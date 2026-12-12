package com.hunt.core.detect

import com.hunt.core.ident.AdvDecoder
import com.hunt.core.ident.AdvParser
import com.hunt.core.ident.BleFingerprinter
import com.hunt.core.ident.DeviceKind
import com.hunt.core.ident.RemoteId
import com.hunt.core.ident.RemoteIdParser
import com.hunt.core.map.Layer
import com.hunt.core.map.LocationFilter
import com.hunt.core.map.MapAgg
import com.hunt.core.map.MapItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10

/**
 * TDD tests covering the four research-driven Hunt upgrades:
 *  1. Drone Remote ID full live telemetry (ASTM F3411 0x0-0x5/0xF, French Drone ID, DJI DroneID Wi-Fi IE, merge, AdvDecoder).
 *  2. Rich BLE passive telemetry & fingerprinting (address type, calibrated TX-power distance, structural RPA fingerprint,
 *     Apple 0x07/0x0E/0x09/0x03/0x10/0x12, GATT 0x180F battery, TPMS, Govee, AltBeacon, Fast Pair battery).
 *  3. Location & RF positioning (GNSS C/N0 + used-sat multipath gating in LocationFilter, calibrated TX-power P0 prior in MapAgg).
 *  4. Modern 4G/5G cell-site simulator detection (post-2024 AU 3G LOUD, ACMA EARFCN validation, neighbor starvation,
 *     LTE Timing Advance vs RSRP anomaly, stationary TAC thrashing, PCI collision, and zero false positives on normal handovers).
 */
class AdvancedDroneBleCellLocTest {

    // =========================================================================
    // 1. DRONE REMOTE ID & LIVE TELEMETRY EXTRACTION
    // =========================================================================

    private fun astmBasicId(serial: String, idType: Int = 1, uaType: Int = 2): ByteArray {
        val m = ByteArray(25)
        m[0] = 0x02 // type 0, proto v2
        m[1] = (((idType and 0x0F) shl 4) or (uaType and 0x0F)).toByte()
        val s = serial.toByteArray(Charsets.US_ASCII)
        System.arraycopy(s, 0, m, 2, minOf(20, s.size))
        return m
    }

    private fun astmLocation(
        lat: Double,
        lon: Double,
        altGeoM: Double,
        altBaroM: Double,
        heightAglM: Double,
        speedMps: Double,
        vertSpeedMps: Double,
        headingDeg: Int,
        opStatus: Int = 2, // Airborne
        heightRefAgl: Boolean = true,
    ): ByteArray {
        val m = ByteArray(25)
        val ew = headingDeg >= 180
        val dirByte = (headingDeg - if (ew) 180 else 0).coerceIn(0, 179)
        val mult = speedMps > 255 * 0.25
        val rawSpeed = if (mult) ((speedMps - 255 * 0.25) / 0.75).toInt().coerceIn(0, 254)
            else (speedMps / 0.25).toInt().coerceIn(0, 254)
        m[0] = 0x12 // type 1, proto v2
        m[1] = (((opStatus and 0x0F) shl 4) or (if (heightRefAgl) 0x04 else 0) or (if (ew) 0x02 else 0) or (if (mult) 0x01 else 0)).toByte()
        m[2] = dirByte.toByte()
        m[3] = rawSpeed.toByte()
        m[4] = (vertSpeedMps / 0.5).toInt().coerceIn(-62, 62).toByte()
        val bb = ByteBuffer.wrap(m).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(5, (lat * 1e7).toInt())
        bb.putInt(9, (lon * 1e7).toInt())
        bb.putShort(13, ((altBaroM + 1000.0) / 0.5).toInt().toShort())
        bb.putShort(15, ((altGeoM + 1000.0) / 0.5).toInt().toShort())
        bb.putShort(17, ((heightAglM + 1000.0) / 0.5).toInt().toShort())
        m[19] = ((4 shl 4) or 10).toByte() // vert acc <10m (4), horiz acc <10m (10)
        bb.putShort(21, 12345.toShort()) // 1234.5 s past the hour
        return m
    }

    private fun astmSelfId(desc: String, descType: Int = 0): ByteArray {
        val m = ByteArray(25)
        m[0] = 0x32 // type 3
        m[1] = descType.toByte()
        val b = desc.toByteArray(Charsets.US_ASCII)
        System.arraycopy(b, 0, m, 2, minOf(23, b.size))
        return m
    }

