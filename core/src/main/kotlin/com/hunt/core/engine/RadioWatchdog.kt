package com.hunt.core.engine

/**
 * Decides when an attached radio that has gone silent should be closed and reopened.
 *
 * The USB reader re-arms a stalled stream itself and reports an error when that fails, but one case slips past it:
 * bytes still arrive and nothing usable comes out (lost alignment that never recovers, a wedged firmware state).
 * The service calls [opened] when the radio is opened, [data] for every sweep / IQ block, and [shouldReset] on its
 * tick. Each reset in a row waits longer (10 s, 20 s ... capped at 60 s) so a radio that cannot recover is not
 * hammered; any data clears the streak.
 */
class RadioWatchdog(private val silenceMs: Long = 10_000, private val maxSilenceMs: Long = 60_000) {
    @Volatile private var lastMs = 0L
    @Volatile private var open = false
    @Volatile private var streak = 0
    /** Resets this session (for the health line / connection log). */
    @Volatile var resets = 0; private set
    /** Data blocks since the last [takeCount] (sweep-rate readout). */
    private val count = java.util.concurrent.atomic.AtomicInteger()

    @Synchronized fun opened(nowMs: Long) { lastMs = nowMs; open = true }
    @Synchronized fun closed() { open = false }
    @Synchronized fun data(nowMs: Long) { lastMs = nowMs; streak = 0; count.incrementAndGet() }
    fun takeCount(): Int = count.getAndSet(0)

    /** Milliseconds since the last data (or since opening), or -1 when no radio is open. */
    @Synchronized fun silentMs(nowMs: Long): Long = if (!open) -1 else nowMs - lastMs

    /** True once: the caller must close the radio (the reconnect loop reopens it and calls [opened]). */
    @Synchronized fun shouldReset(nowMs: Long): Boolean {
        if (!open) return false
        val limit = minOf(maxSilenceMs, silenceMs * (streak + 1))
        if (nowMs - lastMs < limit) return false
        streak++; resets++; open = false
        return true
    }
}
