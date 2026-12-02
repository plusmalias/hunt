package com.hunt.core.detect

import com.hunt.core.hackrf.Sweep
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertTrue

class CameraTest {
    private val room = SweepPlans.room.sortedBy { it.first }   // real sweeps are frequency-sorted

    /** Room-plan sweep; [peaky] signals get a strong centre spike like an FM video carrier. */
    private fun sweep(t: Double, sigs: List<Triple<Double, Double, Double>>, r: Random, peaky: Set<Double> = emptySet()): Sweep {
        val f = ArrayList<Double>(); val p = ArrayList<Double>()
        for ((lo, hi) in room) {
            var x = lo * 1e6 + Synth.BIN / 2
            while (x < hi * 1e6) {
                var v = -80.0 + r.nextGaussian() * 1.5
                for ((c, w, lvl) in sigs) if (kotlin.math.abs(x - c) <= w / 2) {
                    val spike = if (c in peaky && kotlin.math.abs(x - c) <= 0.3e6) 14.0 else 0.0
                    v = maxOf(v, lvl + spike + r.nextGaussian() * 1.5)
                }
                f += x; p += v; x += Synth.BIN
            }
        }
        return Sweep(t, f.toDoubleArray(), p.toDoubleArray(), Synth.BIN, "room")
    }

    private fun run(n: Int, gen: (Int, Random) -> Sweep, setup: (CameraDetector) -> Unit = {}): List<Finding> {
        val det = CameraDetector().also(setup); val r = Random(4)
        val all = ArrayList<Finding>()
        for (i in 0 until n) all += det.update(gen(i, r))
        return all
    }

    @Test fun analog24GhzVideoSenderIsFound() {
        val all = run(60, { i, r -> sweep(i * 0.25, listOf(Triple(2432e6, 12e6, -45.0)), r, peaky = setOf(2432e6)) })
        val cams = all.filter { it.kind == "camera_analog" }
        assertTrue(cams.any { it.tier != Tier.QUIET && it.freqMHz in 2428.0..2436.0 }, cams.map { "${it.title} ${it.tier}" }.toString())
    }

    @Test fun camera12GhzBandIsFound() {
        val all = run(60, { i, r -> sweep(i * 0.25, listOf(Triple(1280e6, 14e6, -50.0)), r, peaky = setOf(1280e6)) })
        assertTrue(all.any { it.kind == "camera_analog" && it.freqMHz in 1276.0..1284.0 && it.tier != Tier.QUIET })
    }

    @Test fun burstyFlatWifiIsNotAnAnalogCamera() {
        val all = run(60, { i, r -> sweep(i * 0.25, if (r.nextBoolean()) listOf(Triple(2437e6, 20e6, -45.0)) else emptyList(), r) })
        assertTrue(all.none { it.kind == "camera_analog" && it.tier != Tier.QUIET })
    }

    @Test fun uplinkBurstsAreQuietWhileYourPhoneTransmits() {
        val gen = { i: Int, r: Random -> sweep(i * 0.25, if (i % 3 == 0) listOf(Triple(1750e6, 5e6, -40.0)) else emptyList(), r) }
        val mine = run(60, gen) { it.ownPhoneTransmitting = true }.filter { it.kind == "cell_uplink" }
        val airplane = run(60, gen) { it.ownPhoneTransmitting = false }.filter { it.kind == "cell_uplink" }
        assertTrue(mine.isNotEmpty() && mine.all { it.tier == Tier.QUIET })
        assertTrue(airplane.any { it.tier == Tier.NOTIFY })
        val a = Describe.assess("cell_uplink", Tier.QUIET, 1750.0, "LTE/NR uplink", "x", "x", mine.last().threatFactors)
        assertTrue(a.mostLikely.startsWith("Probably your own phone"))
    }
}