    private fun astmSystem(
        opLat: Double,
        opLon: Double,
        opAltM: Double,
        locType: Int = 1, // Live GNSS
        areaCount: Int = 1,
        areaRadiusM: Int = 0,
        ceilingM: Double? = null,
        floorM: Double? = null,
    ): ByteArray {
        val m = ByteArray(25)
        m[0] = 0x42 // type 4
        m[1] = (locType and 0x03).toByte()
        val bb = ByteBuffer.wrap(m).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(2, (opLat * 1e7).toInt())
        bb.putInt(6, (opLon * 1e7).toInt())
        bb.putShort(10, areaCount.toShort())
        m[12] = (areaRadiusM / 10).coerceIn(0, 255).toByte()
        if (ceilingM != null) bb.putShort(13, ((ceilingM + 1000.0) / 0.5).toInt().toShort())
        if (floorM != null) bb.putShort(15, ((floorM + 1000.0) / 0.5).toInt().toShort())
        bb.putShort(18, ((opAltM + 1000.0) / 0.5).toInt().toShort())
        return m
    }

    private fun astmOperatorId(opId: String): ByteArray {
        val m = ByteArray(25)
        m[0] = 0x52 // type 5
        m[1] = 0x00 // Operator ID type
        val b = opId.toByteArray(Charsets.US_ASCII)
        System.arraycopy(b, 0, m, 2, minOf(20, b.size))
        return m
    }

    private fun astmPack(vararg msgs: ByteArray): ByteArray {
        val out = ByteArray(2 + 3 + msgs.size * 25)
        out[0] = 0x0D
        out[1] = 0x05
        out[2] = 0xF2.toByte() // Message Pack, proto v2
        out[3] = 25
        out[4] = msgs.size.toByte()
        msgs.forEachIndexed { idx, m -> System.arraycopy(m, 0, out, 5 + idx * 25, 25) }
        return out
    }

    @Test
    fun astmFullMessagePackDecodesAllLiveDroneTelemetryAndEmergencyStatus() {
        val pack = astmPack(
            astmBasicId("1581F5B234567890", idType = 1, uaType = 2),
            astmLocation(
                lat = -27.4705, lon = 153.0260, altGeoM = 120.0, altBaroM = 118.0, heightAglM = 65.0,
                speedMps = 14.5, vertSpeedMps = 2.5, headingDeg = 215, opStatus = 3, heightRefAgl = true,
            ),
            astmSelfId("Aerial Survey Sector 4", descType = 0),
            astmSystem(opLat = -27.4720, opLon = 153.0245, opAltM = 55.0, locType = 1, areaCount = 3, areaRadiusM = 150, ceilingM = 180.0, floorM = 30.0),
            astmOperatorId("AU-CASA-OP987654"),
        )
        val rid = RemoteId.parse(pack)
        assertNotNull(rid)
        val info = rid!!.info
        assertNotNull(info)
        assertEquals("1581F5B234567890", info!!.serial)
        assertEquals("Multirotor / helicopter", info.uaType)
        assertEquals("Serial (CTA-2063-A)", info.idTypeLabel)
        assertEquals("Emergency", info.opStatus)
        assertTrue(info.isEmergency)
        assertEquals(-27.4705, info.lat!!, 1e-4)
        assertEquals(153.0260, info.lon!!, 1e-4)
        assertEquals(120.0, info.altitudeM!!, 0.6)
        assertEquals(118.0, info.baroAltitudeM!!, 0.6)
        assertEquals(65.0, info.heightAglM!!, 0.6)
        assertEquals(14.5, info.speedMps!!, 0.3)
        assertEquals(2.5, info.verticalSpeedMps!!, 0.3)
        assertEquals(215.0, info.headingDeg!!, 1.0)
        assertEquals("Aerial Survey Sector 4", info.description)
        assertEquals(-27.4720, info.operatorLat!!, 1e-4)
        assertEquals(153.0245, info.operatorLon!!, 1e-4)
        assertEquals(55.0, info.operatorAltM!!, 0.6)
        assertEquals("Live GNSS", info.operatorLocType)
        assertEquals(3, info.areaCount)
        assertEquals(150, info.areaRadiusM)
        assertEquals("AU-CASA-OP987654", info.operatorId)

        // Rich formatted detail & title
        assertTrue(rid.title, rid.title.contains("DJI") && rid.title.contains("EMERGENCY"))
        assertTrue(rid.detail, rid.detail.contains("14.5 m/s") && rid.detail.contains("215°") && rid.detail.contains("AGL 65 m"))
        assertTrue(rid.detail, rid.detail.contains("AU-CASA-OP987654") && rid.detail.contains("Aerial Survey Sector 4"))
        assertTrue(rid.detail, rid.detail.contains("3 drones"))

        // Merging two rotating single BLE adverts preserves all telemetry
        val ble1 = ByteArray(27).apply { this[0] = 0x0D; this[1] = 1; System.arraycopy(astmBasicId("1581F5B234567890"), 0, this, 2, 25) }
        val ble2 = ByteArray(27).apply {
            this[0] = 0x0D; this[1] = 2
            System.arraycopy(astmLocation(-27.4705, 153.0260, 95.0, 94.0, 42.0, 8.0, -1.5, 90, opStatus = 2), 0, this, 2, 25)
        }
        val r1 = RemoteId.parse(ble1)!!
        val r2 = RemoteId.parse(ble2)!!
        val merged = r1.merge(r2)
        assertEquals("1581F5B234567890", merged.serial)
        assertEquals(-27.4705, merged.lat!!, 1e-4)
        assertEquals(8.0, merged.info!!.speedMps!!, 0.3)
        assertEquals("Airborne", merged.info!!.opStatus)

        // AdvDecoder decodes live 0xFFFA telemetry instead of a stub string
        val rawAd = ByteArray(2 + 2 + ble2.size).apply {
            this[0] = (1 + 2 + ble2.size).toByte()
            this[1] = 0x16 // Service Data 16-bit
            this[2] = 0xFA.toByte(); this[3] = 0xFF.toByte()
            System.arraycopy(ble2, 0, this, 4, ble2.size)
        }
        val lines = AdvDecoder.describe(rawAd)
        assertTrue(lines.joinToString("\n"), lines.any { it.text.contains("Airborne") && it.text.contains("8.0 m/s") && it.text.contains("AGL 42 m") })
    }

