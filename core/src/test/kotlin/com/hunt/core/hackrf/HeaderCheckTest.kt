package com.hunt.core.hackrf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeaderCheckTest {
    private fun header(b: ByteArray, off: Int, fHz: Long) {
        b[off] = 0x7F; b[off + 1] = 0x7F
        for (i in 0 until 8) b[off + 2 + i] = ((fHz ushr (8 * i)) and 0xFF).toByte()
    }

    private val drone = listOf(2400 to 2500, 5640 to 5960)

    @Test fun realHeaderInsideThePlanIsAccepted() {
        val b = ByteArray(64)
        header(b, 0, 2_420_000_000L)
        assertEquals(2_420_000_000L, SweepBlockDecoder.headerFreqHz(b, 0))
        assertTrue(SweepBlockDecoder.isPlausibleHeader(b, 0, drone))
        header(b, 20, 5_940_000_000L)                       // last tuning step of the top range
        assertTrue(SweepBlockDecoder.isPlausibleHeader(b, 20, drone))
    }

    @Test fun strayMarkerInIqDataIsRejected() {
        val b = ByteArray(64)
        // 0x7F 0x7F followed by arbitrary sample bytes: decodes to an absurd / out-of-plan frequency.
        b[10] = 0x7F; b[11] = 0x7F
        for (i in 12 until 20) b[i] = (i * 37).toByte()
        assertFalse(SweepBlockDecoder.isPlausibleHeader(b, 10, drone))
        header(b, 30, 915_000_000L)                         // a valid-looking header, but not a band we sweep
        assertFalse(SweepBlockDecoder.isPlausibleHeader(b, 30, drone))
    }

    @Test fun noMarkerOrTooCloseToTheEnd() {
        val b = ByteArray(16)
        assertNull(SweepBlockDecoder.headerFreqHz(b, 0))
        header(b, 0, 2_420_000_000L)
        assertNull(SweepBlockDecoder.headerFreqHz(b, 8))    // fewer than 10 bytes left
        assertFalse(SweepBlockDecoder.isPlausibleHeader(b, -1, drone))
    }

    @Test fun decoderStillAgreesWithTheHelper() {
        // decode() and headerFreqHz() must read the same frequency from the same header.
        val b = ByteArray(SweepBlockDecoder.BYTES_PER_BLOCK)
        header(b, 0, 2_440_000_000L)
        val slices = SweepBlockDecoder().decode(b, 0, 0.0, "drone")
        assertEquals(2, slices.size)
        assertEquals(SweepBlockDecoder.headerFreqHz(b, 0), slices[0].lowHz)
    }
}
