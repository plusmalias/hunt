package com.hunt.core.detect

import com.hunt.core.adsb.AdsbMessage
import com.hunt.core.adsb.AdsbTracker
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.adsb.EmitterCategory
import com.hunt.core.engine.HuntEngine
import com.hunt.core.engine.Location
import com.hunt.core.engine.RadioSighting
import com.hunt.core.ident.BleAdvertisement
import com.hunt.core.ident.BleFingerprinter
import com.hunt.core.ident.BrandDb
import com.hunt.core.ident.DeviceDb
import com.hunt.core.ident.DeviceKind
import com.hunt.core.ident.Makers
import com.hunt.core.ident.WifiFingerprinter
import com.hunt.core.map.MapAgg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end TDD suite verifying:
 * 1. Live drive-past alerting for Police, Ambulance/EMS, Fire Trucks, Military, and Surveillance Hubs.
 * 2. Expanded Police / Fire / Ambulance / Drone / Surveillance-Hub / Military SIG+IEEE fingerprints.
 * 3. Australian / Australian regional landscape categories (Agriculture, Marine, Weather & Flood, Roads & Industrial)
 *    with zero false threat alerts on everyday regional infrastructure.
 * 4. Expanded ADF military & QGAir rescue 1090 MHz ADS-B detection.
 */
class EmergencyMilitaryLandscapeTest {

    private fun adv(
        addr: String = "4E:11:22:1a:6e:49",
        name: String? = null,
        mfr: Map<Int, ByteArray> = emptyMap(),
        svc16: List<Int> = emptyList(),
        sd16: Map<Int, ByteArray> = emptyMap(),
        svc128: List<String> = emptyList(),
    ) = BleAdvertisement(
        address = addr,
        rssi = -76,
        localName = name,
        flags = 0x06,
        serviceUuids16 = svc16.toSet(),
        serviceUuids128 = svc128.toSet(),
        serviceData16 = sd16,
        manufacturerData = mfr,
        manufacturerRecords = mfr.entries.map { it.key to it.value },
        timestampMs = 1_000_000L,
    )

