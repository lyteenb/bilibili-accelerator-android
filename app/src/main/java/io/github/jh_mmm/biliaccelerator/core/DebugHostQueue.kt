package io.github.jh_mmm.biliaccelerator.core

import java.util.ArrayDeque
import java.util.UUID

enum class DebugBatchResult { ACCEPTED, DISABLED, INVALID }

data class DebugTransportSummary(
    val source: String,
    val lastReceivedAt: Long,
    val hostOverflow: Long,
    val providerRejected: Long,
    val broadcastSubmitted: Long,
    val broadcastReceived: Long,
    val transportFailed: Long
)

internal data class DebugSendCounts(
    val overflow: Long = 0L,
    val providerRejected: Long = 0L,
    val broadcastSubmitted: Long = 0L,
    val transportFailed: Long = 0L
)

internal data class DebugHostBatch(
    val producer: String,
    val sequence: Long,
    val captureId: Long,
    val events: List<DebugEvent>,
    val counters: DebugSendCounts
)

internal enum class DebugSendOutcome { ACCEPTED, REJECTED, BROADCAST_SUBMITTED, FAILED }

internal class DebugHostQueue(private val capacity: Int = 200) {
    private val pending = ArrayDeque<DebugEvent>()
    private var producer: String? = null
    private var sequence = 0L
    private var captureId = 0L
    private var counts = DebugSendCounts()
    val hasEvents: Boolean get() = pending.isNotEmpty()

    fun reset() {
        pending.clear()
        producer = null
        sequence = 0
        captureId = 0
        counts = DebugSendCounts()
    }

    fun offer(event: DebugEvent) {
        if (captureId != event.captureId) {
            reset()
            captureId = event.captureId
        }
        if (offerDebugEvent(pending, event, capacity)) {
            counts = counts.copy(overflow = counts.overflow + 1)
        }
    }

    fun batch(size: Int): DebugHostBatch? {
        if (pending.isEmpty()) return null
        val id = producer ?: UUID.randomUUID().toString().replace("-", "").also { producer = it }
        val events = List(minOf(size, pending.size)) { pending.removeFirst() }
        return DebugHostBatch(id, ++sequence, captureId, events, counts)
    }

    fun sent(batch: DebugHostBatch, outcome: DebugSendOutcome) {
        if (batch.captureId != captureId) return
        val size = batch.events.size.toLong()
        counts = when (outcome) {
            DebugSendOutcome.ACCEPTED -> counts
            DebugSendOutcome.REJECTED -> counts.copy(providerRejected = counts.providerRejected + size)
            DebugSendOutcome.BROADCAST_SUBMITTED -> counts.copy(broadcastSubmitted = counts.broadcastSubmitted + size)
            DebugSendOutcome.FAILED -> counts.copy(transportFailed = counts.transportFailed + size)
        }
    }
}

// Keep errors and terminal request records when ordinary messages fill a bounded queue.
internal fun offerDebugEvent(queue: ArrayDeque<DebugEvent>, event: DebugEvent, limit: Int): Boolean {
    val full = queue.size >= limit
    if (full) {
        val iterator = queue.iterator()
        var removed = false
        while (iterator.hasNext()) {
            if (!iterator.next().isImportant) {
                iterator.remove()
                removed = true
                break
            }
        }
        if (!removed) {
            if (!event.isImportant) return true
            queue.removeFirst()
        }
    }
    queue.addLast(event)
    return full
}
