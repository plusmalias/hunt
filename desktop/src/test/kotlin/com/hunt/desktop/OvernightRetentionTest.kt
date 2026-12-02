package com.hunt.desktop

import com.hunt.core.adsb.Aircraft
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.ble.BlePacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OvernightRetentionTest {

    @Test
    fun stationaryBleWithoutHomeGpsAndOldOvernightAircraftAreRetainedInReport() {
        val tmp = Files.createTempDirectory("hunt-retention-test-").toFile()
        try {
            val ctrl = OvernightController(tmp)
            val cfg = ScanConfig(homeLat = null, homeLon = null) // stationary overnight without GPS
            val sessDir = File(tmp, "sessions/test-run").apply { mkdirs() }
            val rec = OvernightRecorder(sessDir, cfg, startedAtSec = 1_795_520_000.0)

            // 1. Ingest stationary BLE advert with NO Home Lat/Lon -> must still appear in liveItems & OvernightReport!
            val adv = byteArrayOf(0x02, 0x01, 0x06, 0x07, 0x09, 'H'.code.toByte(), 'u'.code.toByte(), 'n'.code.toByte(), 't'.code.toByte(), 'B'.code.toByte(), 'L'.code.toByte())
            val pkt = BlePacket(channel = 37, pduType = 0, randomAddress = true, address = "AA:BB:CC:11:22:33", advData = adv, levelDbfs = -25.0)
            ctrl.ingestBlePacketForTest(pkt, cfg, rec)

            assertTrue("Expected stationary BLE device in liveItems() even without Home Lat/Lon", ctrl.liveItems().any { it.id == "AA:BB:CC:11:22:33" })

            // 2. Record an aircraft 6 hours ago -> must STILL appear in liveAircraft() and report (never expire after 180 s!)
            val sixHoursAgo = System.currentTimeMillis() / 1000.0 - 6 * 3600.0
            val ac = Aircraft(
                icao = "7C0001", callsign = "TST101", country = "Australia", role = AircraftRole.COMMERCIAL,
                lat = -33.87, lon = 151.21, altitudeFt = 15250, speedKt = 325, headingDeg = 166.0,
                levelDbfs = -18.0, messages = 23, firstSeen = sixHoursAgo, lastSeen = sixHoursAgo + 60.0,
            )
            ctrl.recordAircraftForTest(sixHoursAgo, ac, rec)

            val allAc = ctrl.liveAircraft(System.currentTimeMillis() / 1000.0)
            assertTrue("Expected overnight aircraft 7C0001 retained 6h later", allAc.any { it.icao == "7C0001" && it.callsign == "TST101" })

            val report = ctrl.buildLiveReport(System.currentTimeMillis() / 1000.0)
            assertTrue("Report should count stationary BLE + aircraft, got ${report.uniqueDevices}", report.uniqueDevices >= 2)
            assertEquals(1, report.uniqueAircraft)

            // 3. Config persistence across restarts
            ctrl.saveConfig(ScanConfig(homeLat = -33.8688, homeLon = 151.2093, lnaDb = 24, vgaDb = 28))
            val ctrl2 = OvernightController(tmp)
            assertEquals(-33.8688, ctrl2.config.homeLat!!, 1e-4)
            assertEquals(151.2093, ctrl2.config.homeLon!!, 1e-4)
            assertEquals(24, ctrl2.config.lnaDb)
            rec.close()
        } finally {
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }
}
