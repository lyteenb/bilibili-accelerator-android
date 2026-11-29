package io.github.jh_mmm.biliaccelerator.btr

import io.github.jh_mmm.biliaccelerator.core.DebugEventBuffer
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugEvent
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugExpiry
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugPath
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugResult
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugStage
import okhttp3.HttpUrl
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal class BtrRequestTrace private constructor(
    private val capture: Long,
    private val playbackId: String,
    private val requestId: Long,
    private val method: PlaybackDebugPath
) {
    private data class UpstreamKey(val status: Int, val host: String, val expiry: PlaybackDebugExpiry?)
    private data class UpstreamCount(val timestamp: Long, val elapsedMs: Long, var count: Int = 1)
    private val began = System.nanoTime()
    private val upstream = LinkedHashMap<UpstreamKey, UpstreamCount>()
    private var finished = false
    private var otherUpstream = 0
    private var upstreamErrors = 0
    private val resumedChunks = AtomicInteger()
    private val interruptedChunks = AtomicInteger()
    private var status: Int? = null
    private var bytes = 0L
    private var chunks = 0
    private var path: PlaybackDebugPath? = null
    private var result: PlaybackDebugResult? = null

    private fun elapsedMs() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)

    private fun emit(event: PlaybackDebugEvent, timestamp: Long = System.currentTimeMillis()) {
        DebugEventBuffer.recordPlayback(capture, event, timestamp)
    }

    @Synchronized
    fun upstream(status: Int, url: HttpUrl) {
        if (finished) return
        if (status >= 400) upstreamErrors++
        val expiry = if (status == 401 || status == 403) {
            BtrSignatureExpiry.classify(url, System.currentTimeMillis() / 1000L)
        } else null
        val key = UpstreamKey(status, url.host, expiry)
        val seen = upstream[key]
        if (seen != null) {
            seen.count++
        } else if (upstream.size < MAX_UPSTREAM_GROUPS) {
            upstream[key] = UpstreamCount(System.currentTimeMillis(), elapsedMs())
        } else if (status >= 400) {
            val replaceable = upstream.entries.firstOrNull { it.key.status < 400 }
            if (replaceable == null) {
                otherUpstream++
            } else {
                otherUpstream += replaceable.value.count
                upstream.remove(replaceable.key)
                upstream[key] = UpstreamCount(System.currentTimeMillis(), elapsedMs())
            }
        } else {
            otherUpstream++
        }
    }

    fun route(path: PlaybackDebugPath, status: Int? = null, host: String? = null) {
        this.path = path
        emit(PlaybackDebugEvent(playbackId, requestId, PlaybackDebugStage.ROUTE, path, status, host, elapsedMs()))
    }

    fun response(status: Int) {
        this.status = status
    }

    fun bodyWritten(count: Int, chunk: Boolean = false) {
        if (count <= 0) return
        if (bytes == 0L) {
            emit(PlaybackDebugEvent(playbackId, requestId, PlaybackDebugStage.FIRST_BODY,
                path, status, elapsedMs = elapsedMs(), bytes = count.toLong()))
        }
        bytes += count
        if (chunk) chunks++
    }

    fun resumed() {
        resumedChunks.incrementAndGet()
    }

    fun interrupted() {
        interruptedChunks.incrementAndGet()
    }

    fun result(result: PlaybackDebugResult) {
        this.result = result
    }

    fun finish(cancelled: Boolean = false) {
        val observations = synchronized(this) {
            finished = true
            upstream.toList()
        }
        for ((key, count) in observations) {
            emit(PlaybackDebugEvent(playbackId, requestId, PlaybackDebugStage.UPSTREAM,
                status = key.status, host = key.host, elapsedMs = count.elapsedMs, count = count.count,
                expiry = key.expiry),
                count.timestamp)
        }
        val finalResult = result ?: when {
            cancelled -> PlaybackDebugResult.CANCELLED
            (status ?: 0) in 200..299 -> PlaybackDebugResult.COMPLETE
            status == 416 -> PlaybackDebugResult.REJECTED
            else -> PlaybackDebugResult.FAILED
        }
        emit(PlaybackDebugEvent(playbackId, requestId, PlaybackDebugStage.END, path ?: method, status,
            elapsedMs = elapsedMs(), bytes = bytes, count = otherUpstream.takeIf { it != 0 },
            result = finalResult, chunks = chunks, resumed = resumedChunks.get(), failures = upstreamErrors + interruptedChunks.get()))
    }

    companion object {
        private const val MAX_UPSTREAM_GROUPS = 8
        private val nextRequest = AtomicLong()

        fun start(session: BtrMediaSession, head: Boolean, partial: Boolean): BtrRequestTrace? {
            val capture = DebugEventBuffer.activeCapture() ?: return null
            val method = when {
                head -> PlaybackDebugPath.HEAD
                partial -> PlaybackDebugPath.RANGE
                else -> PlaybackDebugPath.GET
            }
            val trace = BtrRequestTrace(capture, session.diagnosticPlaybackId(), nextRequest.incrementAndGet(), method)
            trace.emit(PlaybackDebugEvent(trace.playbackId, trace.requestId, PlaybackDebugStage.REQUEST, path = method))
            return trace
        }
    }
}