    @Test
    fun parsesFrenchDroneIdAndDjiProprietaryWifiVendorIes() {
        // 1. French Drone ID Wi-Fi IE: OUI 6A:5C:35, type 0x01, TLV stream
        val fr = ArrayList<Byte>()
        fr += listOf(0x6A.toByte(), 0x5C, 0x35, 0x01)
        fun tlv(t: Int, v: ByteArray) { fr += t.toByte(); fr += v.size.toByte(); fr.addAll(v.toList()) }
        tlv(0x01, byteArrayOf(0x01)) // version 1
        tlv(0x03, "PARROT-ANAFI-001".toByteArray(Charsets.US_ASCII))
        tlv(0x04, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt((-27.4698 * 1e5).toInt()).array())
        tlv(0x05, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt((153.0251 * 1e5).toInt()).array())
        tlv(0x06, ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(85).array()) // AMSL 85 m
        tlv(0x07, ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(40).array()) // AGL 40 m
        tlv(0x08, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt((-27.4705 * 1e5).toInt()).array())
        tlv(0x09, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt((153.0245 * 1e5).toInt()).array())
        tlv(0x0A, byteArrayOf(11)) // 11 m/s
        tlv(0x0B, ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(135).array()) // 135 deg
        val frRid = RemoteId.fromWifiIe(fr.toByteArray())
        assertNotNull("Expected French Drone ID decode", frRid)
        assertEquals("French Drone ID", frRid!!.info!!.protocol)
        assertEquals("PARROT-ANAFI-001", frRid.serial)
        assertEquals(-27.4698, frRid.lat!!, 1e-3)
        assertEquals(153.0251, frRid.lon!!, 1e-3)
        assertEquals(40.0, frRid.info!!.heightAglM!!, 0.5)
        assertEquals(11.0, frRid.info!!.speedMps!!, 0.5)
        assertEquals(135.0, frRid.info!!.headingDeg!!, 0.5)
        assertEquals(-27.4705, frRid.pilotLat!!, 1e-3)

        // 2. DJI proprietary DroneID Wi-Fi IE: OUI 26:37:12, vendor type 0x58, subcmd 0x10, ver 0x02
        val dji = ByteArray(91)
        dji[0] = 0x26; dji[1] = 0x37; dji[2] = 0x12 // DJI OUI
        dji[3] = 0x58 // type byte
        dji[4] = 0x62
        dji[5] = 0x13
        dji[6] = 0x10 // Flight Info subcommand
        dji[7] = 0x02 // version 2
        val djiBb = ByteBuffer.wrap(dji).order(ByteOrder.LITTLE_ENDIAN)
        val serial = "1581F45T22010001".toByteArray(Charsets.US_ASCII)
        System.arraycopy(serial, 0, dji, 13, serial.size) // 16-byte serial at offset 13 (payload + 7)
        fun rad1e7(deg: Double) = (deg * PI / 180.0 * 1e7).toInt()
        djiBb.putInt(29, rad1e7(153.0260)) // drone lon
        djiBb.putInt(33, rad1e7(-27.4705)) // drone lat
        djiBb.putShort(37, 110)            // altitude m
        djiBb.putShort(39, 52)             // height AGL m
        djiBb.putShort(41, 600)            // vNorth 6.0 m/s
        djiBb.putShort(43, 800)            // vEast 8.0 m/s -> total 10.0 m/s
        djiBb.putShort(45, 150)            // vUp 1.5 m/s
        djiBb.putInt(59, rad1e7(-27.4715)) // pilot/app lat
        djiBb.putInt(63, rad1e7(153.0250)) // pilot/app lon
        djiBb.putInt(67, rad1e7(153.0248)) // home lon
        djiBb.putInt(71, rad1e7(-27.4717)) // home lat
        dji[75] = 68                       // DJI Mavic 3
        val djiRid = RemoteId.fromWifiIe(dji)
        assertNotNull("Expected DJI DroneID Wi-Fi IE decode", djiRid)
        assertEquals("DJI DroneID", djiRid!!.info!!.protocol)
        assertEquals("1581F45T22010001", djiRid.serial)
        assertEquals(-27.4705, djiRid.lat!!, 1e-3)
        assertEquals(153.0260, djiRid.lon!!, 1e-3)
        assertEquals(52.0, djiRid.info!!.heightAglM!!, 0.5)
        assertEquals(10.0, djiRid.info!!.speedMps!!, 0.2)
        assertEquals(-27.4715, djiRid.pilotLat!!, 1e-3)
        assertTrue(djiRid.info!!.djiProductType.orEmpty().contains("Mavic 3", ignoreCase = true))

        // Compact/encrypted DJI 26:37:12 IE still detected as presence
        val djiShort = byteArrayOf(0x26, 0x37, 0x12, 0x10, 0x03, 0xAA.toByte(), 0xBB.toByte())
        val djiPresence = RemoteId.fromWifiIe(djiShort)
        assertNotNull(djiPresence)
        assertEquals("DJI DroneID", djiPresence!!.info!!.protocol)
    }

