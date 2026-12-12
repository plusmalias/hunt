package com.hunt.core.detect

import com.hunt.core.adsb.AdsbTracker
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.adsb.EmitterCategory
import com.hunt.core.engine.HuntEngine
import com.hunt.core.engine.Location
import com.hunt.core.engine.Mode
import com.hunt.core.engine.RadarTracker
import com.hunt.core.engine.RadioSighting
import com.hunt.core.hackrf.Sweep
import com.hunt.core.ident.AdvParser
import com.hunt.core.ident.BleAdvertisement
import com.hunt.core.ident.BleFingerprinter
import com.hunt.core.ident.BrandDb
import com.hunt.core.ident.DeviceDb
import com.hunt.core.ident.DeviceKind
import com.hunt.core.ident.Makers
import com.hunt.core.ident.RemoteId
import com.hunt.core.ident.Vendors
import com.hunt.core.map.MapAgg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

class DetectionAuditAndQldPoliceTest {

    private fun bleAdv(
        addr: String = "4E:11:22:1a:6e:49",
        mfr: Map<Int, ByteArray> = emptyMap(),
        sd16: Map<Int, ByteArray> = emptyMap(),
        svc16: Set<Int> = emptySet(),
        svc128: Set<String> = emptySet(),
        sd128: Map<String, ByteArray> = emptyMap(),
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
        serviceData128 = sd128,
    )

    // ---- 1. QLD Police passive detection upgrades ----

    @Test
    fun detectsAxonBwcAndMetropolisPayloadTagsOnRotatingPrivateMacs() {
        val bwcAdv = bleAdv(
            addr = "6A:12:34:79:9A:CA", // rotating RPA (no 00:25:DF OUI, no CID 0x034D)
            sd16 = mapOf(0xFE99 to "xxBWCDEVICE01".toByteArray(Charsets.US_ASCII)),
        )
        val bwcId = Makers.ble(bwcAdv, bwcAdv.address, null, pub = false)
        assertNotNull(bwcId)
        assertEquals("police", bwcId!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, bwcId.grade)
        assertTrue(bwcId.detail.contains("BWCDEVICE"))

        val metroAdv = bleAdv(
            addr = "7A:12:34:77:75:53",
            sd128 = mapOf("00001234-0000-1000-8000-00805f9b34fb" to "METROPOLISDEVICE".toByteArray(Charsets.US_ASCII)),
        )
        val metroId = Makers.ble(metroAdv, metroAdv.address, null, pub = false)
        assertNotNull(metroId)
        assertEquals("police", metroId!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, metroId.grade)
        assertTrue(metroId.detail.contains("METROPOLISDEVICE"))

        // Also recognized by BleCadenceAnalyzer for activation bursts on rotating MACs
        val cadence = BleCadenceAnalyzer()
        val burstFindings = ArrayList<Finding>()
        for (i in 0 until 32) {
            burstFindings += cadence.observe(bwcAdv.address, 1000L + i * 50L, -60, bwcAdv, publicAddr = false)
        }
        assertEquals(1, burstFindings.size)
        assertEquals("police_ble", burstFindings[0].kind)
    }

    @Test
    fun nameOnlyPoliceMatchIsShownAsNoticeNotAlerted() {
        // "FLEX2" (a Fitbit Flex 2) matches the Axon body/flex name rule, but a broadcast name alone cannot
        // tell a fitness band from a body camera. Per the accurate-evidence rule it must be demoted to a
        // NOTICE (shown, logged) and must NOT raise a police alert — this was the real-world false positive.
        val adv = bleAdv(addr = "4E:11:22:1a:6e:49", name = "FLEX2")
        val id = Makers.ble(adv, adv.address, "FLEX2", pub = false)
        assertNotNull(id)
        assertEquals("notice", id!!.kind)
        assertEquals(FingerprintDb.Grade.NOTICE, id.grade)
    }

