package com.hunt.core.detect

import com.hunt.core.hackrf.Sweep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class GovRadioTest {
    private val bin = 78_125.0
    private val freqs = DoubleArray(((440e6 - 400e6) / bin).toInt()) { 400e6 + (it + 0.5) * bin }

    private fun sweep(t: Double, rnd: Random, tx: Map<Double, Double> = emptyMap(), tower: Boolean = true): Sweep {
        val p = DoubleArray(freqs.size) { -75.0 + rnd.nextDouble() * 4 }
        if (tower) { val k = freqs.indexOfFirst { it >= 412.5e6 }; p[k] = -50.0 }      // distant repeater, always on
        for ((mhz, db) in tx) { val k = freqs.indexOfFirst { it >= mhz * 1e6 }; p[k] = db; p[k + 1] = db - 12 }
        return Sweep(t, freqs, p, bin, "drone")
    }

    private fun learned(rnd: Random): Baseline {
        val b = Baseline("drone")
        for (i in 0 until 60) b.add(sweep(i * 0.05, rnd))
        b.finish(); return b
    }

    @Test fun quietBandAndKnownTowerGiveNothing() {
        val rnd = Random(1); val b = learned(rnd); val d = GovRadioDetector()
        var n = 0
        for (i in 0 until 400) n += d.update(sweep(10 + i * 0.05, rnd), b).size
        assertEquals(0, n)
    }

    @Test fun closeHandheldKeyUpAlerts() {
        val rnd = Random(2); val b = learned(rnd); val d = GovRadioDetector()
        val out = ArrayList<Finding>()
        for (i in 0 until 40) out += d.update(sweep(10 + i * 0.05, rnd, mapOf(418.0 to -25.0)), b)   // 2 s key-up, ~50 dB over floor
        assertTrue(out.isNotEmpty())
        assertEquals("gov_radio", out.last().kind)
        assertEquals(Tier.LOUD, out.last().tier)
    }

    @Test fun singleGlitchSweepIsIgnored() {
        val rnd = Random(3); val b = learned(rnd); val d = GovRadioDetector()
        var n = d.update(sweep(10.0, rnd, mapOf(418.0 to -30.0)), b).size
        for (i in 1 until 100) n += d.update(sweep(10 + i * 0.05, rnd), b).size
        assertEquals(0, n)
    }

    @Test fun manyChannelsAtOnceIsOverloadNotRadios() {
        val rnd = Random(4); val b = learned(rnd); val d = GovRadioDetector()
        val comb = (0 until 8).associate { (404.0 + it * 3) to -35.0 }
        var n = 0
        for (i in 0 until 40) n += d.update(sweep(10 + i * 0.05, rnd, comb), b).size
        assertEquals(0, n)
    }

    @Test fun strongBriefTwoSweepMobileBurstAlerts() {
        // Driving past a patrol car: brief ~0.25 s P25 mobile burst (2 sweeps, +42 dB above floor) should alert.
        val rnd = Random(5); val b = learned(rnd); val d = GovRadioDetector()
        val out = ArrayList<Finding>()
        out += d.update(sweep(10.0, rnd, mapOf(415.5 to -30.0)), b)
        out += d.update(sweep(10.25, rnd, mapOf(415.5 to -30.0)), b)
        assertTrue("Strong 2-sweep close P25 burst should alert", out.isNotEmpty())
        assertEquals("gov_radio", out.last().kind)
    }
}

class FollowerTest {
    @Test fun trackerAcrossThreePlacesOverTenMinutesFollows() {
        val ft = FollowerTracker()
        val lat0 = -33.0; val lon0 = 151.0
        for (i in 0..12) ft.observe("AA", "AirTag", "tracker", i * 60.0, lat0 + i * 0.001, lon0, -60)   // ~111 m per minute
        val f = ft.followers(12 * 60.0, emptySet())
        assertEquals(1, f.size)
        assertEquals(Tier.LOUD, f[0].tier)
    }

    @Test fun standingStillNeverFollows() {
        val ft = FollowerTracker()
        for (i in 0..60) ft.observe("BB", "Phone", "other", i * 60.0, -33.0, 151.0, -50)
        assertTrue(ft.followers(3600.0, emptySet()).isEmpty())
    }

    @Test fun mineIsIgnored() {
        val ft = FollowerTracker()
        for (i in 0..12) ft.observe("CC", "My watch", "other", i * 60.0, -33.0 + i * 0.001, 151.0, -40)
        assertTrue(ft.followers(720.0, setOf("CC")).isEmpty())
    }

    @Test fun briefPassByDoesNotFollow() {
        val ft = FollowerTracker()
        for (i in 0..4) ft.observe("DD", "Bus", "other", i * 30.0, -33.0 + i * 0.004, 151.0, -70)   // fast, 2 min
        assertTrue(ft.followers(120.0, emptySet()).isEmpty())
    }
}

class PublicSafetyIdsTest {
    @Test fun axonIsPolice() {
        assertEquals("police", PublicSafetyIds.classify("00:25:DF:12:34:56", emptyList(), null))
        assertEquals("police", PublicSafetyIds.classify("7A:11:22:33:44:55", listOf(0x034D), null))
        assertEquals("public_safety", PublicSafetyIds.classify("11:22:33:44:55:66", listOf(0x04EC), null))
        assertEquals(null, PublicSafetyIds.classify("11:22:33:44:55:66", listOf(0x004C), "iPhone"))
    }
}