    // =========================================================================
    // 2. RICHER BLUETOOTH DEVICE INFORMATION & STRUCTURAL FINGERPRINTING
    // =========================================================================

    @Test
    fun classifiesBleAddressPrivacyTypesCalibratedDistanceAndStructuralFingerprint() {
        // Address types per Bluetooth Core Spec Vol 6 Part B §1.3.2
        assertTrue(AdvDecoder.classifyAddress("00:25:DF:83:48:03", txAddRandom = false).contains("Public"))
        assertTrue(AdvDecoder.classifyAddress("D4:11:22:1a:6e:49", txAddRandom = true).contains("Static Random"))
        assertTrue(AdvDecoder.classifyAddress("5A:11:22:1a:6e:49", txAddRandom = true).contains("RPA"))
        assertTrue(AdvDecoder.classifyAddress("1A:11:22:1a:6e:49", txAddRandom = true).contains("NRPA"))

        // Calibrated TX power extraction from iBeacon (tx1m = -59 dBm = 0xC5) and AD 0x0A (+4 dBm -> -37 dBm at 1 m)
        val ibeaconAdv = AdvParser.fromRawAdvBytes(
            AdvParser.hex("0201061AFF4C00021574278BDAB64445208F0C720EAF05993500010002C5"),
            "5A:11:22:1a:6e:49", -83, 0L,
        )
        assertEquals(-59, AdvDecoder.calibratedTxPower1m(ibeaconAdv))
        val distM = AdvDecoder.estimateDistanceM(rssi = -83, txPower1m = -59, pathLossN = 2.4)
        assertEquals(10.0, distM, 0.2) // 10^((-59 - (-83)) / 24) = 10^1 = 10.0 m

        // Structural RPA fingerprint stays identical across rotating MAC addresses for the same device class
        val rawApple = AdvParser.hex("02011A020A0C0CFF4C0010073E1F0A1BCC2D45")
        val fpA = AdvDecoder.structuralFingerprint(AdvParser.fromRawAdvBytes(rawApple, "4A:11:22:c0:33:99", -60, 0L))
        val fpB = AdvDecoder.structuralFingerprint(AdvParser.fromRawAdvBytes(rawApple, "6E:99:88:2D:09:FF", -72, 1000L))
        assertEquals("Rotating RPA with identical AD structure must yield identical structural fingerprint", fpA.id, fpB.id)
        assertTrue(fpA.summary.contains("004C"))
    }

