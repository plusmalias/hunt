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
}
