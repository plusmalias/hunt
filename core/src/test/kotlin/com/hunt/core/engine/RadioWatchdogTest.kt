package com.hunt.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioWatchdogTest {
    @Test fun noRadioNeverResets() {
        val w = RadioWatchdog()
        assertFalse(w.shouldReset(1_000_000))
        assertEquals(-1, w.silentMs(5))
    }

    @Test fun resetsAfterSilenceThenBacksOff() {
        val w = RadioWatchdog()
        w.opened(1_000)
        for (t in 1_000L..10_000L step 400) { w.data(t); assertFalse(w.shouldReset(t + 300)) }
        // Stream stops at t = 10 000.
        assertFalse(w.shouldReset(19_000))
        assertTrue(w.shouldReset(20_100))
        assertFalse("only once until reopened", w.shouldReset(40_000))
        assertEquals(1, w.resets)
        // Reopened, still silent: second reset waits 20 s, not 10.
        w.opened(21_000)
        assertFalse(w.shouldReset(35_000))
        assertTrue(w.shouldReset(41_100))
        // Reopened and data flows: the streak clears, the next silence is judged at 10 s again.
        w.opened(42_000); w.data(42_500)
        assertFalse(w.shouldReset(52_000))
        assertTrue(w.shouldReset(52_600))
        assertEquals(3, w.resets)
    }

    @Test fun backOffIsCapped() {
        val w = RadioWatchdog()
        var t = 0L
        repeat(12) { w.opened(t); t += 60_000; assertTrue(w.shouldReset(t)) }
    }

    @Test fun countsDataForTheRateReadout() {
        val w = RadioWatchdog()
        w.opened(0); repeat(7) { w.data(it.toLong()) }
        assertEquals(7, w.takeCount()); assertEquals(0, w.takeCount())
    }
}
