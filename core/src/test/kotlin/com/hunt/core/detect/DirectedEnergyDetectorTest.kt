package com.hunt.core.detect

import com.hunt.core.engine.HuntEngine
import com.hunt.core.engine.Mode
import com.hunt.core.engine.RadioSighting
import com.hunt.core.hackrf.Sweep
import com.hunt.core.ident.BrandDb
import com.hunt.core.ident.DeviceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectedEnergyDetectorTest {

    private fun dewSweep(
        t: Double,
        floorDb: Double = -75.0,
        pulses: List<Triple<Double, Double, Double>> = emptyList(), // (centreMHz, widthMHz, addDb)
        bandShock: Map<String, Double> = emptyMap(),               // bandKey -> addDb across whole band
    ): Sweep {
        val fList = ArrayList<Double>()
        val pList = ArrayList<Double>()
        val binHz = 1_000_000.0
        for ((bandKey, lo, hi) in DirectedEnergyDetector.BANDS) {
            val shockAdd = bandShock[bandKey] ?: 0.0
            var f = lo + binHz / 2
            while (f < hi) {
                var p = floorDb + shockAdd
                val mhz = f / 1e6
                for ((c, w, add) in pulses) {
                    val d = kotlin.math.abs(mhz - c)
                    if (d <= w / 2.0) {
                        // Peaked pulse shape when narrow/high-crest
                        p = maxOf(p, floorDb + add)
                    }
                }
                fList += f
                pList += p
                f += binHz
            }
        }
        return Sweep(t, fList.toDoubleArray(), pList.toDoubleArray(), binHz, "dew")
    }

    private fun learnedBaseline(): Baseline {
        val b = Baseline("dew")
        for (i in 0 until 15) b.add(dewSweep(i * 0.5))
        b.finish()
        return b
    }

    @Test
    fun detectsPulsedSBandHpmBurstAndIgnoresSteadyFlatCarrierOrKnownWifi() {
        val base = learnedBaseline()
        val det = DirectedEnergyDetector()
        det.knownWifi = listOf(5260.0 to 20.0)

        // 1. Steady continuous +22 dB flat carrier at 2900 MHz + known 5 GHz Wi-Fi at 5260 MHz -> no hpm_pulse!
        var last = emptyList<Finding>()
        for (i in 1..10) {
            val s = dewSweep(
                t = 10.0 + i * 0.8,
                pulses = listOf(
                    Triple(2900.0, 6.0, 22.0),   // continuous, never turns off, flat 0 dB crest
                    Triple(5260.0, 20.0, 28.0),  // known 5 GHz DFS Wi-Fi channel -> must be masked
                ),
            )
            last = det.update(s, base)
        }
        assertTrue("Continuous carrier & known Wi-Fi must not emit hpm_pulse: ${last.map { it.kind }}",
            last.none { it.kind == "hpm_pulse" || it.kind == "radar_sweep" })

        // 2. Pulsed +33 dB S-band HPM bursts at 3100 MHz (alternating ON / OFF over 6s) -> LOUD hpm_pulse
        val det2 = DirectedEnergyDetector()
        var hpm: Finding? = null
        for (i in 0 until 10) {
            val on = (i % 2 == 0)
            val s = dewSweep(
                t = 30.0 + i * 0.8,
                pulses = if (on) listOf(Triple(3100.0, 4.0, 33.0)) else emptyList(),
            )
            det2.update(s, base).firstOrNull { it.kind == "hpm_pulse" }?.let { hpm = it }
        }
        assertNotNull("Expected hpm_pulse on repeated +33 dB S-band pulsed bursts", hpm)
        assertEquals(Tier.LOUD, hpm!!.tier)
        assertEquals(Category.DIRECTED_ENERGY, Category.of(hpm!!.kind))
        Describe.apply(hpm!!)
        assertNotNull(hpm!!.assessment)
        assertTrue(hpm!!.assessment!!.alsoPossible.any { it.contains("weather radar", ignoreCase = true) })
    }

    @Test
    fun detectsPeriodicTrackingRadarSweepAndRejectsRandomBursts() {
        val base = learnedBaseline()
        val det = DirectedEnergyDetector()
        var radar: Finding? = null

        // Periodic radar sweep at 2850 MHz every 2.0 s (5 illuminations, OFF in between)
        for (step in 0 until 22) {
            val t = 10.0 + step * 0.5
            val on = (step % 4 == 0) // hits at t=10, 12, 14, 16, 18, 20
            val s = dewSweep(t, pulses = if (on) listOf(Triple(2850.0, 3.0, 18.0)) else emptyList())
            det.update(s, base).firstOrNull { it.kind == "radar_sweep" }?.let { radar = it }
        }
        assertNotNull("Expected periodic radar_sweep at 2850 MHz", radar)
        assertEquals(Tier.NOTIFY, radar!!.tier)
        assertEquals(Category.DIRECTED_ENERGY, Category.of(radar!!.kind))
        assertTrue("Expected ~2.0s scan interval in title: ${radar!!.title}", radar!!.title.contains("2.0s"))

        // Highly irregular burst timings (0.5s, 6.0s, 0.7s, 5.5s -> CV > 0.7) must NOT trigger radar_sweep
        val detIrr = DirectedEnergyDetector()
        val hitTimes = setOf(10.0, 10.7, 16.7, 17.4, 23.0)
        var falseRadar: Finding? = null
        for (i in 0..30) {
            val t = 10.0 + i * 0.5
            val on = hitTimes.any { kotlin.math.abs(it - t) < 0.25 }
            val s = dewSweep(t, pulses = if (on) listOf(Triple(2850.0, 3.0, 16.0)) else emptyList())
            detIrr.update(s, base).firstOrNull { it.kind == "radar_sweep" }?.let { falseRadar = it }
        }
        assertEquals(null, falseRadar)
    }

    @Test
    fun detectsTransientAndMultiBandHighPowerRfFrontendShock() {
        val base = learnedBaseline()
        val det = DirectedEnergyDetector()

        // Single shock alone must not alert
        assertTrue(det.update(dewSweep(10.0, bandShock = mapOf("s_band" to 24.0)), base).none { it.kind == "rf_frontend_shock" })
        // Recover
        assertTrue(det.update(dewSweep(11.0), base).none { it.kind == "rf_frontend_shock" })
        // Second shock in S-band -> repeated transient rf_frontend_shock
        val second = det.update(dewSweep(12.0, bandShock = mapOf("s_band" to 27.0)), base)
        val shock = second.firstOrNull { it.kind == "rf_frontend_shock" }
        assertNotNull("Expected rf_frontend_shock on second transient surge", shock)
        assertEquals(Tier.LOUD, shock!!.tier)

        // Multi-band simultaneous shock across L-band + S-band -> immediate LOUD shock
        val det2 = DirectedEnergyDetector()
        val multi = det2.update(dewSweep(20.0, bandShock = mapOf("l_band" to 22.0, "s_band" to 24.0)), base)
        val multiShock = multi.firstOrNull { it.key == "dew-shock-multiband" }
        assertNotNull("Expected multi-band shock finding", multiShock)
        assertEquals(Tier.LOUD, multiShock!!.tier)
    }

    @Test
    fun engineDewModeCorrelatesHighPowerRfWithDefenseSubsystemsIntoKillChain() {
        val engine = HuntEngine(learnSeconds = 5.0)
        engine.setMode(Mode.DEW, 0.0)
        assertEquals("dew", engine.desiredPlan(0.0).name)
        assertEquals(SweepPlans.dew, engine.desiredPlan(0.0).rangesMHz)

        // Learn baseline over 6 seconds (12 sweeps)
        for (i in 0..12) engine.onSweep(dewSweep(i * 0.5))

        // Inject a co-located defense/DEW subsystem seen by phone Wi-Fi/BLE
        engine.onPhoneRadios(
            now = 10.0,
            seen = listOf(
                RadioSighting("fc:5b:24:83:48:03", "wifi", "Weibel Doppler tracking radar (C-UAS / DEW)", "public_safety", -60, "Matched OUI"),
            ),
        )

        // Fire pulsed S-band HPM bursts -> should trigger hpm_pulse AND kit-dew kill-chain correlation!
        for (i in 0 until 8) {
            val on = (i % 2 == 0)
            engine.onSweep(dewSweep(11.0 + i * 0.9, pulses = if (on) listOf(Triple(3100.0, 4.0, 32.0)) else emptyList()))
        }
        val active = engine.snapshot(18.0).active
        assertTrue("Expected hpm_pulse in active findings: ${active.map { it.kind }}", active.any { it.kind == "hpm_pulse" })
        val kit = active.firstOrNull { it.key == "kit-dew" }
        assertNotNull("Expected DEW/C-UAS kill-chain correlation finding", kit)
        assertEquals(Tier.LOUD, kit!!.tier)
    }

    @Test
    fun identifiesVerifiedDewRadarOptronicsAndFiberLaserSubsystems() {
        val db = FingerprintDb.bundled
        assertTrue("Expected >= 2130 fingerprints, got ${db.size}", db.size >= 2130)
        assertTrue("Expected >= 1140 brands, got ${BrandDb.size}", BrandDb.size >= 1140)

        assertEquals("military", db.best(db.matchWifi("FC:5B:24:83:48:03", "x"))!!.fp.category) // Weibel Doppler tracking radar
        assertEquals(FingerprintDb.Grade.ALERT, db.best(db.matchWifi("FC:5B:24:83:48:03", "x"))!!.fp.grade)
        assertEquals("military", db.best(db.matchWifi("00:0D:D2:83:48:03", "x"))!!.fp.category) // Simrad Optronics fire-control/laser
        assertEquals("military", db.best(db.matchWifi("00:1F:2D:83:48:03", "x"))!!.fp.category) // Electro-Optical Imaging target tracker
        assertEquals("military", db.best(db.matchWifi("80:C4:5D:83:48:03", "x"))!!.fp.category) // IPG Laser high-power fiber laser
        assertEquals("military", db.best(db.matchWifi("74:57:98:83:48:03", "x"))!!.fp.category) // TRUMPF high-power laser
        assertEquals("military", db.best(db.matchWifi("00:1E:AF:83:48:03", "x"))!!.fp.category) // Ophir IR optics / laser beam sensor
        assertEquals("military", db.best(db.matchBle(null, false, emptyList(), emptyList(), "DroneShield-RFPatrol"))!!.fp.category)
        assertEquals("military", db.best(db.matchBle(null, false, emptyList(), emptyList(), "LRAD-100X"))!!.fp.category)
        assertEquals(DeviceKind.EMERGENCY, BrandDb.match(name = "Epirus Leonidas")!!.kind)
    }
}
