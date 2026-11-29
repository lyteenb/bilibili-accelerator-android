package io.github.jh_mmm.biliaccelerator.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugHostQueueTest {
    private val id = "123456789abc"

    @Test
    fun pressureKeepsErrorsAndTerminalEventsAndCountsLosses() {
        val queue = DebugHostQueue(capacity = 2)
        val error = playback(PlaybackDebugStage.UPSTREAM, status = 403)
        val end = playback(PlaybackDebugStage.END, status = 502)
        queue.offer(error)
        queue.offer(DebugEvent(1, "BTR", "ordinary", captureId = 1))
        queue.offer(end)
        queue.offer(DebugEvent(1, "BTR", "another ordinary event", captureId = 1))
        val batch = requireNotNull(queue.batch(40))
        assertEquals(listOf(error, end), batch.events)
        assertEquals(2L, batch.counters.overflow)
        queue.sent(batch, DebugSendOutcome.REJECTED)
        queue.offer(end)
        assertEquals(2L, requireNotNull(queue.batch(40)).counters.providerRejected)
    }

    @Test
    fun rejectedDataIsNotReportedAsAcceptedAndBroadcastFallbackDoesNotDuplicate() {
        val previous = DebugEventBuffer.isEnabled
        DebugEventBuffer.setEnabled(true)
        try {
            assertEquals(DebugBatchResult.INVALID, DebugEventBuffer.ingestHostEvents("broken", "tv.danmaku.bili", null))
            val queue = DebugHostQueue()
            queue.offer(playback(PlaybackDebugStage.ROUTE, host = "https://cdn.example/test?token=omit"))
            val first = requireNotNull(queue.batch(40))
            val json = DebugEventBuffer.encodeHostEvents(first)
            assertFalse(json.contains("token="))
            val process = "tv.danmaku.bili:player"
            assertEquals(DebugBatchResult.ACCEPTED,
                DebugEventBuffer.ingestHostEvents(json, "tv.danmaku.bili", process, viaBroadcast = true))
            assertEquals(DebugBatchResult.ACCEPTED,
                DebugEventBuffer.ingestHostEvents(json, "tv.danmaku.bili", process))
            queue.sent(first, DebugSendOutcome.BROADCAST_SUBMITTED)
            queue.offer(playback(PlaybackDebugStage.END, status = 206))
            val next = DebugEventBuffer.encodeHostEvents(requireNotNull(queue.batch(40)))
            assertEquals(DebugBatchResult.ACCEPTED, DebugEventBuffer.ingestHostEvents(next, "tv.danmaku.bili", process))
            val snapshot = DebugEventBuffer.snapshot()
            assertEquals(2, snapshot.events.count { it.source == process && it.playback != null })
            assertFalse(snapshot.events.any { it.playback?.line()?.contains("token=") == true })
            assertEquals(1L, snapshot.transport.single { it.source == process }.broadcastSubmitted)
            assertEquals(1L, snapshot.transport.single { it.source == process }.broadcastReceived)
        } finally {
            DebugEventBuffer.setEnabled(previous)
        }
    }

    @Test
    fun previousCaptureCannotPublishWhenLoggingIsTurnedBackOn() {
        val previous = DebugEventBuffer.isEnabled
        DebugEventBuffer.setEnabled(true)
        val before = requireNotNull(DebugEventBuffer.activeCapture())
        DebugEventBuffer.setEnabled(false)
        assertEquals(DebugBatchResult.DISABLED, DebugEventBuffer.ingestHostEvents("[]", "tv.danmaku.bili", null))
        DebugEventBuffer.setEnabled(true)
        try {
            assertFalse(DebugEventBuffer.isCurrentCapture(before))
            DebugEventBuffer.recordPlayback(before, playback(PlaybackDebugStage.END).playback!!, 1L)
            assertTrue(DebugEventBuffer.snapshot().events.none { it.playback != null })
        } finally {
            DebugEventBuffer.setEnabled(previous)
        }
    }

    private fun playback(stage: PlaybackDebugStage, status: Int? = null, host: String? = null) =
        DebugEvent(System.currentTimeMillis(), "BTR", "",
            PlaybackDebugEvent(id, 1L, stage, status = status, host = host), captureId = 1L)
}
