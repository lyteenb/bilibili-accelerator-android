package io.github.jh_mmm.biliaccelerator.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

import java.util.ArrayDeque
import java.util.TreeSet

data class DebugEvent(
    val timestamp: Long,
    val category: String,
    val message: String,
    val playback: PlaybackDebugEvent? = null,
    val source: String? = null,
    internal val captureId: Long = 0L
) {
    internal val isImportant: Boolean get() = playback?.let {
        it.stage == PlaybackDebugStage.END ||
            it.stage == PlaybackDebugStage.UPSTREAM && (it.status ?: 0) >= 400
    } == true
}

data class DebugEventSnapshot(
    val events: List<DebugEvent>,
    val droppedCount: Long,
    val transport: List<DebugTransportSummary> = emptyList()
)

object DebugEventBuffer {

    private const val MAX_EVENTS = 1_000
    private const val MAX_CATEGORY_LENGTH = 32
    private const val MAX_MESSAGE_LENGTH = 768
    internal const val IPC_BATCH_SIZE = 40
    private const val MAX_IPC_CHARS = 96 * 1024
    private val urls = Regex("""(?i)\b(?:https?|wss?)://[^\s<>"']+""")
    private val sensitiveValues = Regex(
        """(?i)\b(authorization|cookie|token|sign|signature|deadline|w_rid|wssecret|session|access_key|auth_key)=[^\s,;]+"""
    )

    private val sensitiveHeaders = Regex(
        """(?i)\b(authorization|proxy-authorization|cookie|set-cookie|referer|user-agent)\s*:[^\r\n]*"""
    )
    private val producerPattern = Regex("[0-9a-f]{32}")
    private val processSuffix = Regex("[A-Za-z0-9_.-]{1,80}")
    private const val MAX_PRODUCERS = 48
    private const val RECENT_SEQUENCES = 64L

    @Volatile private var forwarder: ((DebugEvent) -> Unit)? = null

    internal fun setForwarder(forward: (DebugEvent) -> Unit) {
        forwarder = forward
    }

    private val lock = Any()
    private val events = ArrayDeque<DebugEvent>(MAX_EVENTS)
    private var droppedCount = 0L
    private var captureSequence = 0L
    @Volatile private var captureId = 0L