    @Test
    fun decodesRichAppleTetheringNearbyFlagsAirPodsBatteryTpmsGoveeAndGattBattery() {
        // 1. Apple Continuity 0x0E Tethering Source: version/flags, battery=84% (0x54), cellType=7 (5G), signal=3 bars
        val tetherRaw = AdvParser.hex("02011A0BFF4C000E06010054000703")
        val tetherAdv = AdvParser.fromRawAdvBytes(tetherRaw, "5A:01:02:9c:a7:63", -65, 0L)
        val tetherFp = BleFingerprinter.fingerprint(tetherAdv, null)
        assertTrue(tetherFp.evidence, tetherFp.evidence.contains("84%") && tetherFp.evidence.contains("5G") && tetherFp.evidence.contains("3/4"))
        val tetherLines = AdvDecoder.describe(tetherRaw, rssi = -65)
        assertTrue(tetherLines.joinToString("\n"), tetherLines.any { it.text.contains("84%") && it.text.contains("5G") })

        // 2. Apple Continuity 0x10 Nearby Info with flags (Wi-Fi On + Watch Paired + Auth Tag)
        val nearbyRaw = AdvParser.hex("02011A020A080CFF4C00100717B40A1BCC2D45")
        val nearbyLines = AdvDecoder.describe(nearbyRaw, rssi = -68)
        assertTrue(nearbyLines.joinToString("\n"), nearbyLines.any { it.text.contains("screen on") && it.text.contains("Wi-Fi") })
        assertTrue(nearbyLines.joinToString("\n"), nearbyLines.any { it.text.contains("TX power 8 dBm") && it.text.contains("~") && it.text.contains("m") })

        // 3. Apple Continuity 0x07 AirPods Pro in AdvDecoder shows model + L/R/Case battery + charging
        val podsRaw = AdvParser.hex("1EFF4C000719010E20559835" + "00".repeat(19))
        val podsLines = AdvDecoder.describe(podsRaw)
        assertTrue(podsLines.joinToString("\n"), podsLines.any { it.text.contains("AirPods Pro") && it.text.contains("90%") && it.text.contains("case 50%") })

        // 4. Standard GATT Battery Service Data (0x180F = 73%)
        val batRaw = AdvParser.hex("02010604160F1849")
        val batLines = AdvDecoder.describe(batRaw)
        assertTrue(batLines.joinToString("\n"), batLines.any { it.text.contains("73%") })

        // 5. Govee H5075 hygrometer (0xEC88): encoded temp=24.5°C, hum=61.2%, bat=88%
        // Govee H5075 encoding: 3-byte big-endian int = temp_tenths*1000 + hum_tenths -> 245 * 1000 + 612 = 245612 = 0x03BF6C
        val goveeRaw = AdvParser.hex("02010609FF88EC0003BF6C5800")
        val goveeFp = BleFingerprinter.fingerprint(AdvParser.fromRawAdvBytes(goveeRaw, "A4:C1:38:83:48:03", -60, 0L), "GVH5075_1234")
        assertEquals(DeviceKind.SMART_HOME, goveeFp.kind)
        assertTrue(goveeFp.model.orEmpty() + " " + goveeFp.evidence, goveeFp.model.orEmpty().contains("24.5°C") && goveeFp.model.orEmpty().contains("61.2%") && goveeFp.model.orEmpty().contains("88%"))

        // 6. BLE TPMS tire sensor (0x0100, 16-byte body: 1-byte sensor pos + 5-byte addr + 4-byte LE pressure Pa + 4-byte LE temp 0.01C + 1-byte bat + 1-byte alarm)
        val tpmsBody = ByteArray(16)
        tpmsBody[0] = 0x80.toByte() // Front-Left wheel sensor
        val tbb = ByteBuffer.wrap(tpmsBody).order(ByteOrder.LITTLE_ENDIAN)
        tbb.putInt(6, 240_000) // 240.0 kPa (~34.8 PSI)
        tbb.putInt(10, 3150)   // 31.5°C
        tpmsBody[14] = 92      // 92% battery
        tpmsBody[15] = 0x00    // no leak
        val tpmsAd = ByteArray(2 + 2 + 16).apply {
            this[0] = 19; this[1] = 0xFF.toByte()
            this[2] = 0x00; this[3] = 0x01 // company 0x0100
            System.arraycopy(tpmsBody, 0, this, 4, 16)
        }
        val tpmsFp = BleFingerprinter.fingerprint(AdvParser.fromRawAdvBytes(tpmsAd, "80:EA:CA:9b:1c:05", -70, 0L), "TPMS1_102030")
        assertEquals(DeviceKind.VEHICLE, tpmsFp.kind)
        assertTrue(tpmsFp.model.orEmpty(), tpmsFp.model.orEmpty().contains("34.8 PSI") && tpmsFp.model.orEmpty().contains("31.5°C") && tpmsFp.model.orEmpty().contains("92%"))

        // 7. AltBeacon decoded with ID & calibrated 1 m RSSI
        val altRaw = AdvParser.hex("0201061BFF1801BEAC11223344556677889900AABBCCDDEEFF00112233C400")
        val altAdv = AdvParser.fromRawAdvBytes(altRaw, "C1:11:22:1a:6e:49", -72, 0L)
        assertEquals(-60, AdvDecoder.calibratedTxPower1m(altAdv)) // 0xC4 = -60 dBm
        val altLines = AdvDecoder.describe(altRaw, rssi = -72)
        assertTrue(altLines.joinToString("\n"), altLines.any { it.text.contains("AltBeacon") && it.text.contains("-60 dBm") })
    }

