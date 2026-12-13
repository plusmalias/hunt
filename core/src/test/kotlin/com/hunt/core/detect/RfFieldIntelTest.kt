package com.hunt.core.detect

import com.hunt.core.engine.Location
import com.hunt.core.map.MapAgg
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RfFieldIntelTest {

    @Test fun fieldListenPresetsCoverCoreAuAndGlobalBands() {
        val presets = RfPresets.fieldListenPresets
        assertTrue(presets.size >= 6)
        assertTrue(presets.all { it.freqMHz in 100.0..1000.0 })
        val airGuard = presets.first { it.freqMHz == 121.5 }
        assertTrue(airGuard.am)
        val uhf40 = presets.first { it.freqMHz == 477.4 }
        assertEquals(false, uhf40.am)
    }

    @Test fun computesExact3gppLteDownlinkFrequencyAndCellBreakdown() {
        // B28 (700 APT): F_DL_low = 758.0, N_Offs = 9210 -> 9410 = 778.0 MHz
        assertEquals(778.0, MapAgg.lteDownlinkMHz(9410)!!, 0.05)
        // B3 (1800): F_DL_low = 1805.0, N_Offs = 1200 -> 1300 = 1815.0 MHz
        assertEquals(1815.0, MapAgg.lteDownlinkMHz(1300)!!, 0.05)
        // B7 (2600): F_DL_low = 2620.0, N_Offs = 2750 -> 2850 = 2630.0 MHz
        assertEquals(2630.0, MapAgg.lteDownlinkMHz(2850)!!, 0.05)
        // B1 (2100): F_DL_low = 2110.0, N_Offs = 0 -> 100 = 2120.0 MHz
        assertEquals(2120.0, MapAgg.lteDownlinkMHz(100)!!, 0.05)
        assertNull(MapAgg.lteDownlinkMHz(-1))
        assertNull(MapAgg.lteDownlinkMHz(999999))

        val eci = ((91367L shl 8) or 2L).toString()
        val brk = MapAgg.lteCellBreakdown(eci)
        assertNotNull(brk)
        assertEquals(91367L, brk.eNodeBId)
        assertEquals(2, brk.sectorId)
        assertNull(MapAgg.lteCellBreakdown("2147483647"))
    }

    @Test fun computesWifiChannelAndBandAcross24And5And6Ghz() {
        val ch1 = WifiChannelInfo.fromFreqMHz(2412.0)
        assertNotNull(ch1)
        assertEquals(1, ch1.channel)
        assertEquals("2.4 GHz", ch1.band)

        val ch6 = WifiChannelInfo.fromFreqMHz(2437.0)
        assertEquals(6, ch6?.channel)

        val ch149 = WifiChannelInfo.fromFreqMHz(5745.0)
        assertNotNull(ch149)
        assertEquals(149, ch149.channel)
        assertEquals("5 GHz", ch149.band)

        val ch6g = WifiChannelInfo.fromFreqMHz(6135.0)
        assertNotNull(ch6g)
        assertEquals(37, ch6g.channel)
        assertEquals("6 GHz", ch6g.band)
    }

    @Test fun computesMultiSegmentWalkTrackDistanceWithoutBridgingGaps() {
        assertEquals(0.0, MapAgg.trackDistanceM(emptyList()), 0.001)
        val seg1 = listOf(
            Location(-27.4700, 153.0200, 5.0),
            Location(-27.4690, 153.0200, 5.0), // ~111.3 m north
        )
        val seg2 = listOf(
            Location(-27.4000, 153.0200, 5.0), // 7.7 km jump in separate segment (must NOT be summed)
            Location(-27.3990, 153.0200, 5.0), // ~111.3 m north
        )
        val total = MapAgg.trackDistanceM(listOf(seg1, seg2))
        assertTrue(total in 215.0..230.0, "expected ~222.6 m across two segments without gap jump, got $total")
    }

    @Test fun clearDirectionSamplesPreservesLockedTargetWhileResettingPolarAndPeak() {
        val eng = com.hunt.core.engine.HuntEngine()
        eng.headingDeg = 90.0
        eng.lockTarget(com.hunt.core.engine.LockedTarget("radio-aa", "Test Tag", 0.0, 0.0, radioId = "AA:BB:CC:80:7a:80"))
        eng.onPhoneRadios(10.0, listOf(com.hunt.core.engine.RadioSighting("AA:BB:CC:80:7a:80", "ble", "Test Tag", "tracker", -50)))
        eng.headingDeg = 180.0
        eng.onPhoneRadios(12.0, listOf(com.hunt.core.engine.RadioSighting("AA:BB:CC:80:7a:80", "ble", "Test Tag", "tracker", -70)))
        assertTrue(eng.snapshot(12.0).df.isNotEmpty())
        eng.clearDirectionSamples()
        val snap = eng.snapshot(12.5)
        assertNotNull(snap.lock)
        assertTrue(snap.df.isEmpty())
    }
}
