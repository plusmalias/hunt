package com.hunt.core.engine

import com.hunt.core.hackrf.Sweep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AllPlanTest {
    @Test fun allPlanFitsTheHackRfRangeLimitAndNeverSwitches() {
        val all = HuntEngine.PLANS["all"]!!
        assertTrue("HackRF firmware allows at most 10 sweep ranges", all.rangesMHz.size <= 10)
        val e = HuntEngine()
        e.setMode(Mode.ALL, 0.0)
        assertEquals("all", e.desiredPlan(0.0).name)
        assertEquals("all", e.desiredPlan(1000.0).name)          // no time-slot switching any more
    }

    @Test fun combinedSweepFeedsBothDetectorGroups() {
        val ranges = HuntEngine.PLANS["all"]!!.rangesMHz
        val bin = 78_125.0
        val f = ArrayList<Double>()
        for ((lo, hi) in ranges) { var x = lo * 1e6 + bin / 2; while (x < hi * 1e6) { f += x; x += bin } }
        val freqs = f.distinct().sorted().toDoubleArray()
        val e = HuntEngine()
        e.onSweep(Sweep(1.0, freqs, DoubleArray(freqs.size) { -70.0 }, bin, "all"))
        val counts = e.snapshot(1.0).sweeps
        assertEquals(1L, counts["drone"])
        assertEquals(1L, counts["cell"])
    }
}
