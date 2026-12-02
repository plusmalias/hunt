package com.hunt.core.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationFilterTest {
    private val baseLat = -27.47000
    private val baseLon = 153.02000
    private val mPerDeg = 111320.0

    private fun latAt(northM: Double) = baseLat + northM / mPerDeg
    private fun lonAt(eastM: Double) = baseLon + eastM / (mPerDeg * kotlin.math.cos(Math.toRadians(baseLat)))

    @Test fun hardwareZuptHoldsSteadyAnchorAndRefinesCoarseInitialFix() {
        val f = LocationFilter()
        // Initial coarse fix 22 m north with 30 m accuracy.
        val first = f.accept(100.0, latAt(22.0), baseLon, accM = 30.0, deviceStill = true)!!
        assertEquals(latAt(22.0), first.loc.lat, 1e-7)

        // Crisp 3 m fix at true house position inside the 30 m circle snaps the coarse anchor onto the house!
        val snapped = f.accept(105.0, baseLat, baseLon, accM = 3.0, deviceStill = true)!!
        assertEquals(baseLat, snapped.loc.lat, 1e-7)
        assertFalse(snapped.stationaryHeld)

        // Overnight indoor GNSS multipath drifts 60 m away while phone is sitting still -> held firmly at house!
        val drifted = f.accept(115.0, latAt(60.0), lonAt(40.0), accM = 7.0, deviceStill = true)!!
        assertTrue(drifted.stationaryHeld)
        assertEquals(baseLat, drifted.loc.lat, 1e-7)
        assertEquals(baseLon, drifted.loc.lon, 1e-7)
    }

    @Test fun wifiEnvironmentAnchorBlocksIndoorMultipathDriftAndReleasesWhenWalkingAway() {
        val f = LocationFilter()
        val homeWifi = mapOf(
            "02:00:00:00:00:01" to -42,
            "02:00:00:00:00:02" to -64,
            "02:00:00:00:00:03" to -70,
            "02:00:00:00:00:04" to -76,
        )
        assertNotNull(f.accept(100.0, baseLat, baseLon, accM = 5.0, speedMps = 0.0, wifiBssids = homeWifi))

        // Indoor GNSS claims user walked 55 m down the road at 2 m/s while ALL 4 home/neighbour APs stay identical!
        val blocked = f.accept(130.0, latAt(55.0), baseLon, accM = 12.0, speedMps = 0.2, wifiBssids = homeWifi)!!
        assertTrue(blocked.stationaryHeld)
        val (errM, _) = MapAgg.distanceBearing(baseLat, baseLon, blocked.loc.lat, blocked.loc.lon)
        assertTrue("Wi-Fi anchored fix must stay at home (err=$errM m)", errM < 2.0)

        // User actually walks down the street: home APs fade out / disappear and new street APs appear!
        val streetWifi = mapOf(
            "02:00:00:00:00:01" to -88,
            "02:00:00:00:00:91" to -62,
            "02:00:00:00:00:92" to -68,
            "02:00:00:00:00:93" to -72,
        )
        val walk1 = f.accept(145.0, latAt(22.0), baseLon, accM = 5.0, speedMps = 1.5, wifiBssids = streetWifi)!!
        assertFalse(walk1.stationaryHeld)
        val (movedM, _) = MapAgg.distanceBearing(baseLat, baseLon, walk1.loc.lat, walk1.loc.lon)
        assertTrue("Walking away must release Wi-Fi anchor (moved=$movedM m)", movedM > 18.0)
    }

    @Test fun dopplerContradictionRejectsIndoorMultipathJump() {
        val f = LocationFilter()
        assertNotNull(f.accept(100.0, baseLat, baseLon, accM = 4.0, speedMps = 0.0))
        // Pseudorange jumps 45 m in 4 s (11.2 m/s) while GNSS Doppler velocity says 0.0 m/s!
        assertNull(f.accept(104.0, latAt(45.0), baseLon, accM = 7.0, speedMps = 0.0))
    }

    @Test fun coldStartAndPostGapBushlandSpikesAreRejectedWhileRealDriveRelocationConfirms() {
        val f = LocationFilter()
        assertNotNull(f.accept(100.0, baseLat, baseLon, accM = 5.0))

        // Post-gap 151 m bushland spike after 17 s gap, followed by bounce back toward house -> MUST be rejected!
        assertNull(f.accept(117.0, latAt(151.0), baseLon, accM = 6.0))
        assertNull(f.accept(125.0, latAt(81.0), baseLon, accM = 7.0))
        val backHome = f.accept(140.0, latAt(4.0), baseLon, accM = 2.0)
        assertNotNull(backHome)
        assertTrue(MapAgg.distanceBearing(baseLat, baseLon, backHome!!.loc.lat, backHome.loc.lon).first < 10.0)

        // Real car exiting a tunnel: 3 consecutive consistent forward fixes down the highway -> MUST confirm!
        assertNull(f.accept(160.0, latAt(300.0), baseLon, accM = 5.0, speedMps = 22.0))
        assertNull(f.accept(162.0, latAt(344.0), baseLon, accM = 5.0, speedMps = 22.0))
        val confirmed = f.accept(164.0, latAt(388.0), baseLon, accM = 5.0, speedMps = 22.0)
        assertNotNull("Consistent forward driving relocation must confirm", confirmed)
        assertEquals(latAt(388.0), confirmed!!.loc.lat, 1e-6)
    }

    @Test fun realWalkAndHighwayDrivePassThroughCleanly() {
        val f = LocationFilter()
        var accepted = 0
        // 1. Walk 100 m north at 1.5 m/s (2 s ticks)
        var t = 100.0; var north = 0.0
        for (k in 0..30) {
            if (f.accept(t, latAt(north), baseLon, accM = 4.0, speedMps = 1.5) != null) accepted++
            t += 2.0; north += 3.0
        }
        assertEquals(31, accepted)

        // 2. Accelerate smoothly to 22 m/s (80 km/h) highway cruise
        var spd = 2.0
        var driveAccepted = 0
        for (k in 1..25) {
            spd = minOf(22.0, spd + 2.0)
            t += 2.0; north += spd * 2.0
            if (f.accept(t, latAt(north), baseLon, accM = 4.0, speedMps = spd) != null) driveAccepted++
        }
        assertEquals(25, driveAccepted)
    }

    @Test fun degradedCoarseFixesCannotBreakStationaryLockOrSnapOntoColdStartSpike() {
        val f = LocationFilter()
        assertNotNull(f.accept(100.0, latAt(18.0), baseLon, accM = 30.0))
        // Degraded 73 m fix 44 m away must be rejected (cannot degrade anchor to 73 m).
        assertNull(f.accept(121.0, latAt(-26.0), baseLon, accM = 73.0))
        // Cold-start 8 m spike 53 m away from the initial fix within 24 s must NOT trigger coarse-anchor snap or accept!
        assertNull(f.accept(124.0, latAt(71.0), baseLon, accM = 8.0))
        // Crisp 2 m fix right at true house (18 m from initial 30 m fix, 28 s later -> 0.6 m/s) DOES snap cleanly!
        val snapped = f.accept(128.0, baseLat, baseLon, accM = 2.0)
        assertNotNull(snapped)
        assertEquals(baseLat, snapped!!.loc.lat, 1e-7)
    }
}