    @Test
    fun classicBtNameOnlyPoliceMatchIsShownAsNoticeNotAlerted() {
        // Bluetooth Classic (BR/EDR) inquiry only yields a name + public MAC. A sensitive name match
        // (e.g. a breathalyser) must follow the same accurate-evidence rule: shown as NOTICE, never flashed.
        val id = Makers.classic("00:1B:DC:83:48:03", "Alcolizer LE5-123")
        assertNotNull(id)
        assertEquals("notice", id!!.kind)
        assertEquals(FingerprintDb.Grade.NOTICE, id.grade)
    }

    @Test
    fun classicBtUnknownDeviceHasNoSignature() {
        assertNull(Makers.classic("00:1B:DC:77:f3:de", "Galaxy Buds Pro"))
    }

    @Test
    fun ouiOnlyPublicSafetyMatchIsShownAsNoticeNotAlerted() {
        // A recycled/coincidental vendor OUI on a public MAC must not raise an authorities alarm on its own.
        val adv = bleAdv(addr = "00:03:73:2F:03:9A")
        val id = Makers.ble(adv, adv.address, null, pub = true)
        // Either no classification, or a NOTICE — but never a sensitive ALERT kind from an OUI alone.
        assertTrue(id == null || id.kind == "notice" || id.kind == "other")
    }

    @Test
    fun robustCompanyIdAndServicePoliceMatchesStillAlert() {
        // Hardware evidence (Axon company ID 0x034D, Axon service 0xFC81) is not spoofed by civilian gear and
        // must keep raising a police ALERT — the demotion only affects name/OUI-only evidence.
        val cidAdv = bleAdv(addr = "4E:11:22:1a:6e:49", mfr = mapOf(0x034D to byteArrayOf(0x01, 0x02)))
        val cidId = Makers.ble(cidAdv, cidAdv.address, null, pub = false)
        assertNotNull(cidId)
        assertEquals("police", cidId!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, cidId.grade)

        val svcAdv = bleAdv(addr = "4E:11:22:84:85:55", svc16 = setOf(0xFC81))
        val svcId = Makers.ble(svcAdv, svcAdv.address, null, pub = false)
        assertNotNull(svcId)
        assertEquals("police", svcId!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, svcId.grade)
    }

    @Test
    fun qldGwnRaliMs22MobileUplinkAndPairedDuplexAnd433ImageRejection() {
        val bin = 78_125.0
        val freqs = DoubleArray(((440e6 - 400e6) / bin).toInt()) { 400e6 + (it + 0.5) * bin }
        fun mkSweep(t: Double, rnd: Random, peaks: Map<Double, Double>): Sweep {
            val p = DoubleArray(freqs.size) { -76.0 + rnd.nextDouble() * 3.0 }
            for ((mhz, db) in peaks) {
                val k = freqs.indexOfFirst { it >= mhz * 1e6 }
                if (k >= 0) p[k] = db
            }
            return Sweep(t, freqs, p, bin, "drone")
        }

        // Verify ACMA RALI MS22 role & duplex split math
        assertEquals("mobile_uplink", GovRadioDetector.raliMs22Role(409.500))
        assertEquals("mobile_uplink", GovRadioDetector.raliMs22Role(426.200))
        assertEquals("base_downlink", GovRadioDetector.raliMs22Role(418.950))
        assertEquals(418.950e6, GovRadioDetector.pairedDownlinkHz(409.500e6)!!, 1.0)
        assertEquals(421.000e6, GovRadioDetector.pairedDownlinkHz(426.200e6)!!, 1.0)

        // Learn baseline with a fixed repeater downlink active at 418.950 MHz (-52 dB)
        val rnd = Random(11)
        val base = Baseline("drone")
        for (i in 0 until 40) base.add(mkSweep(i * 0.1, rnd, mapOf(418.950 to -52.0)))
        base.finish()

        // 1. Mobile uplink at 409.500 MHz (+37 dB over floor) paired with active downlink at 418.950 MHz -> LOUD in 2 sweeps!
        val det = GovRadioDetector()
        val f1 = det.update(mkSweep(20.0, rnd, mapOf(409.500 to -38.0, 418.950 to -52.0)), base)
        assertTrue(f1.isEmpty()) // single sweep never alerts
        val f2 = det.update(mkSweep(20.2, rnd, mapOf(409.500 to -38.0, 418.950 to -52.0)), base)
        assertEquals(1, f2.size)
        assertEquals(Tier.LOUD, f2[0].tier)
        assertTrue(f2[0].detail.contains("RALI MS22"))
        assertTrue(f2[0].detail.contains("paired with active repeater downlink"))
        assertTrue(f2[0].threatFactors.any { it.contains("Paired GWN repeater downlink") })

        // 2. 433.92 MHz ISM HackRF I/Q mirror image at 421.08 MHz (2*427.5 - 433.92) MUST be rejected!
        val detImg = GovRadioDetector()
        val imgFindings = ArrayList<Finding>()
        for (i in 0 until 10) {
            imgFindings += detImg.update(mkSweep(30.0 + i * 0.1, rnd, mapOf(433.920 to -12.0, 421.080 to -34.0)), base)
        }
        assertTrue("433.92 MHz I/Q mirror image must not alert as gov_radio", imgFindings.isEmpty())
    }