    @Test
    fun liveDrivePastAlertsFireForPoliceAmbulanceAndFireTruck() {
        val db = FingerprintDb.bundled

        // 1. Police patrol car (Axon Body/Fleet)
        val axonMatch = Makers.ble(adv(mfr = mapOf(0x034D to byteArrayOf(0x01))), "4E:11:22:c0:33:99", null, false)
        assertNotNull(axonMatch)
        assertEquals("police", axonMatch!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, axonMatch.grade)

        // 2. Ambulance / EMS (QAS ZOLL X Series 0xFE22, Stryker Power-PRO / LIFEPAK 0x0A5F, Corpuls3)
        val zollMatch = Makers.ble(adv(svc16 = listOf(0xFE22)), "4E:11:22:35:16:de", null, false)
        assertNotNull("ZOLL defibrillator must identify for drive-past ambulance alert", zollMatch)
        assertEquals("ambulance", zollMatch!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, zollMatch.grade)

        val strykerMatch = Makers.ble(adv(mfr = mapOf(0x0A5F to byteArrayOf(0x01))), "4E:11:22:7e:aa:84", null, false)
        assertNotNull("Stryker ambulance cot/LIFEPAK must identify for ambulance alert", strykerMatch)
        assertEquals("ambulance", strykerMatch!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, strykerMatch.grade)

        // Accurate-evidence rule: a broadcast NAME alone cannot raise an authorities alarm (a civilian device
        // can advertise any name). Corpuls3 identified by name is shown as a NOTICE, not a loud ambulance alert;
        // real ambulance gear still alerts on hardware evidence (ZOLL service / Stryker CID above).
        val corpulsMatch = Makers.ble(adv(name = "corpuls3-4021"), "4E:11:22:16:fc:96", "corpuls3-4021", false)
        assertNotNull("Corpuls3 monitor/defib must still be identified (shown)", corpulsMatch)
        assertEquals("notice", corpulsMatch!!.kind)
        assertEquals(FingerprintDb.Grade.NOTICE, corpulsMatch.grade)

        // 3. Fire Truck / Rescue (QFD MSA M1/G1 SCBA 0x01A4, Dräger PSS SCBA 0x04BC, Rosenbauer / Scott Sight)
        val msaMatch = Makers.ble(adv(mfr = mapOf(0x01A4 to byteArrayOf(0x01))), "4E:11:22:bb:d8:af", null, false)
        assertNotNull("MSA SCBA must identify for drive-past fire truck alert", msaMatch)
        assertEquals("fire_rescue", msaMatch!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, msaMatch.grade)

        val dragerMatch = Makers.ble(adv(mfr = mapOf(0x04BC to byteArrayOf(0x01))), "4E:11:22:21:a3:f4", null, false)
        assertNotNull("Dräger SCBA must identify for drive-past fire truck alert", dragerMatch)
        assertEquals("fire_rescue", dragerMatch!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, dragerMatch.grade)

        val rosenbauerWifi = Makers.wifi("Rosenbauer-EMEREC-04", "06:11:22:68:14:45")
        assertNotNull("Rosenbauer fire appliance Wi-Fi must identify as fire_rescue", rosenbauerWifi)
        assertEquals("fire_rescue", rosenbauerWifi!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, rosenbauerWifi.grade)

        // Verify HuntEngine emits immediate drive-past live alerts at highway passing RSSI (-80 dBm)
        val engine = HuntEngine()
        val alerts = ArrayList<Finding>()
        engine.onAlert = { alerts += it }

        engine.onPhoneRadios(
            now = 100.0,
            seen = listOf(
                RadioSighting("4E:11:22:c0:33:99", "ble", axonMatch.label, axonMatch.kind, -82, axonMatch.detail),
                RadioSighting("4E:11:22:35:16:de", "ble", zollMatch.label, zollMatch.kind, -80, zollMatch.detail),
                RadioSighting("4E:11:22:bb:d8:af", "ble", msaMatch.label, msaMatch.kind, -80, msaMatch.detail),
            ),
        )

        val policeAlert = alerts.firstOrNull { it.kind == "police_ble" }
        val amboAlert = alerts.firstOrNull { it.kind == "ambulance_ble" }
        val fireAlert = alerts.firstOrNull { it.kind == "fire_ble" }
        assertNotNull("Passing Police car must trigger live alert", policeAlert)
        assertNotNull("Passing Ambulance must trigger live alert", amboAlert)
        assertNotNull("Passing Fire truck must trigger live alert", fireAlert)
        assertEquals(Tier.LOUD, policeAlert!!.tier)
        assertEquals(Tier.LOUD, amboAlert!!.tier)
        assertEquals(Tier.LOUD, fireAlert!!.tier)
        assertEquals(Category.POLICE, Category.of(policeAlert.kind))
        assertEquals(Category.AMBULANCE, Category.of(amboAlert.kind))
        assertEquals(Category.FIRE_RESCUE, Category.of(fireAlert.kind))

        // Single fire truck with 2 MSA SCBAs must NOT falsely trigger "Multiple police units"
        val fireOnlyEngine = HuntEngine()
        val fireAlerts = ArrayList<Finding>()
        fireOnlyEngine.onAlert = { fireAlerts += it }
        fireOnlyEngine.onPhoneRadios(
            now = 200.0,
            seen = listOf(
                RadioSighting("4E:11:22:8e:cd:c2", "ble", "MSA firefighter SCBA", "fire_rescue", -75, "Matched CID 0x01A4"),
                RadioSighting("4E:11:22:c5:e2:e0", "ble", "MSA firefighter SCBA", "fire_rescue", -77, "Matched CID 0x01A4"),
            ),
        )
        assertFalse(
            "Two SCBAs on one fire truck must not claim multiple police units",
            fireAlerts.any { it.key == "kit-police-multi" },
        )

        // Everyday hospital / personal medical gear must still NEVER alert as an ambulance
        assertNull("ResMed CPAP must not alert as ambulance", db.best(db.matchBle(null, false, listOf(0x00BD), emptyList(), null)))
        assertNull("Omron BP monitor must not alert as ambulance", db.best(db.matchBle(null, false, listOf(0x020E), emptyList(), null)))
    }

