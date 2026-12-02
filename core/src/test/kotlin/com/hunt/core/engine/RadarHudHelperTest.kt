package com.hunt.core.engine

import com.hunt.core.detect.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class RadarHudHelperTest {

    @Test
    fun turnCoverageMaskTracks30DegreeCompassSectorsAndExpiresOldSamples() {
        val r = RadarTracker(windowMs = 40_000)
        r.observeHeading(5.0, 10_000L)
        r.observeHeading(95.0, 11_000L)
        r.observeHeading(210.0, 12_000L)
        val mask = r.turnCoverageMask(15_000L)
        assertTrue("Expected bin 0 set", (mask and (1 shl 0)) != 0)
        assertTrue("Expected bin 3 set", (mask and (1 shl 3)) != 0)
        assertTrue("Expected bin 7 set", (mask and (1 shl 7)) != 0)
        assertEquals(3, Integer.bitCount(mask))
        assertEquals(0, r.turnCoverageMask(60_000L))
    }

    @Test
    fun relativeTurnDegAndCueGiveShortestSignedDirection() {
        assertEquals(35.0, RadarTracker.relativeTurnDeg(bearingDeg = 50.0, headingDeg = 15.0), 1e-6)
        assertEquals(-30.0, RadarTracker.relativeTurnDeg(bearingDeg = 350.0, headingDeg = 20.0), 1e-6)
        assertEquals(20.0, RadarTracker.relativeTurnDeg(bearingDeg = 10.0, headingDeg = 350.0), 1e-6)
        assertEquals("Ahead", RadarTracker.turnCue(bearingDeg = 100.0, headingDeg = 94.0))
        assertEquals("45° right", RadarTracker.turnCue(bearingDeg = 145.0, headingDeg = 100.0))
        assertEquals("60° left", RadarTracker.turnCue(bearingDeg = 40.0, headingDeg = 100.0))
        assertEquals("Behind", RadarTracker.turnCue(bearingDeg = 280.0, headingDeg = 100.0))
    }

    @Test
    fun eightSectorLayoutsMatchUpdatedDatabaseInBothAllAndThreatsModes() {
        // Threats mode: 8 dedicated 45° sectors separating Police, Fire, Ambulance, Military/Hub, Drones, Trackers, Cameras, Hacking
        assertEquals(8, RadarTracker.THREAT_SECTORS.size)
        assertEquals(0.0, RadarTracker.sectorCenterDeg(Category.POLICE, threatsOnly = true), 0.0)
        assertEquals(45.0, RadarTracker.sectorCenterDeg(Category.FIRE_RESCUE, threatsOnly = true), 0.0)
        assertEquals(90.0, RadarTracker.sectorCenterDeg(Category.AMBULANCE, threatsOnly = true), 0.0)
        assertEquals(135.0, RadarTracker.sectorCenterDeg(Category.MILITARY, threatsOnly = true), 0.0)
        assertEquals(135.0, RadarTracker.sectorCenterDeg(Category.SURVEILLANCE_HUB, threatsOnly = true), 0.0)
        assertEquals(180.0, RadarTracker.sectorCenterDeg(Category.DRONES, threatsOnly = true), 0.0)
        assertEquals(225.0, RadarTracker.sectorCenterDeg(Category.TRACKERS, threatsOnly = true), 0.0)
        assertEquals(225.0, RadarTracker.sectorCenterDeg(Category.FLEET, threatsOnly = true), 0.0)
        assertEquals(270.0, RadarTracker.sectorCenterDeg(Category.CAMERAS, threatsOnly = true), 0.0)
        assertEquals(270.0, RadarTracker.sectorCenterDeg(Category.PLATE_READERS, threatsOnly = true), 0.0)
        assertEquals(315.0, RadarTracker.sectorCenterDeg(Category.HACKING, threatsOnly = true), 0.0)

        // All/Named mode: 8 balanced 45° sectors with dedicated WI-FI / NETS separate from PHONES / PC
        assertEquals(8, RadarTracker.ALL_SECTORS.size)
        assertTrue(RadarTracker.ALL_SECTORS.any { it.second == "WI-FI / NETS" })
        assertEquals(0.0, RadarTracker.sectorCenterDeg(Category.POLICE, threatsOnly = false), 0.0)
        assertEquals(0.0, RadarTracker.sectorCenterDeg(Category.FIRE_RESCUE, threatsOnly = false), 0.0)
        assertEquals(0.0, RadarTracker.sectorCenterDeg(Category.AMBULANCE, threatsOnly = false), 0.0)
        assertEquals(45.0, RadarTracker.sectorCenterDeg(Category.MILITARY, threatsOnly = false), 0.0)
        assertEquals(45.0, RadarTracker.sectorCenterDeg(Category.DRONES, threatsOnly = false), 0.0)
        assertEquals(90.0, RadarTracker.sectorCenterDeg(Category.TRACKERS, threatsOnly = false), 0.0)
        assertEquals(90.0, RadarTracker.sectorCenterDeg(Category.CAMERAS, threatsOnly = false), 0.0)
        assertEquals(135.0, RadarTracker.sectorCenterDeg(Category.ROUTERS, threatsOnly = false), 0.0)
        assertEquals(135.0, RadarTracker.sectorCenterDeg(Category.HOTSPOTS, threatsOnly = false), 0.0)
        assertEquals(135.0, RadarTracker.sectorCenterDeg(Category.HIDDEN_NETS, threatsOnly = false), 0.0)
        assertEquals(180.0, RadarTracker.sectorCenterDeg(Category.PHONES, threatsOnly = false), 0.0)
        assertEquals(180.0, RadarTracker.sectorCenterDeg(Category.COMPUTERS, threatsOnly = false), 0.0)
        assertEquals(225.0, RadarTracker.sectorCenterDeg(Category.AUDIO, threatsOnly = false), 0.0)
        assertEquals(225.0, RadarTracker.sectorCenterDeg(Category.MEDICAL, threatsOnly = false), 0.0)
        assertEquals(270.0, RadarTracker.sectorCenterDeg(Category.LOCKS, threatsOnly = false), 0.0)
        assertEquals(270.0, RadarTracker.sectorCenterDeg(Category.ENERGY, threatsOnly = false), 0.0)
        assertEquals(270.0, RadarTracker.sectorCenterDeg(Category.RETAIL, threatsOnly = false), 0.0)
        assertEquals(270.0, RadarTracker.sectorCenterDeg(Category.TOOLS, threatsOnly = false), 0.0)
        assertEquals(315.0, RadarTracker.sectorCenterDeg(Category.VEHICLES, threatsOnly = false), 0.0)
        assertEquals(315.0, RadarTracker.sectorCenterDeg(Category.MARINE, threatsOnly = false), 0.0)
        assertEquals(315.0, RadarTracker.sectorCenterDeg(Category.AGRICULTURE, threatsOnly = false), 0.0)
        assertEquals(315.0, RadarTracker.sectorCenterDeg(Category.ENVIRONMENT, threatsOnly = false), 0.0)
        assertEquals(315.0, RadarTracker.sectorCenterDeg(Category.INFRASTRUCTURE, threatsOnly = false), 0.0)
        // Every Category enum entry must resolve cleanly to a valid multiple of 45°
        for (c in Category.entries) {
            val dAll = RadarTracker.sectorCenterDeg(c, threatsOnly = false)
            val dThr = RadarTracker.sectorCenterDeg(c, threatsOnly = true)
            assertTrue("Bad all-mode angle $dAll for $c", dAll in 0.0..315.0 && dAll % 45.0 == 0.0)
            assertTrue("Bad threat-mode angle $dThr for $c", dThr in 0.0..315.0 && dThr % 45.0 == 0.0)
        }
    }

    @Test
    fun spreadSectorAnglesPreventsOverlappingDotsWithin45DegreeSector() {
        val ids = listOf("AA:01", "AA:02", "AA:03", "AA:04", "AA:05")
        val angles = RadarTracker.spreadSectorAngles(sectorCenterDeg = 0.0, ids = ids)
        assertEquals(5, angles.size)
        val sorted = angles.values.sorted()
        for (i in 1 until sorted.size) {
            assertTrue("Angles must be cleanly separated (>= 5°), got $sorted", sorted[i] - sorted[i - 1] >= 5.0)
        }
        // Strictly within ±18° of center so dots stay cleanly inside their 45° wedge!
        for (deg in sorted) {
            assertTrue("Angle $deg exceeded ±18° bounds for a 45° sector", abs(deg) <= 18.5)
        }
    }

    @Test
    fun groupByCategoryOrdersThreatsFirstSeparatesWifiAndSortsClosestFirstWithinEachGroup() {
        data class Item(val id: String, val cat: Category, val distM: Double, val rssi: Int)
        val input = listOf(
            Item("router-far", Category.ROUTERS, 22.0, -78),
            Item("unnamed-1", Category.UNNAMED, 1.5, -55),
            Item("phone-far", Category.PHONES, 10.0, -68),
            Item("hotspot-1", Category.HOTSPOTS, 6.0, -64),
            Item("police-1", Category.POLICE, 18.0, -75),
            Item("phone-near-weak", Category.PHONES, 3.0, -62),
            Item("phone-near-strong", Category.PHONES, 3.0, -56),
            Item("drone-1", Category.DRONES, 45.0, -82),
            Item("router-near", Category.ROUTERS, 4.5, -60),
        )
        val grouped = RadarTracker.groupByCategory(input, { it.cat }, { it.distM }, { it.rssi })
        assertEquals(
            listOf(Category.DRONES, Category.POLICE, Category.PHONES, Category.ROUTERS, Category.HOTSPOTS, Category.UNNAMED),
            grouped.map { it.first },
        )
        val phones = grouped.first { it.first == Category.PHONES }.second
        assertEquals(listOf("phone-near-strong", "phone-near-weak", "phone-far"), phones.map { it.id })
        val routers = grouped.first { it.first == Category.ROUTERS }.second
        assertEquals(listOf("router-near", "router-far"), routers.map { it.id })
        assertTrue(RadarTracker.groupByCategory(emptyList<Item>(), { it.cat }, { it.distM }).isEmpty())
    }
}
