package com.hunt.core.engine

import com.hunt.core.detect.Baseline
import com.hunt.core.detect.GovRadioDetector
import com.hunt.core.hackrf.Sweep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Scope modes sweep only their bands; UHF CB is detected like government radio, in its own band. */
class ScopeModeTest {
    @Test fun scopePlansAreNarrow() {
        val e = HuntEngine()
        e.setMode(Mode.GOV, 0.0)
        assertEquals(listOf(148 to 174, 400 to 440), e.desiredPlan(0.0).rangesMHz)
        e.setMode(Mode.WORKS, 0.0)
        assertEquals(listOf(148 to 174, 400 to 440, 470 to 490), e.desiredPlan(0.0).rangesMHz)
    }

    private fun sweep(t: Double, burstMHz: Double?): Sweep {
        val freqs = DoubleArray(1600) { 470e6 + it * 12_500.0 }   // 470–490 MHz
        val p = DoubleArray(freqs.size) { -80.0 }
        if (burstMHz != null) {
            val i = ((burstMHz * 1e6 - 470e6) / 12_500.0).toInt()
            p[i] = -30.0
        }
        return Sweep(t, freqs, p, 12_500.0, "works")
    }

    private fun vhfSweep(t: Double, burstMHz: Double?): Sweep {
        val freqs = DoubleArray(2080) { 148e6 + it * 12_500.0 }   // 148–174 MHz
        val p = DoubleArray(freqs.size) { -80.0 }
        if (burstMHz != null) p[((burstMHz * 1e6 - 148e6) / 12_500.0).toInt()] = -30.0
        return Sweep(t, freqs, p, 12_500.0, "gov")
    }

    /** Field case 2026-11-10: a fire truck keyed up on VHF (~149 MHz); the phone only watched 400 MHz. */
    @Test fun vhfKeyUpsAreShownButNeverAlerted() {
        val d = GovRadioDetector.vhf()
        val base = Baseline("gov")
        for (k in 0 until 20) base.add(vhfSweep(k * 0.1, null))
        base.finish()
        var out = emptyList<com.hunt.core.detect.Finding>()
        for (k in 0 until 10) out = d.update(vhfSweep(10.0 + k * 0.2, 149.075), base)
        assertTrue(out.any { it.kind == "vhf_radio" && "VHF" in it.title })
        assertTrue("vhf_radio" in HuntEngine.NO_ALERT_KINDS)
        // A single stray sweep is not a radio.
        val d2 = GovRadioDetector.vhf()
        assertTrue(d2.update(vhfSweep(10.0, 160.0), base).isEmpty())
    }

    @Test fun uhfCbKeyUpsAreReported() {
        val d = GovRadioDetector.uhfCb()
        val base = Baseline("works")
        for (k in 0 until 20) base.add(sweep(k * 0.1, null))
        base.finish()
        var out = emptyList<com.hunt.core.detect.Finding>()
        for (k in 0 until 10) out = d.update(sweep(10.0 + k * 0.2, 476.825), base)
        assertTrue(out.any { it.kind == "uhf_cb" && "UHF CB" in it.title })
        // Outside the CB band (e.g. 480 MHz) nothing.
        val d2 = GovRadioDetector.uhfCb()
        var out2 = emptyList<com.hunt.core.detect.Finding>()
        for (k in 0 until 10) out2 = d2.update(sweep(10.0 + k * 0.2, 480.0), base)
        assertTrue(out2.isEmpty())
    }
}
