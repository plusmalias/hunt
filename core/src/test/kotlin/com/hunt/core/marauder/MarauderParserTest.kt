package com.hunt.core.marauder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parses the sanitized serial capture fixtures in core/src/test/resources/marauder/ (Marauder v1.10.2 on hardware "v6.1"). */
class MarauderParserTest {

    private fun parseFixture(name: String): List<MarauderEvent> {
        val text = javaClass.classLoader.getResourceAsStream("marauder/$name")!!.bufferedReader().readText()
        val p = MarauderParser()
        p.mode = name.substringBefore('.').replace('_', ' ')
        val out = ArrayList<MarauderEvent>()
        for (line in text.split("\n")) out += p.parse(line)
        out += p.flush()
        return out
    }

    @Test fun apBeaconLine() {
        val e = MarauderParser().parse("-83 Ch: 6 BSSID: 02:00:00:00:01:01 ESSID: ExampleISP-01 ")
        assertEquals(listOf(MarauderEvent.Ap(-83, 6, "02:00:00:00:01:01", "ExampleISP-01")), e)
    }

    @Test fun mergedBeaconLineStillParses() {
        // Fast scanall merges the previous print onto the beacon line; we must still recover the AP, or Hunt's
        // AP list falls short of the board's and spoof/deauth indexes drift. Sample merged lines:
        assertEquals(MarauderEvent.Ap(-91, 9, "02:00:00:00:01:04", "LabModem-01"),
            MarauderParser().parse("Be-91 Ch: 9 BSSID: 02:00:00:00:01:04 ESSID: LabModem-01").single())
        assertEquals(MarauderEvent.Ap(-48, 12, "02:00:00:00:01:03", "LabRouter1"),
            MarauderParser().parse("-66 C-48 Ch: 12 BSSID: 02:00:00:00:01:03 ESSID Len: 8 ESSID: LabRouter1 ").single())
        assertEquals(MarauderEvent.Ap(-76, 13, "02:00:00:00:01:03", "LabRouter1"),
            MarauderParser().parse("Failed to set AP MAC: x | 0x-76 Ch: 13 BSSID: 02:00:00:00:01:03 ESSID: LabRouter1").single())
    }

    @Test fun evilPortalCredentialCapture() {
        assertEquals(MarauderEvent.Credential("bob@example.com", "hunter2"),
            MarauderParser().parse("u: bob@example.com p: hunter2").single())
        // empty submit shouldn't crash
        assertEquals(MarauderEvent.Credential("", ""), MarauderParser().parse("u:  p: ").single())
    }

    @Test fun hiddenNetworkEssidEqualsBssid() {
        // scanall prints the BSSID as the ESSID for a hidden network → we treat it as "".
        val e = MarauderParser().parse("-82 Ch: 6 BSSID: 02:00:00:00:01:02 ESSID:  02:00:00:00:01:02 ")
        assertEquals(MarauderEvent.Ap(-82, 6, "02:00:00:00:01:02", ""), e.single())
    }

    @Test fun sniffbeaconEssidLenForm() {
        val e = MarauderParser().parse("-91 Ch: 1 BSSID: 02:00:00:00:01:05 ESSID Len: 8 ESSID: smartac01 ")
        assertEquals(MarauderEvent.Ap(-91, 1, "02:00:00:00:01:05", "smartac01"), e.single())
    }

    @Test fun deauthFrame() {
        val e = MarauderParser().parse("-40 Ch: 6 BSSID: aa:bb:cc:dd:ee:ff -> 11:22:33:44:55:66")
        assertEquals(MarauderEvent.Deauth(-40, 6, "aa:bb:cc:dd:ee:ff", "11:22:33:44:55:66"), e.single())
    }

    @Test fun probeRequestWildcard() {
        val e = MarauderParser().parse("-66 Ch: 12 Client: 02:00:00:00:02:01 Requesting: ")
        assertEquals(MarauderEvent.Probe(-66, 12, "02:00:00:00:02:01", ""), e.single())
    }

    @Test fun bleDeviceByMacAndByName() {
        assertEquals(MarauderEvent.Ble(-75, "02:00:00:00:03:01", null),
            MarauderParser().parse("-75 Device: 02:00:00:00:03:01").single())
        assertEquals(MarauderEvent.Ble(-60, null, "Alex's Watch"),
            MarauderParser().parse("-60 Device: Alex's Watch").single())
    }

    @Test fun flipperTwoLineRecord() {
        val p = MarauderParser(); p.mode = "sniffbt -t flipper"
        assertTrue(p.parse("-55 MAC: aa:bb:cc:dd:ee:ff").isEmpty())      // waits for the Name: line
        assertEquals(MarauderEvent.Flipper(-55, "aa:bb:cc:dd:ee:ff", "Flipper xyz"),
            p.parse("Name: Flipper xyz").single())
    }