    private data class Producer(val source: String, val id: String)
    private class Transport {
        val seen = TreeSet<Long>()
        var highest = 0L
        var lastReceived = 0L
        var counters = DebugSendCounts()
        var broadcastReceived = 0L
    }
    private val transport = object : LinkedHashMap<Producer, Transport>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Producer, Transport>?): Boolean =
            size > MAX_PRODUCERS
    }

    val isEnabled: Boolean get() = captureId != 0L

    internal fun activeCapture(): Long? = captureId.takeIf { it != 0L }
    internal fun isCurrentCapture(id: Long): Boolean = id != 0L && id == captureId

    fun setEnabled(value: Boolean) {
        synchronized(lock) {
            if (isEnabled == value) return
            captureId = if (value) ++captureSequence else 0L
            if (!value) clearLocked()
        }
        if (value) record("DEBUG", "debug event buffer enabled")
    }

    internal inline fun recordLazy(category: String, message: () -> String) {
        if (isEnabled) record(category, message())
    }

    fun record(category: String, message: String) {
        val capture = activeCapture() ?: return
        val event = sanitize(category, message, System.currentTimeMillis()) ?: return
        publish(event.copy(captureId = capture))
    }

    internal fun recordPlayback(capture: Long, playback: PlaybackDebugEvent, timestamp: Long) {
        if (!isCurrentCapture(capture)) return
        publish(DebugEvent(timestamp, "BTR", "", playback.withSafeHost(), captureId = capture))
    }

    private fun publish(event: DebugEvent) {
        synchronized(lock) {
            if (!isCurrentCapture(event.captureId)) return
            appendLocked(event)
        }
        forwarder?.invoke(event)
    }

    private fun sanitize(category: String, message: String, timestamp: Long): DebugEvent? {
        val safeCategory = IpcSecurity.sanitizeSingleLine(category, MAX_CATEGORY_LENGTH)
            ?.takeIf { label -> label.all { it.isLetterOrDigit() || it in "_/-" } } ?: "GENERAL"
        val headersRemoved = sensitiveHeaders.replace(message) { "${it.groupValues[1]}: [redacted]" }
        val redacted = sensitiveValues.replace(urls.replace(headersRemoved, "[URL]")) { "${it.groupValues[1]}=[redacted]" }
        val safeMessage = IpcSecurity.sanitizeSingleLine(redacted, MAX_MESSAGE_LENGTH) ?: return null
        return DebugEvent(timestamp, safeCategory, safeMessage)
    }

    private fun appendLocked(event: DebugEvent) {
        if (offerDebugEvent(events, event, MAX_EVENTS)) droppedCount++
    }

    private fun encodeEvents(batch: List<DebugEvent>): JsonArray = JsonArray().apply {
        batch.take(IPC_BATCH_SIZE).forEach { event ->
            add(JsonObject().apply {
                addProperty("time", event.timestamp)
                if (event.playback == null) {
                    addProperty("category", event.category)
                    addProperty("message", event.message)
                } else {
                    add("playback", event.playback.toJson())
                }
            })
        }
    }

    internal fun encodeHostEvents(batch: List<DebugEvent>): String = encodeEvents(batch).toString()

    internal fun encodeHostEvents(batch: DebugHostBatch): String = JsonObject().apply {
        addProperty("producer", batch.producer)
        addProperty("sequence", batch.sequence)
        addProperty("overflow", batch.counters.overflow)
        addProperty("rejected", batch.counters.providerRejected)
        addProperty("broadcast", batch.counters.broadcastSubmitted)
        addProperty("failed", batch.counters.transportFailed)
        add("events", encodeEvents(batch.events))
    }.toString()

    private data class DecodedBatch(
        val events: List<DebugEvent>,
        val producer: Producer?,
        val sequence: Long,
        val counters: DebugSendCounts
    )

    private fun decodeBatch(json: String, source: String, now: Long, capture: Long): DecodedBatch? = runCatching {
        val root = JsonParser.parseString(json)
        val envelope = if (root.isJsonObject) root.asJsonObject else null
        val records = envelope?.getAsJsonArray("events") ?: root.asJsonArray
        require(records.size() in 1..IPC_BATCH_SIZE)
        val decoded = records.map { item ->
            val record = item.asJsonObject
            val timestamp = record.get("time").asLong.takeIf { it in 1L..now + 60_000L } ?: now
            if (record.has("playback")) {
                val playback = requireNotNull(PlaybackDebugEvent.fromJson(record.getAsJsonObject("playback")))
                DebugEvent(timestamp, "HOST/BTR", "", playback, source, capture)
            } else {
                val category = record.get("category").asString
                val message = record.get("message").asString
                requireNotNull(sanitize("HOST/$category", "source=$source $message", timestamp))
                    .copy(source = source, captureId = capture)
            }
        }
        val producer = envelope?.get("producer")?.asString?.takeIf(producerPattern::matches)?.let {
            Producer(source, it)
        }
        val sequence = envelope?.get("sequence")?.asLong ?: 0L
        require(envelope == null || producer != null && sequence in 1..Long.MAX_VALUE - RECENT_SEQUENCES)
        fun count(key: String) = envelope?.get(key)?.asLong?.coerceIn(0L, 1_000_000_000L) ?: 0L
        DecodedBatch(decoded, producer, sequence, DebugSendCounts(
            count("overflow"), count("rejected"), count("broadcast"), count("failed")
        ))
    }.getOrNull()

    internal fun ingestHostEvents(
        json: String?, packageName: String, processName: String?, viaBroadcast: Boolean = false
    ): DebugBatchResult {
        val capture = activeCapture() ?: return DebugBatchResult.DISABLED
        if (json.isNullOrEmpty() || json.length > MAX_IPC_CHARS) return DebugBatchResult.INVALID
        val suffix = processName?.takeIf { it.startsWith("$packageName:") }?.substringAfter(':')
        val source = if (suffix != null && processSuffix.matches(suffix)) "$packageName:$suffix" else packageName
        val now = System.currentTimeMillis()
        val batch = decodeBatch(json, source, now, capture) ?: return DebugBatchResult.INVALID
        synchronized(lock) {
            if (!isCurrentCapture(capture)) return DebugBatchResult.DISABLED
            // Preserve legacy array batches and give them receive-time statistics as well.
            val state = transport.getOrPut(batch.producer ?: Producer(source, "")) { Transport() }
            if (batch.sequence > 0L) {
                if (batch.sequence <= state.highest - RECENT_SEQUENCES || !state.seen.add(batch.sequence)) {
                    return DebugBatchResult.ACCEPTED
                }
                state.highest = maxOf(state.highest, batch.sequence)
                while (state.seen.first() <= state.highest - RECENT_SEQUENCES) state.seen.pollFirst()
            }
            val old = state.counters
            val next = batch.counters
            state.counters = DebugSendCounts(
                maxOf(old.overflow, next.overflow),
                maxOf(old.providerRejected, next.providerRejected),
                maxOf(old.broadcastSubmitted, next.broadcastSubmitted),
                maxOf(old.transportFailed, next.transportFailed)
            )
            if (viaBroadcast) state.broadcastReceived += batch.events.size
            state.lastReceived = now
            batch.events.forEach(::appendLocked)
        }
        return DebugBatchResult.ACCEPTED
    }

    fun snapshot(): DebugEventSnapshot = synchronized(lock) {
        val summaries = transport.entries.groupBy { it.key.source }.map { (source, producers) ->
            val states = producers.map { it.value }
            DebugTransportSummary(
                source, states.maxOf { it.lastReceived },
                states.sumOf { it.counters.overflow },
                states.sumOf { it.counters.providerRejected },
                states.sumOf { it.counters.broadcastSubmitted },
                states.sumOf { it.broadcastReceived },
                states.sumOf { it.counters.transportFailed }
            )
        }.sortedBy { it.source }
        DebugEventSnapshot(events.toList(), droppedCount, summaries)
    }

    private fun clearLocked() {
        events.clear()
        transport.clear()
        droppedCount = 0L
    }

    fun clear() {
        synchronized(lock) { clearLocked() }
    }
}