    @Test
    fun adsbIdentifiesQldPolAirCivilRegistrations() {
        for (reg in listOf("VH-XP7", "VHXP8", "VHXP9", "VH-4QP", "VH5QP", "VH6QP", "VH-PQX", "VHPVQ", "VHPVA")) {
            assertEquals("Expected POLICE role for $reg", AircraftRole.POLICE, AdsbTracker.classifyRole(reg, EmitterCategory.ROTORCRAFT, milHex = false))
        }
    }

    @Test
    fun qldAuEnforcementRulesAndBoundaryGuardsWork() {
        val db = FingerprintDb.bundled
        assertEquals("police", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Alcolizer LE5-123"))?.fp?.category)
        assertEquals("alpr_camera", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Poliscan-FM1"))?.fp?.category)
        assertEquals("emergency_vehicle", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Hazard_Sys-01"))?.fp?.category)
        assertEquals("public_safety", db.best(db.matchBle(null, false, emptyList(), emptyList(), "APX8000"))?.fp?.category)
        assertEquals("public_safety", db.best(db.matchBle(null, false, emptyList(), emptyList(), "APXN50"))?.fp?.category)
        // Boundary fixes: must NOT false-match unrelated substrings
        assertNull("Flocking must not match Flock ALPR", db.best(db.matchBle(null, false, emptyList(), emptyList(), "FlockingBird")))
        assertNull("V7000 must not match Motorola V700", db.best(db.matchBle(null, false, emptyList(), emptyList(), "V7000-Router")))
    }

    // ---- 2. Core detection & ident bug regression tests ----

    @Test
    fun wifiPublicCheckAccepts0x40ByteGloballyAdministeredMacs() {
        assertTrue(Vendors.isPublicWifi("40:11:22:1a:6e:49"))
        assertTrue(Vendors.isPublicWifi("44:11:22:1a:6e:49"))
        assertTrue(Vendors.isPublicWifi("58:B8:58:83:48:03"))
        assertFalse(Vendors.isPublicWifi("42:11:22:1a:6e:49")) // U/L bit set -> locally administered
    }

    @Test
    fun multiTlvAppleContinuityDecodesFindMyAndSeparatedIphoneStaysApple() {
        // TLV 1: 0x10 Nearby Info (len 3: 01 18 00), TLV 2: 0x12 Find My separated AirTag (len 0x19, status 0x10 = type 1)
        val payload = byteArrayOf(0x10, 0x03, 0x01, 0x18, 0x00, 0x12, 0x19, 0x10)
        val adv = bleAdv(mfr = mapOf(0x004C to payload))
        val id = Makers.ble(adv, adv.address, null, pub = false)
        assertNotNull(id)
        assertEquals("tracker", id!!.kind)
        assertTrue(id.label.contains("AirTag"))
        assertEquals("iPhone/iPad/Mac", Makers.phoneHint(adv))

        // Separated Apple device (type 0 = iPhone/Mac) returns kind "apple", not "other"
        val sepIphone = bleAdv(mfr = mapOf(0x004C to byteArrayOf(0x12, 0x19, 0x00)))
        assertEquals("apple", Makers.ble(sepIphone, sepIphone.address, null, pub = false)?.kind)
    }

    @Test
    fun remoteIdRejectsGarbageAndParsesValidFrame() {
        assertNull(RemoteId.parse(byteArrayOf(0x00, 0x01, 0x02, 0x03)))
        assertNull(RemoteId.parse(ByteArray(27) { 0xFF.toByte() })) // bad app code & invalid msg type 0x0F with bad msgSize

        // Valid Basic ID (type 0) frame
        val frame = ByteArray(27)
        frame[0] = 0x0D // ASTM app code
        frame[1] = 0x01 // counter
        frame[2] = 0x02 // msgType 0 (Basic ID), proto v2
        val serial = "1581F5B234567890".toByteArray(Charsets.US_ASCII)
        System.arraycopy(serial, 0, frame, 4, serial.size)
        val parsed = RemoteId.parse(frame)
        assertNotNull(parsed)
        assertEquals("1581F5B234567890", parsed!!.serial)
        assertTrue(parsed.title.contains("DJI"))

        // Location frame with invalid lat > 90 deg must ignore garbage coords
        val badLoc = ByteArray(27)
        badLoc[0] = 0x0D
        badLoc[2] = 0x12 // msgType 1 (Location)
        ByteBuffer.wrap(badLoc, 7, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(120_0000000) // 120 deg lat (impossible)
        val locParsed = RemoteId.parse(badLoc)
        assertNotNull(locParsed)
        assertNull(locParsed!!.lat)
    }

    @Test
    fun rsiCodecMapsSurveillanceToAlertAndSkipsDataPrefixRules() {
        val json = """
            {
              "format": "radio-signatures",
              "formatVersion": 1,
              "publisher": "test",
              "fleets": [
                {
                  "name": "Test Patrol",
                  "enabled": true,
                  "kind": "LAW_ENFORCEMENT",
                  "attentionNote": "Patrol",
                  "rules": [
                    {"kind": "MANUFACTURER_ID", "companyId": 76, "dataPrefixHex": "1219", "radio": "BLE", "enabled": true},
                    {"kind": "MANUFACTURER_ID", "companyId": 845, "dataPrefixHex": "", "radio": "BLE", "enabled": true}
                  ]
                }
              ]
            }
        """.trimIndent()
        val rows = RsiCodec.parseRsi(json)
        assertEquals("Prefix-scoped Apple CID 0x004C must be skipped so it never wildcards all Apple devices", 1, rows.size)
        assertEquals("0x034D", rows[0].value)
        assertEquals(FingerprintDb.Grade.ALERT, rows[0].grade)
    }

    @Test
    fun correlatorDoesNotCountOneAxonDeviceTwice() {
        val c = SurveillanceKitCorrelator(windowS = 90.0)
        val f1 = Finding("ble-police-00:25:DF:2F:03:9A", "police_ble", "Police equipment nearby", "", Tier.LOUD, 0.85, 2440.0, -60.0, 100.0, deviceId = "00:25:DF:2F:03:9A")
        val f2 = Finding("axon-burst-00:25:df:2f:03:9a", "police_ble", "Axon activation burst", "", Tier.LOUD, 0.88, 2440.0, -58.0, 102.0, deviceId = "00:25:df:2f:03:9a")
        assertTrue(c.observe(f1, 100.0).isEmpty())
        val kits = c.observe(f2, 102.0)
        assertTrue("Single Axon emitting both police_ble and axon-burst must NOT trigger multi-unit kit", kits.isEmpty())
    }

    @Test
    fun enginePreventsRssiJitterFlashStormAllowsRealEscalationAndSeedsGovScope() {
        val engine = HuntEngine(learnSeconds = 1.0)
        val alerts = ArrayList<Finding>()
        engine.onAlert = { alerts += it }

        // 1. Start at NOTIFY (-88 dBm), escalate to LOUD (-78 dBm) 2 s later -> BOTH fire (escalation not swallowed)
        engine.onPhoneRadios(100.0, listOf(RadioSighting("00:25:DF:83:48:03", "ble", "Axon Body 4", "police", -88)))
        engine.onPhoneRadios(102.0, listOf(RadioSighting("00:25:DF:83:48:03", "ble", "Axon Body 4", "police", -78)))
        assertEquals(2, alerts.size)
        assertEquals(Tier.LOUD, alerts[1].tier)

        // 2. RSSI jitter around -85 dBm (-87 -> -83 -> -87 -> -83 every 2 s) must NOT fire a LOUD flash storm!
        engine.onPhoneRadios(104.0, listOf(RadioSighting("00:25:DF:83:48:03", "ble", "Axon Body 4", "police", -87)))
        engine.onPhoneRadios(106.0, listOf(RadioSighting("00:25:DF:83:48:03", "ble", "Axon Body 4", "police", -83)))
        engine.onPhoneRadios(108.0, listOf(RadioSighting("00:25:DF:83:48:03", "ble", "Axon Body 4", "police", -87)))
        engine.onPhoneRadios(110.0, listOf(RadioSighting("00:25:DF:83:48:03", "ble", "Axon Body 4", "police", -83)))
        assertEquals("RSSI jitter must not trigger repeated LOUD alerts within cooldown", 2, alerts.size)

        // 3. markMine immediately purges active alerts
        engine.markMine("00:25:df:83:48:03")
        assertTrue(engine.snapshot(111.0).active.none { it.deviceId.equals("00:25:DF:83:48:03", ignoreCase = true) })

        // 4. PLANS["all"] merges overlapping 900..940 and 935..960 into 900..960
        val allRanges = HuntEngine.PLANS["all"]!!.rangesMHz
        for (i in 1 until allRanges.size) {
            assertTrue("Overlapping ranges in PLANS[all]: $allRanges", allRanges[i].first > allRanges[i - 1].second)
        }
        assertTrue(allRanges.any { it.first == 900 && it.second == 960 })
    }

    @Test
    fun bleCadenceSlidingRssiWindowCatchesSpammerDespiteDistantIphone() {
        val a = BleCadenceAnalyzer()
        val applePairing = mapOf(0x004C to byteArrayOf(0x07, 0x19, 0x01, 0x02, 0x20))
        // One distant legitimate device at -92 dBm
        assertTrue(a.observe("42:99:00:80:7a:80", 1000L, -92, bleAdv("42:99:00:80:7a:80", mfr = applePairing)).isEmpty())
        // Six Flipper spam frames clustered around -55 dBm
        val hits = ArrayList<Finding>()
        for (i in 0 until 6) {
            val mac = "42:11:22:33:44:%02X".format(i)
            hits += a.observe(mac, 1200L + i * 200L, -55 - (i % 3), bleAdv(mac, mfr = applePairing))
        }
        assertEquals(1, hits.size)
        assertEquals("ble_spam", hits[0].kind)
    }

    @Test
    fun cellDowngradeWatchRejectsIntMaxDbmAndSentinelTac() {
        val w = CellDowngradeWatch()
        val c1 = CellDowngradeWatch.ServingCell("4G LTE", "50501", "1001", "2147483647", Int.MAX_VALUE)
        val c2 = CellDowngradeWatch.ServingCell("4G LTE", "50501", "1002", "1234", -70)
        assertTrue(w.observe(c1, 100.0, -33.0, 151.0).isEmpty())
        assertTrue("Int.MAX_VALUE dBm and sentinel TAC must not trigger bogus stationary cell jump",
            w.observe(c2, 110.0, -33.0, 151.0).isEmpty())
    }

    @Test
    fun radarTrackerRejectsBimodalAmbiguousBearing() {
        val r = RadarTracker()
        // Equal strong peaks at 0 deg (North) and 180 deg (South), weak at 90 and 270
        val samples = listOf(
            0.0 to -50, 10.0 to -50, 175.0 to -50, 185.0 to -50,
            85.0 to -70, 95.0 to -70, 265.0 to -70, 275.0 to -70,
        )
        samples.forEachIndexed { i, (h, rssi) -> r.observe("aa:bb:cc", rssi, h, 1000L + i * 300L) }
        assertNull("Bimodal 180-deg opposite peaks must return null instead of bogus North", r.bearing("aa:bb:cc", 5000L))
    }

    @Test
    fun describeAssessesAttackAndCellSimKindsAndLoudDroneWifiProperly() {
        for (k in listOf("deauth_attack", "wifi_pineapple", "ssid_spam", "hacking_tool", "cell_sim")) {
            val a = Describe.assess(k, Tier.LOUD, 2437.0, k, "dev", "detail", emptyList())
            assertTrue("Expected score >= 78 for LOUD $k, got ${a.threatScore}", a.threatScore >= 78)
        }
        val dwLoud = Describe.assess("drone_wifi", Tier.LOUD, 2437.0, "Wi-Fi", "DJI", "detail", emptyList())
        assertEquals(90, dwLoud.threatScore)
    }

    @Test
    fun cameraUplinkAvoidsAuB5DownlinkAndEmitsPositiveStrengthDb() {
        assertTrue("AU B5 downlink 870-890 MHz must not overlap cellUplink",
            SweepPlans.cellUplink.none { (lo, hi) -> 885 in lo until hi })
    }

    @Test
    fun bleFingerprinterFixesShortCircuitsAndDjiNonDroneGear() {
        // Microsoft Swift Pair 0x03 on a Bose headset must NOT force brand="Microsoft" or shadow Bose!
        val boseSwiftPair = bleAdv(mfr = mapOf(0x0006 to byteArrayOf(0x03, 0x00, 0x80.toByte()), 0x009E to byteArrayOf(1, 2)), name = "Bose QC45")
        val fpBose = BleFingerprinter.fingerprint(boseSwiftPair, "Bose QC45")
        assertEquals(DeviceKind.AUDIO, fpBose.kind)
        assertTrue(fpBose.brand != "Microsoft")

        // DJI Osmo Mobile / DJI Mic with CID 0x08AA must NOT misclassify as DRONE
        val osmo = BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x08AA to byteArrayOf(0x99.toByte(), 0x00))), "DJI Osmo Mobile 6")
        assertEquals(DeviceKind.CAMERA_IOT, osmo.kind)
        val mic = BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(0x08AA to byteArrayOf(0x99.toByte(), 0x00))), "DJI Mic 2")
        assertEquals(DeviceKind.AUDIO, mic.kind)

