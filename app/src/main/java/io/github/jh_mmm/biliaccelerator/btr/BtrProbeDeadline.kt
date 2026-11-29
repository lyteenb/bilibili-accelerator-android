package io.github.jh_mmm.biliaccelerator.btr

import okhttp3.Call
import java.io.InterruptedIOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class BtrProbeTimeout : InterruptedIOException("BTR probe deadline exceeded")

/** Bounds a single probe call, including its sampled body. A full 200 response can leave the probe. */
internal class BtrProbeDeadline(
    private val call: Call,
    private val deadlineNanos: Long
) : AutoCloseable {
    private enum class State { ACTIVE, FINISHED, EXPIRED }

    private val state = AtomicReference(State.ACTIVE)
    private val timeoutTask = scheduler.schedule(
        ::expire, (deadlineNanos - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS
    )

    val timedOut: Boolean get() = state.get() == State.EXPIRED

    private fun expire() {
        if (state.compareAndSet(State.ACTIVE, State.EXPIRED)) call.cancel()
    }

    fun check() {
        if (System.nanoTime() - deadlineNanos >= 0L) expire()
        if (timedOut) throw BtrProbeTimeout()
    }

    fun leaveProbe() {
        check()
        close()
        if (timedOut) throw BtrProbeTimeout()
    }

    override fun close() {
        state.compareAndSet(State.ACTIVE, State.FINISHED)
        timeoutTask.cancel(false)
    }

    companion object {
        fun watch(call: Call, deadlineNanos: Long?): BtrProbeDeadline? =
            deadlineNanos?.let { BtrProbeDeadline(call, it) }

        private val scheduler = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "BTR-ProbeDeadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