    // =========================================================================
    // 3. BETTER LOCATION (GNSS C/N0 MULTIPATH GATING + CALIBRATED P0 PRIOR)
    // =========================================================================

    @Test
    fun gnssCn0AndUsedSatelliteGatingBlocksIndoorMultipathButAllowsOpenSkyWalk() {
        val f = LocationFilter()
        // Establish clean open-sky anchor at (0, 0)
        val a0 = f.accept(100.0, -27.46000, 153.02000, accM = 6.0, highAccuracy = true, speedMps = 0.0, gnssUsedSats = 12, gnssMeanCn0DbHz = 34.0)
        assertNotNull(a0)

        // Indoor multipath: chipset falsely reports accM = 8.0 m and speed = null, but only 3 satellites used at 17 dB-Hz -> 22 m jump MUST be rejected!
        val jumpLat = -27.46000 + 22.0 / 111_320.0
        val indoorJump = f.accept(105.0, jumpLat, 153.02000, accM = 8.0, highAccuracy = true, speedMps = null, gnssUsedSats = 3, gnssMeanCn0DbHz = 17.5)
        assertNull("Poor sky view (3 sats, 17.5 dB-Hz) must reject 22 m multipath jump even with optimistic 8 m reported accuracy", indoorJump)

        // Open-sky normal walking (11 sats, 33 dB-Hz, 1.4 m/s -> 7 m in 5 s) MUST be accepted immediately!
        val walkLat = -27.46000 + 7.0 / 111_320.0
        val openWalk = f.accept(110.0, walkLat, 153.02000, accM = 6.0, highAccuracy = true, speedMps = 1.4, gnssUsedSats = 11, gnssMeanCn0DbHz = 33.0)
        assertNotNull("Good open-sky walking fix must be accepted", openWalk)
        assertEquals(walkLat, openWalk!!.loc.lat, 1e-6)
    }

