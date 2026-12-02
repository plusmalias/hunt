package com.hunt.core.engine

import com.hunt.core.hackrf.Sweep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TrackTest {
    private val bin = 78_125.0

    /** A narrow "track" sweep 40 MHz wide with a carrier at [fMHz] of [levelDb] over a -80 dB floor (+noise). */
    private fun trackSweep(t: Double, loMHz: Int, fMHz: Double, levelDb: Double, rnd: Random): Sweep {
        val f = ArrayList<Double>()
        var x = loMHz * 1e6 + bin / 2
        while (x < (loMHz + 40) * 1e6) { f += x; x += bin }
        val freqs = f.toDoubleArray()
        val p = DoubleArray(freqs.size) { i ->
            val noise = rnd.nextDouble(-3.0, 3.0)
            if (kotlin.math.abs(freqs[i] - fMHz * 1e6) < 0.3e6) levelDb + noise else -80.0 + noise
        }
        return Sweep(t, freqs, p, bin, "track")
    }

    @Test fun lockSwitchesToNarrowPlanAndBack() {
        val e = HuntEngine()
        e.setMode(Mode.ALL, 0.0)
        e.lockTarget(LockedTarget("k", "test", 433.92, 0.3))
        val p = e.desiredPlan(0.0)
        assertEquals("track", p.name)
        assertEquals(1, p.rangesMHz.size)
        val (lo, hi) = p.rangesMHz[0]
        assertTrue(433.92 > lo && 433.92 < hi)
        e.lockTarget(null)
        assertEquals("all", e.desiredPlan(0.0).name)
        // Phone-radio targets keep the normal plan (tracked by phone RSSI).
        e.lockTarget(LockedTarget("r", "ble", 0.0, 0.0, radioId = "AA:BB"))
        assertEquals("all", e.desiredPlan(0.0).name)
    }

    @Test fun strengthHistoryIsClearedOnLock() {
        val e = HuntEngine()
        val rnd = Random(1)
        e.lockTarget(LockedTarget("a", "a", 433.92, 0.3))
        for (i in 0 until 20) e.onSweep(trackSweep(i * 0.05, 413, 433.92, -40.0, rnd))
        assertTrue(e.snapshot(1.0).strength.isNotEmpty())
        e.lockTarget(LockedTarget("b", "b", 915.0, 0.3))
        assertTrue(e.snapshot(1.0).strength.isEmpty())
    }

    @Test fun smoothedLevelAndWindowedTrend() {
        val e = HuntEngine()
        val rnd = Random(7)
        e.lockTarget(LockedTarget("k", "test", 433.92, 0.3))
        // 6 s at 20 sweeps/s: level rises 10 dB/s while walking in (±3 dB noise per bin).
        var t = 0.0
        while (t < 6.0) { e.onSweep(trackSweep(t, 413, 433.92, -70.0 + 5.0 * t, rnd)); t += 0.05 }
        val lt = e.snapshot(t).lock
        assertNotNull(lt)
        assertEquals("closing", lt!!.trend)
        // Smoothed level tracks the truth within a few dB (EMA lag ~0.5 s at 5 dB/s = ~2.5 dB).
        assertTrue("level ${lt.currentDb}", lt.currentDb!! in -46.0..-38.0)
        assertTrue("snr ${lt.snrDb}", (lt.snrDb ?: 0.0) > 30.0)
        // Holding still: trend settles to steady, no flicker.
        val end = t + 5.0
        while (t < end) { e.onSweep(trackSweep(t, 413, 433.92, -40.0, rnd)); t += 0.05 }
        assertEquals("steady", e.snapshot(t).lock!!.trend)
        // Track sweeps must not feed detectors / baselines.
        assertTrue(e.snapshot(t).active.isEmpty())
        assertTrue(e.snapshot(t).learning.isEmpty())
    }

    @Test fun closeRangeGainCutKeepsReadingContinuous() {
        val e = HuntEngine()
        val rnd = Random(3)
        e.lockTarget(LockedTarget("k", "test", 433.92, 0.3))
        var t = 0.0
        while (t < 2.0) { e.onSweep(trackSweep(t, 413, 433.92, -15.0, rnd)); t += 0.05 }
        assertTrue(e.trackNeedsLessGain(t))
        val before = e.snapshot(t).lock!!.currentDb!!
        e.setTrackGainCut(8)                                   // service dropped LNA by 8 dB
        assertFalse(e.trackNeedsLessGain(t))
        val end = t + 2.0
        while (t < end) { e.onSweep(trackSweep(t, 413, 433.92, -23.0, rnd)); t += 0.05 }
        val after = e.snapshot(t).lock!!
        assertTrue("before $before after ${after.currentDb}", kotlin.math.abs(after.currentDb!! - before) < 3.0)
        assertEquals(8, after.gainCutDb)
    }

    @Test fun bluetoothTargetTrackedByPhoneRssi() {
        val e = HuntEngine()
        e.lockTarget(LockedTarget("r", "Tag", 0.0, 0.0, radioId = "AA:BB"))
        var t = 0.0
        var rssi = -90
        while (t < 8.0) {
            e.onPhoneRadios(t, listOf(RadioSighting("AA:BB", "ble", "Tag", "other", rssi), RadioSighting("CC:DD", "ble", "x", "other", -40)))
            t += 1.0; rssi += 5
        }
        val lt = e.snapshot(t).lock!!
        assertEquals("closing", lt.trend)
        assertTrue("level ${lt.currentDb}", lt.currentDb!! in -65.0..-50.0)
    }
}
