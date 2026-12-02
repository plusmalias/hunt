package com.hunt.core.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapClusterTest {

    private fun item(id: String, lat: Double, lon: Double, rssi: Int = -65): MapItem =
        MapAgg.merge(null, Layer.BLE, id, "Dev $id", "other", null, "", rssi, lat, lon, 100.0, group = "Phones & tablets")

    @Test fun worldSpaceClustersAreLockedToEarthAndDeterministic() {
        // Two devices 10 m apart straddling a round lat/lon boundary (must stay ONE cluster at zoom 16, never split on grid lines)
        val a = item("A", -27.47000, 153.02000, rssi = -55)
        val b = item("B", -27.47008, 153.02006, rssi = -68)
        // A distant device 400 m away stays separate
        val c = item("C", -27.47360, 153.02000, rssi = -60)

        val r1 = MapCluster.clusterAtTier(listOf(a, b, c), zoomTier = 16)
        val r2 = MapCluster.clusterAtTier(listOf(c, b, a), zoomTier = 16) // shuffled input order

        assertEquals(1, r1.clusters.size)
        assertEquals(2, r1.clusters[0].members.size)
        assertEquals(1, r1.singles.size)
        assertEquals("C", r1.singles[0].id)

        // Exact same geographic coordinates regardless of input order (zero scatter!)
        assertEquals(r1.clusters[0].lat, r2.clusters[0].lat, 1e-12)
        assertEquals(r1.clusters[0].lon, r2.clusters[0].lon, 1e-12)
    }

    @Test fun zoomHysteresisPreventsFlickeringAcrossTierBoundary() {
        val t0 = MapCluster.resolveZoomTier(16.4, null)
        assertEquals(16, t0)
        // Crossing slightly over 17.0 (e.g. 17.10) stays locked to 16 until >= 17.18
        assertEquals(16, MapCluster.resolveZoomTier(17.10, t0))
        // Pushing cleanly past 17.20 steps to 17
        val t1 = MapCluster.resolveZoomTier(17.25, t0)
        assertEquals(17, t1)
        // Slight finger recoil back to 16.90 stays locked to 17 until <= 16.82
        assertEquals(17, MapCluster.resolveZoomTier(16.90, t1))
        assertEquals(16, MapCluster.resolveZoomTier(16.75, t1))
    }

    @Test fun highZoomUnpacksCloseDevicesIntoIndividualPoints() {
        val a = item("A", -27.47000, 153.02000, rssi = -55)
        val b = item("B", -27.47020, 153.02000, rssi = -62) // ~22 m apart
        val zoomedOut = MapCluster.clusterAtTier(listOf(a, b), zoomTier = 16)
        val zoomedIn = MapCluster.clusterAtTier(listOf(a, b), zoomTier = 19)
        assertEquals("Should cluster 22 m apart at zoom 16", 1, zoomedOut.clusters.size)
        assertTrue("Should unpack 22 m apart into individual dots at zoom 19", zoomedIn.singles.size == 2 && zoomedIn.clusters.isEmpty())
    }

    @Test fun highDensityClustersNeverOverlapAlongDenseStreet() {
        // 24 devices spaced ~18 m apart along a dense street on a 320 dpi (density=2.0) display.
        val street = (0 until 24).map { i ->
            item("D$i", -27.47000 - i * 0.00012, 153.02000 + i * 0.00012, rssi = -60 - (i % 15))
        }
        val density = 2.0
        val res = MapCluster.clusterAtTier(street, zoomTier = 16, density = density)
        val minSepLat = MapCluster.radiusDegLatForTier(16, density) * 0.90
        for (i in res.clusters.indices) {
            for (j in i + 1 until res.clusters.size) {
                val a = res.clusters[i]; val b = res.clusters[j]
                val cosLat = kotlin.math.cos(Math.toRadians((a.lat + b.lat) * 0.5))
                val dDeg = kotlin.math.hypot(a.lat - b.lat, (a.lon - b.lon) * cosLat)
                assertTrue("Clusters $i and $j overlap (distDeg=$dDeg < minSep=$minSepLat)", dDeg >= minSepLat)
            }
        }
    }

    @Test fun resolveTapListsClusterAndOverlappingCapturesWithoutZooming() {
        val threat = MapAgg.merge(null, Layer.BLE, "T1", "AirTag (away)", "tracker", "Apple", "", -62, -27.4700, 153.0200, 100.0, group = "Trackers")
        val a = item("A", -27.4700, 153.0200, rssi = -58)
        val b = item("B", -27.4701, 153.0201, rssi = -72)
        val c = item("C", -27.4710, 153.0210, rssi = -64)
        val d = item("D", -27.4710, 153.0210, rssi = -68)
        val alone = item("E", -27.4750, 153.0250, rssi = -60)

        val threats = listOf(MapCluster.ScreenPoint(100f, 100f, threat))
        val singles = listOf(
            MapCluster.ScreenPoint(300f, 300f, c),
            MapCluster.ScreenPoint(312f, 306f, d),
            MapCluster.ScreenPoint(500f, 500f, alone),
        )
        val clusters = listOf(MapCluster.ScreenCluster(108f, 104f, 24f, listOf(a, b)))

        // 1. Tapping a cluster overlapped by a threat returns ALL of them deduped, threat first then strongest RSSI.
        val hitCluster = MapCluster.resolveTap(105f, 102f, reachPx = 44f, threats = threats, singles = singles, clusters = clusters)
        assertEquals(listOf("T1", "A", "B"), hitCluster.map { it.id })

        // 2. Tapping two closely-spaced singles returns both so the UI lists them instead of guessing one.
        val hitPair = MapCluster.resolveTap(306f, 303f, reachPx = 44f, threats = threats, singles = singles, clusters = clusters)
        assertEquals(listOf("C", "D"), hitPair.map { it.id })

        // 3. Tapping one isolated single returns just that single capture.
        val hitSingle = MapCluster.resolveTap(502f, 498f, reachPx = 44f, threats = threats, singles = singles, clusters = clusters)
        assertEquals(listOf("E"), hitSingle.map { it.id })

        // 4. Tapping empty map returns empty list.
        val miss = MapCluster.resolveTap(700f, 700f, reachPx = 44f, threats = threats, singles = singles, clusters = clusters)
        assertTrue(miss.isEmpty())
    }
}
