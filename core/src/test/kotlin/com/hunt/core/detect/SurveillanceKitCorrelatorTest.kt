package com.hunt.core.detect

import com.hunt.core.engine.HuntEngine
import com.hunt.core.engine.RadioSighting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SurveillanceKitCorrelatorTest {

    private fun f(key: String, kind: String, title: String, tier: Tier = Tier.NOTIFY, t: Double = 100.0) =
        Finding(key, kind, title, "", tier, 0.8, 2440.0, -65.0, t)

    @Test
    fun emitsVehicleKitWhenGovRadioAndPoliceBleCoincide() {
        val c = SurveillanceKitCorrelator(windowS = 90.0)
        assertTrue(c.observe(f("g1", "gov_radio", "Gov radio 412 MHz", Tier.NOTIFY, 100.0), 100.0).isEmpty())
        val kits = c.observe(f("p1", "police_ble", "Axon Body 4", Tier.LOUD, 120.0), 120.0)
        assertEquals(1, kits.size)
        assertEquals("surveillance_kit", kits[0].kind)
        assertEquals(Tier.LOUD, kits[0].tier)
        assertEquals("kit-vehicle", kits[0].key)
    }

    @Test
    fun emitsRoadsideClusterForAlprPlusGunshot() {
        val c = SurveillanceKitCorrelator()
        assertTrue(c.observe(f("a1", "alpr_camera", "Flock ALPR", Tier.NOTIFY, 100.0), 100.0).isEmpty())
        val kits = c.observe(f("r1", "gunshot_sensor", "Raven sensor", Tier.NOTIFY, 110.0), 110.0)
        assertEquals(1, kits.size)
        assertEquals("kit-roadside", kits[0].key)
        assertEquals(Tier.NOTIFY, kits[0].tier)
    }

    @Test
    fun emitsTailPlusCellKitOnFollowerAndDowngrade() {
        val c = SurveillanceKitCorrelator()
        assertTrue(c.observe(f("fol1", "follower", "Unknown AirTag", Tier.LOUD, 200.0), 200.0).isEmpty())
        val kits = c.observe(f("c1", "cell_downgrade", "Cell downgraded to 2G GSM", Tier.LOUD, 230.0), 230.0)
        assertEquals(1, kits.size)
        assertEquals("kit-tail-cell", kits[0].key)
        assertEquals(Tier.LOUD, kits[0].tier)
    }

    @Test
    fun huntEngineFusesIngestedFindingsIntoSurveillanceKit() {
        val engine = HuntEngine()
        engine.onPhoneRadios(100.0, listOf(RadioSighting("00:25:DF:01:02:03", "ble", "Axon Body 3", "police", -65)))
        engine.onPhoneRadios(105.0, listOf(RadioSighting("AA:BB:CC:01:02:03", "ble", "Flock ALPR", "alpr", -70)))
        val active = engine.snapshot(106.0).active
        val kit = active.firstOrNull { it.kind == "surveillance_kit" }
        assertTrue("Expected surveillance_kit finding from police_ble + alpr_camera", kit != null)
        assertEquals(Tier.LOUD, kit!!.tier)
        assertTrue(kit.assessment != null)
    }

    @Test
    fun emitsMultiUnitPoliceKitWhenTwoAgencyEmittersCoincide() {
        val c = SurveillanceKitCorrelator(windowS = 90.0)
        assertTrue(c.observe(f("ble-safety-1", "safety_ble", "Tait TP9400 radio", Tier.NOTIFY, 100.0), 100.0).isEmpty())
        val kits = c.observe(f("ble-ev-2", "emergency_vehicle", "Safety Lighting lightbar", Tier.LOUD, 125.0), 125.0)
        assertEquals(1, kits.size)
        assertEquals("kit-police-multi", kits[0].key)
        assertEquals("surveillance_kit", kits[0].kind)
        assertEquals(Tier.LOUD, kits[0].tier)
        assertTrue(kits[0].title.contains("2"))
    }

    @Test
    fun huntEngineEscalatesCloseRangePublicSafetyRadioToLoud() {
        val engine = HuntEngine()
        // Mid-range public_safety (-70 dBm) stays NOTIFY so routine nearby utility/radio traffic does not cry wolf
        engine.onPhoneRadios(100.0, listOf(RadioSighting("AA:11:22:33:44:01", "ble", "Tait P25 radio", "public_safety", -70)))
        val mid = engine.snapshot(101.0).active.first { it.kind == "safety_ble" }
        assertEquals(Tier.NOTIFY, mid.tier)

        // Very close range (-58 dBm, ~1-2 m) escalates to LOUD
        engine.onPhoneRadios(105.0, listOf(RadioSighting("AA:11:22:33:44:02", "ble", "Motorola V700 bodycam", "public_safety", -58)))
        val close = engine.snapshot(106.0).active.first { it.key == "ble-safety-AA:11:22:33:44:02" }
        assertEquals(Tier.LOUD, close.tier)
        // Two distinct agency emitters active together also fire multi-unit convergence kit
        assertTrue(engine.snapshot(106.0).active.any { it.key == "kit-police-multi" && it.tier == Tier.LOUD })
    }
}