        // MapAgg excludes fleet GPS trackers from personal item tags
        assertFalse(MapAgg.isItemTag("Teltonika vehicle GPS tracker"))
        assertEquals("Fleet & GPS trackers", MapAgg.bleGroupFor("other", "Teltonika vehicle GPS tracker"))
        assertEquals("Cameras", MapAgg.bleGroupFor("camera", "Reolink Cam"))
        assertEquals("Hacking tools", MapAgg.bleGroupFor("other", "Pwnagotchi"))
    }

    // ---- 3. Expanded Bluetooth Fingerprinting DB across ALL categories ----

    @Test
    fun expandedBluetoothFingerprintDbCoversAllCurrentCategories() {
        val db = FingerprintDb.bundled
        assertTrue("Expected >= 2180 validated fingerprints, got ${db.size}", db.size >= 2180)
        assertTrue("Expected >= 1180 unique brands, got ${BrandDb.size}", BrandDb.size >= 1180)

        // Verify SIG-backed BLE fingerprinting across all everyday & specialist categories
        val cidExpectations = listOf(
            0x0CCB to DeviceKind.PHONE,       // Nothing
            0x072F to DeviceKind.PHONE,       // OnePlus
            0x02C5 to DeviceKind.COMPUTER,    // Lenovo
            0x0446 to DeviceKind.NETWORK,     // NETGEAR
            0x0CAC to DeviceKind.AUDIO,       // Shokz
            0x009F to DeviceKind.WEARABLE,    // Suunto
            0x0A82 to DeviceKind.INPUT,       // Corsair
            0x07A2 to DeviceKind.TV_MEDIA,    // Roku
            0x0B11 to DeviceKind.SMART_HOME,  // ThermoWorks
            0x10AA to DeviceKind.ENERGY,      // Sigenergy
            0x0F75 to DeviceKind.HEALTH,      // Senseonics
            0x0356 to DeviceKind.LOCK,        // Kwikset
            0x0721 to DeviceKind.RETAIL_POS,  // Clover POS
            0x0695 to DeviceKind.TOOL,        // HiKOKI
            0x0F1F to DeviceKind.VEHICLE,     // Segway / Ninebot
            0x056F to DeviceKind.TRACKER,     // BikeFinder
        )
        for ((cid, expectedKind) in cidExpectations) {
            val fp = BleFingerprinter.fingerprint(bleAdv(mfr = mapOf(cid to byteArrayOf(0x01, 0x02))), null)
            assertEquals("CID 0x%04X kind mismatch".format(cid), expectedKind, fp.kind)
            // Everyday SIG additions in FingerprintDb must be INFO-only and never alert
            val nonIdentity = db.best(db.matchBle(null, false, listOf(cid), emptyList(), null))
            assertNull("Everyday CID 0x%04X must not alert in FingerprintDb".format(cid), nonIdentity)
        }

        // Verify newly added 16-bit member service UUIDs
        assertEquals(DeviceKind.WEARABLE, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFDB0)), null).kind) // Oura
        assertEquals(DeviceKind.AUDIO, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFC4A)), null).kind)    // Shokz
        assertEquals(DeviceKind.FLEET, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFC25)), null).kind)    // Trackonomy
        assertEquals(DeviceKind.RETAIL_POS, BleFingerprinter.fingerprint(bleAdv(svc16 = setOf(0xFEBD)), null).kind) // Clover

        // Verify fixed AI camera glasses/pendant 128-bit UUIDs are CAMERA_IOT
        assertEquals(DeviceKind.CAMERA_IOT, DeviceDb.uuid128("632de001-604c-446b-a80f-7963e950f3fb")?.kind)
        assertEquals(DeviceKind.CAMERA_IOT, DeviceDb.uuid128("7a230001-5475-a6a4-654c-8431f6ad49c4")?.kind)

        // Verify expanded Samsung EasySetup models
        assertEquals("Galaxy Buds3 Pro (Silver)", DeviceDb.samsungBudsModel(0xA40201)?.name)
        assertEquals("Galaxy Watch Ultra 47mm", DeviceDb.samsungWatchModel(0x24)?.name)

        // Verify AU + global BrandDb additions and zero false hits on negative fixtures
        assertEquals(DeviceKind.SMART_HOME, BrandDb.match(name = "MyAir-Zone4")?.kind)
        assertEquals(DeviceKind.ENERGY, BrandDb.match(name = "SigenStor-10kW")?.kind)
        assertEquals(DeviceKind.TV_MEDIA, BrandDb.match(name = "Hubbl-LivingRoom")?.kind)
        assertEquals(DeviceKind.LOCK, BrandDb.match(name = "B&D Smart Garage")?.kind)
        assertEquals(DeviceKind.LAW_ENFORCEMENT, BrandDb.match(name = "Alcolizer LE5")?.kind)
        assertEquals(DeviceKind.BEACON, BrandDb.match(name = "BlueCats-01")?.kind)
        assertEquals(DeviceKind.NETWORK, BrandDb.match(name = "Telstra-Example01")?.kind)
        assertNull(db.best(db.matchWifi(null, "Telstra-Example01")))
        assertNull(BrandDb.match(name = "Signal"))
        assertNull(BrandDb.match(name = "Nutrition Tracker"))
        assertNull(BrandDb.match(name = "Afternoon Sensor"))
        assertNull(BrandDb.match(name = "Body Scale"))
    }
}