    @Test
    fun mapAggUsesCalibratedTxPowerPriorForTighterBleRangingAndTrilateration() {
        // Low-power beacon calibrated at -74 dBm @ 1 m vs default -59 dBm @ 1 m
        val rDefault = MapAgg.rssiRangeM(-86)
        val rCal = MapAgg.rssiRangeM(-86, txPower1m = -74)
        assertTrue("Calibrated -74 dBm beacon at -86 dBm (~3.2 m) must estimate much closer than default -59 dBm (~13.3 m): cal=$rCal vs def=$rDefault",
            rCal in 2.0..5.0 && rDefault > 10.0)

        // 2D trilateration with calibrated tx:-72 embedded in adv string
        val mPerDeg = 111_320.0
        val trueX = 12.0; val trueY = 10.0
        val trueP0 = -72.0; val trueN = 2.4
        val spots = listOf(
            0.0 to 0.0, 24.0 to 0.0, 24.0 to 20.0, 0.0 to 20.0,
            12.0 to -5.0, 12.0 to 25.0, -4.0 to 10.0, 28.0 to 10.0,
        )
        var item: MapItem? = null
        spots.forEachIndexed { idx, (x, y) ->
            val d = hypot(x - trueX, y - trueY).coerceAtLeast(1.0)
            val rssi = (trueP0 - 10.0 * trueN * log10(d)).toInt()
            item = MapAgg.merge(
                item, Layer.BLE, "AA:11:22:1a:6e:49", "Calibrated Beacon", "other", null, "",
                rssi, y / mPerDeg, x / mPerDeg, 100.0 + idx * 4.0, adv = "c:004C tx:-72", accM = 5.0,
            )
        }
        val place = item!!.place
        val errM = hypot(place.lon * mPerDeg - trueX, place.lat * mPerDeg - trueY)
        assertTrue("Expected calibrated trilateration error < 6 m, got ${"%.1f".format(errM)} m", errM < 6.0)
    }

    // =========================================================================
    // 4. MODERN 4G/5G CELL-SITE SIMULATOR (IMSI/SUCI CATCHER) DETECTION
    // =========================================================================

    @Test
    fun post2024Australia3gCellIsFlaggedLoudWhileForeignRoaming3gStaysNormal() {
        // MapAgg.cellFlag flags AU 505xx 3G when not roaming, but NOT foreign/roaming 3G
        assertNotNull(MapAgg.cellFlag("3G", "50501", serving = true, roaming = false))
        assertNotNull(MapAgg.cellFlag("3G", "50502", serving = false, roaming = false))
        assertNull(MapAgg.cellFlag("3G", "23410", serving = true, roaming = true))

        // CellDowngradeWatch flags ANY Australian 505xx 3G serving cell as LOUD (even without prior 4G)
        val w = CellDowngradeWatch()
        val au3g = w.observe(CellDowngradeWatch.ServingCell("3G", "50501", "5555", "100", -75, roaming = false), 100.0, -27.47, 153.02)
        assertTrue("Australian 3G serving cell must alert LOUD post-2024 shutdown", au3g.any { it.tier == Tier.LOUD && it.kind == "cell_downgrade" })

        // Foreign roaming 3G after weak LTE stays silent (no false alert overseas)
        w.reset()
        w.observe(CellDowngradeWatch.ServingCell("4G LTE", "23410", "100", "50", -112, roaming = true), 200.0, null, null)
        val ukWeak3g = w.observe(CellDowngradeWatch.ServingCell("3G", "23410", "200", "50", -95, roaming = true), 210.0, null, null)
        assertTrue("Weak LTE -> 3G while roaming overseas must not false-alert", ukWeak3g.isEmpty())
    }