    @Test
    fun fingerprintsSurveillanceHubPoliceStationAndCorrelatesCluster() {
        val db = FingerprintDb.bundled

        // Police station / surveillance hub gear (Genetec, Milestone, Gallagher, Inner Range, Axon Dock, Cellebrite)
        assertEquals("surveillance_hub", db.best(db.matchWifi("00:50:C2:83:48:03", "Genetec-Streamvault"))?.fp?.category)
        assertEquals("surveillance_hub", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Axon-Dock-Bay4"))?.fp?.category)
        assertEquals("surveillance_hub", db.best(db.matchWifi(null, "Milestone-XProtect-HQ"))?.fp?.category)
        assertEquals("surveillance_hub", db.best(db.matchWifi(null, "Gallagher-Command-01"))?.fp?.category)
        assertEquals("surveillance_hub", db.best(db.matchWifi(null, "InnerRange-Integriti"))?.fp?.category)
        assertEquals("surveillance_hub", db.best(db.matchWifi(null, "AddInsight-WTS-04"))?.fp?.category)

        // Name-only match is shown as a NOTICE, not a loud surveillance alarm (accurate-evidence rule): a name
        // like "Axon-Dock-Bay4" can't be told from a civilian device choosing the same name. The DB still
        // classifies it (category surveillance_hub) and it stays visible; hardware evidence would alert.
        val dockId = Makers.ble(adv(name = "Axon-Dock-Bay4"), "4E:11:22:8c:9e:c3", "Axon-Dock-Bay4", false)
        assertNotNull(dockId)
        assertEquals("notice", dockId!!.kind)
        assertEquals(FingerprintDb.Grade.NOTICE, dockId.grade)

        // HuntEngine + SurveillanceKitCorrelator emit surveillance_hub and correlate multi-signal hub
        val engine = HuntEngine()
        val alerts = ArrayList<Finding>()
        engine.onAlert = { alerts += it }
        engine.onPhoneRadios(
            now = 300.0,
            seen = listOf(
                RadioSighting("4E:11:22:8c:9e:c3", "ble", "Axon Evidence Dock", "surveillance_hub", -65, "Matched name"),
                RadioSighting("02:11:22:7b:14:31", "wifi", "Genetec Security Center / Streamvault", "surveillance_hub", -64, "Matched SSID"),
            ),
        )
        assertTrue(alerts.any { it.kind == "surveillance_hub" })
        assertTrue(
            "Co-located station/hub signals should correlate into kit-surv-hub",
            engine.snapshot(301.0).active.any { it.key == "kit-surv-hub" },
        )
        assertEquals(Category.SURVEILLANCE_HUB, Category.of("surveillance_hub"))
    }

    @Test
    fun fingerprintsMilitaryGearAndAdfNorthQldAdsb() {
        val db = FingerprintDb.bundled

        // Military BLE + Wi-Fi fingerprints (Australian & allied defence)
        assertEquals("military", db.best(db.matchWifi("00:90:25:83:48:03", "x"))?.fp?.category) // BAE Systems Australia
        assertEquals("military", db.best(db.matchWifi("98:49:E1:83:48:03", "x"))?.fp?.category) // Boeing Defence Australia
        assertEquals("military", db.best(db.matchBle(null, false, listOf(0x0D46), emptyList(), null))?.fp?.category) // Thales
        assertEquals("military", db.best(db.matchBle(null, false, listOf(0x0B47), emptyList(), null))?.fp?.category) // Gentex / Ops-Core
        assertEquals("military", db.best(db.matchBle(null, false, listOf(0x0CCC), emptyList(), null))?.fp?.category) // Kord Defence AU
        assertEquals("military", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Codan-Sentry-6161"))?.fp?.category)
        assertEquals("military", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Barrett-4050"))?.fp?.category)
        assertEquals("military", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Silvus-SC4200"))?.fp?.category)
        assertEquals("military", db.best(db.matchWifi(null, "Anduril-Sentry-01"))?.fp?.category)

        val thalesId = Makers.ble(adv(mfr = mapOf(0x0D46 to byteArrayOf(0x01))), "4E:11:22:14:bd:6b", null, false)
        assertNotNull(thalesId)
        assertEquals("military", thalesId!!.kind)
        assertEquals(FingerprintDb.Grade.ALERT, thalesId.grade)

        val engine = HuntEngine()
        val alerts = ArrayList<Finding>()
        engine.onAlert = { alerts += it }
        engine.onPhoneRadios(
            now = 400.0,
            seen = listOf(RadioSighting("4E:11:22:14:bd:6b", "ble", thalesId.label, thalesId.kind, -78, thalesId.detail)),
        )
        val milAlert = alerts.firstOrNull { it.kind == "military_ble" }
        assertNotNull("Military equipment sighting should alert", milAlert)
        assertEquals(Category.MILITARY, Category.of(milAlert!!.kind))

        // ADF / RAAF / Army Aviation ADS-B callsigns + QGAir Rescue 510/520
        assertEquals(AircraftRole.MILITARY, AdsbTracker.classifyRole("WALLABY1", EmitterCategory.LARGE, false))
        assertEquals(AircraftRole.MILITARY, AdsbTracker.classifyRole("STALLION2", EmitterCategory.HEAVY, false))
        assertEquals(AircraftRole.MILITARY, AdsbTracker.classifyRole("BLACKCAT3", EmitterCategory.LARGE, false))
        assertEquals(AircraftRole.MILITARY, AdsbTracker.classifyRole("TAIPAN1", EmitterCategory.ROTORCRAFT, false))
        assertEquals(AircraftRole.MILITARY, AdsbTracker.classifyRole("CHINOOK2", EmitterCategory.ROTORCRAFT, false))
        assertEquals(AircraftRole.MILITARY, AdsbTracker.classifyRole("APACHE1", EmitterCategory.ROTORCRAFT, false))
        assertEquals(AircraftRole.EMERGENCY, AdsbTracker.classifyRole("RSCU510", EmitterCategory.ROTORCRAFT, false))
        assertEquals(AircraftRole.EMERGENCY, AdsbTracker.classifyRole("RSCU520", EmitterCategory.ROTORCRAFT, false))
        assertEquals(AircraftRole.EMERGENCY, AdsbTracker.classifyRole("VHEZJ", EmitterCategory.ROTORCRAFT, false))
        assertEquals(AircraftRole.EMERGENCY, AdsbTracker.classifyRole("VHEGK", EmitterCategory.ROTORCRAFT, false))

        // Close low-altitude ADF military flight alerts as aircraft_military (Category.MILITARY)
        val tracker = AdsbTracker()
        val ref = Location(-27.4600, 153.0300, 5.0)
        val dLat = 360.0 / 60.0
        val cprLat = ((((ref.lat % dLat) + dLat) % dLat) / dLat * 131072.0).toInt()
        val dLon = 360.0 / com.hunt.core.adsb.AdsbDecoder.nl(ref.lat)
        val cprLon = ((((ref.lon % dLon) + dLon) % dLon) / dLon * 131072.0).toInt()
        tracker.observe(
            AdsbMessage.Identification("7CF812", df = 17, typeCode = 4, levelDbfs = -20.0, callsign = "TAIPAN1", category = EmitterCategory.ROTORCRAFT),
            10.0, ref,
        )
        val (_, milFlightAlert) = tracker.observe(
            AdsbMessage.AirbornePosition("7CF812", df = 17, typeCode = 11, levelDbfs = -18.0, altitudeFt = 1500, gnssAltitude = false, cprOdd = false, cprLat = cprLat, cprLon = cprLon),
            11.0, ref,
        )
        assertNotNull("Close low-altitude ADF military flight must emit aircraft_military alert", milFlightAlert)
        assertEquals("aircraft_military", milFlightAlert!!.kind)
        assertEquals(Tier.NOTIFY, milFlightAlert.tier)
        assertEquals(Category.MILITARY, Category.of(milFlightAlert.kind))
        assertEquals(AircraftRole.MILITARY, tracker.snapshot(12.0).first().role)

        // High-altitude military cruise transit (34,000 ft) must NOT spam alerts
        val trackerHigh = AdsbTracker()
        trackerHigh.observe(
            AdsbMessage.Identification("7CF819", df = 17, typeCode = 4, levelDbfs = -22.0, callsign = "STALLION1", category = EmitterCategory.HEAVY),
            10.0, ref,
        )
        val (_, highAlert) = trackerHigh.observe(
            AdsbMessage.AirbornePosition("7CF819", df = 17, typeCode = 11, levelDbfs = -22.0, altitudeFt = 34000, gnssAltitude = false, cprOdd = false, cprLat = cprLat, cprLon = cprLon),
            11.0, ref,
        )
        assertNull("High-altitude military cruise must not spam alerts", highAlert)
    }

    @Test
    fun fingerprintsExpandedDronesIncludingAgriculturalAndEnterpriseUavs() {
        val db = FingerprintDb.bundled

        // Agricultural spraying drones (massive in regional agricultural operations), tactical & enterprise drones
        assertEquals("drone", db.best(db.matchWifi(null, "DJI-Agras-T50-AB12"))?.fp?.category)
        assertEquals("drone", db.best(db.matchBle(null, false, emptyList(), emptyList(), "XAG-P150-001"))?.fp?.category)
        assertEquals("drone", db.best(db.matchWifi(null, "XAG-P100Pro-1234"))?.fp?.category)
        assertEquals("drone", db.best(db.matchBle(null, false, emptyList(), emptyList(), "Brinc-Lemur2"))?.fp?.category)
        assertEquals("drone", db.best(db.matchWifi(null, "HereLink-AirUnit-01"))?.fp?.category)
        assertEquals("drone", db.best(db.matchWifi(null, "SIYI-MK15-9012"))?.fp?.category)
        assertEquals("drone", db.best(db.matchWifi(null, "SwellPro-SplashDrone4"))?.fp?.category)
        assertEquals("drone", db.best(db.matchWifi(null, "WingtraOne-Gen2"))?.fp?.category)
        assertEquals("drone", db.best(db.matchWifi(null, "Skydio-X10-4421"))?.fp?.category)
        assertEquals("drone", db.best(db.matchWifi(null, "Autel-EvoMax4T"))?.fp?.category)
        // CubePilot (Australian autopilot hardware) IEEE OUI
        val cubeOuis = db.matchWifi("70:B3:D5:83:48:03", "CubePilot-01")
        assertTrue(db.best(db.matchWifi(null, "CubePilot-01"))?.fp?.category == "drone" || cubeOuis.isNotEmpty())
    }

    @Test
    fun fingerprintsRegionalLandscapeCategoriesWithoutFalseThreatAlerts() {
        val db = FingerprintDb.bundled

        // 1. Agriculture & rural (cane machinery, livestock, irrigation) — INFO only, never alerts
        val agco = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x10D3 to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.AGRICULTURE, agco.kind)
        val datamars = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0903 to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.AGRICULTURE, datamars.kind)
        val deere = WifiFingerprinter.fingerprint("JohnDeere-StarFire-7000", "06:11:22:22:32:4a")
        assertEquals(DeviceKind.AGRICULTURE, deere.kind)
        assertEquals(Category.AGRICULTURE, MapAgg.wifiCategory("ap", "JohnDeere-StarFire-7000", deere.model ?: ""))
        assertEquals("Agriculture & rural", MapAgg.bleGroupFor("other", "Ceres Tag livestock collar"))
        assertNull("AGCO tractor CID must never raise threat alert", db.best(db.matchBle(null, false, listOf(0x10D3), emptyList(), null)))
        assertNull("Datamars livestock reader must never raise threat alert", db.best(db.matchBle(null, false, listOf(0x0903), emptyList(), null)))

        // 2. Marine & boating (coastal / reef / beach ramps) — INFO only, never alerts
        val minnKota = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0278 to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.MARINE, minnKota.kind)
        val yanmar = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x105C to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.MARINE, yanmar.kind)
        val raymarine = WifiFingerprinter.fingerprint("Raymarine-AxiomPro", "06:11:22:a8:76:ee")
        assertEquals(DeviceKind.MARINE, raymarine.kind)
        assertEquals(Category.MARINE, MapAgg.wifiCategory("ap", "Raymarine-AxiomPro", raymarine.model ?: ""))
        assertEquals("Marine & boating", MapAgg.bleGroupFor("other", "Minn Kota i-Pilot trolling motor"))
        assertNull("Johnson Outdoors / Minn Kota must never alert", db.best(db.matchBle(null, false, listOf(0x0278), emptyList(), null)))
        assertNotNull("Garmin Marine UUID 0xFE1F should resolve in DeviceDb", DeviceDb.sigService16(0xFE1F))

        // 3. Weather & flood monitoring (tropical river floodplains / hydrology) — INFO only
        val hobo = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x00C5 to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.ENVIRONMENT, hobo.kind)
        val campbell = WifiFingerprinter.fingerprint("CampbellSci-CR1000X", "06:11:22:34:80:31")
        assertEquals(DeviceKind.ENVIRONMENT, campbell.kind)
        assertEquals(Category.ENVIRONMENT, MapAgg.wifiCategory("ap", "CampbellSci-CR1000X", campbell.model ?: ""))
        assertEquals("Weather & flood", MapAgg.bleGroupFor("other", "Onset HOBO flood / weather logger"))
        assertNull("Onset HOBO logger must never raise threat alert", db.best(db.matchBle(null, false, listOf(0x00C5), emptyList(), null)))

