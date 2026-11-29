package io.github.jh_mmm.biliaccelerator.core

import com.google.gson.JsonObject

enum class PlaybackDebugStage { REQUEST, UPSTREAM, ROUTE, FIRST_BODY, END }
enum class PlaybackDebugPath { GET, RANGE, HEAD, SEGMENTED, PASSTHROUGH, DIRECT }
enum class PlaybackDebugResult { COMPLETE, CANCELLED, DOWNSTREAM_CLOSED, FAILED, REJECTED }
enum class PlaybackDebugExpiry { EXPIRED, EXPIRING, VALID, UNKNOWN }

data class PlaybackDebugEvent(
    val playbackId: String,
    val requestId: Long,
    val stage: PlaybackDebugStage,
    val path: PlaybackDebugPath? = null,
    val status: Int? = null,
    val host: String? = null,
    val elapsedMs: Long? = null,
    val bytes: Long? = null,
    val count: Int? = null,
    val result: PlaybackDebugResult? = null,
    val chunks: Int? = null,
    val resumed: Int? = null,
    val failures: Int? = null,
    val expiry: PlaybackDebugExpiry? = null
) {
    internal fun withSafeHost(): PlaybackDebugEvent =
        if (host == null || isSafeHost(host)) this else copy(host = null)

    internal fun toJson(): JsonObject = JsonObject().apply {
        addProperty("playback", playbackId)
        addProperty("request", requestId)
        addProperty("stage", stage.name)
        path?.let { addProperty("path", it.name) }
        status?.let { addProperty("status", it) }
        host?.takeIf(::isSafeHost)?.let { addProperty("host", it) }
        elapsedMs?.let { addProperty("ms", it) }
        bytes?.let { addProperty("bytes", it) }
        count?.let { addProperty("count", it) }
        result?.let { addProperty("result", it.name) }
        chunks?.let { addProperty("chunks", it) }
        resumed?.let { addProperty("resumed", it) }
        failures?.let { addProperty("failures", it) }
        expiry?.let { addProperty("expiry", it.name) }
    }

    internal fun line(): String = buildString {
        append(stage.name)
        append(" playback=").append(playbackId).append(" request=").append(requestId)
        path?.let { append(" path=").append(it.name) }
        status?.let { append(" status=").append(it) }
        host?.let { append(" host=").append(it) }
        elapsedMs?.let { append(" elapsed_ms=").append(it) }
        bytes?.let { append(" bytes=").append(it) }
        count?.let { append(" count=").append(it) }
        result?.let { append(" result=").append(it.name) }
        chunks?.let { append(" chunks=").append(it) }
        resumed?.let { append(" resumed_chunks=").append(it) }
        failures?.let { append(" upstream_errors=").append(it) }
        expiry?.let { append(" signature_expiry=").append(it.name) }
    }

    companion object {
        private val diagnosticIdPattern = Regex("[0-9a-f]{12}")
        private val hostPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?")
        private fun isSafeHost(host: String): Boolean =
            host.length <= 253 && !host.contains("..") && hostPattern.matches(host)

        internal fun fromJson(obj: JsonObject): PlaybackDebugEvent? = runCatching {
            val playback = obj.get("playback").asString
            val request = obj.get("request").asLong
            require(diagnosticIdPattern.matches(playback) && request > 0)
            PlaybackDebugEvent(
                playback, request, PlaybackDebugStage.valueOf(obj.get("stage").asString),
                obj.get("path")?.asString?.let(PlaybackDebugPath::valueOf),
                obj.get("status")?.asInt?.takeIf { it in 100..599 },
                obj.get("host")?.asString?.takeIf(::isSafeHost),
                obj.get("ms")?.asLong?.takeIf { it >= 0 },
                obj.get("bytes")?.asLong?.takeIf { it >= 0 },
                obj.get("count")?.asInt?.takeIf { it > 0 },
                obj.get("result")?.asString?.let(PlaybackDebugResult::valueOf),
                obj.get("chunks")?.asInt?.takeIf { it >= 0 },
                obj.get("resumed")?.asInt?.takeIf { it >= 0 },
                obj.get("failures")?.asInt?.takeIf { it >= 0 },
                obj.get("expiry")?.asString?.let(PlaybackDebugExpiry::valueOf)
            )
        }.getOrNull()
    }
}
