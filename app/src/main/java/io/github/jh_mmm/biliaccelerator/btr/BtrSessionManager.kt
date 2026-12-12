package io.github.jh_mmm.biliaccelerator.btr

import io.github.jh_mmm.biliaccelerator.core.AcceleratorConfig
import io.github.jh_mmm.biliaccelerator.core.BiliAcceleratorCore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

private const val DEFAULT_REFERER = "https://www.bilibili.com/"
private const val BANGUMI_REFERER = "https://www.bilibili.com/bangumi/play/"
internal const val NATIVE_DIRECT_FALLBACK_DURATION_MS = 45_000L

private fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

data class BtrMediaSession(
    val sessionId: String,
    val primaryUrl: String,
    @Volatile var backupUrls: List<String>,
    @Volatile var userAgent: String?,
    @Volatile var referer: String = DEFAULT_REFERER,
    val isAudio: Boolean = false,
    val isEpisode: Boolean = false,
    val originalUrl: String = primaryUrl,
    internal val config: AcceleratorConfig? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val lastAccessed: AtomicLong = AtomicLong(monotonicMillis()),
    @Volatile var totalLength: Long = -1L,
    @Volatile var contentType: String? = null
) {
    @Volatile private var playbackDiagnosticId: String? = null

    internal fun diagnosticPlaybackId(): String = playbackDiagnosticId ?: synchronized(this) {
        playbackDiagnosticId ?: UUID.randomUUID().toString().replace("-", "").take(12)
            .also { playbackDiagnosticId = it }
    }

    internal val safeFallbackUrl = BiliAcceleratorCore.safeDirectFallbackUrl(originalUrl, config?.allowDrmTechTypeOne ?: true)
    internal val isNativeAppStream = sequenceOf(originalUrl, primaryUrl).any { url ->
        BiliAcceleratorCore.unwrapRelayUrl(url)?.toHttpUrlOrNull()?.let(BtrHttpSafety::isNativeAppUrl) == true
    }
    @Volatile internal var observedPlayerReferer: String? = null
    @Volatile internal var candidatePlan: BtrCandidatePlan? = null
    @Volatile internal var sample: BtrMediaSample? = null
    @Volatile private var lastSuccessfulAuthFallback: String? = null
    @Volatile private var primaryForbiddenUntil = 0L
    // Accessed only under the session registry lock.
    internal var inFlightRequests = 0
    internal val routeMetrics = BtrRouteMetrics()
    private val activeRoutes = mutableMapOf<String, Int>()
    private val routeLimit = config?.btrCdnPoolSize?.coerceIn(1, 32) ?: 9
    private val verificationSlots = Array(16) { Semaphore(1, true) }

    internal fun verificationSlot(url: String): Semaphore =
        verificationSlots[Math.floorMod(url.hashCode(), verificationSlots.size)]

    internal fun acquireRoute(host: String): AutoCloseable? = synchronized(activeRoutes) {
        val active = activeRoutes[host]
        if (active == null && activeRoutes.size >= routeLimit) return null
        activeRoutes[host] = (active ?: 0) + 1
        AutoCloseable {
            synchronized(activeRoutes) {
                val count = activeRoutes.getValue(host)
                if (count == 1) activeRoutes.remove(host) else activeRoutes[host] = count - 1
            }
        }
    }
    @Volatile private var fallbackUntil = 0L
    private val rejectedUrls = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 64
    }

    @Synchronized
    internal fun cacheSample(
        candidate: BtrMediaSample,
        type: String,
        sourceUrl: String,
        resource: BtrVerifiedResource
    ): BtrMediaSample {
        val previous = sample
        val matching = previous?.takeIf {
            it.totalLength == candidate.totalLength && it.start == candidate.start &&
                it.bytes.contentEquals(candidate.bytes)
        }
        if (matching == null && (previous == null || previous.totalLength != candidate.totalLength ||
                previous.bytes.size < candidate.bytes.size ||
                (previous.start == candidate.start && previous.bytes.size == candidate.bytes.size))
        ) {
            sample = candidate
        }
        contentType = type
        totalLength = candidate.totalLength

        // A fresh response must check alternate sources against the bytes it is about to serve.
        val reference = matching ?: candidate
        reference.markVerified(sourceUrl, resource)
        return reference
    }

    internal fun recordPrimaryForbidden(now: Long = monotonicMillis()) {
        primaryForbiddenUntil = now + URL_REJECTION_MS
    }

    internal fun hasRecentPrimaryForbidden(now: Long = monotonicMillis()): Boolean =
        primaryForbiddenUntil != 0L && now < primaryForbiddenUntil

    internal fun clearPrimaryForbidden() {
        primaryForbiddenUntil = 0L
    }

    @Synchronized
    internal fun rejectUrl(url: String) {
        rejectedUrls[url] = monotonicMillis() + URL_REJECTION_MS
        if (lastSuccessfulAuthFallback == url) lastSuccessfulAuthFallback = null
    }

    internal fun hasSuccessfulAuthFallback(url: String): Boolean = lastSuccessfulAuthFallback == url

    @Synchronized
    internal fun recordSuccessfulAuthFallback(url: String) {
        if (!isUrlRejected(url)) lastSuccessfulAuthFallback = url
    }

    @Synchronized
    internal fun forgetSuccessfulAuthFallback(url: String) {
        if (lastSuccessfulAuthFallback == url) lastSuccessfulAuthFallback = null
    }

    @Synchronized
    internal fun isUrlRejected(url: String): Boolean {
        val until = rejectedUrls[url] ?: return false
        if (until > monotonicMillis()) return true
        rejectedUrls.remove(url)
        return false
    }

    @Synchronized
    internal fun armDirectFallback(now: Long = monotonicMillis()) {
        if (safeFallbackUrl == null) return
        fallbackUntil = maxOf(fallbackUntil, now + NATIVE_DIRECT_FALLBACK_DURATION_MS)
        BtrSessionManager.recordDirectFallback(originalUrl, fallbackUntil)
    }

    internal fun activeFallbackDeadline(now: Long = monotonicMillis()): Long? =
        fallbackUntil.takeIf { it != 0L && it > now }

    internal fun isDirectFallbackActive(now: Long = monotonicMillis()): Boolean =
        activeFallbackDeadline(now) != null

    @Synchronized
    internal fun clearDirectFallback(expected: Long = fallbackUntil) {
        if (expected == 0L || fallbackUntil != expected) return
        fallbackUntil = 0L
        BtrSessionManager.clearDirectFallback(originalUrl, expected)
    }

    private companion object {
        const val URL_REJECTION_MS = 10_000L
    }
}

