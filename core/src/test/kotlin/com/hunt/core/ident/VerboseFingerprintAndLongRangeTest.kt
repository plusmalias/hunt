package com.hunt.core.ident

import com.hunt.core.ble.BlePacket
import com.hunt.core.ble.BleRx
import com.hunt.core.detect.Category
import com.hunt.core.detect.FingerprintDb
import com.hunt.core.map.MapAgg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class VerboseFingerprintAndLongRangeTest {

    private fun bleAdv(
        addr: String = "4E:11:22:33:44:55",
        mfr: Map<Int, ByteArray> = emptyMap(),
        sd16: Map<Int, ByteArray> = emptyMap(),
        svc16: Set<Int> = emptySet(),
        svc128: Set<String> = emptySet(),
        name: String? = null,
        appearance: Int? = null,
    ) = BleAdvertisement(
        manufacturerData = mfr,
        serviceData16 = sd16,
        serviceUuids16 = svc16,
        address = addr,
        rssi = -62,
        timestampMs = 1000L,
        localName = name,
        appearance = appearance,
        serviceUuids128 = svc128,
    )

    // ---- 1. Safes, gun safes, vaults & lockboxes ----

    @Test
    fun fingerprintsSafesGunSafesAndLockboxes() {
        // Gunnebo / Chubbsafes SIG CID 0x0D5A & member UUID 0xFCA3
        val gunneboCid = BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0D5A to byteArrayOf(0x01, 0x02))), null)
        assertEquals(DeviceKind.LOCK, gunneboCid.kind)
        assertTrue("Expected Gunnebo/Chubbsafes safe, got ${gunneboCid.model}", gunneboCid.model.orEmpty().contains("Gunnebo", true))

        val gunneboSvc = BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFCA3)), null)
        assertEquals(DeviceKind.LOCK, gunneboSvc.kind)
        assertTrue(gunneboSvc.model.orEmpty().contains("Gunnebo", true))

        // Vaultek, SecuRam, Lockdown Puck, Hornady, Liberty Safe, TTLock/Sciener, SentriLock, Supra iBox, KeySafe, Southco, ABUS
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(), "VAULTEK VT20i").kind)
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(), "LifePod 2.0").kind)
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(), "SecuRam ProLogic B01").kind)
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(), "Lockdown Puck").kind)
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(), "Hornady RAPiD Safe").kind)
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(), "Liberty SafeElert").kind)
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(), "Yale Smart Safe").kind)
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0F85 to byteArrayOf(1))), null).kind) // Sciener / TTLock
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(svc128 = setOf("00001910-0000-1000-8000-00805f9b34fb")), null).kind) // TTLock 128-bit
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0176 to byteArrayOf(1))), null).kind) // SentriLock
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFD51)), null).kind) // UTC / Supra iBox
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0608 to byteArrayOf(1))), null).kind) // KeySafe-Cloud
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0F73 to byteArrayOf(1))), null).kind) // Keycafe
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0D64 to byteArrayOf(1))), null).kind) // Southco
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0CC4 to byteArrayOf(1))), null).kind) // ABUS
        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x02DE to byteArrayOf(1))), null).kind) // Samsung SDS smart lock

        // Everyday safes/locks stay INFO in FingerprintDb (never false police alerts)
        assertNull(FingerprintDb.bundled.best(FingerprintDb.bundled.matchBle("4E:11:22:33:44:55", false, listOf(0x0D5A), listOf(0xFCA3), "VAULTEK VT20i")))
        assertEquals("Locks & access", MapAgg.bleGroupFor("other", "Gunnebo / Chubbsafes safe lock"))
    }

    // ---- 2. Shopping centres, retail POS, ESLs, vending, elevators, parking & beacons ----

    @Test
    fun fingerprintsShoppingCentreAndRetailInfrastructure() {
        // Retail display security, POS, vending, parking, elevators, building BMS, scent diffusers
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0AB1 to byteArrayOf(1))), null).kind) // InVue retail tether
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFC1B)), null).kind) // InVue service
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x02AB to byteArrayOf(1))), null).kind) // BBPOS / Stripe Reader
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x00F0 to byteArrayOf(1))), null).kind) // PayPal / Zettle
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0044 to byteArrayOf(1))), null).kind) // Socket Mobile scanner
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0D6B to byteArrayOf(1))), null).kind) // Crane Payment vending/checkout
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0794 to byteArrayOf(1))), null).kind) // Coca-Cola smart vending
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFD9E)), null).kind) // Coca-Cola service
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0485 to byteArrayOf(1))), null).kind) // SKIDATA car park
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFE40)), null).kind) // Inugo parking gate
        assertEquals(DeviceKind.SMART_HOME, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x06EA to byteArrayOf(1))), null).kind) // SafeLine elevator intercom
        assertEquals(DeviceKind.SMART_HOME, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x042F to byteArrayOf(1))), null).kind) // Danfoss HVAC/chiller
        assertEquals(DeviceKind.SMART_HOME, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0D69 to byteArrayOf(1))), null).kind) // Air Aroma AU mall diffuser
        assertEquals(DeviceKind.SMART_HOME, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFD48)), null).kind) // Geberit smart washroom
        assertEquals(DeviceKind.SMART_HOME, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFC23)), null).kind) // Helvar commercial lighting
        assertEquals(DeviceKind.AUDIO, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0x1856)), null).kind) // Auracast public broadcast
        assertEquals(DeviceKind.HEALTH, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0x1854)), null).kind) // LE Audio Hearing Access

        // Public iBeacon Proximity UUID resolution (Estimote, Kontakt.io, BlueCats AU)
        val estimoteHex = "1AFF4C00 0215 B9407F30F5F8466EAFF925556B57FE6D 000A 0014 C5"
        val estFp = BleFingerprinter.fingerprint(AdvParser.fromRawAdvBytes(AdvParser.hex(estimoteHex), "AA:BB:CC:DD:EE:01", -55, 0), null)
        assertEquals(DeviceKind.BEACON, estFp.kind)
        assertTrue("Expected Estimote iBeacon, got ${estFp.model}", estFp.model.orEmpty().contains("Estimote", true))
        assertEquals("Estimote", estFp.brand)

        val bluecatsHex = "1AFF4C00 0215 E56E1617D9814C96A732C6E7D1D8D3A1 0001 0002 C5"
        val bcFp = BleFingerprinter.fingerprint(AdvParser.fromRawAdvBytes(AdvParser.hex(bluecatsHex), "AA:BB:CC:DD:EE:02", -58, 0), null)
        assertEquals(DeviceKind.BEACON, bcFp.kind)
        assertTrue("Expected BlueCats iBeacon, got ${bcFp.model}", bcFp.model.orEmpty().contains("BlueCats", true))
    }

    // ---- 3. Rich binary payload decoders (HomeKit 0x06, SwitchBot 0xFD3D, Victron 0x02E1, Samsung 42 04) ----

    @Test
    fun decodesHomeKitSwitchBotVictronAndSamsungBinaryPayloads() {
        // Apple HomeKit 0x06: TY=06, STL=31 (subtype 1, len 17), SF=01, DevID(6), ACID=0x0006 (Door Lock LE), GSN(2), CN(1), CV(1), hash(4)
        val hkLockHex = "16FF4C00 06 31 01 112233445566 0600 0100 01 02 AABBCCDD"
        val hkLock = BleFingerprinter.fingerprint(AdvParser.fromRawAdvBytes(AdvParser.hex(hkLockHex), "AA:BB:CC:DD:EE:10", -55, 0), null)
        assertEquals(DeviceKind.LOCK, hkLock.kind)
        assertTrue("Expected HomeKit Door Lock, got ${hkLock.model}", hkLock.model.orEmpty().contains("Door Lock", true))

        // HomeKit IP Camera (ACID = 17 = 0x0011 LE)
        val hkCamHex = "16FF4C00 06 31 01 112233445566 1100 0100 01 02 AABBCCDD"
        val hkCam = BleFingerprinter.fingerprint(AdvParser.fromRawAdvBytes(AdvParser.hex(hkCamHex), "AA:BB:CC:DD:EE:11", -55, 0), null)
        assertEquals(DeviceKind.CAMERA_IOT, hkCam.kind)
        assertTrue(hkCam.model.orEmpty().contains("Camera", true))

        // SwitchBot 0xFD3D Smart Lock ('o' = 0x6F) & Meter ('T' = 0x54)
        val sbLock = BleFingerprinter.fingerprint(bleAdv(sd16 = mapOf(0xFD3D to byteArrayOf(0x6F, 0x00, 0x5A))), null)
        assertEquals(DeviceKind.LOCK, sbLock.kind)
        assertTrue(sbLock.model.orEmpty().contains("SwitchBot", true) && sbLock.model.orEmpty().contains("Lock", true))

        val sbMeter = BleFingerprinter.fingerprint(bleAdv(sd16 = mapOf(0xFD3D to byteArrayOf(0x54, 0x00, 0x64))), null)
        assertEquals(DeviceKind.SMART_HOME, sbMeter.kind)
        assertTrue(sbMeter.model.orEmpty().contains("Meter", true))

        // Victron 0x02E1 Instant Readout: 0x10 + model(2) + 0xA0 + recordType (0x01 Solar Charger, 0x02 Battery Monitor)
        val vicSolar = BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x02E1 to byteArrayOf(0x10, 0x57, 0x02, 0xA0.toByte(), 0x01, 0x11, 0x22, 0x33))), null)
        assertEquals(DeviceKind.ENERGY, vicSolar.kind)
        assertTrue("Expected SmartSolar MPPT, got ${vicSolar.model}", vicSolar.model.orEmpty().contains("MPPT", true))

        val vicShunt = BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x02E1 to byteArrayOf(0x10, 0x89.toByte(), 0xA3.toByte(), 0xA0.toByte(), 0x02, 0x11, 0x22, 0x33))), null)
        assertEquals(DeviceKind.ENERGY, vicShunt.kind)
        assertTrue(vicShunt.model.orEmpty().contains("SmartShunt", true))

        // Samsung 0x0075 0x42 0x04 Smart TV / Soundbar beacon
        val samTv = BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0075 to byteArrayOf(0x42, 0x04, 0x01, 0x20, 0x6E))), null)
        assertEquals(DeviceKind.TV_MEDIA, samTv.kind)
        assertTrue(samTv.model.orEmpty().contains("TV", true))
    }

    // ---- 4. Street, 4WD, AU devices & Verbose Wi-Fi fingerprinting ----

    @Test
    fun fingerprintsStreetDevicesAndVerboseWifi() {
        // Street / 4WD / AU BLE devices
        assertEquals(DeviceKind.VEHICLE, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0845 to byteArrayOf(1))), null).kind) // Dometic
        assertEquals(DeviceKind.VEHICLE, BleFingerprinter.fingerprint(bleAdv(), "ARB ZERO 4821").kind)
        assertEquals(DeviceKind.VEHICLE, BleFingerprinter.fingerprint(bleAdv(), "Elecbrakes EB2").kind)
        assertEquals(DeviceKind.ENERGY, BleFingerprinter.fingerprint(bleAdv(svc128 = setOf("175f8f23-a570-49bd-9627-815a6a27de2a")), null).kind) // Wallbox
        assertEquals(DeviceKind.WEARABLE, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFEE0)), null).kind) // Huami / Mi Band
        assertEquals(DeviceKind.WEARABLE, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0178 to byteArrayOf(1))), null).kind) // Casio G-Shock
        assertEquals(DeviceKind.HEALTH, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x1127 to byteArrayOf(1))), null).kind) // Permobil wheelchair
        assertEquals(DeviceKind.HEALTH, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0451 to byteArrayOf(1))), null).kind) // Tunstall aged-care pendant
        assertEquals(DeviceKind.SMART_HOME, BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x0171 to byteArrayOf(1))), null).kind) // Amazon Echo/Ring/Sidewalk

        // Verbose Wi-Fi fingerprinting (safes, solar, EV chargers, shopping centres, retail POS)
        val safeWifi = WifiFingerprinter.fingerprint("Vaultek-Safe-4F12", "06:11:22:33:44:55")
        assertEquals(DeviceKind.LOCK, safeWifi.kind)
        assertEquals(Category.LOCKS, MapAgg.wifiCategory("ap", "Vaultek-Safe-4F12", safeWifi.model ?: safeWifi.kind.label))

        val solarWifi = WifiFingerprinter.fingerprint("Fronius_240.123456", "06:11:22:33:44:56")
        assertEquals(DeviceKind.ENERGY, solarWifi.kind)
        assertEquals(Category.ENERGY, MapAgg.wifiCategory("ap", "Fronius_240.123456", solarWifi.model ?: solarWifi.kind.label))

        val evWifi = WifiFingerprinter.fingerprint("TeslaWallConnector_1A2B", "06:11:22:33:44:57")
        assertEquals(DeviceKind.ENERGY, evWifi.kind)

        val mallWifi = WifiFingerprinter.fingerprint("Westfield Free Wi-Fi", "06:11:22:33:44:58")
        assertEquals(DeviceKind.NETWORK, mallWifi.kind)
        assertTrue("Expected Westfield mall Wi-Fi model, got ${mallWifi.model}", mallWifi.model.orEmpty().contains("Westfield", true))

        val starlinkWifi = WifiFingerprinter.fingerprint("STARLINK", "06:11:22:33:44:59")
        assertEquals(DeviceKind.NETWORK, starlinkWifi.kind)
        assertTrue(starlinkWifi.model.orEmpty().contains("Starlink", true))

        // Generic home network on Apple OUI stays NETWORK (no regression on IdentificationTest)
        assertEquals(DeviceKind.NETWORK, WifiFingerprinter.fingerprint("HomeNet", "3C:2E:F9:00:11:22").kind)
    }

    @Test
    fun expandedDatabaseScaleAndZeroDuplicateBrands() {
        assertTrue("Expected >= 2500 fingerprints, got ${FingerprintDb.bundled.size}", FingerprintDb.bundled.size >= 2500)
        assertTrue("Expected >= 1350 brands, got ${BrandDb.size}", BrandDb.size >= 1350)
        assertTrue("Expected >= 300 SIG CIDs, got ${DeviceDb.sigCompanyCount}", DeviceDb.sigCompanyCount >= 300)
        assertTrue("Expected >= 250 SIG 16-bit UUIDs, got ${DeviceDb.sigService16Count}", DeviceDb.sigService16Count >= 250)
        assertTrue("Expected >= 100 128-bit UUIDs, got ${DeviceDb.uuid128Count}", DeviceDb.uuid128Count >= 100)
        assertTrue("Expected >= 15 public iBeacon UUIDs, got ${DeviceDb.iBeaconCount}", DeviceDb.iBeaconCount >= 15)
    }

    // ---- 5. Long-Range Bluetooth (HackRF BleRx DSP + ADV_IND/SCAN_RSP Merging) ----

    @Test
    fun bleRxDecodesWithLargeCrystalOffsetAndHugeDcSpikeAndAdjacentInterferer() {
        val advBytes = AdvParser.hex("020106 05FF5A0D0102") // Gunnebo safe CID 0x0D5A
        val pktIq = BleRx.modulate(37, 0, "44:22:33:44:55:66", advBytes, sps = 4, amp = 55.0)

        // 1. +110 kHz crystal offset (typical HackRF + BLE device CFO) + noise + DC spike at 0-IF
        val rx0 = BleRx(sps = 4, ifOffsetHz = 0).apply { channel = 37 }
        val got0 = ArrayList<BlePacket>()
        val imp0 = impair(pktIq, seed = 42, noise = 7.0, offsetHz = 110_000.0, dcI = 28.0, dcQ = -24.0)
        rx0.feed(imp0, imp0.size) { got0 += it }
        assertEquals("Should decode packet at +110 kHz CFO", 1, got0.size)
        assertEquals("44:22:33:44:55:66", got0[0].address)

        // 2. -120 kHz crystal offset with +1.0 MHz IF offset, huge DC spike at 0 Hz, AND strong +1.6 MHz Wi-Fi interferer
        val rxIf = BleRx(sps = 4, ifOffsetHz = BleRx.IF_OFFSET_HZ).apply { channel = 38 }
        val pkt38 = BleRx.modulate(38, 2, "00:25:DF:AA:BB:CC", AdvParser.hex("020106 05FF4D030102"), sps = 4, amp = 50.0)
        val impIf = impair(
            pkt38, seed = 99, noise = 6.0,
            offsetHz = BleRx.IF_OFFSET_HZ - 120_000.0,
            dcI = 45.0, dcQ = -38.0,
            interfererHz = -600_000.0, interfererAmp = 22.0,
        )
        val gotIf = ArrayList<BlePacket>()
        rxIf.feed(impIf, impIf.size) { gotIf += it }
        assertEquals("Should decode IF-shifted BLE through huge DC spike + interferer + -120 kHz CFO", 1, gotIf.size)
        assertEquals("00:25:DF:AA:BB:CC", gotIf[0].address)
    }

    @Test
    fun longRangeBleAdvertMergerCombinesAdvIndAndScanRspForFullFingerprint() {
        val merger = BleAdvertMerger()
        val addr = "44:11:22:33:44:55" // public address starting with 0x44 (maybePublic wrongly rejects 0x40..0x7F!)
        // Packet 1 (ADV_IND): Flags + Bose CID 0x009E (no name)
        val advInd = AdvParser.hex("020106 04FF9E0001")
        // Packet 2 (SCAN_RSP): Complete Local Name "Bose QC Ultra"
        val scanRsp = AdvParser.hex("0E09426F736520514320556C747261")

        val first = merger.merge(addr, advInd, rssi = -72, nowMs = 1000L)
        assertTrue(0x009E in first.adv.manufacturerData)
        assertNull(first.adv.localName)

        val second = merger.merge(addr, scanRsp, rssi = -70, nowMs = 1200L)
        // Merged advert retains BOTH CID 0x009E from ADV_IND AND name from SCAN_RSP, plus merged raw bytes for AdvDecoder
        assertTrue(0x009E in second.adv.manufacturerData)
        assertEquals("Bose QC Ultra", second.adv.localName)
        val fp = BleFingerprinter.fingerprint(second.adv, second.adv.localName)
        assertEquals(DeviceKind.AUDIO, fp.kind)
        assertEquals("Bose", fp.brand)
        val decoded = AdvDecoder.describe(second.rawBytes)
        assertTrue(decoded.any { it.text.contains("0x009E") })
        assertTrue(decoded.any { it.text.contains("Bose QC Ultra") })
    }

    private fun impair(
        iq: ByteArray,
        seed: Int,
        noise: Double,
        offsetHz: Double,
        dcI: Double = 12.0,
        dcQ: Double = -9.0,
        interfererHz: Double = 0.0,
        interfererAmp: Double = 0.0,
        fs: Double = 4e6,
    ): ByteArray {
        val r = Random(seed)
        val lead = 6000 + r.nextInt(7)
        val total = lead + iq.size / 2 + 4000
        val out = ByteArray(total * 2)
        for (s in 0 until total) {
            var i = 0.0
            var q = 0.0
            val k = s - lead
            if (k >= 0 && k < iq.size / 2) {
                val a = iq[2 * k].toDouble()
                val b = iq[2 * k + 1].toDouble()
                val ph = 2.0 * Math.PI * offsetHz * s / fs
                i = a * Math.cos(ph) - b * Math.sin(ph)
                q = a * Math.sin(ph) + b * Math.cos(ph)
            }
            if (interfererAmp > 0.0) {
                val iph = 2.0 * Math.PI * interfererHz * s / fs
                i += interfererAmp * Math.cos(iph)
                q += interfererAmp * Math.sin(iph)
            }
            i += dcI + r.nextDouble(-noise, noise)
            q += dcQ + r.nextDouble(-noise, noise)
            out[2 * s] = i.toInt().coerceIn(-127, 127).toByte()
            out[2 * s + 1] = q.toInt().coerceIn(-127, 127).toByte()
        }
        return out
    }
}