        // 4. Roads & industrial (Highway VMS, cane rail, heavy plant, Ergon) — INFO only
        val hitachi = BleFingerprinter.fingerprint(adv(mfr = mapOf(0x0F0C to byteArrayOf(0x01))), null)
        assertEquals(DeviceKind.INFRASTRUCTURE, hitachi.kind)
        val vms = WifiFingerprinter.fingerprint("Bartco-VMS-04", "06:11:22:b8:d0:22")
        assertEquals(DeviceKind.INFRASTRUCTURE, vms.kind)
        assertEquals(Category.INFRASTRUCTURE, MapAgg.wifiCategory("ap", "Bartco-VMS-04", vms.model ?: ""))
        assertEquals("Roads & industrial", MapAgg.bleGroupFor("other", "Caterpillar heavy plant telematics"))
        assertNull("Hitachi industrial CID must never raise threat alert", db.best(db.matchBle(null, false, listOf(0x0F0C), emptyList(), null)))

        // Verify BrandDb has rich regional coverage
        assertNotNull(BrandDb.match(name = "SwarmFarm-Bot01"))
        assertNotNull(BrandDb.match(name = "PowerPole-Blade"))
        assertNotNull(BrandDb.match(name = "Environdata-AWS"))
        assertNotNull(BrandDb.match(name = "Ergon-SmartMeter"))
    }
}
