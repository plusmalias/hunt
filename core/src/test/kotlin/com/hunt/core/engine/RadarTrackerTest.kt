package com.hunt.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.random.Random

class RadarTrackerTest {
    /** Body shadow: strongest facing the device, ~14 dB weaker with your back to it, plus BLE fading. */
    private fun rssi(heading: Double, deviceDeg: Double, r: Random) =
        (-62 + 7 * cos(Math.toRadians(heading - deviceDeg)) + r.nextDouble(-3.0, 3.0)).toInt()

    @Test fun fullTurnFindsDirection() {
        for (dev in listOf(0.0, 90.0, 200.0, 315.0)) {
            val t = RadarTracker(); val r = Random(dev.toInt())
            var ms = 0L
            for (k in 0 until 80) { val h = k * 4.5; t.observe("d", rssi(h, dev, r), h, ms); ms += 300 }   // one slow turn, 24 s
            val b = t.bearing("d", ms)
            assertNotNull("device at $dev", b)
            assertTrue("device at $dev got ${b!!.deg}", RadarTracker.angleDiff(b.deg, dev) <= 30)
        }
    }

    @Test fun slowSweepCanAccumulateAcrossTwoMinutes() {
        val t = RadarTracker(); val r = Random(8)
        var ms = 0L
        for (k in 0 until 120) {
            val h = k * 3.0
            t.observe("slow", rssi(h, 225.0, r), h, ms)
            ms += 900
        }
        val b = t.bearing("slow", ms)
        assertNotNull(b)
        assertTrue("slow sweep got ${b!!.deg}", RadarTracker.angleDiff(b.deg, 225.0) <= 30)
    }

    @Test fun acquiredBearingStaysLockedWhileTargetRemainsActive() {
        val t = RadarTracker(windowMs = 10_000, bearingHoldMs = 30_000)
        val r = Random(9)
        var ms = 0L
        for (k in 0 until 72) {
            val h = k * 5.0
            t.observe("held", rssi(h, 135.0, r), h, ms)
            ms += 100
        }
        val acquired = t.bearing("held", ms)
        assertNotNull(acquired)

        // Stay pointed in one direction while the old turn samples age out. The validated lock
        // remains useful, and then expires after the target itself has gone quiet.
        repeat(130) {
            t.observe("held", rssi(180.0, 135.0, r), 180.0, ms)
            ms += 100
        }
        val held = t.bearing("held", ms)
        assertNotNull(held)
        assertTrue(RadarTracker.angleDiff(held!!.deg, acquired!!.deg) < 0.1)
        assertNull(t.bearing("held", ms + 31_000))
    }

    @Test fun noTurnNoDirection() {
        val t = RadarTracker(); val r = Random(1)
        var ms = 0L
        for (k in 0 until 40) { val h = 80.0 + (k % 10); t.observe("d", rssi(h, 90.0, r), h, ms); ms += 300 }
        assertNull(t.bearing("d", ms))
    }

    @Test fun flatSignalNoDirection() {
        // Device directly above / far away: level doesn't change with heading -> no guess.
        val t = RadarTracker()
        var ms = 0L
        for (k in 0 until 80) { val h = k * 4.5; t.observe("d", -70 + (k % 3), h, ms); ms += 300 }
        assertNull(t.bearing("d", ms))
    }

    @Test fun oldSamplesExpire() {
        val t = RadarTracker(windowMs = 10_000, bearingHoldMs = 5_000); val r = Random(3)
        var ms = 0L
        for (k in 0 until 80) { val h = k * 4.5; t.observe("d", rssi(h, 45.0, r), h, ms); ms += 100 }
        assertNotNull(t.bearing("d", ms))
        assertNull(t.bearing("d", ms + 20_000))
    }

    @Test fun distanceIsMonotonic() {
        assertEquals(1.0, RadarTracker.distanceM(-59), 0.01)
        assertTrue(RadarTracker.distanceM(-80) > RadarTracker.distanceM(-70))
        assertEquals(0.3, RadarTracker.distanceM(-20), 0.0)
    }

    @Test fun levelIsRobustToDeepFades() {
        // Strong steady device (~-55 dBm) with occasional deep multipath fades to -85. The smoothed level
        // must stay near the strong line-of-sight cluster, not get dragged down to the fades.
        val t = RadarTracker(); var ms = 0L
        for (k in 0 until 20) { val v = if (k % 5 == 0) -85 else -55; t.observe("x", v, 0.0, ms); ms += 300 }
        val lv = t.level("x", ms)!!
        assertTrue("smoothed level $lv should stay near the strong cluster", lv >= -60)
    }

    @Test fun levelFallsBackToRecentAndNullWhenUnheard() {
        val t = RadarTracker()
        t.observe("y", -70, 0.0, 1_000)
        assertEquals(-70, t.level("y", 1_200))
        assertNull(t.level("missing", 1_200))
    }
}