internal data class BtrCandidatePlan(
    val primaryUrl: String,
    val backupUrls: List<String>,
    val candidateHosts: List<String>,
    val isRelay: Boolean,
    val isDirectUpos: Boolean,
    val hasMultiSource: Boolean,
    val synthesizedUrls: Set<String>,
    val authFallbackUrl: String?,
    val backupDeadlines: Map<String, Long>
)

object BtrSessionManager {

    private const val MAX_SESSIONS = 50
    private const val SESSION_TTL_MS = 30 * 60 * 1000L // 30 分钟无访问自动清理

    private val sessions = ConcurrentHashMap<String, BtrMediaSession>()
    private val builderSessionMap = Collections.synchronizedMap(WeakHashMap<Any, String>())

    internal class SessionLease(val session: BtrMediaSession) : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            release(session)
        }
    }

    private const val MAX_DIRECT_FALLBACKS = 128
    private data class FallbackKey(val host: String, val media: BiliAcceleratorCore.MediaIdentity)
    private val directFallbacks = object : LinkedHashMap<FallbackKey, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FallbackKey, Long>?): Boolean =
            size > MAX_DIRECT_FALLBACKS
    }

    private fun fallbackKey(url: String, allowDrmTechTypeOne: Boolean = true): FallbackKey? {
        val direct = BiliAcceleratorCore.safeDirectFallbackUrl(url, allowDrmTechTypeOne) ?: return null
        val identity = BiliAcceleratorCore.mediaIdentity(direct) ?: return null
        return FallbackKey(cleanHost(direct), identity)
    }

    @Synchronized
    internal fun recordDirectFallback(url: String, until: Long = monotonicMillis() + NATIVE_DIRECT_FALLBACK_DURATION_MS) {
        val key = fallbackKey(url) ?: return
        directFallbacks[key] = maxOf(directFallbacks[key] ?: until, until)
    }

    @Synchronized
    internal fun clearDirectFallback(url: String, expected: Long) {
        val key = fallbackKey(url) ?: return
        directFallbacks.remove(key, expected)
    }

    @Synchronized
    internal fun activeDirectFallback(url: String, allowDrmTechTypeOne: Boolean = true): String? {
        val key = fallbackKey(url, allowDrmTechTypeOne) ?: return null
        val until = directFallbacks[key] ?: return null
        if (until > monotonicMillis()) return BiliAcceleratorCore.safeDirectFallbackUrl(url, allowDrmTechTypeOne)
        directFallbacks.remove(key)
        return null
    }

    @Synchronized
    fun register(
        primaryUrl: String,
        backupUrls: List<String> = emptyList(),
        userAgent: String? = null,
        isAudio: Boolean = false,
        isEpisode: Boolean = false,
        config: AcceleratorConfig? = null,
        originalUrl: String = primaryUrl
    ): String? {
        cleanupStaleSessions()
        if (sessions.size >= MAX_SESSIONS) return null
        val id = UUID.randomUUID().toString().replace("-", "")
        val plan = buildCandidatePlan(primaryUrl, backupUrls, config, isEpisode, originalUrl)
        val resolvedIsAudio = isAudio ||
            BiliAcceleratorCore.isAudioTrack(primaryUrl) ||
            BiliAcceleratorCore.isAudioTrack(originalUrl)
        val referer = if (isEpisode) BANGUMI_REFERER else DEFAULT_REFERER
        val session = BtrMediaSession(
            sessionId = id,
            primaryUrl = primaryUrl,
            backupUrls = plan.backupUrls,
            userAgent = userAgent,
            referer = referer,
            isAudio = resolvedIsAudio,
            isEpisode = isEpisode,
            originalUrl = originalUrl,
            config = config
        )
        session.candidatePlan = plan
        sessions[id] = session
        io.github.jh_mmm.biliaccelerator.core.DebugEventBuffer.record(
            "BTR",
            "session_created session=${id.take(6)} active=${sessions.size}"
        )
        return id
    }

    fun activeSessionCountForDiagnostics(): Int = sessions.size

    /**
     * Direct UPOS streams are only accelerated when at least two trusted,
     * same-region candidates are available. A single host can still be a valid
     * native URL, but entering BTR would add a loopback hop without providing
     * multi-source acceleration and makes host-bound signatures prone to 403s.
     */
    fun shouldUseBtr(
        primaryUrl: String,
        backupUrls: List<String> = emptyList(),
        config: AcceleratorConfig? = null,
        isEpisode: Boolean = false
    ): Boolean {
        val plan = buildCandidatePlan(primaryUrl, backupUrls, config, isEpisode)
        if (plan.isDirectUpos && !plan.hasMultiSource) {
            io.github.jh_mmm.biliaccelerator.core.DebugEventBuffer.record(
                "BTR",
                "bypass direct-upos reason=insufficient-candidates primary=${cleanHost(primaryUrl)} candidates=${plan.candidateHosts.size}"
            )
            return false
        }
        return true
    }

    internal fun buildCandidatePlan(
        primaryUrl: String,
        backupUrls: List<String> = emptyList(),
        config: AcceleratorConfig? = null,
        isEpisode: Boolean = false,
        originalUrl: String = primaryUrl
    ): BtrCandidatePlan {
        val uri = BiliAcceleratorCore.parseUri(primaryUrl)
        val primaryHost = BiliAcceleratorCore.cleanHost(uri?.host).lowercase()
        val isRelay = BiliAcceleratorCore.isRelayUrl(primaryUrl)
        val identity = BiliAcceleratorCore.mediaIdentity(primaryUrl)
        val isDirectUpos = !isRelay &&
                uri != null &&
                uri.path.contains("/upgcxcode/") &&
                BiliAcceleratorCore.isBiliCdnHost(primaryHost) &&
                !BiliAcceleratorCore.isAkamaiHost(primaryHost)
        val allowDrm1 = config?.allowDrmTechTypeOne ?: true
        val deadlines = mutableMapOf<String, Long>()
        val nowSeconds = System.currentTimeMillis() / 1000L
        val sameMediaBackups = backupUrls.asSequence()
            .filter { BtrHttpSafety.isAllowedUpstreamUrl(it) && it != primaryUrl }
            .filter { !BiliAcceleratorCore.isLiveMediaUrl("", it) &&
                !BiliAcceleratorCore.hasDrmSignal(it, allowDrm1) && !BiliAcceleratorCore.isEpisodePreview(it) }
            .filter { identity != null && BiliAcceleratorCore.mediaIdentity(it) == identity }
            .distinct()
            .onEach { url ->
                url.toHttpUrlOrNull()?.let(BtrSignatureExpiry::expiresAt)?.let { deadlines[url] = it }
            }
            // Stable demotion before the pool cap. Keep unknown signatures and last-resort URLs.
            .sortedBy { (deadlines[it] ?: Long.MAX_VALUE) <= nowSeconds }
            .toList()
        val safeExplicitBackups = sameMediaBackups
            .filter { BiliAcceleratorCore.isRelayUrl(it) == isRelay }
            .filter { isRelay || isSameRegion(primaryHost, it) }
        val synthesized = if (isRelay) {
            synthesizeRelayWrapperBackups(primaryUrl, config)
        } else if (safeExplicitBackups.isEmpty()) {
            synthesizeCompatibleBackups(primaryUrl, config, isEpisode)
        } else {
            emptyList()
        }
        val poolLimit = config?.btrCdnPoolSize?.coerceIn(1, 32)?.minus(1) ?: 8
        val authFallbackUrl = if (poolLimit > 0 && originalUrl != primaryUrl &&
            BiliAcceleratorCore.isRelayWrapper(primaryUrl) && identity != null &&
            BiliAcceleratorCore.mediaIdentity(originalUrl) == identity
        ) {
            val originalHost = BiliAcceleratorCore.unwrapRelayUrl(originalUrl)?.let(::cleanHost).orEmpty()
            val originalFallback = BiliAcceleratorCore.safeDirectFallbackUrl(originalUrl, allowDrm1)
            val configuredRelay = config?.let(BiliAcceleratorCore::resolveProxyHost)
            sameMediaBackups.firstOrNull { candidate ->
                candidate != originalFallback && isSameRegion(originalHost, candidate) &&
                    !BiliAcceleratorCore.isUnsuitableMirrorHost(cleanHost(candidate), configuredRelay) &&
                    BiliAcceleratorCore.safeDirectFallbackUrl(candidate, allowDrm1) == candidate
            }
        } else null
        val finalBackups = (safeExplicitBackups + synthesized)
            .filter { BtrHttpSafety.isAllowedUpstreamUrl(it) && it != primaryUrl }
            .filter { BiliAcceleratorCore.isRelayUrl(it) == isRelay }
            .filter { isRelay || isSameRegion(primaryHost, it) }
            .distinct()
            .take(poolLimit)
        val candidateHosts = (listOf(primaryUrl) + finalBackups)
            .map { cleanHost(it) }
            .filter { it.isNotBlank() }
            .distinct()
        return BtrCandidatePlan(
            primaryUrl = primaryUrl,
            backupUrls = finalBackups,
            candidateHosts = candidateHosts,
            isRelay = isRelay,
            isDirectUpos = isDirectUpos,
            hasMultiSource = candidateHosts.size >= 2,
            synthesizedUrls = finalBackups.filterNot { it in safeExplicitBackups }.toSet(),
            authFallbackUrl = authFallbackUrl,
            backupDeadlines = deadlines.filterKeys { it in finalBackups || it == authFallbackUrl }
        )
    }

    fun bindBuilderSession(builder: Any, sessionId: String) {
        builderSessionMap[builder] = sessionId
    }

    fun getSessionForBuilder(builder: Any): String? {
        return builderSessionMap[builder]
    }

    @Synchronized
    internal fun get(sessionId: String?, now: Long = monotonicMillis()): BtrMediaSession? {
        val session = sessionId?.let(sessions::get) ?: return null
        if (isIdleExpired(session, now)) {
            sessions.remove(session.sessionId, session)
            return null
        }
        session.lastAccessed.set(now)
        return session
    }

    @Synchronized
    internal fun acquire(sessionId: String): SessionLease? =
        get(sessionId)?.let { session ->
            session.inFlightRequests++
            SessionLease(session)
        }

    @Synchronized
    private fun release(session: BtrMediaSession) {
        session.inFlightRequests--
        session.lastAccessed.set(monotonicMillis())
    }

    fun updateBackups(sessionId: String, backups: List<String>) {
        val current = sessions[sessionId] ?: return
        if (backups.isEmpty() || backups.any { BiliAcceleratorCore.isLiveMediaUrl("", it) }) return
        val identity = BiliAcceleratorCore.mediaIdentity(current.primaryUrl) ?: return
        if (backups.none { BiliAcceleratorCore.mediaIdentity(it) == identity }) return

        val plan = buildCandidatePlan(current.primaryUrl, backups, current.config, current.isEpisode, current.originalUrl)
        current.candidatePlan = plan
        current.backupUrls = plan.backupUrls
    }

    fun updateBackupsByCandidateUrls(backups: List<String>) {
        if (backups.isEmpty() || backups.any { BiliAcceleratorCore.isLiveMediaUrl("", it) }) return
        val identities = backups.mapNotNull(BiliAcceleratorCore::mediaIdentity).distinct()
        val identity = identities.singleOrNull() ?: return
        val session = sessions.values.filter {
            BiliAcceleratorCore.mediaIdentity(it.primaryUrl) == identity
        }.singleOrNull() ?: return
        updateBackups(session.sessionId, backups)
    }

    private fun cleanHost(value: String): String {
        val parsedHost = BiliAcceleratorCore.parseUri(value)?.host
        return BiliAcceleratorCore.cleanHost(parsedHost ?: value).lowercase()
    }

    private fun isSameRegion(primaryHost: String, candidateUrl: String): Boolean {
        return isSameRegionHosts(primaryHost, cleanHost(candidateUrl))
    }

    private fun isSameRegionHosts(primaryHost: String, candidateHost: String): Boolean {
        if (primaryHost.isBlank() || candidateHost.isBlank()) return false
        val primaryOverseas = isOverseasFamily(primaryHost)
        if (primaryOverseas != isOverseasFamily(candidateHost)) return false
        if (!primaryOverseas) return true
        // Overseas signatures are safest when only the known ov/bstar/
        // Akamai families are used. cn-hk-eq is accepted as a primary region
        // marker, but is not treated as a generic interchangeable backup.
        return candidateHost.contains("ov.bilivideo.com") ||
                candidateHost.contains("bstarstatic.com") ||
                candidateHost.endsWith(".akamaized.net")
    }

    private fun isOverseasFamily(host: String): Boolean {
        val clean = host.lowercase()
        return clean.contains("ov.bilivideo.com") ||
                clean.contains("cn-hk-eq") ||
                clean.contains("bstarstatic.com") ||
                clean.endsWith(".akamaized.net")
    }

    /**
     * 安全合成同源通用 UPOS 备用节点：
     * 当宿主未提供 backupUrls 时，在同组通用 UPOS 节点之间安全互换，
     * 解决海外/大陆多源并发拉取，彻底杜绝 403 熔断。
     */
    fun synthesizeCompatibleBackups(
        primaryUrl: String,
        config: AcceleratorConfig? = null,
        isEpisode: Boolean = false
    ): List<String> {
        if (BiliAcceleratorCore.isEpisodePreview(primaryUrl)) return emptyList()
        val relayBackups = synthesizeRelayWrapperBackups(primaryUrl, config)
        if (relayBackups.isNotEmpty()) return relayBackups

        val results = mutableListOf<String>()
        val uri = BiliAcceleratorCore.parseUri(primaryUrl) ?: return emptyList()
        val path = uri.path
        if (!path.contains("/upgcxcode/") ||
            !BtrHttpSafety.isAllowedUpstreamUrl(primaryUrl) ||
            BiliAcceleratorCore.hasHostBoundSignature(uri)
        ) return emptyList()

        // 对齐 BTR Issue #47：中继地址（Relay/MCDN）与 DRM 版权流严禁作为 Donor 母本合成普通镜像
        val allowDrm1 = config?.allowDrmTechTypeOne ?: true
        if (BiliAcceleratorCore.isRelayUrl(primaryUrl) || path.startsWith("/v1/resource/") || BiliAcceleratorCore.hasDrmSignal(primaryUrl, allowDrm1)) {
            return emptyList()
        }

        val host = BiliAcceleratorCore.cleanHost(uri.host).lowercase()
        val proxyHost = config?.let(BiliAcceleratorCore::resolveProxyHost)
        if (BiliAcceleratorCore.isUnsuitableMirrorHost(host, proxyHost)) return emptyList()
        val isAkamai = host.endsWith(".akamaized.net")
        val isRegionalPgcHost = host.contains("bstar") ||
                host.contains("cn-hk-eq") ||
                host.contains("ov.bilivideo.com") ||
                isAkamai
        val isExplicitOverseas = host.contains("ov.bilivideo.com") ||
                isAkamai ||
                host.endsWith(".bstarstatic.com")
        val isExplicitMainland = BiliAcceleratorCore.isBiliCdnHost(host) && !isExplicitOverseas
        val isOverseasStream = when {
            isExplicitOverseas -> true
            isEpisode && isRegionalPgcHost -> true
            isExplicitMainland -> false
            else -> BiliAcceleratorCore.isOverseasEnvironment()
        }

        val defaultPool = if (isOverseasStream) {
            BiliAcceleratorCore.OVERSEAS_CANDIDATE_POOL
        } else {
            BiliAcceleratorCore.MAINLAND_CANDIDATE_POOL
        }
        val customPool = BiliAcceleratorCore.normalizeCustomCdnPool(config?.customCdnPool, proxyHost)
        val candidateList = customPool.ifEmpty { defaultPool }
        if (candidateList.isEmpty()) return emptyList()

        val maxBackups = config?.btrCdnPoolSize?.coerceIn(1, 32) ?: 3

        for (m in candidateList) {
            val cleanM = BiliAcceleratorCore.cleanHost(m).lowercase()
            if (cleanM == host || cleanM.endsWith(".akamaized.net")) continue
            if (!isSameRegionHosts(host, cleanM)) continue

            results.add(uri.replaceAuthority(cleanM))
            if (results.size >= maxBackups) break
        }
        return results
    }

    private fun synthesizeRelayWrapperBackups(
        primaryUrl: String,
        config: AcceleratorConfig?
    ): List<String> {
        val uri = BiliAcceleratorCore.parseUri(primaryUrl) ?: return emptyList()
        val host = BiliAcceleratorCore.cleanHost(uri.host).lowercase()
        if (!BiliAcceleratorCore.isRelayWrapper(primaryUrl) ||
            !BtrHttpSafety.isAllowedUpstreamUrl(primaryUrl) ||
            BiliAcceleratorCore.hasDrmSignal(primaryUrl, config?.allowDrmTechTypeOne ?: true) || BiliAcceleratorCore.isEpisodePreview(primaryUrl)
        ) return emptyList()
        // Swapping the relay may keep the inner signature intact, but never use a local URL as its source.
        val inner = BiliAcceleratorCore.unwrapRelayUrl(primaryUrl)?.let(BiliAcceleratorCore::parseUri)
        if (inner == null || BiliAcceleratorCore.isLoopbackHost(inner.host)) return emptyList()

        val preferred = config?.proxyHost?.let { BiliAcceleratorCore.cleanHost(it).lowercase() }
        val candidates = (listOfNotNull(preferred) + BiliAcceleratorCore.OFFICIAL_RELAY_HOSTS)
            .map { BiliAcceleratorCore.cleanHost(it).lowercase() }
            .filter { BiliAcceleratorCore.isVodHost(it) && it != host }
            .distinct()
        val limit = config?.btrCdnPoolSize?.coerceIn(1, 32) ?: candidates.size
        return candidates.take(limit).map { candidate -> uri.replaceAuthority(candidate) }
    }

    private fun cleanupStaleSessions() {
        val now = monotonicMillis()
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (isIdleExpired(entry.value, now)) {
                iterator.remove()
            }
        }

        // MAX_SESSIONS is a hard cap, not only a trigger for TTL cleanup.
        // Evict the least-recently-used session if a burst of active streams
        // would otherwise grow the in-memory session map without bound.
        while (sessions.size >= MAX_SESSIONS) {
            val oldest = sessions.entries.asSequence().filter { it.value.inFlightRequests == 0 }
                .minByOrNull { it.value.lastAccessed.get() } ?: break
            sessions.remove(oldest.key, oldest.value)
        }
    }

    private fun isIdleExpired(session: BtrMediaSession, now: Long): Boolean =
        session.inFlightRequests == 0 && now - session.lastAccessed.get() >= SESSION_TTL_MS
}
