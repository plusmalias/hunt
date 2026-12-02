package com.hunt.core.detect

import com.hunt.core.hackrf.RecFile
import com.hunt.core.hackrf.Sweep
import java.util.Random
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic spectra like sentinel/synth.py: flat noisy floor plus rectangular plateaus. */
object Synth {
    val D = Bands.droneRangesMHz
    const val BIN = 78125.0
    val HOME = listOf(Triple(2412e6, 20e6, -50.0), Triple(5775e6, 80e6, -55.0), Triple(920.5e6, 0.25e6, -60.0))

    fun sweep(t: Double, sigs: List<Triple<Double, Double, Double>>, rng: Random, floor: Double = -72.0, ranges: List<Pair<Int, Int>> = D): Sweep {
        val f = ArrayList<Double>(); val p = ArrayList<Double>()
        for ((lo, hi) in ranges) {
            var x = lo * 1e6 + BIN / 2
            while (x < hi * 1e6) {
                var v = floor + rng.nextGaussian() * 1.5
                for ((c, w, lvl) in sigs) if (kotlin.math.abs(x - c) <= w / 2) v = maxOf(v, lvl + rng.nextGaussian() * 1.5)
                f += x; p += v; x += BIN
            }
        }
        return Sweep(t, f.toDoubleArray(), p.toDoubleArray(), BIN, "drone")
    }

    fun learn(sigs: List<Triple<Double, Double, Double>> = HOME, n: Int = 40): Baseline {
        val b = Baseline("drone"); val r = Random(3)
        repeat(n) { b.add(sweep(it * 0.1, sigs, r)) }
        b.finish(); return b
    }
}

class GoldenParityTest {
    @Test fun fpvChannelNamesMatchSentinel() {
        assertEquals("R7/F8", Bands.fpvChannelName(5880.0))
        assertEquals("R8", Bands.fpvChannelName(5917.0))
        assertEquals("F4", Bands.fpvChannelName(5800.0))
        assertEquals("R5/A4", Bands.fpvChannelName(5805.5))
        assertEquals("A4", Bands.fpvChannelName(5804.6))
        assertEquals("E8", Bands.fpvChannelName(5945.0))
        assertNull(Bands.fpvChannelName(5600.0))
        assertEquals(listOf(10, 20, 40), listOf(9.5, 18.0, 36.0).map { Bands.djiBwMode(it) })
    }

    @Test fun fingerprintsMatchSentinel() {
        assertEquals("FP:9F89", rfFingerprint("rc_2g4", "2g4", 2442.0, 2.0, 20.0, 2.0))
        assertEquals("FP:C939", rfFingerprint("tracker_burst", "900", 921.5, 0.5, 5.0, 0.5))
    }

    @Test fun assessmentsMatchSentinel() {
        data class C(val k: String, val t: Tier, val f: Double, val p: String, val d: String, val det: String, val fac: List<String>,
                     val most: String, val lk: String, val sc: Int, val nf: Int, val na: Int)
        val cases = listOf(
            C("drone_link", Tier.LOUD, 2449.0, "DJI OcuSync/O3/O4", "DJI OcuSync OFDM downlink · 20 MHz mode", "x",
                listOf("+Off-Wi-Fi 20 MHz OFDM video link", "+Correlated RC + Video link"),
                "DJI drone video downlink (OcuSync / O2 / O3 / O4, 20 MHz mode)", "likely", 78, 3, 0),
            C("drone_link", Tier.QUIET, 5652.0, "Wideband OFDM (non-drone band)", "Wideband signal", "x",
                listOf("+Continuous 12 MHz carrier", "-Outside drone video bands"), "Wi-Fi access point on DFS channel 130 (or nearby)", "unlikely", 20, 1, 2),
            C("fpv_video", Tier.LOUD, 5800.0, "5.8G Analog FPV", "Analog FPV VTX [F4 · 5800 MHz]", "x", listOf("+FPV channel F4"),
                "Analog FPV video transmitter (5.8 GHz FM video, channel F4)", "possible", 55, 1, 0),
            C("tracker_burst", Tier.NOTIFY, 920.0, "915M LoRa/ISM Tracker", "x", "d [CO-TRAVEL: seen in 3 locations]", listOf("+Periodic"),
                "Possible GPS tracker travelling with you (heard at 3 different places)", "very likely", 90, 1, 0),
            C("cell_narrow", Tier.LOUD, 947.4, "GSM-2G (ARFCN 62)", "GSM-2G Carrier [ARFCN 62]", "x", listOf("+Isolated", "+Multi-anomaly (2G + Wideband)"),
                "2G (GSM) base station — 2G is switched off in Australia, so a cell-site simulator forcing phones to 2G is a real possibility", "very likely", 90, 2, 0),
            C("rc_2g4", Tier.QUIET, 2431.0, "2.4G FHSS RC Control", "Wider 2.4G FHSS controller — DJI RC · FrSky class (7 ch)", "x [Marked as yours here]",
                listOf("+7 ch"), "Drone/RC controller (DJI RC / FrSky class)", "unlikely", 20, 1, 1),
        )
        for (c in cases) {
            val a = Describe.assess(c.k, c.t, c.f, c.p, c.d, c.det, c.fac)
            assertEquals(listOf<Any>(c.most, c.lk, c.sc, c.nf, c.na), listOf(a.mostLikely, a.likelihood, a.threatScore, a.evidenceFor.size, a.evidenceAgainst.size))
        }
    }
}

