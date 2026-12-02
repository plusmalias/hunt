package com.hunt.core.ident

import com.hunt.core.detect.FingerprintDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrandAndTelemetryTest {

    private fun adv(
        mfr: Map<Int, ByteArray> = emptyMap(),
        sd16: Map<Int, ByteArray> = emptyMap(),
        svc16: Set<Int> = emptySet(),
        svc128: Set<String> = emptySet(),
        name: String? = null,
        addr: String = "52:11:22:33:44:55",
    ) = BleAdvertisement(
        manufacturerData = mfr,
        serviceData16 = sd16,
        serviceUuids16 = svc16,
        address = addr,
        rssi = -65,
        timestampMs = 1000L,
        localName = name,
        serviceUuids128 = svc128,
    )

    @Test
    fun brandDbLoadsFullOrcaCatalogAndMatchesRegexPrefixTokenAndCompany() {
        assertTrue("Expected >= 790 entries in BrandDb, got ${BrandDb.size}", BrandDb.size >= 790)

        // Anchored model regexes
        val tesla = BrandDb.match(name = "S0123456789abcdefC")
        assertNotNull(tesla)
        assertEquals("Tesla", tesla!!.brand)
        assertEquals(DeviceKind.VEHICLE, tesla.kind)

        val sony = BrandDb.match(name = "WH-1000XM5")
        assertNotNull(sony)
        assertEquals("Sony Headphones", sony!!.brand)
        assertEquals(DeviceKind.AUDIO, sony.kind)

        val tv = BrandDb.match(name = "[TV] Samsung QN90C")
        assertNotNull(tv)
        assertEquals("Samsung TV", tv!!.brand)
        assertEquals(DeviceKind.TV_MEDIA, tv.kind)

        val fireTv = BrandDb.match(name = "AFTMM")
        assertNotNull(fireTv)
        assertEquals("Amazon Fire TV", fireTv!!.brand)
        assertEquals(DeviceKind.TV_MEDIA, fireTv.kind)

        // AU-relevant brands & everyday consumer devices
        assertEquals(DeviceKind.VEHICLE, BrandDb.match(name = "Holden MyLink")!!.kind)
        assertEquals(DeviceKind.TV_MEDIA, BrandDb.match(name = "Foxtel iQ5")!!.kind)
        assertEquals(DeviceKind.AUDIO, BrandDb.match(name = "Rode Wireless GO II")!!.kind)
        assertEquals(DeviceKind.CAMERA_IOT, BrandDb.match(name = "BlackVue DR900X")!!.kind)
        assertEquals(DeviceKind.INPUT, BrandDb.match(name = "Keychron K2 Pro")!!.kind)

        // SIG company IDs from Orca
        assertEquals("Oral-B", BrandDb.match(companyIds = listOf(0x00DC))!!.brand)
        assertEquals("Cochlear", BrandDb.match(companyIds = listOf(0x01BB))!!.brand)
        assertEquals(DeviceKind.HEALTH, BrandDb.match(companyIds = listOf(0x01BB))!!.kind)

        // Motorola Solutions 0x04EC must remain LAW_ENFORCEMENT in BleFingerprinter, NOT consumer phone
        val moto = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x04EC to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.LAW_ENFORCEMENT, moto.kind)
    }

    @Test
    fun brandDbGuardsAgainstShortPrefixAndGenericServiceFalsePositives() {
        assertNull(BrandDb.match(name = "Nutrition Tracker"))
        assertNull(BrandDb.match(name = "Afternoon Sensor"))
        assertNull(BrandDb.match(services16 = listOf(0x180A, 0x180F, 0x1800)))
        assertEquals("JBL", BrandDb.match(name = "JBL Flip 6")!!.brand)
        // Jared's iPhone should match Apple iPhone, never Casper Glow lamp ("jar")
        val jared = BrandDb.match(name = "Jared's iPhone")
        assertNotNull(jared)
        assertEquals("Apple iPhone", jared!!.brand)
    }

    @Test
    fun deviceDbIncludesNewOrca128BitUuids() {
        assertTrue("Expected >= 65 128-bit UUIDs, got ${DeviceDb.uuid128Count}", DeviceDb.uuid128Count >= 65)
        val airthings = BleFingerprinter.fingerprint(adv(svc128 = setOf("b42e1c08-ade7-11e4-89d3-123b93f75cba")), null)
        assertEquals("Airthings", airthings.brand)
        assertEquals(DeviceKind.SMART_HOME, airthings.kind)

        val ebike = BleFingerprinter.fingerprint(adv(svc128 = setOf("00000001-3731-3032-494d-484f42525554")), null)
        assertEquals("Specialized", ebike.brand)
        assertEquals(DeviceKind.VEHICLE, ebike.kind)
    }

    @Test
    fun decodesOrcaVendorTelemetryPayloads() {
        // 1. Xiaomi MiBeacon (0xFE95) product ID 0x055B (LE: 5B 05) -> LYWSD03MMC
        val mi = BleFingerprinter.fingerprint(adv(sd16 = mapOf(0xFE95 to byteArrayOf(0x50, 0x20, 0x5B, 0x05, 0x01))), null)
        assertEquals("Xiaomi", mi.brand)
        assertTrue("Expected LYWSD03MMC, got ${mi.model}", mi.model!!.contains("LYWSD03MMC"))

        // 2. RuuviTag RAWv2 (0x0499, format 0x05): 24.3°C (4860 = 0x12FC), 50% (20000 = 0x4E20), 1013 hPa (51300 = 0xC864), 3000 mV ((1400 << 5) = 0xAF00)
        val ruuviBody = byteArrayOf(
            0x05,
            0x12, 0xFC.toByte(),
            0x4E, 0x20,
            0xC8.toByte(), 0x64,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0xAF.toByte(), 0x00,
        )
        val ruuvi = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0499 to ruuviBody)), null)
        assertEquals("Ruuvi", ruuvi.brand)
        assertTrue(ruuvi.model!!.contains("24.3°C"))
        assertTrue(ruuvi.model!!.contains("50%"))
        assertTrue(ruuvi.model!!.contains("1013 hPa"))
        assertTrue(ruuvi.model!!.contains("3000 mV"))

        // 3. BTHome v2 (0xFCD2): flags=0x40 (v2 unencrypted), 0x01=87% bat, 0x02=21.50°C (2150=0x0866 LE -> 66 08)
        val bthome = BleFingerprinter.fingerprint(
            adv(sd16 = mapOf(0xFCD2 to byteArrayOf(0x40, 0x01, 87, 0x02, 0x66, 0x08))),
            null,
        )
        assertTrue(bthome.model!!.contains("87% bat"))
        assertTrue(bthome.model!!.contains("21.50°C"))

        // 4. ATC1441 13-byte (0x181A): 6-byte MAC + 2-byte BE temp (22.5°C = 225 = 0x00E1) + 45% hum + 92% bat + 2B mV + 1B cnt
        val atc = BleFingerprinter.fingerprint(
            adv(sd16 = mapOf(0x181A to byteArrayOf(1, 2, 3, 4, 5, 6, 0x00, 0xE1.toByte(), 45, 92, 0x0B, 0xB8.toByte(), 1))),
            null,
        )
        assertTrue(atc.model!!.contains("22.5°C"))
        assertTrue(atc.model!!.contains("45%"))
        assertTrue(atc.model!!.contains("92% bat"))

        // 5. Apple Nearby Info (0x10) driving activity (0x0D) + Find My (0x12) battery bits
        val driving = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x004C to byteArrayOf(0x10, 0x05, 0x0D, 0x00, 0x00, 0x00, 0x00))), null)
        assertTrue(driving.evidence.contains("driving"))

        // 6. Eddystone-URL (0xFEAA, frame 0x10): https://www. + "test" + ".com" (0x07)
        val eddyUrl = BleFingerprinter.fingerprint(
            adv(sd16 = mapOf(0xFEAA to byteArrayOf(0x10, (-20).toByte(), 0x01, 't'.code.toByte(), 'e'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(), 0x07))),
            null,
        )
        assertTrue(eddyUrl.evidence.contains("https://www.test.com"))
    }

    @Test
    fun detectsRfWatchTrackerExtensionsAndSkimmerModules() {
        // RFWatch TrackerParser additions in Makers.ble: 0xFD44, 0xFD59, 0xFE65, Apple Find My battery
        val fd44 = Makers.ble(adv(svc16 = setOf(0xFD44)), "52:00:00:00:00:01", null, pub = false)
        assertNotNull(fd44)
        assertEquals("tracker", fd44!!.kind)

        val fd59 = Makers.ble(adv(svc16 = setOf(0xFD59)), "52:00:00:00:00:02", null, pub = false)
        assertNotNull(fd59)
        assertTrue(fd59!!.label.contains("SmartTag"))

        val fe65 = Makers.ble(adv(svc16 = setOf(0xFE65)), "52:00:00:00:00:03", null, pub = false)
        assertNotNull(fe65)
        assertTrue(fe65!!.label.contains("Chipolo"))

        // Apple Find My separated (len=0x19) with status byte 0x90 (bits 6-7 = 10 -> low battery, bits 4-5 = 01 -> AirTag)
        val airtag = Makers.ble(
            adv(mfr = mapOf(0x004C to byteArrayOf(0x12, 0x19, 0x90.toByte()))),
            "52:00:00:00:00:04", null, pub = false,
        )
        assertNotNull(airtag)
        assertEquals("tracker", airtag!!.kind)
        assertTrue(airtag.detail.contains("Battery low"))

        // RFWatch SkimmerScorer signatures in FingerprintDb.bundled (SUPPORT grade = context only, never false-flashes)
        val db = FingerprintDb.bundled
        val hc04 = db.best(db.matchBle(null, false, emptyList(), emptyList(), "HC-04"))
        assertNotNull(hc04)
        assertEquals("skimmer", hc04!!.fp.category)
        assertEquals(FingerprintDb.Grade.SUPPORT, hc04.fp.grade)

        val rnbt = db.best(db.matchBle(null, false, emptyList(), emptyList(), "RNBT-4A2F"))
        assertNotNull(rnbt)
        assertEquals("skimmer", rnbt!!.fp.category)

        val bolutek = db.best(db.matchBle("98:D3:31:11:22:33", true, emptyList(), emptyList(), null))
        assertNotNull(bolutek)
        assertEquals("skimmer", bolutek!!.fp.category)

        // Random MAC must NOT match Bolutek OUI
        val randomMac = db.best(db.matchBle("98:D3:31:11:22:33", false, emptyList(), emptyList(), null))
        assertFalse(randomMac?.fp?.category == "skimmer")
    }

    @Test
    fun identifiesAustralianAndGlobalDevicesAcrossFiveNewCategories() {
        assertTrue("Expected >= 930 entries in BrandDb, got ${BrandDb.size}", BrandDb.size >= 930)
        assertTrue("Expected >= 1550 entries in FingerprintDb, got ${FingerprintDb.bundled.size}", FingerprintDb.bundled.size >= 1550)

        // 1. Solar & energy (AU & global)
        val redarc = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0B2D to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.ENERGY, redarc.kind)
        assertTrue(redarc.model!!.contains("REDARC"))

        val bmpro = BleFingerprinter.fingerprint(adv(svc16 = setOf(0xFE0E)), null)
        assertEquals(DeviceKind.ENERGY, bmpro.kind)
        assertTrue(bmpro.model!!.contains("BMPRO"))

        val powerpal = BleFingerprinter.fingerprint(adv(svc16 = setOf(0xFCD7)), null)
        assertEquals(DeviceKind.ENERGY, powerpal.kind)
        assertTrue(powerpal.model!!.contains("PowerPal"))

        assertEquals(DeviceKind.ENERGY, BrandDb.match(name = "Clipsal Wiser Hub")!!.kind)
        assertEquals(DeviceKind.ENERGY, BrandDb.match(name = "Fronius Symo 5.0")!!.kind)

        // 2. Locks & access control (AU/NZ & global)
        val innerRange = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0AB3 to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.LOCK, innerRange.kind)
        assertTrue(innerRange.model!!.contains("Inner Range"))

        val gallagher = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x03C9 to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.LOCK, gallagher.kind)
        assertTrue(gallagher.model!!.contains("Gallagher"))

        assertEquals(DeviceKind.LOCK, BleFingerprinter.fingerprint(adv(svc16 = setOf(0xFFF2)), null).kind) // Aliro
        assertEquals(DeviceKind.LOCK, BrandDb.match(name = "Schlage Encode Plus")!!.kind)

        // 3. Retail & POS (AU supermarkets + EFTPOS; verify Square 0x0AEB fix and 0x0625 non-collision!)
        val square = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0AEB to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.RETAIL_POS, square.kind)
        assertTrue(square.model!!.contains("Square"))
        assertNull("0x0625 is Square Panda toy, must not match Square POS", BrandDb.match(companyIds = listOf(0x0625)))

        val vusion = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0A89 to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.RETAIL_POS, vusion.kind)
        val solum = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0B6D to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.RETAIL_POS, solum.kind)
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(adv(svc16 = setOf(0x1857)), null).kind) // ESL
        assertEquals(DeviceKind.RETAIL_POS, BrandDb.match(name = "Tyro Pro EFTPOS")!!.kind)
        assertEquals(DeviceKind.RETAIL_POS, BrandDb.match(name = "Zeller Terminal")!!.kind)

        // 4. Tools & trade (AU & global)
        val milwaukee = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0165 to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.TOOL, milwaukee.kind)
        val minelab = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x01DE to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.TOOL, minelab.kind)
        val pinecil = BleFingerprinter.fingerprint(adv(svc128 = setOf("9eae1000-9d0d-48c5-aa55-33e27f9bc533")), null)
        assertEquals(DeviceKind.TOOL, pinecil.kind)

        // 5. Health & medical (AU/NZ & global)
        assertEquals(DeviceKind.HEALTH, BleFingerprinter.fingerprint(adv(svc16 = setOf(0xFD56)), null).kind) // ResMed
        assertEquals(DeviceKind.HEALTH, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x059F to byteArrayOf(0x01))), null).kind) // F&P Healthcare
        assertEquals(DeviceKind.HEALTH, BleFingerprinter.fingerprint(adv(svc16 = setOf(0xFEBC)), null).kind) // Dexcom
        assertEquals(DeviceKind.HEALTH, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x09F2 to byteArrayOf(0x01))), null).kind) // Audeara AU

        // 6. AU consumer / audio / vehicle / smart home
        assertEquals(DeviceKind.AUDIO, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0A7D to byteArrayOf(0x01))), null).kind) // RØDE
        assertEquals(DeviceKind.SMART_HOME, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0955 to byteArrayOf(0x01))), null).kind) // Breville
        assertEquals(DeviceKind.VEHICLE, BleFingerprinter.fingerprint(adv(svc16 = setOf(0xFC55)), null).kind) // BYD
        assertEquals(DeviceKind.VEHICLE, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0DE0 to byteArrayOf(0x01))), null).kind) // Knog
        assertEquals(DeviceKind.SMART_HOME, BrandDb.match(name = "Arlec Grid Connect Plug")!!.kind)
        assertEquals(DeviceKind.VEHICLE, BrandDb.match(name = "ARB LINX Controller")!!.kind)
        assertEquals(DeviceKind.VEHICLE, BrandDb.match(name = "Neuron Scooter 42")!!.kind)
    }

    @Test
    fun detectsExpandedAustralianAndGlobalPoliceAlprAndEmergencySignatures() {
        val db = FingerprintDb.bundled

        // Safety Lighting Research Pty Ltd (AU emergency vehicle lightbar) -> ALERT emergency_vehicle
        val slr = db.best(db.matchBle(null, false, listOf(0x104F), emptyList(), null))
        assertNotNull(slr)
        assertEquals("emergency_vehicle", slr!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, slr.fp.grade)

        // Rhombus Systems cloud / LPR camera (CID 0x075D & SVC 0xFDA9) -> ALERT camera
        assertEquals("camera", db.best(db.matchBle(null, false, listOf(0x075D), emptyList(), null))!!.fp.category)
        assertEquals("camera", db.best(db.matchBle(null, false, emptyList(), listOf(0xFDA9), null))!!.fp.category)

        // AU roadside speed / ANPR cameras (Sensys Gatso, Redflex, Acusensus) -> ALERT alpr_camera
        assertEquals("alpr_camera", db.best(db.matchWifi("00:18:29:11:22:33", "x"))!!.fp.category) // Gatsometer
        assertEquals("alpr_camera", db.best(db.matchWifi("00:22:9F:11:22:33", "x"))!!.fp.category) // Sensys Traffic AB
        assertEquals("alpr_camera", db.best(db.matchWifi("00:30:7E:11:22:33", "x"))!!.fp.category) // Redflex
        assertEquals(FingerprintDb.Grade.ALERT, db.best(db.matchWifi("00:30:7E:11:22:33", "x"))!!.fp.grade)
        assertEquals("alpr_camera", db.best(db.matchWifi(null, "Acusensus-Trailer-04"))!!.fp.category)
        assertEquals("alpr_camera", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Acusensus-Unit7"))!!.fp.category)

        // AU police / emergency radios & modern bodycams
        assertEquals("public_safety", db.best(db.matchBle("00:1A:08:11:22:33", true, emptyList(), emptyList(), null))!!.fp.category) // Simoco
        assertEquals("public_safety", db.best(db.matchBle(null, false, emptyList(), emptyList(), "TP9400-1234"))!!.fp.category) // Tait P25
        assertEquals("public_safety", db.best(db.matchBle(null, false, emptyList(), emptyList(), "V700-98765"))!!.fp.category) // Motorola V700
        assertEquals("police", db.best(db.matchBle(null, false, emptyList(), emptyList(), "TASER10-AB12"))!!.fp.category)
        assertEquals("police", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Axon Fleet 3"))!!.fp.category)
        assertEquals("police", db.best(db.matchBle(null, false, emptyList(), emptyList(), "VR-X20-01"))!!.fp.category) // Getac Video
        assertEquals("police", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Reveal K7"))!!.fp.category)
        assertEquals("two_way_radio", db.best(db.matchBle(null, false, emptyList(), emptyList(), "XRS-370C"))!!.fp.category) // GME XRS AU
        assertEquals("military", db.best(db.matchBle(null, false, listOf(0x0EFA), emptyList(), null))!!.fp.category) // Sensear AU
        assertEquals("ambulance", db.best(db.matchBle(null, false, listOf(0x01CA), emptyList(), null))!!.fp.category) // Laerdal EMS
        assertEquals("fleet_tracker", db.best(db.matchBle(null, false, listOf(0x064F), emptyList(), null))!!.fp.category) // Digital Matter AU
        assertEquals("tracker", db.best(db.matchBle(null, false, listOf(0x036D), emptyList(), null))!!.fp.category) // AirBolt AU
    }

    @Test
    fun detectsExpandedCovertCamerasDronesRecordersTrackersAndSkimmers() {
        val db = FingerprintDb.bundled
        assertTrue("Expected >= 1670 fingerprints, got ${db.size}", db.size >= 1670)
        assertTrue("Expected >= 980 brands, got ${BrandDb.size}", BrandDb.size >= 980)

        // 1. Covert wearable AI voice recorders & smart glasses
        val plaudCid = db.best(db.matchBle(null, false, listOf(0x0FB2), emptyList(), null))
        assertEquals("camera_glasses", plaudCid!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, plaudCid.fp.grade)
        assertEquals("camera_glasses", db.best(db.matchBle("9C:06:CF:11:22:33", true, emptyList(), emptyList(), null))!!.fp.category)
        assertEquals("camera_glasses", db.best(db.matchBle("04:9F:15:11:22:33", true, emptyList(), emptyList(), null))!!.fp.category) // Humane AI Pin
        assertEquals(DeviceKind.CAMERA_IOT, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0FB2 to byteArrayOf(0x01))), null).kind)

        // 2. Hidden / spy / mini / trail / dash / thermal cameras
        assertEquals("hidden_camera", db.best(db.matchWifi(null, "MV48291042"))!!.fp.category) // V380 AP
        assertEquals(FingerprintDb.Grade.ALERT, db.best(db.matchWifi(null, "MV48291042"))!!.fp.grade)
        assertEquals("hidden_camera", db.best(db.matchWifi(null, "CAM_A1B2C3D4"))!!.fp.category) // GardePro/Suntek spy/trail AP
        assertEquals("hidden_camera", db.best(db.matchWifi(null, "ACC-123456-ABCDE"))!!.fp.category) // P2P UID AP
        assertEquals(FingerprintDb.Grade.NOTICE, db.best(db.matchWifi(null, "ACC-123456-ABCDE"))!!.fp.grade)
        assertEquals("hidden_camera", db.best(db.matchWifi(null, "iWFCam-0091"))!!.fp.category)
        assertEquals("hidden_camera", db.best(db.matchWifi(null, "LittleStars_A9"))!!.fp.category)
        assertEquals("camera", db.best(db.matchWifi(null, "Tactacam_Pro"))!!.fp.category)
        assertEquals("camera", db.best(db.matchWifi(null, "VIOFO_A129"))!!.fp.category)
        assertEquals("camera", db.best(db.matchWifi("A4:4C:62:11:22:33", "x"))!!.fp.category) // HIKMICRO thermal
        assertEquals("camera", db.best(db.matchWifi("00:D9:8B:11:22:33", "x"))!!.fp.category) // Imou
        assertEquals("camera", db.best(db.matchWifi("08:00:6C:11:22:33", "x"))!!.fp.category) // Suntek trail cam
        assertEquals("camera", db.best(db.matchWifi("E8:AB:FA:11:22:33", "x"))!!.fp.category) // Reecam covert cam
        assertEquals("camera", db.best(db.matchBle(null, false, listOf(0x05A1), emptyList(), null))!!.fp.category) // Yi / Kami
        assertEquals("camera", db.best(db.matchBle(null, false, emptyList(), listOf(0xFC2D), null))!!.fp.category) // Insta360
        assertEquals("camera", db.best(db.matchBle(null, false, listOf(0x0909), emptyList(), null))!!.fp.category) // 70mai
        assertEquals("camera", db.best(db.matchBle(null, false, listOf(0x0B20), emptyList(), null))!!.fp.category) // TKH Security

        // 3. Drones & FPV
        assertEquals("drone", db.best(db.matchBle(null, false, listOf(0x09F3), emptyList(), null))!!.fp.category) // HoverAir
        assertEquals(DeviceKind.DRONE, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x09F3 to byteArrayOf(0x01))), null).kind)
        assertEquals("drone", db.best(db.matchWifi("EC:71:5E:11:22:33", "x"))!!.fp.category) // Freefly
        assertEquals("drone", db.best(db.matchWifi("54:6F:71:11:22:33", "x"))!!.fp.category) // uAvionix
        assertEquals("drone", db.best(db.matchWifi(null, "HS720G_8842"))!!.fp.category)
        assertEquals("drone", db.best(db.matchWifi(null, "Walksnail_VRX"))!!.fp.category)
        assertEquals("drone", db.best(db.matchBle(null, false, emptyList(), emptyList(), "HoverAir X1"))!!.fp.category)

        // 4. Covert GPS / item trackers & ankle monitors
        assertEquals("tracker", db.best(db.matchBle(null, false, listOf(0x0A45), emptyList(), null))!!.fp.category) // 3SI Security
        assertEquals("tracker", db.best(db.matchBle(null, false, emptyList(), listOf(0xFC27), null))!!.fp.category) // Fi Collar
        assertEquals("tracker", db.best(db.matchBle("18:B7:9E:11:22:33", true, emptyList(), emptyList(), null))!!.fp.category) // Invoxia
        assertEquals("tracker", db.best(db.matchBle("00:24:DB:11:22:33", true, emptyList(), emptyList(), null))!!.fp.category) // SCRAM
        assertEquals("fleet_tracker", db.best(db.matchBle("B4:A8:28:11:22:33", true, emptyList(), emptyList(), null))!!.fp.category) // Concox
        assertEquals("fleet_tracker", db.best(db.matchBle("D8:58:C6:11:22:33", true, emptyList(), emptyList(), null))!!.fp.category) // Katch AU
        assertEquals("fleet_tracker", db.best(db.matchBle(null, false, listOf(0x0128), emptyList(), null))!!.fp.category) // GPSI AU
        assertEquals("tracker", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Atuvos Tag"))!!.fp.category)

        // 5. Roadside sensors, skimmers & hacking tools + false-positive guards
        assertEquals("gunshot_sensor", db.best(db.matchWifi("D4:11:D6:11:22:33", "x"))!!.fp.category) // ShotSpotter
        assertEquals("alpr_camera", db.best(db.matchWifi("84:F6:FA:11:22:33", "x"))!!.fp.category) // Miovision
        assertEquals("skimmer", db.best(db.matchBle(null, false, listOf(0x0A2D), emptyList(), null))!!.fp.category) // Feasycom
        assertEquals(FingerprintDb.Grade.SUPPORT, db.best(db.matchBle(null, false, listOf(0x0A2D), emptyList(), null))!!.fp.grade)
        assertEquals("skimmer", db.best(db.matchBle(null, false, emptyList(), emptyList(), "JDY-23"))!!.fp.category)
        assertEquals("hacking_tool", db.best(db.matchBle(null, false, emptyList(), emptyList(), "EvilCardputer"))!!.fp.category)

        // Everyday non-surveillance SSIDs must NOT false-match
        assertNull(db.best(db.matchWifi(null, "Hover-Board-5G")))
        assertNull(db.best(db.matchWifi(null, "Bugs-Bunny-WiFi")))
        assertNull(db.best(db.matchWifi(null, "Home-WiFi-5G")))
    }

    @Test
    fun detectsCounterSurveillanceRtlsObdIntercomAudioSatcomAndTacticalGear() {
        val db = FingerprintDb.bundled
        assertTrue("Expected >= 1775 fingerprints, got ${db.size}", db.size >= 1775)
        assertTrue("Expected >= 1025 brands, got ${BrandDb.size}", BrandDb.size >= 1025)
        assertTrue("Expected >= 70 128-bit UUIDs, got ${DeviceDb.uuid128Count}", DeviceDb.uuid128Count >= 70)

        // 1. RTLS / AoA direction-finding people trackers & venue people counters
        assertEquals("tracker", db.best(db.matchBle(null, false, listOf(0x00C7), emptyList(), null))!!.fp.category) // Quuppa AoA
        assertEquals("tracker", db.best(db.matchBle(null, false, emptyList(), listOf(0xFD03), null))!!.fp.category)
        assertEquals(DeviceKind.TRACKER, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x00C7 to byteArrayOf(0x01))), null).kind)
        assertEquals("tracker", db.best(db.matchBle(null, false, listOf(0x0757), emptyList(), null))!!.fp.category) // ELA Innovation
        assertEquals("tracker", db.best(db.matchBle(null, false, listOf(0x0104), emptyList(), null))!!.fp.category) // PLUS Location Systems AU
        assertEquals("camera", db.best(db.matchWifi("00:6E:02:11:22:33", "x"))!!.fp.category) // Xovis 3D people counter
        assertEquals("camera", db.best(db.matchWifi("20:C3:A4:11:22:33", "x"))!!.fp.category) // RetailNext shopper tracker
        assertEquals(DeviceKind.BEACON, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x008C to byteArrayOf(0x01))), null).kind) // Gimbal

        // 2. Commercial fleet AI dashcams & OBD-II vehicle-sweep port trackers
        assertEquals("fleet_tracker", db.best(db.matchBle(null, false, listOf(0x036E), emptyList(), null))!!.fp.category) // Motive / KeepTruckin
        assertEquals("fleet_tracker", db.best(db.matchBle(null, false, emptyList(), listOf(0xFC6D), null))!!.fp.category)
        assertEquals(DeviceKind.FLEET, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x036E to byteArrayOf(0x01))), null).kind)
        assertEquals("camera", db.best(db.matchBle(null, false, listOf(0x0A65), emptyList(), null))!!.fp.category) // Lytx DriveCam
        assertEquals("fleet_tracker", db.best(db.matchBle(null, false, emptyList(), emptyList(), "OBDLink CX"))!!.fp.category)
        assertEquals("fleet_tracker", db.best(db.matchBle(null, false, emptyList(), emptyList(), "VEEPEAK"))!!.fp.category)
        assertEquals("fleet_tracker", db.best(db.matchWifi(null, "WiFi_OBDII"))!!.fp.category)
        assertEquals(DeviceKind.FLEET, BleFingerprinter.fingerprint(adv(svc128 = setOf("000018f0-0000-1000-8000-00805f9b34fb")), null).kind) // Vgate / vLinker

        // 3. Smart video door intercoms & OpenGoPro 128-bit UUIDs
        val doorbird = db.best(db.matchBle(null, false, listOf(0x04EB), emptyList(), null))
        assertEquals("camera", doorbird!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, doorbird.fp.grade)
        assertEquals("camera", db.best(db.matchWifi("58:D8:A7:11:22:33", "x"))!!.fp.category) // DoorBird OUI
        assertEquals("camera", db.best(db.matchBle(null, false, listOf(0x07B3), emptyList(), null))!!.fp.category) // 2N intercom
        assertEquals("camera", db.best(db.matchWifi("7C:1E:B3:11:22:33", "x"))!!.fp.category) // 2N OUI
        assertEquals("camera", db.best(db.matchBle(null, false, emptyList(), emptyList(), null, listOf("b5f90001-aa8d-11e3-9046-0002a5d5c51b")))!!.fp.category)
        assertEquals(DeviceKind.CAMERA_IOT, BleFingerprinter.fingerprint(adv(svc128 = setOf("b5f90001-aa8d-11e3-9046-0002a5d5c51b")), null).kind)

        // 4. Pro pocket audio recorders & concealed wireless bodypack mics (INFO context — never false-alert via best())
        val tentacleMatches = db.matchBle(null, false, listOf(0x043F), emptyList(), null)
        assertNull(db.best(tentacleMatches))
        assertEquals("identity", tentacleMatches.first().fp.category)
        assertTrue(tentacleMatches.first().fp.label.contains("Tentacle"))
        assertEquals(DeviceKind.AUDIO, BleFingerprinter.fingerprint(adv(svc16 = setOf(0xFDAC)), null).kind)
        assertEquals(DeviceKind.AUDIO, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0EBE to byteArrayOf(0x01))), null).kind) // Deity PR-2
        val sdMatches = db.matchBle("00:12:1B:11:22:33", true, emptyList(), emptyList(), null)
        assertNull(db.best(sdMatches))
        assertEquals("identity", sdMatches.first().fp.category)
        assertTrue(sdMatches.first().fp.label.contains("Sound Devices"))

        // 5. Off-grid satellite backhaul modems
        val iridium = db.best(db.matchWifi("00:1C:B4:11:22:33", "x"))
        assertEquals("fleet_modem", iridium!!.fp.category)
        assertEquals(FingerprintDb.Grade.NOTICE, iridium.fp.grade)

        // 6. Tactical MANET mesh, covert COFDM video & counter-drone (C-UAS) RF gear
        val dtc = db.best(db.matchWifi("98:49:9F:11:22:33", "x")) // Domo Tactical Communications
        assertEquals("public_safety", dtc!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, dtc.fp.grade)
        val dfend = db.best(db.matchWifi("24:7E:7F:11:22:33", "x")) // D-Fend EnforceAir C-UAS
        assertEquals("public_safety", dfend!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, dfend.fp.grade)
        assertEquals("two_way_radio", db.best(db.matchWifi("00:18:A6:11:22:33", "x"))!!.fp.category) // Persistent Systems MPU5
        assertEquals("two_way_radio", db.best(db.matchWifi("84:8D:84:11:22:33", "x"))!!.fp.category) // Rajant Kinetic Mesh
        assertEquals("military", db.best(db.matchBle(null, false, listOf(0x0019), emptyList(), null))!!.fp.category) // Rohde & Schwarz
        assertEquals(DeviceKind.MILITARY, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0019 to byteArrayOf(0x01))), null).kind)

        // Husqvarna Automower reclassified to TOOL
        assertEquals(DeviceKind.TOOL, BleFingerprinter.fingerprint(adv(svc128 = setOf("98bd0001-0b0e-421a-84e5-ddbf75dc6de4")), null).kind)
    }

    @Test
    fun detectsHouseholdItemsAndMilitaryDefenseWeaponGovernmentGear() {
        val db = FingerprintDb.bundled
        assertTrue("Expected >= 2100 fingerprints, got ${db.size}", db.size >= 2100)
        assertTrue("Expected >= 1130 brands, got ${BrandDb.size}", BrandDb.size >= 1130)
        assertTrue("Expected >= 74 128-bit UUIDs, got ${DeviceDb.uuid128Count}", DeviceDb.uuid128Count >= 74)

        // 1. Weapon / firearm telemetry, ballistic optics & tactical weapon gear
        val yardarm = db.best(db.matchBle(null, false, listOf(0x025F), emptyList(), null))
        assertEquals("police", yardarm!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, yardarm.fp.grade)
        assertEquals(DeviceKind.LAW_ENFORCEMENT, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x025F to byteArrayOf(0x01))), null).kind)

        val sigSauer = db.best(db.matchBle(null, false, listOf(0x0B17), emptyList(), null))
        assertEquals("public_safety", sigSauer!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, sigSauer.fp.grade)
        assertEquals(DeviceKind.EMERGENCY, BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0B17 to byteArrayOf(0x01))), null).kind)

        assertEquals("public_safety", db.best(db.matchBle(null, false, listOf(0x0AF0), emptyList(), null))!!.fp.category) // Leupold
        assertEquals("public_safety", db.best(db.matchBle(null, false, emptyList(), listOf(0xFCF9), null))!!.fp.category)
        assertEquals("public_safety", db.best(db.matchBle(null, false, listOf(0x04CA), emptyList(), null))!!.fp.category) // Steiner-Optik
        assertEquals("public_safety", db.best(db.matchBle(null, false, listOf(0x0308), emptyList(), null))!!.fp.category) // SureFire
        assertEquals("public_safety", db.best(db.matchBle(null, false, listOf(0x0761), emptyList(), null))!!.fp.category) // MantisX
        assertEquals("public_safety", db.best(db.matchBle(null, false, emptyList(), emptyList(), "MantisX-01"))!!.fp.category)
        assertEquals("camera", db.best(db.matchWifi(null, "ATN_ThOR4_1234"))!!.fp.category)
        assertEquals("camera", db.best(db.matchWifi(null, "Pulsar_Thermion2"))!!.fp.category)

        // 2. Military / defence primes, tactical comms, EW/SIGINT, military UAVs & government gear
        assertEquals("military", db.best(db.matchWifi("00:90:25:11:22:33", "x"))!!.fp.category) // BAE Systems Australia
        assertEquals("military", db.best(db.matchWifi("98:49:E1:11:22:33", "x"))!!.fp.category) // Boeing Defence Australia
        assertEquals("military", db.best(db.matchWifi("00:07:EF:11:22:33", "x"))!!.fp.category) // Lockheed Martin Tactical
        assertEquals("military", db.best(db.matchWifi("00:14:8C:11:22:33", "x"))!!.fp.category) // General Dynamics Mission Systems
        assertEquals("military", db.best(db.matchWifi("00:00:8F:11:22:33", "x"))!!.fp.category) // Raytheon
        assertEquals("military", db.best(db.matchWifi("00:19:8A:11:22:33", "x"))!!.fp.category) // Northrop Grumman
        assertEquals("military", db.best(db.matchWifi("00:26:B3:11:22:33", "x"))!!.fp.category) // Thales Communications
        assertEquals("military", db.best(db.matchWifi("7C:05:1E:11:22:33", "x"))!!.fp.category) // Rafael
        assertEquals("military", db.best(db.matchWifi("00:1E:89:11:22:33", "x"))!!.fp.category) // CRFS RFeye SIGINT
        assertEquals("military", db.best(db.matchWifi("30:44:49:11:22:33", "x"))!!.fp.category) // PLATH COMINT/DF
        assertEquals("military", db.best(db.matchWifi("00:C0:ED:11:22:33", "x"))!!.fp.category) // US Army Electronic
        assertEquals("military", db.best(db.matchWifi("A0:41:A7:11:22:33", "x"))!!.fp.category) // NL Ministry of Defense
        assertEquals("military", db.best(db.matchBle(null, false, listOf(0x0B47), emptyList(), null))!!.fp.category) // Gentex / Ops-Core
        assertEquals("military", db.best(db.matchWifi("00:14:CF:11:22:33", "x"))!!.fp.category) // INVISIO tactical headset
        assertEquals("public_safety", db.best(db.matchBle(null, false, listOf(0x0A51), emptyList(), null))!!.fp.category) // CSIRO AU
        assertEquals("public_safety", db.best(db.matchWifi("00:40:4A:11:22:33", "x"))!!.fp.category) // West Australian Dept
        val trellis = db.best(db.matchWifi("00:1E:3F:11:22:33", "x")) // TrellisWare TW-950 MANET
        assertEquals("two_way_radio", trellis!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, trellis.fp.grade)
        val blackHornet = db.best(db.matchWifi("70:A6:6A:11:22:33", "x")) // Prox Dynamics Black Hornet nano-UAV
        assertEquals("drone", blackHornet!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, blackHornet.fp.grade)
        assertEquals("drone", db.best(db.matchWifi("7C:BF:88:11:22:33", "x"))!!.fp.category) // Mobilicom SkyHopper

        // 3. Household items (AU & Global) — clean identity labels, NEVER false-alert via db.best()
        fun assertHouseholdBle(cid: Int, expectedKind: DeviceKind, labelContains: String) {
            val matches = db.matchBle(null, false, listOf(cid), emptyList(), null)
            assertNull("Household CID 0x%04X must never alert".format(cid), db.best(matches))
            assertEquals("identity", matches.first().fp.category)
            assertTrue("Expected '$labelContains' in '${matches.first().fp.label}'", matches.first().fp.label.contains(labelContains, ignoreCase = true))
            assertEquals(expectedKind, BleFingerprinter.fingerprint(adv(mfr = mapOf(cid to byteArrayOf(0x01))), null).kind)
        }
        assertHouseholdBle(0x0BC1, DeviceKind.SMART_HOME, "Miele")
        assertHouseholdBle(0x0705, DeviceKind.SMART_HOME, "Electrolux")
        assertHouseholdBle(0x0C4F, DeviceKind.SMART_HOME, "SharkNinja")
        assertHouseholdBle(0x086E, DeviceKind.SMART_HOME, "Thermomix")
        assertHouseholdBle(0x0DF2, DeviceKind.SMART_HOME, "Weber")
        assertHouseholdBle(0x037B, DeviceKind.SMART_HOME, "MEATER")
        assertHouseholdBle(0x02B9, DeviceKind.SMART_HOME, "Rinnai")
        assertHouseholdBle(0x060F, DeviceKind.SMART_HOME, "Hue")
        assertHouseholdBle(0x0B27, DeviceKind.SMART_HOME, "Aqara")
        assertHouseholdBle(0x0FBB, DeviceKind.SMART_HOME, "Rollease")
        assertHouseholdBle(0x0374, DeviceKind.SMART_HOME, "Holman")
        assertHouseholdBle(0x0893, DeviceKind.SMART_HOME, "Maytronics")
        assertHouseholdBle(0x0C0A, DeviceKind.SMART_HOME, "Litter-Robot")
        assertHouseholdBle(0x0A69, DeviceKind.SMART_HOME, "SNOO")
        assertHouseholdBle(0x1142, DeviceKind.SMART_HOME, "Eight Sleep")
        assertHouseholdBle(0x0A8F, DeviceKind.SMART_HOME, "TOTO")
        assertHouseholdBle(0x0792, DeviceKind.SMART_HOME, "Cricut")

        // Household 128-bit UUIDs (MEATER & Weber iGrill) + Wi-Fi OUIs (iRobot, Roborock, Rheem AU, Starlink)
        assertEquals(DeviceKind.SMART_HOME, BleFingerprinter.fingerprint(adv(svc128 = setOf("a75cc7fc-c956-488f-ac2a-2dbc08b63a04")), null).kind)
        assertEquals(DeviceKind.SMART_HOME, BleFingerprinter.fingerprint(adv(svc128 = setOf("ada7590f-2e6d-469e-8f7b-1822b386a5e9")), null).kind)
        for ((oui, namePart) in listOf("50:14:79" to "Roomba", "24:9E:7D" to "Roborock", "50:98:F3" to "Rheem", "00:26:12" to "Starlink")) {
            val m = db.matchWifi("$oui:11:22:33", "HomeNet")
            assertNull("Household OUI $oui must never alert", db.best(m))
            assertTrue("Expected '$namePart' in '${m.first().fp.label}'", m.first().fp.label.contains(namePart, ignoreCase = true))
        }

        // Collision guards: DJI Phantom must stay DRONE (not Devialet), XL-200 must stay L3Harris radio (not Prusa)
        assertEquals("two_way_radio", db.best(db.matchBle(null, false, emptyList(), emptyList(), "XL-200"))!!.fp.category)
        assertEquals(DeviceKind.DRONE, BrandDb.match(name = "DJI Phantom 4")!!.kind)
    }
}
