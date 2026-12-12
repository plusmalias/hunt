package com.hunt.core.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CellDowngradeWatchTest {

    @Test
    fun flags2gGsmServingCellAsLoud() {
        val w = CellDowngradeWatch()
        val lte = CellDowngradeWatch.ServingCell("4G LTE", "50501", "123456", "2001", -80)
        assertTrue(w.observe(lte, 100.0, -33.86, 151.20).isEmpty())

        val gsm = CellDowngradeWatch.ServingCell("2G GSM", "50501", "9999", "100", -62)
        val out = w.observe(gsm, 110.0, -33.86, 151.20)
        val downgrade = out.firstOrNull { it.key.startsWith("cell-downgrade-2g-") }
        assertTrue(downgrade != null)
        assertEquals("cell_downgrade", downgrade!!.kind)
        assertEquals(Tier.LOUD, downgrade.tier)
        assertTrue(downgrade.detail.contains("2G GSM"))
    }

    @Test
    fun flagsStrongLteTo3gDowngradeButNotWeakFadeWhileRoamingAndFlagsAu3gLoud() {
        val w = CellDowngradeWatch()
        // Overseas / roaming where 3G still exists: weak LTE -> 3G should NOT alert
        w.observe(CellDowngradeWatch.ServingCell("4G LTE", "23410", "100", "50", -112, roaming = true), 100.0, null, null)
        assertTrue(w.observe(CellDowngradeWatch.ServingCell("3G", "23410", "200", "50", -95, roaming = true), 110.0, null, null).isEmpty())

        // Overseas / roaming: strong 5G -> 3G SHOULD alert NOTIFY
        w.reset()
        w.observe(CellDowngradeWatch.ServingCell("5G NR", "23410", "100", "50", -82, roaming = true), 200.0, null, null)
        val out = w.observe(CellDowngradeWatch.ServingCell("3G", "23410", "201", "50", -85, roaming = true), 210.0, null, null)
        assertEquals(1, out.size)
        assertEquals("cell_downgrade", out[0].kind)
        assertEquals(Tier.NOTIFY, out[0].tier)

        // Post-2024 Australia (505xx non-roaming): all AU 3G networks shut down -> ALWAYS LOUD
        w.reset()
        w.observe(CellDowngradeWatch.ServingCell("4G LTE", "50502", "100", "50", -112), 300.0, null, null)
        val au3g = w.observe(CellDowngradeWatch.ServingCell("3G", "50502", "201", "50", -85), 310.0, null, null)
        assertEquals(1, au3g.size)
        assertEquals("cell_downgrade", au3g[0].kind)
        assertEquals(Tier.LOUD, au3g[0].tier)
    }

    @Test
    fun flagsStationaryTacChangeAndIgnoresMovingHandover() {
        val w = CellDowngradeWatch()
        val c1 = CellDowngradeWatch.ServingCell("4G LTE", "50501", "1001", "3000", -88)
        val c2 = CellDowngradeWatch.ServingCell("4G LTE", "50501", "1002", "4999", -86)
        w.observe(c1, 100.0, -33.8688, 151.2093)
        // Stationary (moved ~2 m): TAC changed -> NOTIFY
        val stationary = w.observe(c2, 120.0, -33.86881, 151.20931)
        assertEquals(1, stationary.size)
        assertEquals("cell_downgrade", stationary[0].kind)
        assertEquals(Tier.NOTIFY, stationary[0].tier)

        // Moving (~500 m): TAC change is normal -> no alert
        w.reset()
        w.observe(c1, 300.0, -33.8688, 151.2093)
        val moving = w.observe(c2, 320.0, -33.8735, 151.2093)
        assertTrue(moving.isEmpty())
    }

    // ---- LTE PCI reuse / eNodeB-aware regression tests (the real false-positive the user reported) ----

    /**
     * Real captured values. CIDs 23390010 and 23390002 both decode to eNodeB 91367 (ECI >> 8): they are two
     * sectors/carriers of ONE physical Optus tower, sharing EARFCN 9260 (B28) / PCI 146. This used to spam a
     * "Stationary LTE PCI collision" alert. It must now produce nothing.
     */
    @Test
    fun samePhysicalSiteSharingPciAndEarfcnDoesNotAlert() {
        val w = CellDowngradeWatch()
        val lat = -27.47; val lon = 153.02
        val a = CellDowngradeWatch.ServingCell("4G LTE", "50502", "23390010", "1000", -85, pci = 146, earfcn = 9260)
        val b = CellDowngradeWatch.ServingCell("4G LTE", "50502", "23390002", "1000", -85, pci = 146, earfcn = 9260)
        assertTrue(w.observe(a, 100.0, lat, lon).isEmpty())
        // Same eNodeB (91367), same TAC, no signal jump, stationary -> absolutely no finding.
        assertTrue(w.observe(b, 100.5, lat, lon).isEmpty())
        assertTrue(w.observe(a, 101.0, lat, lon).isEmpty())
    }

    /** Two DIFFERENT eNodeBs sharing a PCI+EARFCN, but nothing else wrong, must NOT raise a standalone alert. */
    @Test
    fun differentEnodeBsSharingPciAloneIsNotAStandaloneAlert() {
        val w = CellDowngradeWatch()
        val lat = -27.47; val lon = 153.02
        val a = CellDowngradeWatch.ServingCell("4G LTE", "50502", "25601", "1000", -85, pci = 146, earfcn = 9260)   // eNB 100
        val b = CellDowngradeWatch.ServingCell("4G LTE", "50502", "51201", "1000", -85, pci = 146, earfcn = 9260)   // eNB 200
        assertTrue(w.observe(a, 100.0, lat, lon).isEmpty())
        assertTrue(w.observe(b, 110.0, lat, lon).isEmpty())
    }

    /** PCI reuse by a different eNodeB only surfaces as a corroborating factor on another finding (here a stationary TAC change). */
    @Test
    fun pciReuseByDifferentEnodeBCorroboratesAConcurrentFinding() {
        val w = CellDowngradeWatch()
        val lat = -27.47; val lon = 153.02
        val a = CellDowngradeWatch.ServingCell("4G LTE", "50502", "25601", "1000", -85, pci = 146, earfcn = 9260)   // eNB 100
        val b = CellDowngradeWatch.ServingCell("4G LTE", "50502", "51201", "2000", -85, pci = 146, earfcn = 9260)   // eNB 200, TAC changed
        w.observe(a, 100.0, lat, lon)
        val out = w.observe(b, 110.0, lat, lon)
        assertEquals(1, out.size)
        assertEquals(Tier.NOTIFY, out[0].tier)
        assertTrue(out[0].threatFactors.any { it.contains("two different eNodeBs") })
    }

    /** An internally inconsistent (untrusted) snapshot is dropped and never becomes the baseline. */
    @Test
    fun untrustedSnapshotIsDroppedAndDoesNotPolluteBaseline() {
        val w = CellDowngradeWatch()
        val lat = -27.47; val lon = 153.02
        val a = CellDowngradeWatch.ServingCell("4G LTE", "50502", "25601", "1000", -88, pci = 10, earfcn = 9260)   // eNB 100
        val garbled = CellDowngradeWatch.ServingCell("4G LTE", "50502", "99999999", "9999", -60, pci = 1, earfcn = 3100, trusted = false)
        val b = CellDowngradeWatch.ServingCell("4G LTE", "50502", "25601", "2000", -86, pci = 10, earfcn = 9260)   // same eNB 100, TAC changed
        w.observe(a, 100.0, lat, lon)
        assertTrue(w.observe(garbled, 110.0, lat, lon).isEmpty())
        // prev is still 'a' (garbled was not stored), so the stationary TAC change a->b still fires normally.
        val out = w.observe(b, 120.0, lat, lon)
        assertEquals(1, out.size)
        assertEquals(Tier.NOTIFY, out[0].tier)
    }

    /** A strong signal jump between two carriers of the SAME eNodeB (e.g. B7 -> B28) is ordinary, not a cell jump. */
    @Test
    fun strongSignalJumpWithinSameEnodeBDoesNotAlert() {
        val w = CellDowngradeWatch()
        val lat = -27.47; val lon = 153.02
        val b7 = CellDowngradeWatch.ServingCell("4G LTE", "50502", "23390002", "1000", -95, pci = 146, earfcn = 3100)   // eNB 91367, B7
        val b28 = CellDowngradeWatch.ServingCell("4G LTE", "50502", "23390010", "1000", -72, pci = 200, earfcn = 9260)  // eNB 91367, B28, +23 dB
        w.observe(b7, 100.0, lat, lon)
        assertTrue(w.observe(b28, 110.0, lat, lon).isEmpty())
    }
}
