package com.hunt.desktop

import com.hunt.core.ble.BlePacket
import com.hunt.core.detect.Finding
import com.hunt.core.detect.Tier
import com.hunt.core.map.MapEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class LiveCaptureDedupTest {

    @Test
    fun coalescesRotatingGenericRpasWithinRssiBandButNeverMergesDistinctBandsThreatsOrPublicMacs() {
        val dedup = LiveBleDeduplicator()

        // 10 rotating Samsung Galaxy random MACs at -60..-61 dBm (synthetic RPA capture scenario)
        val samsungMacs = listOf(
            "42:00:00:00:01:01", "46:00:00:00:01:02", "4A:00:00:00:01:03", "52:00:00:00:01:04", "56:00:00:00:01:05",
            "5A:00:00:00:01:06", "5E:00:00:00:01:07", "62:00:00:00:01:08", "76:00:00:00:01:09", "7E:00:00:00:01:0A",
        )
        var lastSam: ResolvedBleIdentity? = null
        samsungMacs.forEachIndexed { i, mac ->
            lastSam = dedup.resolve(
                rawAddr = mac,
                randomAddress = true,
                rssi = -60 - (i % 2),
                rawName = null,
                rawLabel = "Samsung Galaxy device",
                rawKind = "other",
                rawGroup = "Phones & tablets",
                rawVendor = "Samsung",
                rawDetail = "Samsung 0x0075 frame type 01 00",
                advIdsFingerprint = "c:0075",
                advSummary = "c:0075 HackRF ch39",
                specific = true,
            )
        }
        assertEquals(samsungMacs.first(), lastSam!!.canonicalAddr)
        assertEquals(10, lastSam!!.mergedMacCount)
        assertTrue(lastSam!!.detail.contains("10 rotating random MACs merged"))

        // Desk iPhone (-35 dBm) vs neighbour iPhone (-68 dBm) MUST stay 2 separate rows (> 10 dB apart)
        val deskPhone = dedup.resolve(
            rawAddr = "42:00:00:00:02:01", randomAddress = true, rssi = -35, rawName = null,
            rawLabel = "Apple iPhone / iPad / Mac", rawKind = "other", rawGroup = "Phones & tablets",
            rawVendor = "Apple", rawDetail = "Apple Continuity nearby info · idle",
            advIdsFingerprint = "c:004C", advSummary = "c:004C HackRF ch37", specific = true,
        )
        val neighbourPhone = dedup.resolve(
            rawAddr = "62:00:00:00:02:02", randomAddress = true, rssi = -68, rawName = null,
            rawLabel = "Apple iPhone / iPad / Mac", rawKind = "other", rawGroup = "Phones & tablets",
            rawVendor = "Apple", rawDetail = "Apple Continuity nearby info · locked",
            advIdsFingerprint = "c:004C", advSummary = "c:004C HackRF ch38", specific = true,
        )
        assertNotEquals("Devices > 10 dB apart must NOT be merged", deskPhone.canonicalAddr, neighbourPhone.canonicalAddr)

        // Two separated AirTags (threats!) MUST NEVER be merged even at identical RSSI
        val tag1 = dedup.resolve(
            rawAddr = "DA:11:22:33:44:55", randomAddress = true, rssi = -62, rawName = null,
            rawLabel = "AirTag (away from its owner)", rawKind = "tracker", rawGroup = "Trackers",
            rawVendor = "Apple", rawDetail = "Separated Find My beacon",
            advIdsFingerprint = "c:004C", advSummary = "c:004C HackRF ch37", specific = true,
        )
        val tag2 = dedup.resolve(
            rawAddr = "DB:66:77:88:99:AA", randomAddress = true, rssi = -62, rawName = null,
            rawLabel = "AirTag (away from its owner)", rawKind = "tracker", rawGroup = "Trackers",
            rawVendor = "Apple", rawDetail = "Separated Find My beacon",
            advIdsFingerprint = "c:004C", advSummary = "c:004C HackRF ch37", specific = true,
        )
        assertNotEquals("Threats/trackers must NEVER be coalesced", tag1.canonicalAddr, tag2.canonicalAddr)

        // Two public IEEE OUI MACs (randomAddress = false) MUST NEVER be merged
        val pub1 = dedup.resolve(
            rawAddr = "00:1A:7D:11:22:33", randomAddress = false, rssi = -60, rawName = null,
            rawLabel = "Samsung Galaxy device", rawKind = "other", rawGroup = "Phones & tablets",
            rawVendor = "Samsung", rawDetail = "Samsung 0x0075 frame type 01 00",
            advIdsFingerprint = "c:0075", advSummary = "c:0075 HackRF ch39", specific = true,
        )
        val pub2 = dedup.resolve(
            rawAddr = "00:1A:7D:44:55:66", randomAddress = false, rssi = -60, rawName = null,
            rawLabel = "Samsung Galaxy device", rawKind = "other", rawGroup = "Phones & tablets",
            rawVendor = "Samsung", rawDetail = "Samsung 0x0075 frame type 01 00",
            advIdsFingerprint = "c:0075", advSummary = "c:0075 HackRF ch39", specific = true,
        )
        assertNotEquals("Public IEEE MACs must NEVER be coalesced", pub1.canonicalAddr, pub2.canonicalAddr)

        // Galaxy Watch5 scenario: two rotating RPAs advertising the exact same name stay ONE row,
        // while a different named device stays separate!
        val w1 = dedup.resolve(
            rawAddr = "4A:00:00:00:03:01", randomAddress = true, rssi = -68, rawName = "Galaxy Watch5 (ABCD)",
            rawLabel = "Galaxy Watch5 (ABCD) · Samsung Galaxy Watch", rawKind = "other", rawGroup = "Watches & fitness",
            rawVendor = "Samsung", rawDetail = "Brand catalog: galaxy watch",
            advIdsFingerprint = "c:0075", advSummary = "c:0075 HackRF ch37", specific = true,
        )
        val w2 = dedup.resolve(
            rawAddr = "62:00:00:00:03:02", randomAddress = true, rssi = -69, rawName = "Galaxy Watch5 (ABCD)",
            rawLabel = "Galaxy Watch5 (ABCD) · Samsung Galaxy Watch", rawKind = "other", rawGroup = "Watches & fitness",
            rawVendor = "Samsung", rawDetail = "Brand catalog: galaxy watch",
            advIdsFingerprint = "c:0075", advSummary = "c:0075 HackRF ch38", specific = true,
        )
        val otherNamed = dedup.resolve(
            rawAddr = "6E:00:00:00:03:03", randomAddress = true, rssi = -68, rawName = "LAB_DEV_12",
            rawLabel = "LAB_DEV_12", rawKind = "other", rawGroup = "Other named devices",
            rawVendor = null, rawDetail = "",
            advIdsFingerprint = "", advSummary = "HackRF ch37", specific = true,
        )
        assertEquals("Same-named rotating watch RPAs must stay merged as 1 row", w1.canonicalAddr, w2.canonicalAddr)
        assertNotEquals("Different named devices must NEVER merge", w1.canonicalAddr, otherNamed.canonicalAddr)

        // Benign kind="apple" (Find My Near-its-owner rotating random MACs) MUST coalesce across -35..-47 dBm!
        val ap1 = dedup.resolve(
            rawAddr = "F2:00:00:00:04:01", randomAddress = true, rssi = -35, rawName = null,
            rawLabel = "Apple device", rawKind = "apple", rawGroup = "Phones & tablets",
            rawVendor = "Apple", rawDetail = "Near its owner · Battery full",
            advIdsFingerprint = "c:004C", advSummary = "c:004C HackRF ch37", specific = true,
        )
        val ap2 = dedup.resolve(
            rawAddr = "E2:00:00:00:04:02", randomAddress = true, rssi = -46, rawName = null,
            rawLabel = "Apple device", rawKind = "apple", rawGroup = "Phones & tablets",
            rawVendor = "Apple", rawDetail = "Near its owner · Battery medium",
            advIdsFingerprint = "c:004C", advSummary = "c:004C HackRF ch38", specific = true,
        )
        assertEquals("Rotating kind=apple Near-its-owner RPAs within 14 dB must merge", ap1.canonicalAddr, ap2.canonicalAddr)
        assertEquals(2, ap2.mergedMacCount)
    }

    @Test
    fun reviewStorePromotesSavedAircraftIntoItemsAndFlagsOvernightSleepGaps() {
        val tmp = Files.createTempDirectory("hunt-review-sleep-").toFile()
        try {
            val sd = java.io.File(tmp, "sessions/20261125-220000").apply { mkdirs() }
            java.io.File(sd, "track.csv").writeText("t,lat,lon,acc_m\n1700000000.0,-33.8688,151.2093,10\n")
            // 10 radio rows with two 30-minute macOS Clamshell Sleep gaps inside a 2-hour window
            val radios = StringBuilder("t,source,id,kind,rssi,label\n")
            val times = listOf(0, 60, 120, 180, 2100, 2160, 2220, 4200, 4260, 4320)
            for (dt in times) {
                radios.append("${1700000000.0 + dt},ble,42:00:00:00:02:01,other,-45,\"Apple iPhone / iPad / Mac\"\n")
            }
            java.io.File(sd, "radios.csv").writeText(radios.toString())
            java.io.File(sd, "aircraft.jsonl").writeText(
                """{"t":1700000100.0,"icao":"7CAE61","callsign":"JTE378","country":"Australia","role":"COMMERCIAL","role_label":"Commercial","lat":-33.85,"lon":151.22,"alt_ft":16000,"speed_kt":330,"heading_deg":168.0,"vrate_fpm":0,"squawk":"4437","emergency":"NONE","circling":false,"level_dbfs":-20.0,"messages":25}""" + "\n"
            )

            val store = CaptureReviewStore(tmp)
            val ds = store.loadDirectory(sd)
            assertEquals(1, ds.aircraft.size)
            assertTrue("Saved aircraft from aircraft.jsonl must be promoted into Devices items", ds.items.any { it.layer == com.hunt.core.map.Layer.AIRCRAFT && it.id == "7CAE61" })
            assertEquals("Expected 2 detected sleep gaps (> 8 min)", 2, ds.report.sleepGaps)
            assertTrue("Sleep missed seconds should be >= 3500 s", ds.report.sleepMissedSec >= 3500.0)
            assertTrue("Sleep warning must be populated", ds.report.sleepWarning?.contains("Computer slept 2×") == true)
            assertTrue("Markdown briefing must include Capture Gap Warning", ds.report.toMarkdown().contains("Capture Gap Warning"))
        } finally {
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }

    @Test
    fun preservesLearnedBleNameAndSpecificLabelAcrossBarePacketsAndSplitsPromotedRpa() {
        val tmp = Files.createTempDirectory("hunt-dedup-ble-").toFile()
        try {
            val ctrl = OvernightController(tmp, explicitHackRfBin = "/nonexistent")
            val cfg = ScanConfig(homeLat = -33.8688, homeLon = 151.2093)
            val rec = OvernightRecorder(OvernightRecorder.newSessionDir(tmp), cfg)
            try {
                // Packet 1: named BLE device "LAB_DEV_12" (Complete Local Name AD type 0x09)
                val nameBytes = "LAB_DEV_12".toByteArray()
                val namedAdv = byteArrayOf((nameBytes.size + 1).toByte(), 0x09) + nameBytes
                ctrl.ingestBlePacketForTest(
                    BlePacket(37, 4, true, "72:00:00:00:05:01", namedAdv, -19.0),
                    cfg, rec,
                )
                assertEquals("LAB_DEV_12", ctrl.liveItems().first().label)

                // Packet 2: bare ADV_IND with only flags (no name, no manufacturer data) on same MAC
                val bareAdv = byteArrayOf(0x02, 0x01, 0x06)
                ctrl.ingestBlePacketForTest(
                    BlePacket(39, 0, true, "72:00:00:00:05:01", bareAdv, -19.0),
                    cfg, rec,
                )
                // Label MUST stay "LAB_DEV_12" and never regress to "BLE device (no payload)" / "Unknown BLE device"
                assertEquals(1, ctrl.liveItems().size)
                assertEquals("LAB_DEV_12", ctrl.liveItems().first().label)
                assertEquals(2, ctrl.liveItems().first().n)
            } finally {
                rec.close(System.currentTimeMillis() / 1000.0, 0, 0, 2)
            }
        } finally {
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }

    @Test
    fun deduplicatesJitteredCellCarriersInLiveEventsAndOvernightReportHighlights() {
        val tmp = Files.createTempDirectory("hunt-dedup-ev-").toFile()
        try {
            val ctrl = OvernightController(tmp, explicitHackRfBin = "/nonexistent")
            val f1 = Finding("c1", "cell_new", "New cell carrier 2658 MHz (B7 2600)", "", Tier.QUIET, 0.5, 2658.0, -31.0, 1000.0)
            val f2 = Finding("c2", "cell_new", "New cell carrier 2662 MHz (B7 2600)", "", Tier.QUIET, 0.5, 2662.0, -33.0, 1060.0)
            val f3 = Finding("c3", "cell_new", "New cell carrier 1815 MHz (B3 1800)", "", Tier.QUIET, 0.5, 1815.0, -32.0, 1070.0)
            val loud1 = Finding("d1", "drone_link", "DJI OcuSync link", "", Tier.LOUD, 0.9, 2440.0, -24.0, 1000.0, deviceId = "FP:DRONE")
            val loud2 = Finding("d1", "drone_link", "DJI OcuSync link", "", Tier.LOUD, 0.9, 2440.0, -24.0, 1045.0, deviceId = "FP:DRONE")

            assertFalse(ctrl.isDuplicateLiveEvent(1000.0, f1))
            assertTrue("2662 MHz within 15 MHz bucket of 2658 MHz within 15 min must dedup", ctrl.isDuplicateLiveEvent(1060.0, f2))
            assertFalse("1815 MHz is a distinct cellular band and must NOT dedup", ctrl.isDuplicateLiveEvent(1070.0, f3))
            assertFalse(ctrl.isDuplicateLiveEvent(1000.0, loud1))
            assertFalse("LOUD threats after 30 s must still log", ctrl.isDuplicateLiveEvent(1045.0, loud2))

            // OvernightReport also collapses historical jittered 2658/2660/2662 MHz cell_new events into 1 highlight row
            val report = OvernightReport.build(
                sessionName = "test-night",
                events = listOf(
                    MapEvent(1000.0, "cell_new", "QUIET", "New cell carrier 2658 MHz (B7 2600)", 2658.0, -31.0, 0.0, 0.0, "", "", "", "LTE/5G Downlink [EARFCN 3130]"),
                    MapEvent(1200.0, "cell_new", "QUIET", "New cell carrier 2660 MHz (B7 2600)", 2660.0, -30.0, 0.0, 0.0, "", "", "", "LTE/5G Downlink [EARFCN 3150]"),
                    MapEvent(1400.0, "cell_new", "QUIET", "New cell carrier 2662 MHz (B7 2600)", 2662.0, -32.0, 0.0, 0.0, "", "", "", "LTE/5G Downlink [EARFCN 3170]"),
                    MapEvent(1500.0, "cell_new", "QUIET", "New cell carrier 1815 MHz (B3 1800)", 1815.0, -33.0, 0.0, 0.0, "", "", "", "LTE/5G Downlink [EARFCN 1300]"),
                ),
                items = emptyList(),
                aircraft = emptyList(),
            )
            assertEquals("B7 2658/2660/2662 + B3 1815 should yield 2 grouped highlights, not 4", 2, report.highlights.size)
            assertEquals(3, report.highlights.first().count)
        } finally {
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }
}
