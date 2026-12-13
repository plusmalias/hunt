package com.hunt.core.map

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WalkDiffAndClassicImportTest {

    @Test fun importsBluetoothClassicBtcRowsIntoCaptureMap() {
        val track = listOf(
            MapAgg.Fix(1000.0, -27.4700, 153.0200, 6.0),
            MapAgg.Fix(1010.0, -27.4701, 153.0201, 6.0),
        )
        val radios = listOf(
            MapAgg.Radio(1005.0, "btc", "AA:BB:CC:83:48:03", "notice", -64, "Handset SPP Device"),
            MapAgg.Radio(1006.0, "ble", "DD:EE:FF:77:f3:de", "tracker", -58, "AirTag"),
        )
        val items = LinkedHashMap<String, MapItem>()
        val placed = MapAgg.importSession(items, track, radios)
        assertEquals(2, placed)
        val classicItem = items[MapAgg.key(Layer.BLE, "AA:BB:CC:83:48:03")]
        assertTrue(classicItem != null, "Classic BT ('btc') sighting must not be dropped during session import")
        assertEquals("Handset SPP Device", classicItem.label)
        assertEquals(-64, classicItem.bestRssi)
    }

    @Test fun formatsWalkDiffMarkdownReportWithNewThreatsAndEveryday() {
        val base = listOf(
            MapItem(Layer.WIFI, "11:22:33:79:96:be", "HomeRouter", "ap", "Netgear", "", -55, -27.47, 153.02, 100.0, 200.0, 5),
        )
        val curr = listOf(
            MapItem(Layer.WIFI, "11:22:33:79:96:be", "HomeRouter", "ap", "Netgear", "", -54, -27.47, 153.02, 100.0, 500.0, 8),
            MapItem(Layer.BLE, "AA:00:00:62:a2:74", "Separated Tracker", "tracker", "Apple", "", -61, -27.47, 153.02, 450.0, 500.0, 3, group = "Trackers"),
            MapItem(Layer.WIFI, "22:33:44:04:7f:69", "VisitorHotspot", "hotspot", "Apple", "", -68, -27.47, 153.02, 460.0, 500.0, 2),
        )
        val diff = WalkDiff.compare(base, curr)
        val md = diff.toMarkdown("This walk")
        assertTrue(md.contains("# Hunt Walk Diff — This walk"))
        assertTrue(md.contains("Separated Tracker"))
        assertTrue(md.contains("VisitorHotspot"))
        assertTrue(md.contains("1 persistent"))
    }
}
