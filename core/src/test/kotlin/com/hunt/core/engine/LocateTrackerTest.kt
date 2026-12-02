package com.hunt.core.engine

import com.hunt.core.map.PlaceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10

class LocateTrackerTest {
    private val perDeg = 111_320.0

    @Test fun walkingPastGivesSpotsAndAnEstimateNearTheDevice() {
        val t = LocateTracker()
        var ms = 1000L
        for (x in -100..100 step 8) {
            val rssi = (-59 - 24 * log10(maxOf(1.0, hypot(x.toDouble(), 6.0)))).toInt()
            t.observe("A", rssi, 6 / perDeg, x / perDeg, 8.0, ms); ms += 5000
        }
        val v = t.view("A")!!
        assertTrue(v.spots.size >= 20)
        assertEquals(PlaceKind.LIKELY, v.place!!.kind)
        assertTrue("off by ${v.place!!.lon * perDeg} m", abs(v.place!!.lon * perDeg) < 12)
    }

    @Test fun theSameAdvertCountsOnceAndBadFixesAddNoSpot() {
        val t = LocateTracker()
        t.observe("A", -60, 1.0, 2.0, 8.0, 5000); t.observe("A", -60, 1.0, 2.0, 8.0, 5000)
        t.observe("A", -50, 1.5, 2.5, 200.0, 6000)
        val v = t.view("A")!!
        assertEquals(1, v.hearings); assertEquals(1, v.spots.size); assertEquals(listOf(-60, -50), v.recent)
        assertNotNull(v.place)
        assertNull(t.view("nobody"))
    }
}