    @Test
    fun detectsUnallocatedAustralianEarfcnNeighborStarvationTimingAdvanceCollapseAndTacThrashing() {
        // 1. Australian PLMN 50501 broadcasting on US Band 12 EARFCN 5110 (not allocated in Australia!) -> LOUD
        assertNotNull(MapAgg.cellFlag("4G LTE", "50501", serving = true, roaming = false, earfcn = 5110))
        assertNull(MapAgg.cellFlag("4G LTE", "50501", serving = true, roaming = false, earfcn = 9410)) // AU B28 700 MHz valid!
        assertNull(MapAgg.cellFlag("4G LTE", "50501", serving = true, roaming = false, earfcn = 1300)) // AU B3 1800 MHz valid!
        assertEquals("B28 (700 MHz)", MapAgg.lteBandLabel(9410))

        val w = CellDowngradeWatch()
        val badBand = w.observe(
            CellDowngradeWatch.ServingCell("4G LTE", "50501", "77777", "2001", -70, pci = 12, earfcn = 5110, timingAdvance = 1, neighborCount = 0),
            100.0, -27.47, 153.02,
        )
        assertTrue("AU PLMN on foreign EARFCN 5110 must fire LOUD alert", badBand.any { it.tier == Tier.LOUD && it.detail.contains("EARFCN 5110") })

        // 2. Neighbor-cell starvation (Rayhunter SIB4/SIB5 omission): healthy 4 neighbors -> sudden 0 neighbors on new strong unknown cell while stationary (2 polls)
        w.reset()
        w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "1001", "2001", -88, pci = 101, earfcn = 9410, timingAdvance = 12, neighborCount = 4), 100.0, -27.4600, 153.0200)
        w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "1001", "2001", -87, pci = 101, earfcn = 9410, timingAdvance = 12, neighborCount = 4), 105.0, -27.4600, 153.0200)
        // First poll with rogue close-range cell: TA collapses 12 (~940 m) -> 1 (~78 m) + 0 neighbors + strong -72 dBm
        val p1 = w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "99001", "2001", -72, pci = 502, earfcn = 9410, timingAdvance = 1, neighborCount = 0), 115.0, -27.46001, 153.02001)
        val p2 = w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "99001", "2001", -71, pci = 502, earfcn = 9410, timingAdvance = 1, neighborCount = 0), 120.0, -27.46001, 153.02001)
        val combined = p1 + p2
        assertTrue("Timing Advance collapse + neighbor starvation must alert (got $combined)",
            combined.any { it.kind == "cell_downgrade" && (it.detail.contains("Timing Advance") || it.detail.contains("neighbor")) })
        assertTrue("Corroborated TA collapse + neighbor starvation should escalate to LOUD",
            combined.any { it.tier == Tier.LOUD })

        // 3. Rural single-tower baseline (always 0 neighbors) must NOT false-alert on neighbor starvation!
        w.reset()
        assertTrue(w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "5001", "3000", -82, pci = 10, earfcn = 9410, timingAdvance = 15, neighborCount = 0), 200.0, -33.86, 151.20).isEmpty())
        assertTrue(w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "5002", "3000", -80, pci = 11, earfcn = 9410, timingAdvance = 14, neighborCount = 0), 210.0, -33.86, 151.20).isEmpty())
        assertTrue(w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "5002", "3000", -79, pci = 11, earfcn = 9410, timingAdvance = 14, neighborCount = 0), 215.0, -33.86, 151.20).isEmpty())

        // 4. Stationary rapid TAC thrashing (>= 3 distinct TACs in 120 s while still) -> LOUD
        w.reset()
        w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "1001", "2001", -85, pci = 10, earfcn = 1300, neighborCount = 3), 300.0, -27.4600, 153.0200)
        w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "1002", "2002", -84, pci = 11, earfcn = 1300, neighborCount = 3), 320.0, -27.4600, 153.0200)
        val thrash = w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50501", "1003", "2003", -83, pci = 12, earfcn = 1300, neighborCount = 3), 340.0, -27.4600, 153.0200)
        assertTrue("3 distinct TACs in 40 s while stationary must escalate to LOUD",
            thrash.any { it.tier == Tier.LOUD && it.detail.contains("TAC") })

        // 5. Impossible TA >= 25 (>1.95 km) + screaming -54 dBm RSRP -> NOTIFY
        w.reset()
        val impossible = w.observe(
            CellDowngradeWatch.ServingCell("4G LTE", "50501", "88888", "2001", -54, pci = 44, earfcn = 1300, timingAdvance = 30, neighborCount = 2),
            400.0, -27.4600, 153.0200,
        )
        assertTrue("Impossible TA=30 with -54 dBm RSRP must flag anomaly",
            impossible.any { it.kind == "cell_downgrade" && it.detail.contains("Timing Advance") })
    }
}
