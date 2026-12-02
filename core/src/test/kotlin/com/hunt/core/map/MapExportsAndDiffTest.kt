package com.hunt.core.map

import com.hunt.core.engine.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapExportsAndDiffTest {

    private val items = listOf(
        MapItem(Layer.WIFI, "AA:BB:CC:00:00:01", "HomeRouter", "ap", "TP-Link", "ch6 2437 MHz", -58, -33.8688, 151.2093, 1000.0, 2000.0, 5),
        MapItem(Layer.BLE, "00:25:DF:11:22:33", "Axon Body 4", "police", "Axon", "service 0xFC81", -64, -33.8690, 151.2095, 1900.0, 2000.0, 3, group = "Police gear"),
        MapItem(Layer.CELL, "4G LTE|50501|100|200", "Telstra 4G", "4G LTE", "Telstra", "TAC 100", -82, -33.8685, 151.2090, 1000.0, 1500.0, 4),
    )

    private val events = listOf(
        MapEvent(1950.0, "police_ble", "LOUD", "Police equipment nearby", 2440.0, -64.0, -33.8690, 151.2095, "Axon Body 4", "Police gear", "very likely", "00:25:DF:11:22:33"),
    )

    private val tracks = listOf(
        listOf(Location(-33.8688, 151.2093, 5.0), Location(-33.8690, 151.2095, 5.0)),
    )

    @Test
    fun exportsValidWigleCsvGeoJsonAndKml() {
        val csv = MapExports.toWigleCsv(items)
        val lines = csv.trim().lines()
        assertTrue(lines[0].startsWith("WigleWifi-1.4,"))
        assertTrue(lines[1].startsWith("MAC,SSID,AuthMode,FirstSeen,Channel,RSSI"))
        assertEquals(5, lines.size) // 2 header lines + 3 items
        assertTrue(csv.contains(",6,-58,"))
        assertTrue(csv.contains(",WIFI"))
        assertTrue(csv.contains(",BLE"))
        assertTrue(csv.contains(",LTE"))

        val geo = MapExports.toGeoJson(items, events, tracks)
        assertTrue(geo.contains("\"FeatureCollection\""))
        assertTrue(geo.contains("\"feature_type\":\"capture\""))
        assertTrue(geo.contains("\"feature_type\":\"event\""))
        assertTrue(geo.contains("\"feature_type\":\"track\""))
        assertTrue(geo.contains("151.209300,-33.868800")) // GeoJSON is lon,lat

        val kml = MapExports.toKml(items, events, tracks)
        assertTrue(kml.contains("<kml xmlns=\"http://www.opengis.net/kml/2.2\">"))
        assertTrue(kml.contains("<Folder><name>Police gear</name>"))
        assertTrue(kml.contains("<Folder><name>Alerts &amp; Events</name>"))
        assertTrue(kml.contains("<Folder><name>Walk Track</name>"))
    }

    @Test
    fun walkDiffIdentifiesNewPersistentAndRemovedDevices() {
        // Split at t = 1800:
        // - HomeRouter (first 1000, last 2000) -> persistent
        // - Axon Body 4 (first 1900, last 2000) -> added (and new threat!)
        // - Telstra 4G (first 1000, last 1500) -> removed
        val diff = WalkDiff.since(items, splitEpochS = 1800.0)
        assertEquals(1, diff.added.size)
        assertEquals("Axon Body 4", diff.added[0].label)
        assertEquals(1, diff.newThreats.size)
        assertEquals(1, diff.persistent.size)
        assertEquals("HomeRouter", diff.persistent[0].label)
        assertEquals(1, diff.removed.size)
        assertEquals("Telstra 4G", diff.removed[0].label)
        assertEquals("1 new (1 threats) · 1 persistent · 1 gone", diff.summary())
    }
}
