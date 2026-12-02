package com.hunt.core.map

import com.hunt.core.engine.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TrackBuilderTest {
    private val m = 1.0 / 111320.0          // ~1 m of latitude
    private fun at(northM: Double, acc: Double = 5.0) = Location(-10.0 + northM * m, 140.0, acc)

    @Test fun walkIsOneLine() {
        val t = TrackBuilder()
        for (i in 0..10) t.add(at(i * 10.0), i * 5_000L, gps = true)
        assertEquals(1, t.segments().size); assertEquals(11, t.segments()[0].size)
    }

    @Test fun networkAndInaccurateFixesDoNotDraw() {
        val t = TrackBuilder()
        t.add(at(0.0), 0, gps = true)
        assertFalse(t.add(at(50.0), 5_000, gps = false))         // network provider
        assertFalse(t.add(at(60.0, acc = 60.0), 6_000, gps = true))
        t.add(at(15.0), 10_000, gps = true)
        assertEquals(listOf(2), t.segments().map { it.size })
    }

    @Test fun glitchJumpIgnored() {
        val t = TrackBuilder()
        t.add(at(0.0), 0, gps = true)
        assertFalse(t.add(at(2000.0), 5_000, gps = true))        // 400 m/s
        t.add(at(10.0), 10_000, gps = true)
        assertEquals(1, t.segments().size)
    }

    @Test fun gapStartsNewPiece() {
        val t = TrackBuilder()
        t.add(at(0.0), 0, gps = true); t.add(at(10.0), 5_000, gps = true)
        t.add(at(5000.0), 600_000, gps = true); t.add(at(5010.0), 605_000, gps = true)   // 10 min later, far away
        assertEquals(2, t.segments().size)
    }

    @Test fun oldPartsDropOff() {
        val t = TrackBuilder(maxAgeMs = 60_000)
        t.add(at(0.0), 0, gps = true); t.add(at(10.0), 5_000, gps = true)
        t.add(at(20.0), 200_000, gps = true); t.add(at(30.0), 205_000, gps = true)
        assertEquals(1, t.segments().size)
        assertEquals(at(20.0).lat, t.segments()[0][0].lat, 1e-12)
    }

    @Test fun indoorErrorCircleJitterAndHairpinSpikesDoNotDrawFakeWalks() {
        val t = TrackBuilder()
        t.add(at(0.0, acc = 4.0), 0, gps = true)
        // A 12 m step with 12 m accuracy is inside the error circle (12 < 12 * 1.35) -> ignored.
        assertFalse(t.add(at(12.0, acc = 12.0), 4_000, gps = true))
        // An indoor 20 m-accuracy fix is rejected outright (>15 m).
        assertFalse(t.add(at(40.0, acc = 20.0), 8_000, gps = true))
        // Single-fix 45 m out-and-back spike within 12 s is pruned when the next fix returns home.
        t.add(at(45.0, acc = 6.0), 12_000, gps = true)
        t.add(at(2.0, acc = 4.0), 16_000, gps = true)
        assertEquals(0, t.segments().size)
    }
}
