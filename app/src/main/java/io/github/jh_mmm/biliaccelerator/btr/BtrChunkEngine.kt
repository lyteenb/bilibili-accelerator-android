package io.github.jh_mmm.biliaccelerator.btr

import io.github.jh_mmm.biliaccelerator.core.BiliAcceleratorCore
import io.github.jh_mmm.biliaccelerator.core.DebugEventBuffer
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugPath
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugResult
import io.github.jh_mmm.biliaccelerator.core.RelayHealthRegistry
import io.github.jh_mmm.biliaccelerator.core.RewriteResult
import io.github.jh_mmm.biliaccelerator.hook.RemoteClient
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolException
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class BtrVerifiedResource(val finalUrl: HttpUrl, val strongEtag: String? = null) {
    fun matches(other: BtrVerifiedResource): Boolean =
        finalUrl == other.finalUrl && (strongEtag == null || strongEtag == other.strongEtag)
}

internal class BtrMediaSample(val totalLength: Long, val start: Long, val bytes: ByteArray) {
    val end: Long get() = start + bytes.size - 1L
    private val verifiedRoutes = object : LinkedHashMap<String, BtrVerifiedResource>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BtrVerifiedResource>?): Boolean =
            size > 40
    }

    @Synchronized fun verifiedResource(url: String): BtrVerifiedResource? = verifiedRoutes[url]

    @Synchronized fun isVerified(url: String): Boolean = url in verifiedRoutes

    @Synchronized fun markVerified(url: String, resource: BtrVerifiedResource) {
        verifiedRoutes[url] = resource
    }

    @Synchronized fun forgetVerification(url: String, expected: BtrVerifiedResource) {
        if (verifiedRoutes[url] == expected) verifiedRoutes.remove(url)
    }
}

object BtrChunkEngine {

    const val CHUNK_SIZE_AUDIO = 128 * 1024
    const val CHUNK_SIZE_VIDEO = 512 * 1024
    const val AUDIO_MAX_CONCURRENCY = 2
    const val PROBE_PREFIX_BYTES = 64 * 1024

    private const val VIDEO_PROBE_BYTES = 128 * 1024
    private const val AUDIO_PROBE_BYTES = 64 * 1024
    private const val MIN_FALLBACK_SAMPLE_BYTES = 4096
    private val probeSlotWaitNanos = TimeUnit.SECONDS.toNanos(2)
    private val chunkSlotWaitNanos = TimeUnit.SECONDS.toNanos(5)
    private val slotRetryIntervalNanos = TimeUnit.MILLISECONDS.toNanos(35)
    private const val PROBE_ROUTE_TIMEOUT_MS = 7_000L
    private const val MAX_PREFETCH_CHUNKS = 16
    private const val MAX_MEMORY_PREFETCH_BYTES = 8 * 1024 * 1024L
    private const val MAX_PENALTY_ENTRIES = 256
    private const val MAX_HOST_PENALTY_MS = 10L * 60 * 1000L
    private const val SINGLE_RELAY_CONCURRENCY_CAP = 4
    private const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36 BiliApp/7800300"

