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
        val t = RadarTracker(windowMs = 10_000); val r = Random(3)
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
}