class DetectorTest {
    @Test fun dji20MHzLinkGoesLoudAfterTenSeconds() {
        val base = Synth.learn(); val det = DroneDetector(); val r = Random(9)
        var firstLoud = Double.NaN
        for (i in 0 until 64) {
            val t = 1000.0 + i * 0.25
            val found = det.update(Synth.sweep(t, Synth.HOME + Triple(2449e6, 20e6, -40.0), r), base)
            if (firstLoud.isNaN() && found.any { it.kind == "drone_link" && it.tier == Tier.LOUD }) firstLoud = t - 1000.0
        }
        assertTrue(firstLoud in 9.0..14.0, "first LOUD at $firstLoud s")
    }

    @Test fun linkOutsideDroneBandsStaysQuiet() {
        val base = Synth.learn(); val det = DroneDetector(); val r = Random(5)
        var out = emptyList<Finding>()
        for (i in 0 until 60) out = det.update(Synth.sweep(2000.0 + i * 0.25, Synth.HOME + Triple(5652e6, 12e6, -35.0), r), base)
        val links = out.filter { it.kind == "drone_link" }
        assertTrue(links.isNotEmpty())
        assertTrue(links.all { it.tier == Tier.QUIET })
    }

    @Test fun sweepCombArtefactIsIgnoredAndReported() {
        val base = Synth.learn(); val det = DroneDetector(); val r = Random(1)
        val comb = (0 until 6).map { Triple(5640e6 + 20e6 * it + 5e6, 10e6, -30.0) }
        val all = ArrayList<Finding>()
        for (i in 0 until 80) all += det.update(Synth.sweep(3000.0 + i * 0.25, Synth.HOME + comb, r), base)
        assertTrue(all.none { (it.kind == "drone_link" || it.kind == "fpv_video") && it.tier != Tier.QUIET })
        assertTrue(all.any { it.kind == "rx_artefact" })
    }
}

class HomeCorpusTest {
    private fun res(name: String) = javaClass.classLoader.getResourceAsStream("home/$name")!!

    @Test fun realHomeRecordingsRaiseNoAlarms() {
        val droneBase = RecFile.baseline(res("drone_stale_1105.json").readBytes().decodeToString())
        val cellBase = RecFile.baseline(res("cell_1532.json").readBytes().decodeToString())
        val files = listOf("e1-comb-1631", "e2-comb-fpv-1711", "e3-rc900-ism-1744", "e4-cell-narrow-1754",
            "e5-comb-1811", "e6-cell-narrow-1822", "e7-tracker-1825")
        for (name in files) {
            val drone = DroneDetector(); val cell = CellDetector()
            val alarms = HashMap<String, Tier>()
            var sweeps = 0
            for (s in RecFile.sweeps(GZIPInputStream(res("$name.rec.gz")))) {
                sweeps++
                val found = if (s.mode == "cell") cell.update(s, cellBase) else drone.update(s, droneBase)
                for (f in found) if (f.tier != Tier.QUIET) alarms[f.key] = f.tier
            }
            assertTrue(sweeps > 50, "$name: only $sweeps sweeps parsed")
            assertEquals(emptyMap(), alarms, "$name: false alarms")
        }
    }
}