    private data class HostPenalty(val until: Long, val failures: Int)
    private val cdnPenalties = object : LinkedHashMap<String, HostPenalty>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HostPenalty>?): Boolean =
            size > MAX_PENALTY_ENTRIES
    }
    private val failoverSequence = AtomicLong(0L)
    private val streamReportSequence = AtomicLong(0L)

    // Each queued or completed video chunk holds its process-wide reservation
    // until delivered or discarded. Audio has dedicated workers and capacity.
    private const val BUFFER_UNIT = 64 * 1024
    private val videoBudget = Semaphore(24 * 1024 * 1024 / BUFFER_UNIT, true)
    private val audioBudget = Semaphore(4 * 1024 * 1024 / BUFFER_UNIT, true)
    private val videoWorkers = workerPool(16, 192, "BTR-Video")
    private val audioWorkers = workerPool(4, 32, "BTR-Audio")

    private fun workerPool(threads: Int, queued: Int, name: String) = ThreadPoolExecutor(
        threads, threads, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(queued),
        { task -> Thread(task, name).apply { isDaemon = true } }
    )

    private data class DownloadedChunk(val bytes: ByteArray, val host: String, val latency: Long)

    private class PendingChunk(
        private val budget: Semaphore,
        private val permits: Int
    ) {
        private val ready = CountDownLatch(1)
        private var running = false
        private var discarded = false
        private var result: DownloadedChunk? = null

        @Synchronized
        fun start(): Boolean {
            if (discarded) return false
            running = true
            return true
        }

        @Synchronized
        fun finish(chunk: DownloadedChunk?) {
            running = false
            if (discarded) budget.release(permits) else result = chunk
            ready.countDown()
        }

        fun await(stream: BtrCallRegistry.Stream): DownloadedChunk? {
            while (!stream.isClosed) {
                if (ready.await(100, TimeUnit.MILLISECONDS)) return result
            }
            return null
        }

        @Synchronized
        fun discard() {
            if (discarded) return
            discarded = true
            result = null
            if (!running) budget.release(permits)
        }
    }

    private class StreamStatsTracker(
        val sessionId: String,
        val primaryHost: String,
        @Volatile var concurrency: Int,
        @Volatile var burstConcurrency: Int,
        val proxyPort: Int,
        val isEpisode: Boolean,
        val isAudio: Boolean
    ) {
        val totalChunks = AtomicInteger(0)
        val totalBytes = AtomicLong(0L)
        val totalLatency = AtomicLong(0L)
        val hitHosts = ConcurrentHashMap.newKeySet<String>()

        fun recordChunk(host: String, bytes: Long, latencyMs: Long) {
            totalChunks.incrementAndGet()
            totalBytes.addAndGet(bytes)
            totalLatency.addAndGet(latencyMs)
            hitHosts.add(host)
        }

        fun finishAndReport(outcome: TransferOutcome, requestedBytes: Long) {
            val count = totalChunks.get()
            val bytes = totalBytes.get()
            val status = outcome.name.lowercase(Locale.ROOT)
            DebugEventBuffer.recordLazy("BTR") {
                "stream-$status session=$sessionId chunks=$count bytes=$bytes cdns=${hitHosts.size} requested=$requestedBytes"
            }
            if (outcome != TransferOutcome.COMPLETE || count == 0) return

            val avgLatency = totalLatency.get() / count
            val mbStr = String.format(Locale.getDefault(), "%.1f", bytes / (1024.0 * 1024.0))

            val prefix = when {
                isEpisode -> "BTR剧集加速"
                isAudio -> "BTR音频优化"
                else -> "BTR并发加速"
            }
            val summaryReason = "$prefix · ${count}分片(${mbStr}MB) · ${hitHosts.size}个CDN · 均时${avgLatency}ms"
            val concurrencyLabel = if (burstConcurrency > concurrency) {
                "冲刺${burstConcurrency}/稳定${concurrency}线程"
            } else {
                "${concurrency}线程"
            }

            val result = RewriteResult(
                changed = true,
                originalUrl = "",
                finalUrl = "",
                originalHost = primaryHost,
                targetHost = "127.0.0.1:$proxyPort ($concurrencyLabel)",
                reason = summaryReason,
                isPcdn = false,
                isMcdn = false,
                segmentKey = "btr_stream_${sessionId}_${streamReportSequence.incrementAndGet()}",
                isBtr = true,
                btrChunks = count,
                btrBytes = bytes,
                btrConcurrency = concurrency,
                btrCdnCount = hitHosts.size,
                btrAvgLatencyMs = avgLatency
            )
            RemoteClient.notifyRewrite(result)
        }
    }

    internal data class BtrConcurrencyCaps(
        val burst: Int,
        val steady: Int
    )

    internal fun calculateConcurrencyCaps(
        requestedConcurrency: Int,
        autoConcurrency: Boolean,
        isAudio: Boolean,
        isSingleRelay: Boolean,
        isRelayFamily: Boolean,
        memoryBoundPrefetch: Int
    ): BtrConcurrencyCaps {
        val memoryCap = memoryBoundPrefetch.coerceIn(1, MAX_PREFETCH_CHUNKS)
        val requested = requestedConcurrency.coerceIn(2, 16)
        val steady = when {
            isAudio -> AUDIO_MAX_CONCURRENCY
            isSingleRelay || isRelayFamily -> minOf(requested, SINGLE_RELAY_CONCURRENCY_CAP)
            else -> requested
        }.coerceAtMost(memoryCap)
        val burst = when {
            isAudio || !autoConcurrency || isSingleRelay -> steady
            else -> maxOf(steady, 8)
        }.coerceAtMost(memoryCap)
        return BtrConcurrencyCaps(burst = burst, steady = steady)
    }

    internal fun calculateAdaptivePenaltyMs(
        baseDurationMs: Long,
        consecutiveFailures: Int,
        maxDurationMs: Long = MAX_HOST_PENALTY_MS
    ): Long {
        val failures = consecutiveFailures.coerceAtLeast(1)
        val shift = (failures - 1).coerceAtMost(3)
        val multiplied = baseDurationMs.coerceAtLeast(1L) shl shift
        return multiplied.coerceAtMost(maxDurationMs.coerceAtLeast(baseDurationMs.coerceAtLeast(1L)))
    }

    /**
     * 自适应切片尺寸计算：
     * 根据视频总长度（清晰度与体积表征）动态调整切片大小：
     * - 音频流保持 128KB 极低延时
     * - < 15MB: 256KB (小文件/低码率，保证极低首帧起播时延)
     * - 15MB ~ 60MB: 512KB (720P/1080P 常规基准切片)
     * - >= 60MB: 1024KB (1MB)，以限制高码率视频的预取内存
     */
    fun calculateDynamicChunkSize(
        totalLength: Long,
        baseChunkSizeKb: Int,
        autoChunkSize: Boolean,
        isAudio: Boolean
    ): Long {
        if (isAudio) return 128 * 1024L
        if (!autoChunkSize) return (baseChunkSizeKb.coerceIn(128, 2048) * 1024).toLong()
        return when {
            totalLength <= 0 -> (baseChunkSizeKb.coerceIn(128, 2048) * 1024).toLong()
            totalLength < 15 * 1024 * 1024L -> 256 * 1024L
            totalLength < 60 * 1024 * 1024L -> 512 * 1024L
            else -> 1024 * 1024L // 移动端自适应优化：大文件/4K 自动切片上限建议为 1024KB (1MB)，大幅缓解堆内存与 OOM 压力
        }
    }

    private class SeekAuthFallback(val url: String) {
        private enum class State { WAITING_FOR_403, ALLOWED, RESPONSE_STARTED }
        private val state = AtomicReference(State.WAITING_FOR_403)

        fun allowBeforeHeaders(): Boolean = state.compareAndSet(State.WAITING_FOR_403, State.ALLOWED)
        fun isAllowed(): Boolean = state.get() == State.ALLOWED

        fun responseStarted() {
            state.compareAndSet(State.WAITING_FOR_403, State.RESPONSE_STARTED)
        }
    }

    private data class SourceRequest(
        val session: BtrMediaSession,
        val stream: BtrCallRegistry.Stream,
        val userAgent: String,
        val playerReferer: String?,
        val callFactory: (OkHttpClient, Request) -> Call,
        val trace: BtrRequestTrace?,
        val probeTimeoutMs: Long,
        val canUseDirectRoute: (String) -> Boolean,
        val plan: BtrCandidatePlan? = session.candidatePlan,
        val excludedFallbackUrl: String? = null,
        val seekAuthFallback: SeekAuthFallback? = null,
        val failures: AtomicInteger = AtomicInteger(),
        private val forbiddenRoutes: MutableSet<String> = ConcurrentHashMap.newKeySet()
    ) {
        var attemptedAuthFallbackUrl: String? = null

        fun recordFailure(reason: RouteFailure) {
            failures.getAndUpdate { it or reason.bit }
        }

        fun hasFailure(reason: RouteFailure): Boolean = failures.get() and reason.bit != 0

        fun recordForbidden(url: String) {
            forbiddenRoutes.add(url)
            val fallback = seekAuthFallback
            if (url == session.primaryUrl) {
                session.recordPrimaryForbidden()
                if (fallback?.allowBeforeHeaders() == true) {
                    DebugEventBuffer.recordLazy("BTR") { "auth_fallback stage=cached_seek host=${extractHostname(fallback.url)}" }
                }
            }
        }

        fun wasForbidden(url: String): Boolean =
            hasFailure(RouteFailure.AUTH) && forbiddenRoutes.contains(url)

        fun allExplicitlyForbidden(candidates: List<String>): Boolean =
            candidates.isNotEmpty() && failures.get() == RouteFailure.AUTH.bit &&
                forbiddenRoutes.containsAll(candidates)
    }

    private enum class RouteFailure(val bit: Int, val label: String) {
        AUTH(1, "auth"),
        HTTP(2, "http"),
        NETWORK(4, "network"),
        RANGE(8, "range"),
        INVALID(16, "invalid"),
        PROBE_TIMEOUT(32, "probe_timeout"),
        SLOT_BUSY(64, "slots_busy"),
        PROXY_POLICY(128, "proxy_policy")
    }

    private class ProxyRequired : IOException("System proxy required")

    private fun failBeforeResponse(
        source: SourceRequest,
        out: OutputStream,
        stage: String,
        authCandidates: List<String> = emptyList()
    ) {
        val forbidden = source.allExplicitlyForbidden(authCandidates)
        val status = if (forbidden) 403 else 502
        if (DebugEventBuffer.isEnabled) {
            val flags = source.failures.get()
            val causes = RouteFailure.entries.filter { flags and it.bit != 0 }.joinToString("+") { it.label }
            DebugEventBuffer.record("BTR", "$stage failure=${causes.ifEmpty { "unavailable" }}")
        }
        writeError(out, status, if (forbidden) "Forbidden" else "Bad Gateway", trace = source.trace)
    }

    private enum class PipeResult { COMPLETE, FAILED_BEFORE_RESPONSE, FAILED_AFTER_RESPONSE }
    private enum class TransferOutcome { COMPLETE, FAILED, CANCELLED }

    private data class Probe(
        val totalLength: Long = -1L,
        val contentType: String? = null,
        val offset: Long = 0L,
        val firstBytes: ByteArray? = null,
        val host: String = "",
        val latency: Long = 0L,
        val transferred: Boolean = false,
        val sourceUrl: String? = null,
        val resource: BtrVerifiedResource? = null
    )

    internal fun pipeStream(
        session: BtrMediaSession,
        range: BtrRangeRequest,
        head: Boolean,
        out: OutputStream,
        stream: BtrCallRegistry.Stream,
        concurrency: Int,
        chunkSizeKb: Int,
        autoConcurrency: Boolean,
        autoChunkSize: Boolean,
        proxyPort: Int,
        userAgent: String?,
        referer: String?,
        probeTimeoutMs: Long = PROBE_ROUTE_TIMEOUT_MS,
        canUseDirectRoute: (String) -> Boolean = BtrHttpClient::canUseDirectRoute,
        callFactory: (OkHttpClient, Request) -> Call = OkHttpClient::newCall
    ) {
        val effectiveUserAgent = userAgent?.trim()?.takeIf(BtrLocalProxyServer::isUsableClientUserAgent)?.take(1024)
            ?.also { session.userAgent = it }
            ?: session.userAgent?.trim()?.takeIf(BtrLocalProxyServer::isUsableClientUserAgent)?.take(1024)
            ?: DEFAULT_USER_AGENT
        val effectivePlayerReferer = BtrHttpSafety.validatedPlayerReferer(referer)
            ?.also { session.observedPlayerReferer = it }
            ?: session.observedPlayerReferer?.let(BtrHttpSafety::validatedPlayerReferer)
        val source = SourceRequest(
            session, stream, effectiveUserAgent,
            effectivePlayerReferer, callFactory,
            BtrRequestTrace.start(session, head, range.isPartial), probeTimeoutMs, canUseDirectRoute
        )
        try {
            pipeResponse(source, range, head, out, concurrency, chunkSizeKb, autoConcurrency, autoChunkSize, proxyPort)
        } catch (error: InterruptedException) {
            source.trace?.result(PlaybackDebugResult.CANCELLED)
            throw error
        } catch (error: IOException) {
            source.trace?.result(writeFailure(error, stream))
            throw error
        } finally {
            source.trace?.finish(cancelled = stream.isClosed)
        }
    }

    private fun writeFailure(error: IOException, stream: BtrCallRegistry.Stream): PlaybackDebugResult = when {
        error is BtrDownstreamWriteException -> PlaybackDebugResult.DOWNSTREAM_CLOSED
        stream.isClosed -> PlaybackDebugResult.CANCELLED
        else -> PlaybackDebugResult.FAILED
    }

    private fun pipeResponse(
        source: SourceRequest,
        range: BtrRangeRequest,
        head: Boolean,
        out: OutputStream,
        concurrency: Int,
        chunkSizeKb: Int,
        autoConcurrency: Boolean,
        autoChunkSize: Boolean,
        proxyPort: Int
    ) {
        val session = source.session
        val stream = source.stream
        val plan = source.plan
        val authFallback = plan?.authFallbackUrl
        val preferredFallback = authFallback?.takeIf {
            session.hasSuccessfulAuthFallback(it) && session.sample?.isVerified(it) == true &&
                (plan.backupDeadlines[it] ?: Long.MAX_VALUE) > System.currentTimeMillis() / 1000L &&
                !session.isUrlRejected(it) && !isHostPenalized(extractHostname(it))
        }
        val originalCandidates = (listOf(session.primaryUrl) + (plan?.backupUrls ?: session.backupUrls))
            .filter(BtrHttpSafety::isAllowedUpstreamUrl).distinct()
        val candidates = if (preferredFallback == null) originalCandidates else {
            val nodeLimit = session.config?.btrCdnPoolSize?.coerceIn(1, 32) ?: 9
            orderedUrls(listOf(preferredFallback) + originalCandidates, session).take(nodeLimit)
        }
        // A preferred native source can take an active slot, but must not erase an original route.
        val reserveCandidates = if (preferredFallback == null) emptyList() else {
            originalCandidates.filterNot { it in candidates }
        }
        val synthesized = plan?.synthesizedUrls.orEmpty()
        val primaryRelay = session.primaryUrl.takeIf(BiliAcceleratorCore::isRelayWrapper)
            ?.let(BiliAcceleratorCore::unwrapRelayUrl)
        val canProbe: (String) -> Boolean = { url ->
            url !in synthesized || (primaryRelay != null && BiliAcceleratorCore.unwrapRelayUrl(url) == primaryRelay)
        }
        val probeCandidates = candidates.filter(canProbe)
        val probeReserve = reserveCandidates.filter(canProbe)
        val safeFallback = session.safeFallbackUrl
        val fallbackCandidates = (probeCandidates + listOfNotNull(safeFallback)).distinct()
        if (head) {
            val length = session.totalLength
            if (length >= 0L) {
                writeHeaders(out, 200, "OK", session.contentType, length, null, true, source.trace)
                return
            }
            val result = firstAvailableRoute(
                source, orderedUrls(fallbackCandidates, session), reserveRoutes = probeReserve - fallbackCandidates.toSet()
            ) { url ->
                pipeUpstream(source, url, BtrRangeRequest.Full, head = true, out, waitForHost = false)
                    .takeUnless { it == PipeResult.FAILED_BEFORE_RESPONSE }
            }
            if (result != null) return
            if (stream.isClosed) return
            // Some media CDNs accept range GETs and reject HEAD.
            val probe = probeMedia(
                source, fallbackCandidates, BtrRangeRequest.Full, 1, out, headOnly = true,
                reserveRoutes = probeReserve - fallbackCandidates.toSet()
            )
            if (probe?.transferred == true) return
            if (probe != null && probe.totalLength >= 0L) {
                writeHeaders(out, 200, "OK", probe.contentType, probe.totalLength, null, true, source.trace)
            } else if (!stream.isClosed) {
                failBeforeResponse(source, out, "head_failed")
            }
            return
        }

        val directDeadline = session.activeFallbackDeadline()
        val attemptedDirect = safeFallback?.takeIf { directDeadline != null }
        if (attemptedDirect != null && directDeadline != null) {
            when (pipeUpstream(source, attemptedDirect, range, head = false, out)) {
                PipeResult.COMPLETE -> return
                PipeResult.FAILED_AFTER_RESPONSE -> {
                    session.clearDirectFallback(directDeadline)
                    return
                }
                PipeResult.FAILED_BEFORE_RESPONSE -> session.clearDirectFallback(directDeadline)
            }
        }

        val isAudio = session.isAudio
        val probeSize = if (isAudio) AUDIO_PROBE_BYTES else VIDEO_PROBE_BYTES
        val requestedStart = range.start ?: 0L
        val knownLength = session.totalLength
        val cached = session.sample
        val probe = if (knownLength > 0L && (requestedStart > 0L || range.start == null && range.isPartial)) {
            Probe(totalLength = knownLength, contentType = session.contentType)
        } else {
            probeMedia(
                source, probeCandidates.filterNot { it == attemptedDirect }, range, probeSize, out,
                authFallback = authFallback.takeUnless { preferredFallback != null },
                reserveRoutes = probeReserve.filterNot { it == attemptedDirect },
                cachedSample = cached,
                preferredFallback = preferredFallback
            )
        }

        if (probe == null) {
            if (stream.isClosed) return
            if (safeFallback != null && safeFallback != attemptedDirect &&
                safeFallback !in probeCandidates && safeFallback !in probeReserve
            ) {
                when (pipeUpstream(source, safeFallback, range, head = false, out)) {
                    PipeResult.COMPLETE -> {
                        session.armDirectFallback()
                        DebugEventBuffer.record("BTR", "direct_fallback_succeeded stage=probe")
                        return
                    }
                    PipeResult.FAILED_AFTER_RESPONSE -> return
                    PipeResult.FAILED_BEFORE_RESPONSE -> Unit
                }
            } else if (safeFallback != null && safeFallback != attemptedDirect &&
                !session.isUrlRejected(safeFallback) && !source.hasFailure(RouteFailure.SLOT_BUSY)
            ) {
                BtrSessionManager.recordDirectFallback(session.originalUrl)
            }
            // An untried, busy or previously rejected candidate cannot prove an authentication failure.
            val attempted = source.attemptedAuthFallbackUrl
            failBeforeResponse(
                source, out, "probe_failed candidates=${probeCandidates.size + probeReserve.size}",
                fallbackCandidates + probeReserve + listOfNotNull(attempted)
            )
            return
        }
        if (probe.transferred) return

        val total = probe.totalLength
        val resolved = range.resolve(total)
        if (resolved == null) {
            if (!range.isPartial && total == 0L) {
                writeHeaders(out, 200, "OK", probe.contentType, 0L, null, trace = source.trace)
            } else {
                writeError(out, 416, "Range Not Satisfiable", total, source.trace)
            }
            return
        }

        val contentType = probe.contentType ?: if (isAudio) "audio/mp4" else "video/mp4"
        val probeBytes = probe.firstBytes
        val sample = if (probeBytes != null) {
            val candidate = BtrMediaSample(total, probe.offset, probeBytes.copyOf(minOf(probeBytes.size, PROBE_PREFIX_BYTES)))
            checkNotNull(probe.resource)
            session.cacheSample(candidate, contentType, checkNotNull(probe.sourceUrl), probe.resource)
        } else cached?.takeIf { it.totalLength == total }
        val seekAuthFallback = if (probeBytes == null && preferredFallback == null &&
            sample != null && sample.bytes.size >= MIN_FALLBACK_SAMPLE_BYTES
        ) {
            authFallback?.let(::SeekAuthFallback)?.also {
                if (session.hasRecentPrimaryForbidden()) it.allowBeforeHeaders()
            }
        } else null
        val activeChunkSize = calculateDynamicChunkSize(total, chunkSizeKb, autoChunkSize, isAudio)
        val hosts = candidates.map(::extractHostname).distinct()
        val isRelay = BiliAcceleratorCore.isRelayUrl(session.primaryUrl)
        val caps = calculateConcurrencyCaps(
            concurrency, autoConcurrency, isAudio, isRelay && hosts.size <= 1,
            isRelay, (MAX_MEMORY_PREFETCH_BYTES / activeChunkSize).toInt()
        )
        val stats = StreamStatsTracker(
            session.sessionId, extractHostname(session.primaryUrl), caps.steady, caps.burst,
            proxyPort, session.isEpisode, session.isAudio
        )

        source.trace?.route(PlaybackDebugPath.SEGMENTED, host = probe.host.ifEmpty { null })
        val contentRange = if (range.isPartial) "bytes ${resolved.start}-${resolved.end}/$total" else null
        var headersSent = false
        fun beginResponse() {
            if (headersSent) return
            seekAuthFallback?.responseStarted()
            writeHeaders(out, if (range.isPartial) 206 else 200,
                if (range.isPartial) "Partial Content" else "OK", contentType, resolved.length, contentRange, true, source.trace)
            headersSent = true
        }

        var offset = resolved.start
        var outcome = TransferOutcome.FAILED
        try {
            if (probeBytes != null && offset >= probe.offset && offset - probe.offset < probeBytes.size) {
                val from = (offset - probe.offset).toInt()
                val length = minOf((probeBytes.size - from).toLong(), resolved.length).toInt()
                beginResponse()
                out.write(probeBytes, from, length)
                source.trace?.bodyWritten(length, chunk = true)
                out.flush()
                stats.recordChunk(probe.host, length.toLong(), probe.latency)
                probe.sourceUrl?.takeIf { it == source.attemptedAuthFallbackUrl }
                    ?.let(session::recordSuccessfulAuthFallback)
                offset += length
            }
            val chunkCandidates = if (probe.sourceUrl != null && probe.sourceUrl == source.attemptedAuthFallbackUrl) {
                // This original, sample-checked source can replace the rejected rewritten primary.
                candidates.map { if (it == session.primaryUrl) probe.sourceUrl else it }
            } else candidates
            val chunkSource = source.copy(excludedFallbackUrl = attemptedDirect, seekAuthFallback = seekAuthFallback)
            val activeChunks = chunkCandidates.filterNot { it == attemptedDirect }
            val reserveChunks = reserveCandidates.filterNot { it == attemptedDirect }
            outcome = deliverChunks(
                chunkSource,
                activeChunks,
                reserveChunks,
                synthesized, sample, total, offset, resolved.end, activeChunkSize, caps, out, stats, ::beginResponse
            )
            if (!headersSent && outcome == TransferOutcome.FAILED) {
                val eligibleFallback = seekAuthFallback?.takeIf { it.isAllowed() }?.url
                failBeforeResponse(
                    chunkSource, out, "chunk_failed_before_headers",
                    activeChunks + reserveChunks + listOfNotNull(safeFallback, eligibleFallback)
                )
            }
        } catch (error: IOException) {
            outcome = TransferOutcome.CANCELLED
            throw error
        } catch (error: InterruptedException) {
            outcome = TransferOutcome.CANCELLED
            throw error
        } finally {
            source.trace?.result(when (outcome) {
                TransferOutcome.COMPLETE -> PlaybackDebugResult.COMPLETE
                TransferOutcome.CANCELLED -> PlaybackDebugResult.CANCELLED
                TransferOutcome.FAILED -> PlaybackDebugResult.FAILED
            })
            stats.finishAndReport(outcome, resolved.length)
        }
    }

    private fun deliverChunks(
        source: SourceRequest,
        urls: List<String>,
        reserveRoutes: List<String>,
        synthesized: Set<String>,
        sample: BtrMediaSample?,
        total: Long,
        start: Long,
        end: Long,
        chunkSize: Long,
        caps: BtrConcurrencyCaps,
        out: OutputStream,
        stats: StreamStatsTracker,
        beginResponse: () -> Unit
    ): TransferOutcome {
        val budget = if (source.session.isAudio) audioBudget else videoBudget
        val workers = if (source.session.isAudio) audioWorkers else videoWorkers
        val pending = ArrayDeque<PendingChunk>()
        var offset = start
        var dispatched = 0L
        var delivered = 0L
        try {
            while ((offset <= end || pending.isNotEmpty()) && !source.stream.isClosed) {
                val window = if (delivered < 4) caps.burst else caps.steady
                while (offset <= end && pending.size < window && !source.stream.isClosed) {
                    val chunkStart = offset
                    val chunkEnd = minOf(end - chunkStart + 1, chunkSize) + chunkStart - 1
                    val permits = ((chunkEnd - chunkStart + BUFFER_UNIT) / BUFFER_UNIT).toInt()
                    if (!budget.tryAcquire(permits, if (pending.isEmpty()) 100L else 0L, TimeUnit.MILLISECONDS)) break

                    val index = dispatched++
                    val task = PendingChunk(budget, permits)
                    pending.addLast(task)
                    try {
                        workers.execute {
                            if (task.start()) {
                                var result: DownloadedChunk? = null
                                try {
                                    result = fetchChunk(source, urls, reserveRoutes, synthesized, sample, total, chunkStart, chunkEnd, index)
                                } finally {
                                    task.finish(result)
                                }
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        task.finish(null)
                    }
                    offset = chunkEnd + 1
                }

                val task = pending.pollFirst() ?: continue
                try {
                    val chunk = task.await(source.stream)
                    if (chunk == null) {
                        if (!source.stream.isClosed) {
                            DebugEventBuffer.recordLazy("BTR") { "chunk_failed index=$delivered" }
                            val fallback = source.session.safeFallbackUrl
                            if (fallback != null && fallback != source.excludedFallbackUrl &&
                                !source.session.isUrlRejected(fallback) && !source.hasFailure(RouteFailure.SLOT_BUSY)
                            ) {
                                BtrSessionManager.recordDirectFallback(source.session.originalUrl)
                            }
                        }
                        return if (source.stream.isClosed) TransferOutcome.CANCELLED else TransferOutcome.FAILED
                    }
                    if (delivered == 0L) beginResponse()
                    out.write(chunk.bytes)
                    source.trace?.bodyWritten(chunk.bytes.size, chunk = true)
                    out.flush()
                    stats.recordChunk(chunk.host, chunk.bytes.size.toLong(), chunk.latency)
                    delivered++
                } finally {
                    task.discard()
                }
            }
            return if (source.stream.isClosed) TransferOutcome.CANCELLED else TransferOutcome.COMPLETE
        } finally {
            // Closing the request prevents queued work from registering a late call.
            source.stream.close()
            pending.forEach { it.discard() }
        }
    }

    private fun refererFor(source: SourceRequest, url: HttpUrl): String? =
        source.playerReferer ?: source.session.referer.takeUnless {
            source.session.isNativeAppStream || BtrHttpSafety.isNativeAppUrl(url)
        }

    private fun request(source: SourceRequest, url: String, range: String?, head: Boolean = false): Request {
        val upstream = url.toHttpUrl()
        return Request.Builder().url(upstream)
            .header("User-Agent", source.userAgent)
            .header("Accept-Encoding", "identity")
            .apply {
                refererFor(source, upstream)?.let { header("Referer", it) }
                if (head) head() else if (range != null) header("Range", range)
            }.build()
    }

    private inline fun <T> execute(
        source: SourceRequest,
        client: OkHttpClient,
        request: Request,
        waitForHost: Boolean = true,
        deadlineNanos: Long? = null,
        block: (Response, Long, BtrProbeDeadline?) -> T
    ): T {
        val routeLease = source.session.acquireRoute(request.url.host) ?: throw RouteBusy()
        routeLease.use {
            return executeOnRoute(source, client, request, waitForHost, deadlineNanos, block)
        }
    }

    private inline fun <T> executeOnRoute(
        source: SourceRequest,
        client: OkHttpClient,
        request: Request,
        waitForHost: Boolean,
        deadlineNanos: Long?,
        block: (Response, Long, BtrProbeDeadline?) -> T
    ): T {
        var current = request
        var redirectNanos = 0L
        repeat(5) {
            if (deadlineNanos != null && System.nanoTime() - deadlineNanos >= 0L) throw BtrProbeTimeout()
            val upstreamUrl = current.url.toString()
            if (!BtrHttpSafety.isAllowedUpstreamUrl(upstreamUrl)) {
                throw IOException("Blocked unsafe upstream URL")
            }
            if (!source.canUseDirectRoute(upstreamUrl)) throw ProxyRequired()
            val slots = BtrHttpClient.acquireHost(
                current.url.host, source.session.isAudio, source.stream, waitForHost, deadlineNanos
            ) ?: run {
                if (deadlineNanos != null && System.nanoTime() - deadlineNanos >= 0L) throw BtrProbeTimeout()
                throw RouteBusy()
            }
            try {
                val call = source.callFactory(client, current)
                if (!source.stream.register(call)) throw IOException("Stream canceled")
                try {
                    BtrProbeDeadline.watch(call, deadlineNanos).use { probeWatch ->
                        probeWatch?.check()
                        val began = System.nanoTime()
                        try {
                            call.execute().use { response ->
                                probeWatch?.check()
                                val redirected = BtrHttpClient.redirectRequest(current, response)
                                if (redirected == null) {
                                    source.trace?.upstream(response.code, response.request.url)
                                    return block(response, began - redirectNanos, probeWatch)
                                }
                                val referer = refererFor(source, redirected.url)
                                current = if (redirected.header("Referer") == referer) redirected else {
                                    redirected.newBuilder().apply {
                                        if (referer == null) removeHeader("Referer") else header("Referer", referer)
                                    }.build()
                                }
                            }
                        } catch (error: IOException) {
                            if (probeWatch?.timedOut == true && error !is BtrProbeTimeout) throw BtrProbeTimeout()
                            throw error
                        }
                        redirectNanos += System.nanoTime() - began
                    }
                } finally {
                    source.stream.unregister(call)
                }
            } finally {
                slots.close()
            }
        }
        throw IOException("Too many upstream redirects")
    }

    private inline fun <T : Any> firstAvailableRoute(
        source: SourceRequest,
        orderedRoutes: List<String>,
        deadlineNanos: Long? = null,
        slotWaitNanos: Long = probeSlotWaitNanos,
        seekFallback: SeekAuthFallback? = null,
        reserveRoutes: List<String> = emptyList(),
        attempt: (String) -> T?
    ): T? {
        val waiting = orderedRoutes.toMutableList()
        // Recheck time after EWMA rotation, including seeks on a long-lived session.
        val deadlines = source.plan?.backupDeadlines.orEmpty()
        if (waiting.size > 1 && deadlines.isNotEmpty()) {
            val now = System.currentTimeMillis() / 1000L
            if (deadlines.values.any { it <= now }) waiting.sortBy { (deadlines[it] ?: Long.MAX_VALUE) <= now }
        }
        var waitStarted: Long? = null
        var seekFallbackQueued = false
        var reserveQueued = reserveRoutes.isEmpty()
        while (!source.stream.isClosed) {
            val candidates = waiting.iterator()
            while (candidates.hasNext() && !source.stream.isClosed) {
                if (deadlineNanos != null && System.nanoTime() - deadlineNanos >= 0L) return null
                try {
                    attempt(candidates.next())?.let { return it }
                    candidates.remove()
                } catch (_: RouteBusy) {
                    // Try the remaining candidates before waiting for a slot.
                }
            }
            if (source.stream.isClosed) break
            // Another in-flight chunk can authorize the fallback while we are waiting for a host slot.
            if (!seekFallbackQueued && seekFallback?.isAllowed() == true) {
                val expired = (deadlines[seekFallback.url] ?: Long.MAX_VALUE) <= System.currentTimeMillis() / 1000L
                waiting.add(if (expired) waiting.size else 0, seekFallback.url)
                seekFallbackQueued = true
                continue
            }
            if (!reserveQueued && waiting.isEmpty()) {
                waiting.addAll(0, orderedUrls(reserveRoutes, source.session))
                reserveQueued = true
                if (waiting.isNotEmpty()) continue
            }
            if (waiting.isEmpty()) break
            val now = System.nanoTime()
            val start = waitStarted ?: now.also { waitStarted = it }
            val remaining = slotWaitNanos - (now - start)
            if (remaining <= 0L) {
                source.recordFailure(RouteFailure.SLOT_BUSY)
                break
            }
            val available = minOf(remaining, deadlineNanos?.minus(now) ?: Long.MAX_VALUE)
            if (available <= 0L) break
            TimeUnit.NANOSECONDS.sleep(minOf(available, slotRetryIntervalNanos))
        }
        return null
    }

    private fun isFullProbeResponse(response: Response): Boolean =
        response.code == 200 && response.header("Content-Range") == null &&
            usesIdentityEncoding(response) && response.body != null

    private fun probeMedia(
        source: SourceRequest,
        urls: List<String>,
        range: BtrRangeRequest,
        probeSize: Int,
        out: OutputStream,
        headOnly: Boolean = false,
        authFallback: String? = null,
        reserveRoutes: List<String> = emptyList(),
        cachedSample: BtrMediaSample? = null,
        preferredFallback: String? = null
    ): Probe? {
        val start = range.start ?: 0L
        val end = minOf(range.end ?: Long.MAX_VALUE, start + minOf(probeSize - 1L, Long.MAX_VALUE - start))
        val client = if (source.session.isAudio) BtrHttpClient.audioStreamClient else BtrHttpClient.probeClient
        val attemptNanos = TimeUnit.MILLISECONDS.toNanos(source.probeTimeoutMs)
        val roundDeadline = System.nanoTime() + 2 * attemptNanos
        val seek = range.isPartial && range.start != 0L
        var wholeResponseRoute: String? = null
        fun probeRoute(url: String): Probe? {
            var writing = false
            return try {
                val routeDeadline = minOf(roundDeadline, System.nanoTime() + attemptNanos)
                val reference = cachedSample.takeIf { url == authFallback || url == preferredFallback }
                val verified = if (reference == null) null else {
                    verifyCandidate(source, url, reference, client, routeDeadline) ?: return null
                }
                execute(
                    source, client, request(source, url, "bytes=$start-$end"),
                    waitForHost = false, deadlineNanos = routeDeadline
                ) { response, begin, watch ->
                    val host = response.request.url.host
                    if (isFullProbeResponse(response)) {
                        if (reference != null) {
                            source.recordFailure(RouteFailure.RANGE)
                            return@execute null
                        }
                        if (seek && !headOnly) {
                            if (wholeResponseRoute == null) wholeResponseRoute = url
                            return@execute null
                        }
                        // This exact upstream supplied the full representation.
                        watch?.leaveProbe()
                        writing = true
                        source.trace?.route(PlaybackDebugPath.PASSTHROUGH, response.code, host)
                        writeUpstreamResponse(response, out, head = headOnly, trace = source.trace)
                        markHealthy(url)
                        DebugEventBuffer.recordLazy("BTR") { "non_range_passthrough host=$host" }
                        return@execute Probe(transferred = true)
                    }
                    if (response.code == 416) {
                        val length = BtrHttpSafety.parseUnsatisfiedLength(response.header("Content-Range"))
                        if (length != null && (length == 0L || range.resolve(length) == null)) {
                            return@execute Probe(totalLength = length, contentType = response.header("Content-Type"))
                        }
                    }
                    if (response.code != 206) {
                        handleStatus(source, url, response)
                        return@execute null
                    }
                    val resource = BtrVerifiedResource(response.request.url, strongEtag(response))
                    if (verified != null && !verified.matches(resource)) {
                        reference?.forgetVerification(url, verified)
                        rejectUrl(source, url, "probe_resource_changed")
                        return@execute null
                    }
                    val parsed = BtrHttpSafety.parseContentRange(response.header("Content-Range"))
                    val total = parsed?.total
                    if (total == null || parsed.start != start || parsed.end != minOf(end, total - 1)) {
                        rejectUrl(source, url, "probe_range_invalid", RouteFailure.RANGE)
                        return@execute null
                    }
                    val bytes = readChunk(response, start, parsed.end, total)
                    if (bytes == null) {
                        rejectUrl(source, url, "probe_body_invalid")
                        return@execute null
                    }
                    markHealthy(url)
                    if (url == source.session.primaryUrl) source.session.clearPrimaryForbidden()
                    val elapsed = System.nanoTime() - begin
                    source.session.routeMetrics.record(url, bytes.size, elapsed)
                    Probe(total, response.header("Content-Type"), start, bytes, host,
                        TimeUnit.NANOSECONDS.toMillis(elapsed), sourceUrl = url, resource = resource)
                }
            } catch (error: IOException) {
                if (writing) throw error
                if (error is BtrProbeTimeout) {
                    source.recordFailure(RouteFailure.PROBE_TIMEOUT)
                    DebugEventBuffer.recordLazy("BTR") { "probe_deadline host=${extractHostname(url)}" }
                } else {
                    handleNetworkError(source, url, error)
                }
                null
            }
        }
        val rememberedAuthFallback = authFallback?.takeIf { source.session.hasRecentPrimaryForbidden() }
        val probeRoutes = (listOfNotNull(rememberedAuthFallback) + urls).distinct()
        val result = firstAvailableRoute(
            source, orderedUrls(probeRoutes, source.session), roundDeadline, reserveRoutes = reserveRoutes
        ) { url ->
            if (url == rememberedAuthFallback) source.attemptedAuthFallbackUrl = url
            val probe = probeRoute(url)
            if (probe != null || authFallback == null || url != source.session.primaryUrl ||
                !source.wasForbidden(url)
            ) return@firstAvailableRoute probe

            source.attemptedAuthFallbackUrl = authFallback
            if (System.nanoTime() - roundDeadline >= 0L ||
                source.session.isUrlRejected(authFallback) || isHostPenalized(extractHostname(authFallback))
            ) return@firstAvailableRoute null
            try {
                DebugEventBuffer.recordLazy("BTR") { "auth_fallback host=${extractHostname(authFallback)}" }
                probeRoute(authFallback)
            } catch (_: RouteBusy) {
                source.recordFailure(RouteFailure.SLOT_BUSY)
                null
            }
        }.also { probe ->
            if (probe == null && System.nanoTime() - roundDeadline >= 0L) {
                source.recordFailure(RouteFailure.PROBE_TIMEOUT)
            }
        }
        if (result != null || source.stream.isClosed) return result
        val whole = wholeResponseRoute ?: return null
        if (System.nanoTime() - roundDeadline >= 0L) return null
        return when (pipeUpstream(source, whole, range, head = false, out, deadlineNanos = roundDeadline)) {
            PipeResult.COMPLETE, PipeResult.FAILED_AFTER_RESPONSE -> Probe(transferred = true)
            PipeResult.FAILED_BEFORE_RESPONSE -> null
        }
    }

    private fun pipeUpstream(
        source: SourceRequest,
        url: String,
        range: BtrRangeRequest,
        head: Boolean,
        out: OutputStream,
        waitForHost: Boolean = true,
        deadlineNanos: Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(source.probeTimeoutMs) * 2
    ): PipeResult {
        if (source.stream.isClosed || source.session.isUrlRejected(url)) return PipeResult.FAILED_BEFORE_RESPONSE
        var writing = false
        return try {
            val client = if (source.session.isAudio) BtrHttpClient.audioStreamClient else BtrHttpClient.fallbackClient
            // Bound header acquisition across redirects without limiting a validated response body.
            execute(
                source, client, request(source, url, range.headerValue(), head), waitForHost, deadlineNanos
            ) { response, _, watch ->
                val contentRange = response.header("Content-Range")
                if (response.code == 416) {
                    val length = BtrHttpSafety.parseUnsatisfiedLength(contentRange)
                    if (range.isPartial && length != null && range.resolve(length) == null) {
                        watch?.leaveProbe()
                        writing = true
                        writeError(out, 416, "Range Not Satisfiable", length, source.trace)
                        return@execute PipeResult.COMPLETE
                    }
                }
                if (response.code != 200 && response.code != 206) {
                    if (!head || response.code !in listOf(403, 405, 501)) handleStatus(source, url, response)
                    return@execute PipeResult.FAILED_BEFORE_RESPONSE
                }
                if (!usesIdentityEncoding(response) || (!head && response.body == null)) {
                    return@execute PipeResult.FAILED_BEFORE_RESPONSE
                }
                if (response.code == 206) {
                    val actual = BtrHttpSafety.parseContentRange(contentRange)
                    val requested = actual?.total?.let(range::resolve)
                    if (!range.isPartial || requested == null || actual.start != requested.start || actual.end != requested.end) {
                        return@execute PipeResult.FAILED_BEFORE_RESPONSE
                    }
                    val length = response.body?.contentLength() ?: -1L
                    if (length >= 0L && length != requested.length) return@execute PipeResult.FAILED_BEFORE_RESPONSE
                } else if (contentRange != null) {
                    return@execute PipeResult.FAILED_BEFORE_RESPONSE
                }
                watch?.leaveProbe()
                writing = true
                source.trace?.route(PlaybackDebugPath.DIRECT, response.code, response.request.url.host)
                writeUpstreamResponse(response, out, head, source.trace)
                markHealthy(url)
                PipeResult.COMPLETE
            }
        } catch (error: RouteBusy) {
            if (!waitForHost) throw error
            source.recordFailure(RouteFailure.SLOT_BUSY)
            PipeResult.FAILED_BEFORE_RESPONSE
        } catch (error: IOException) {
            if (writing) {
                source.trace?.result(writeFailure(error, source.stream))
                PipeResult.FAILED_AFTER_RESPONSE
            } else {
                if (error is BtrProbeTimeout) {
                    source.recordFailure(RouteFailure.PROBE_TIMEOUT)
                    DebugEventBuffer.recordLazy("BTR") { "direct_header_timeout host=${extractHostname(url)}" }
                } else {
                    handleNetworkError(source, url, error)
                }
                PipeResult.FAILED_BEFORE_RESPONSE
            }
        }
    }

    private fun writeUpstreamResponse(response: Response, out: OutputStream, head: Boolean, trace: BtrRequestTrace?) {
        val range = BtrHttpSafety.parseContentRange(response.header("Content-Range"))
        val length = range?.let { it.end - it.start + 1L }
            ?: response.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0L }
            ?: -1L
        writeHeaders(out, response.code, if (response.code == 206) "Partial Content" else "OK",
            response.header("Content-Type"), length, response.header("Content-Range"),
            range != null || response.header("Accept-Ranges").equals("bytes", ignoreCase = true), trace)
        if (head) return

        val input = response.body?.byteStream() ?: throw EOFException("Missing upstream body")
        val buffer = ByteArray(BUFFER_UNIT)
        var written = 0L
        while (length < 0L || written < length) {
            val limit = if (length < 0L) buffer.size else minOf(buffer.size.toLong(), length - written).toInt()
            val read = input.read(buffer, 0, limit)
            if (read < 0) break
            out.write(buffer, 0, read)
            trace?.bodyWritten(read)
            written += read
        }
        if (length >= 0L && written != length) throw EOFException("Truncated upstream body")
        out.flush()
    }

    private class RouteBusy : Exception()

    private class ChunkBuffer(length: Int) {
        val bytes = ByteArray(length)
        var received = 0
            private set
        data class Resume(val route: String, val resource: HttpUrl, val tag: String)

        private var validator: Resume? = null

        fun resume(): Resume? = validator?.takeIf { received in 32 * 1024 until bytes.size }

        fun read(response: Response, route: String, tag: String?, offset: Int): Boolean {
            val body = response.body ?: return false
            val expected = bytes.size - offset
            val declared = body.contentLength()
            if (declared >= 0L && declared != expected.toLong()) return false

            val input = body.byteStream()
            val savedPrefix = if (offset == 0 && resume() != null) received else offset
            if (savedPrefix > offset && !matchesSavedPrefix(input, savedPrefix)) return false
            received = savedPrefix
            validator = tag?.let { Resume(route, response.request.url, it) }
            while (received < bytes.size) {
                val count = input.read(bytes, received, bytes.size - received)
                if (count < 0) throw EOFException("Truncated upstream range")
                received += count
            }
            if (input.read() < 0) return true
            received = 0
            validator = null
            return false
        }

        private fun matchesSavedPrefix(input: InputStream, length: Int): Boolean {
            val scratch = ByteArray(minOf(8192, length))
            var matched = 0
            while (matched < length) {
                val count = input.read(scratch, 0, minOf(scratch.size, length - matched))
                if (count < 0) throw EOFException("Truncated alternate range prefix")
                for (i in 0 until count) {
                    if (scratch[i] != bytes[matched + i]) return false
                }
                matched += count
            }
            return true
        }
    }

    private fun fetchChunk(
        source: SourceRequest,
        urls: List<String>,
        reserveRoutes: List<String>,
        synthesized: Set<String>,
        sample: BtrMediaSample?,
        total: Long,
        start: Long,
        end: Long,
        index: Long
    ): DownloadedChunk? {
        val ordered = source.session.routeMetrics.order(orderedUrls(urls, source.session), index)
        val client = if (source.session.isAudio) BtrHttpClient.audioClient else BtrHttpClient.client
        val fallback = source.session.safeFallbackUrl
            ?.takeUnless { it == source.excludedFallbackUrl || it in urls || it in reserveRoutes }
        val seekFallback = source.seekAuthFallback
        val buffer = ChunkBuffer((end - start + 1).toInt())
        // Keep room for a retry while bounding all candidates and redirects together.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(client.callTimeoutMillis.toLong() * 2)
        fun download(url: String, resume: ChunkBuffer.Resume? = null): DownloadedChunk? {
            if (source.stream.isClosed || source.session.isUrlRejected(url) ||
                isHostPenalized(extractHostname(url))
            ) return null
            val requiresFullSample = url in synthesized || url == fallback || url == seekFallback?.url
            if (requiresFullSample && (sample == null || sample.bytes.size < MIN_FALLBACK_SAMPLE_BYTES)) return null
            val verified = if (sample == null) null else {
                verifyCandidate(source, url, sample, client, deadline) ?: return null
            }

            val prefix = if (resume == null) 0 else buffer.received
            val actualStart = start + prefix
            val request = request(source, url, "bytes=$actualStart-$end").let { base ->
                if (resume == null) base else base.newBuilder().header("If-Range", resume.tag).build()
            }
            var readingBody = false
            return try {
                execute(source, client, request, waitForHost = false, deadlineNanos = deadline) { response, begin, _ ->
                    val rangeMatches = matchesChunkRange(response, actualStart, end, total)
                    val responseTag = strongEtag(response)
                    if (resume != null && (response.code == 200 || response.code == 412 || response.code == 416 ||
                            (response.code == 206 && (!rangeMatches || responseTag != resume.tag ||
                                response.request.url != resume.resource)))
                    ) {
                        // A validator is only reusable on the resource that supplied the prefix.
                        return@execute null
                    }
                    if (response.code != 206) {
                        handleStatus(source, url, response)
                        if (response.code == 200) rejectUrl(source, url, "chunk_range_ignored")
                        return@execute null
                    }
                    if (verified != null && !verified.matches(BtrVerifiedResource(response.request.url, responseTag))) {
                        sample?.forgetVerification(url, verified)
                        rejectUrl(source, url, "chunk_resource_changed")
                        return@execute null
                    }
                    readingBody = rangeMatches
                    if (!rangeMatches || !buffer.read(response, url, responseTag, prefix)) {
                        rejectUrl(source, url, "chunk_body_invalid")
                        return@execute null
                    }
                    val elapsed = System.nanoTime() - begin
                    source.session.routeMetrics.record(url, buffer.bytes.size - prefix, elapsed)
                    markHealthy(url)
                    if (url == source.session.primaryUrl) source.session.clearPrimaryForbidden()
                    if (url == fallback) source.session.armDirectFallback()
                    if (url == seekFallback?.url) source.session.recordSuccessfulAuthFallback(url)
                    if (prefix > 0) source.trace?.resumed()
                    DownloadedChunk(buffer.bytes, response.request.url.host, TimeUnit.NANOSECONDS.toMillis(elapsed))
                }
            } catch (error: IOException) {
                if (error is BtrProbeTimeout) {
                    source.recordFailure(RouteFailure.PROBE_TIMEOUT)
                } else if (readingBody && !source.stream.isClosed) {
                    if (buffer.resume() != null) {
                        source.trace?.interrupted()
                    } else {
                        rejectUrl(source, url, "chunk_body_interrupted")
                    }
                } else {
                    handleNetworkError(source, url, error)
                }
                null
            }
        }

        // Busy routes share a bounded wait. A ready alternate can serve a whole, prefix-checked chunk.
        firstAvailableRoute(
            source, ordered + listOfNotNull(fallback), deadlineNanos = deadline, slotWaitNanos = chunkSlotWaitNanos,
            seekFallback = seekFallback, reserveRoutes = reserveRoutes
        ) { url ->
            download(url)
        }?.let { return it }

        val resume = buffer.resume() ?: return null
        return firstAvailableRoute(source, listOf(resume.route), deadlineNanos = deadline) { url ->
            download(url, resume)
        }
    }

    private fun verifyCandidate(
        source: SourceRequest,
        url: String,
        sample: BtrMediaSample,
        client: OkHttpClient,
        deadlineNanos: Long
    ): BtrVerifiedResource? {
        sample.verifiedResource(url)?.let { return it }
        val session = source.session
        val slot = session.verificationSlot(url)
        return try {
            if (!BtrHttpClient.acquireSlot(slot, source.stream, wait = false)) throw RouteBusy()
            try {
                sample.verifiedResource(url)?.let { return it }
                if (session.isUrlRejected(url) || isHostPenalized(extractHostname(url))) return null
                execute(
                    source, client, request(source, url, "bytes=${sample.start}-${sample.end}"),
                    waitForHost = false, deadlineNanos = deadlineNanos
                ) { response, _, _ ->
                    if (response.code != 206) {
                        handleStatus(source, url, response)
                        if (response.code == 200) rejectUrl(source, url, "candidate_range_ignored")
                        return@execute null
                    }
                    val data = readChunk(response, sample.start, sample.end, sample.totalLength)
                    if (data == null || !data.contentEquals(sample.bytes)) {
                        rejectUrl(source, url, "candidate_sample_mismatch")
                        null
                    } else {
                        BtrVerifiedResource(response.request.url, strongEtag(response)).also {
                            sample.markVerified(url, it)
                        }
                    }
                }
            } finally {
                slot.release()
            }
        } catch (error: IOException) {
            if (error is BtrProbeTimeout) source.recordFailure(RouteFailure.PROBE_TIMEOUT)
            else handleNetworkError(source, url, error)
            null
        }
    }

    private fun matchesChunkRange(response: Response, start: Long, end: Long, total: Long): Boolean {
        if (response.code != 206 || !usesIdentityEncoding(response)) return false
        val actual = BtrHttpSafety.parseContentRange(response.header("Content-Range")) ?: return false
        return actual.start == start && actual.end == end && actual.total == total
    }

    private fun strongEtag(response: Response): String? {
        val tag = response.header("ETag") ?: return null
        if (tag.length !in 2..256 || tag.first() != '"' || tag.last() != '"') return null
        return tag.takeIf { value -> value.substring(1, value.lastIndex).all { it == '!' || it in '#'..'~' } }
    }

    private fun readChunk(response: Response, start: Long, end: Long, total: Long): ByteArray? {
        if (!matchesChunkRange(response, start, end, total)) return null
        val length = end - start + 1L
        if (length !in 1L..BtrHttpSafety.MAX_UPSTREAM_BODY_BYTES.toLong()) return null
        return BtrHttpSafety.readBodyLimited(response.body, length.toInt())?.takeIf { it.size.toLong() == length }
    }

    private fun usesIdentityEncoding(response: Response): Boolean =
        response.header("Content-Encoding")?.equals("identity", ignoreCase = true) != false

    private fun orderedUrls(urls: List<String>, session: BtrMediaSession): List<String> =
        urls.filterNot { session.isUrlRejected(it) || isHostPenalized(extractHostname(it)) }

    private fun extractHostname(url: String): String =
        BiliAcceleratorCore.parseUri(url)?.host?.lowercase(Locale.ROOT).orEmpty()

    private fun rejectUrl(
        source: SourceRequest,
        url: String,
        reason: String,
        failure: RouteFailure = RouteFailure.INVALID
    ) {
        if (source.stream.isClosed) return
        source.recordFailure(failure)
        source.session.rejectUrl(url)
        DebugEventBuffer.recordLazy("BTR") { "$reason host=${extractHostname(url)}" }
    }

    private fun handleStatus(source: SourceRequest, url: String, response: Response) {
        if (source.stream.isClosed) return
        if (source.session.hasSuccessfulAuthFallback(url)) source.session.forgetSuccessfulAuthFallback(url)
        val code = response.code
        if (code == 403 || code == 401) {
            if (code == 403) source.recordForbidden(url)
            rejectUrl(source, url, "auth_http_$code", RouteFailure.AUTH)
            return
        }
        source.recordFailure(if (code == 416) RouteFailure.RANGE else RouteFailure.HTTP)
        if (httpStatusShouldMarkRelayHealth(code)) {
            penalizeHost(url, 30_000L)
            reportFailover(extractHostname(url), "HTTP $code", source.session.sessionId, 0)
        }
    }

    private fun handleNetworkError(source: SourceRequest, url: String, error: IOException) {
        if (source.stream.isClosed) return
        if (error is ProxyRequired) {
            source.recordFailure(RouteFailure.PROXY_POLICY)
            return
        }
        val reason = error.message.orEmpty()
        if (reason.startsWith("Blocked unsafe upstream")) {
            rejectUrl(source, url, "unsafe_upstream")
            return
        }
        source.recordFailure(RouteFailure.NETWORK)
        if (error is EOFException || error is ProtocolException ||
            error is java.io.InterruptedIOException
        ) {
            // A partial or stalled response is evidence against this signed URL.
            // Other videos on the same CDN can still be healthy.
            rejectUrl(source, url, "request_io_" + error.javaClass.simpleName)
            return
        }
        penalizeHost(url, penaltyForFailureMessage(reason))
        reportFailover(extractHostname(url), error.javaClass.simpleName, source.session.sessionId, 0)
    }

    private fun penalizeHost(url: String, base: Long) {
        val host = extractHostname(url)
        if (host.isEmpty()) return
        val now = System.nanoTime() / 1_000_000L
        val penalty = synchronized(cdnPenalties) {
            val previous = cdnPenalties[host]
            val failures = ((previous?.takeIf { it.until > now }?.failures ?: 0) + 1).coerceAtMost(8)
            val duration = calculateAdaptivePenaltyMs(base, failures)
            cdnPenalties[host] = HostPenalty(maxOf(previous?.until ?: now, now + duration), failures)
            duration
        }
        if (BiliAcceleratorCore.isRelayWrapper(url)) RelayHealthRegistry.markFailure(host, penalty)
    }

    private fun isHostPenalized(host: String): Boolean = synchronized(cdnPenalties) {
        val penalty = cdnPenalties[host] ?: return@synchronized false
        if (penalty.until > System.nanoTime() / 1_000_000L) return@synchronized true
        cdnPenalties.remove(host)
        false
    }

    private fun markHealthy(url: String) {
        val host = extractHostname(url)
        synchronized(cdnPenalties) { cdnPenalties.remove(host) }
        if (BiliAcceleratorCore.isRelayWrapper(url)) RelayHealthRegistry.markSuccess(host)
    }

    internal fun httpStatusShouldMarkRelayHealth(code: Int): Boolean = code >= 500

    internal fun penaltyForFailureMessage(message: String): Long {
        val lower = message.lowercase(Locale.ROOT)
        return when {
            lower.contains("unable to resolve host") ||
                lower.contains("no address associated") ||
                lower.contains("no address returned") -> 300_000L
            lower.contains("blocked unsafe upstream") -> 120_000L
            else -> 30_000L
        }
    }

    private fun writeHeaders(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String?,
        length: Long,
        contentRange: String?,
        acceptRanges: Boolean = false,
        trace: BtrRequestTrace? = null
    ) {
        val headers = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            if (contentType != null) append("Content-Type: $contentType\r\n")
            if (length >= 0L) append("Content-Length: $length\r\n")
            if (contentRange != null) append("Content-Range: $contentRange\r\n")
            if (acceptRanges) append("Accept-Ranges: bytes\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.flush()
        trace?.response(code)
    }

    private fun writeError(
        out: OutputStream, code: Int, reason: String, length: Long = -1L, trace: BtrRequestTrace? = null
    ) = writeHeaders(out, code, reason, null, 0L,
        if (code == 416 && length >= 0L) "bytes */$length" else null, trace = trace)

    private fun reportFailover(
        badHost: String,
        reason: String,
        sessionId: String,
        candidateCount: Int
    ) {
        val failoverId = failoverSequence.incrementAndGet()
        val result = RewriteResult(
            changed = true,
            originalUrl = "",
            finalUrl = "",
            originalHost = badHost,
            targetHost = "单节点退避/继续尝试",
            reason = "BTR节点熔断: $reason",
            isPcdn = false,
            isMcdn = false,
            segmentKey = "btr_failover_${sessionId}_${failoverId}_${Integer.toHexString(badHost.hashCode())}",
            isBtr = true,
            btrCdnCount = candidateCount.coerceIn(0, 64)
        )
        RemoteClient.notifyRewrite(result)
        io.github.jh_mmm.biliaccelerator.core.DebugEventBuffer.record(
            "BTR",
            "node-backoff session=${sessionId.take(6)} host=$badHost candidates=$candidateCount reason=$reason"
        )
    }

}