    @Test fun airtagTwoLineRecord() {
        val p = MarauderParser(); p.mode = "sniffbt -t airtag"
        assertTrue(p.parse("-70 MAC: 11:22:33:44:55:66").isEmpty())
        assertEquals(MarauderEvent.AirTag(-70, "11:22:33:44:55:66", 25),
            p.parse("Payload Len: 25").single())
    }

    @Test fun pineapAndMultiSsidFromSourceFormats() {
        // Exact Serial.print formats from WiFiScan.cpp (can't be produced at home).
        assertEquals(MarauderEvent.PineAp("aa:bb:cc:dd:ee:ff", 6, -50, "SUSP_OUI", "FreeWiFi"),
            MarauderParser().parse("MAC: AA:BB:CC:DD:EE:FF CH: 6 RSSI: -50 DET: SUSP_OUI SSID: FreeWiFi").single())
        assertEquals(MarauderEvent.MultiSsid("aa:bb:cc:dd:ee:ff", 1, -40, 7, "Starbucks"),
            MarauderParser().parse("MAC: AA:BB:CC:DD:EE:FF CH: 1 RSSI: -40 SSIDs: 7 SSID: Starbucks").single())
    }

    @Test fun stationLinesBothDirections() {
        assertEquals(MarauderEvent.Station("02:00:00:00:02:01", "02:00:00:00:01:03"),
            MarauderParser().parse("1: sta: 02:00:00:00:02:01 -> ap: 02:00:00:00:01:03").single())
        assertEquals(MarauderEvent.Station("02:00:00:00:02:02", "02:00:00:00:01:03"),
            MarauderParser().parse("5: ap: 02:00:00:00:01:03 -> sta: 02:00:00:00:02:02").single())
    }

    @Test fun readyAndBootBanners() {
        assertEquals(MarauderEvent.Ready, MarauderParser().parse("CLI Ready").single())
        assertEquals(MarauderEvent.Booted, MarauderParser().parse("ets Jul 29 2019 12:21:46").single())
        assertEquals(MarauderEvent.Booted, MarauderParser().parse("rst:0x1 (POWERON_RESET),boot:0x13").single())
    }

    @Test fun infoReplyParsed() {
        val lines = ("Firmware: Marauder\nVersion: v1.10.2\nHardware: Marauder v6.1\n" +
            "ESP-IDF: v5.5.1\nStation MAC: 02:00:00:00:00:E1").split("\n")
        val p = MarauderParser()
        val info = lines.flatMap { p.parse(it) }.filterIsInstance<MarauderEvent.Info>().last()
        assertEquals("Marauder", info.firmware); assertEquals("v1.10.2", info.version)
        assertEquals("Marauder v6.1", info.hardware); assertEquals("02:00:00:00:00:e1", info.staMac)
    }

    // ---- whole sample captures ----

    @Test fun realScanallHasApsStationsAndWps() {
        val e = parseFixture("scanall.txt")
        val aps = e.filterIsInstance<MarauderEvent.Ap>()
        assertTrue("found APs", aps.any { it.ssid == "ExampleISP-01" } && aps.any { it.ssid == "LabRouter1" })
        assertTrue("hidden network kept as blank ssid", aps.any { it.bssid == "02:00:00:00:01:02" && it.ssid == "" })
        assertTrue("stations linked to the AP", e.filterIsInstance<MarauderEvent.Station>().any { it.ap == "02:00:00:00:01:03" })
        assertTrue("WPS reported", e.filterIsInstance<MarauderEvent.Wps>().any { it.ssid == "LabRouter1" })
    }

    @Test fun realSniffbeaconManyAps() {
        val aps = parseFixture("sniffbeacon.txt").filterIsInstance<MarauderEvent.Ap>()
        assertTrue("dozens of beacons", aps.size > 20)
        assertTrue("channels are sane", aps.all { it.channel in 1..14 })
        assertTrue("rssi are sane", aps.all { it.rssi in -100..0 })
    }

    @Test fun realSniffprobeClients() {
        val probes = parseFixture("sniffprobe.txt").filterIsInstance<MarauderEvent.Probe>()
        assertTrue("probe requests seen", probes.size > 5)
        assertTrue(probes.all { it.client.matches(Regex("[0-9a-f:]{17}")) })
    }

    @Test fun realSniffbtDevices() {
        val ble = parseFixture("sniffbt.txt").filterIsInstance<MarauderEvent.Ble>()
        assertTrue("BLE devices seen", ble.isNotEmpty())
    }

    @Test fun noMisparseAsText() {
        // Nothing in a clean AP/probe/BLE capture should fall through to Text (besides echoes/status).
        val e = parseFixture("scanall.txt")
        val stray = e.filterIsInstance<MarauderEvent.Text>().filter {
            it.line.contains("BSSID") || it.line.contains("Device:") || it.line.startsWith("-") && it.line.contains("Ch:")
        }
        assertEquals("structured lines must parse, not fall to Text: $stray", emptyList<MarauderEvent.Text>(), stray)
    }
}
