package com.hunt.core.detect

import com.hunt.core.hackrf.Sweep
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Room Sweep false-positive fixes ("it says there are 11 cameras in my room"). */
class RoomSweepTest {
    private val room = SweepPlans.room.sortedBy { it.first }

    /** Signals: (centre Hz, width Hz, level dB); floor -80 dB. */
    private fun sweep(t: Double, sigs: List<Triple<Double, Double, Double>>, r: Random): Sweep {
        val f = ArrayList<Double>(); val p = ArrayList<Double>()
        for ((lo, hi) in room) {
            var x = lo * 1e6 + Synth.BIN / 2
            while (x < hi * 1e6) {
                var v = -80.0 + r.nextGaussian() * 1.5
                for ((c, w, lvl) in sigs) if (kotlin.math.abs(x - c) <= w / 2) v = maxOf(v, lvl + r.nextGaussian() * 1.5)
                f += x; p += v; x += Synth.BIN
            }
        }
        return Sweep(t, f.toDoubleArray(), p.toDoubleArray(), Synth.BIN, "room")
    }

    private fun run(n: Int, gen: (Int, Random) -> Sweep, setup: (CameraDetector) -> Unit = { it.ownPhoneTransmitting = false }): Map<String, Finding> {
        val det = CameraDetector().also(setup); val r = Random(7)
        val last = LinkedHashMap<String, Finding>()
        for (i in 0 until n) for (f in det.update(gen(i, r))) last[f.key] = f
        return last
    }

    @Test fun oneWideUplinkCarrierIsOneFinding() {
        // A 20 MHz LTE uplink (spans four 5 MHz chunks) bursting in a third of sweeps, same-room strength.
        val got = run(60, { i, r -> sweep(i * 0.25, if (i % 3 == 0) listOf(Triple(1750e6, 18e6, -40.0)) else emptyList(), r) })
        val ul = got.values.filter { it.kind == "cell_uplink" }
        assertEquals(1, ul.size, ul.map { it.title }.toString())
        assertEquals(Tier.NOTIFY, ul[0].tier)
        assertTrue(ul[0].strengthDb > 30)                       // real level, not 0
    }

    @Test fun singleBinSpurIsIgnored() {
        val got = run(60, { i, r -> sweep(i * 0.25, listOf(Triple(1750e6, Synth.BIN * 0.6, -40.0)), r) })
        assertTrue(got.values.none { it.kind == "cell_uplink" })
    }

    @Test fun phoneOnTwoBandsIsAtMostTwoFindings() {
        val got = run(60, { i, r ->
            sweep(i * 0.25, if (i % 3 == 0) listOf(Triple(1750e6, 18e6, -40.0), Triple(720e6, 9e6, -40.0)) else emptyList(), r)
        })
        assertEquals(2, got.values.count { it.kind == "cell_uplink" })
    }

    @Test fun weakOrOccasionalUplinkIsQuiet() {
        // 27 dB above the floor: a phone in another room / next door.
        val got = run(60, { i, r -> sweep(i * 0.25, if (i % 3 == 0) listOf(Triple(1750e6, 18e6, -53.0)) else emptyList(), r) })
        val ul = got.values.filter { it.kind == "cell_uplink" }
        assertTrue(ul.isNotEmpty() && ul.all { it.tier == Tier.QUIET })
        Describe.apply(ul[0])
        assertTrue(ul[0].assessment!!.mostLikely.startsWith("A phone elsewhere"))
    }

    @Test fun bluetoothPhonesExplainButNeverRaise() {
        val gen = { i: Int, r: Random -> sweep(i * 0.25, if (i % 3 == 0) listOf(Triple(1750e6, 18e6, -40.0)) else emptyList(), r) }
        val got = run(60, gen) { it.ownPhoneTransmitting = false; it.nearbyPhones = listOf(NearPhone("iPhone", -50)) }
        val f = got.values.single { it.kind == "cell_uplink" }
        assertEquals(Tier.NOTIFY, f.tier)                       // same tier as without the hint
        assertTrue(f.detail.contains("iPhone"))
        Describe.apply(f)
        assertTrue(f.assessment!!.mostLikely.startsWith("Probably one of the phones"))
    }

    @Test fun wifiStreamerIsNamedAndStaysQuietUnlessCameraNetwork() {
        val gen = { i: Int, r: Random -> sweep(i * 0.25, listOf(Triple(2437e6, 18e6, -40.0)), r) }
        val home = run(60, gen) { it.ownPhoneTransmitting = false; it.aps = listOf(ApSeen(2437.0, 20.0, "HomeNet", "TP-Link", -42)) }
        val w = home.values.single { it.kind == "camera_wifi" }
        assertEquals(Tier.QUIET, w.tier)
        assertTrue(w.detail.contains("HomeNet"))
        Describe.apply(w)
        assertTrue(w.assessment!!.mostLikely.contains("HomeNet"))
        val cam = run(60, gen) { it.ownPhoneTransmitting = false; it.aps = listOf(ApSeen(2437.0, 20.0, "IPC-1234", null, -40, camera = true)) }
        assertEquals(Tier.NOTIFY, cam.values.single { it.kind == "camera_wifi" }.tier)
        val none = run(60, gen)
        assertEquals(Tier.QUIET, none.values.single { it.kind == "camera_wifi" }.tier)   // unknown network: explained, not raised
    }
}
