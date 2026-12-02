package com.hunt.desktop

import com.hunt.core.engine.HuntEngine
import com.hunt.core.hackrf.SweepAssembler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneOffset

class HackRfCliTest {

    @Test
    fun mergeRangesCoalescesOverlapsAndEnforcesTenRangeLimit() {
        val allRanges = HuntEngine.PLANS["all"]!!.rangesMHz
        val merged = HackRfCli.mergeRanges(allRanges)
        assertTrue("Expected <= 10 ranges for libhackrf, got ${merged.size}", merged.size <= 10)
        // 900..940 and 935..960 should coalesce into 900..960
        assertTrue("Expected coalesced 900..960 range in $merged", merged.any { it.first == 900 && it.second == 960 })
        // Strict ascending order with no overlaps
        for (i in 0 until merged.size - 1) {
            assertTrue(merged[i].second < merged[i + 1].first)
        }
    }

    @Test
    fun buildCommandsAreStrictlyReceiveOnly() {
        val fakeBins = HackRfBinaries(File("/bin/info"), File("/bin/sweep"), File("/bin/transfer"), null)
        val sweepCmd = HackRfCli.buildSweepCommand(
            bins = fakeBins,
            rangesMHz = listOf(400 to 440, 2400 to 2500),
            lnaDb = 35, // rounds down to 8 dB step -> 32
            vgaDb = 31, // rounds down to 2 dB step -> 30
            amp = false,
            numSweeps = 12,
        )
        assertTrue("-f" in sweepCmd && "400:440" in sweepCmd && "2400:2500" in sweepCmd)
        assertTrue("-l" in sweepCmd && "32" in sweepCmd)
        assertTrue("-g" in sweepCmd && "30" in sweepCmd)
        assertTrue("-N" in sweepCmd && "12" in sweepCmd)
        assertFalse("-t" in sweepCmd)

        val iqCmd = HackRfCli.buildIqRxCommand(
            bins = fakeBins,
            freqHz = 1_090_000_000L,
            sampleRateHz = 2_000_000L,
            basebandBwHz = 2_500_000,
            numSamples = 6_000_000L,
        )
        assertTrue("-r" in iqCmd && "-" in iqCmd)
        assertTrue("-f" in iqCmd && "1090000000" in iqCmd)
        assertTrue("-n" in iqCmd && "6000000" in iqCmd)
        assertFalse("hackrf_transfer must NEVER invoke TX (-t)", "-t" in iqCmd)
    }

    @Test
    fun parseSweepCsvFeedsSweepAssemblerCleanly() {
        val asm = SweepAssembler()
        val l1 = "2026-11-24, 23:10:01.250, 400000000, 405000000, 1000000, 5, -82.5, -81.0, -79.5, -80.0, -83.2"
        val l2 = "2026-11-24, 23:10:01.260, 2400000000, 2405000000, 1000000, 5, -75.0, -60.5, -58.0, -61.0, -74.5"
        val l3 = "2026-11-24, 23:10:02.250, 400000000, 405000000, 1000000, 5, -82.0, -81.5, -79.0, -80.5, -83.0"

        val s1 = HackRfCli.parseSweepLine(l1, "all", ZoneOffset.UTC)
        val s2 = HackRfCli.parseSweepLine(l2, "all", ZoneOffset.UTC)
        val s3 = HackRfCli.parseSweepLine(l3, "all", ZoneOffset.UTC)
        assertNotNull(s1); assertNotNull(s2); assertNotNull(s3)

        assertEquals(null, asm.feed(s1!!))
        assertEquals(null, asm.feed(s2!!))
        // Frequency drop back to 400 MHz emits the completed sweep!
        val completed = asm.feed(s3!!)
        assertNotNull("Expected SweepAssembler to emit completed sweep on frequency wrap", completed)
        assertEquals(10, completed!!.freqs.size)
        assertEquals("all", completed.mode)
        assertEquals(-58.0, completed.power[7], 0.01)
    }

    @Test
    fun parseProbeOutputRecognizesConnectedAndDisconnectedStates() {
        val connected = HackRfCli.parseProbeOutput(
            """
            hackrf_info version: git-18b485e
            Found HackRF
            Index: 0
            Serial number: 00000000000000001234567890abcdef
            Board ID Number: 2 (HackRF One)
            Firmware Version: 2024.02.1 (API:1.08)
            """.trimIndent(),
            binDir = "/opt/hackrf/bin",
        )
        assertTrue(connected.connected)
        assertEquals("HackRF One", connected.boardName)
        assertEquals("00000000000000001234567890abcdef", connected.serial)
        assertTrue(connected.summary.contains("HackRF One"))

        val absent = HackRfCli.parseProbeOutput("hackrf_info version: git-18b485e\nNo HackRF boards found.\n")
        assertFalse(absent.connected)
        assertTrue(absent.toolsFound)
    }
}
