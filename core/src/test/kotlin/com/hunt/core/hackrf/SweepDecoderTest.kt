package com.hunt.core.hackrf

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SweepDecoderTest {
    /** A sweep-mode block tuned for header frequency [fHz] with one tone at absolute [toneHz]. */
    private fun block(fHz: Long, toneHz: Double, amp: Double = 100.0): ByteArray {
        val b = ByteArray(SweepBlockDecoder.BYTES_PER_BLOCK)
        b[0] = 0x7F; b[1] = 0x7F
        for (i in 0 until 8) b[2 + i] = ((fHz ushr (8 * i)) and 0xFF).toByte()
        val lo = fHz + 7.5e6           // the firmware tunes 7.5 MHz above the header frequency
        val rel = toneHz - lo
        for (n in 10 / 2 until SweepBlockDecoder.BYTES_PER_BLOCK / 2) {
            val ph = 2 * PI * rel * n / 20e6
            b[2 * n] = (amp * cos(ph)).roundToInt().toByte()
            b[2 * n + 1] = (amp * sin(ph)).roundToInt().toByte()
        }
        return b
    }

    @Test
    fun toneLandsInTheRightSliceAndBin() {
        val d = SweepBlockDecoder()
        val f = 2_400_000_000L
        val sl = d.decode(block(f, f + 2.0e6), 0, 0.0, "drone")
        assertEquals(2, sl.size)
        assertEquals(f, sl[0].lowHz)
        assertEquals(f + 10_000_000L, sl[1].lowHz)
        assertEquals(64, sl[0].db.size)
        val peakA = sl[0].db.indices.maxByOrNull { sl[0].db[it] }!!
        assertTrue(peakA in 24..27, "peak bin $peakA")                  // 2 MHz / 78.125 kHz = 25.6
        assertTrue(sl[0].db[peakA] - sl[0].db.sorted()[32] > 30.0)       // well above the floor
        val sl2 = d.decode(block(f, f + 12.0e6), 0, 0.0, "drone")
        val peakB = sl2[1].db.indices.maxByOrNull { sl2[1].db[it] }!!
        assertTrue(peakB in 24..27, "peak bin $peakB")
    }

    @Test
    fun blocksWithoutHeaderAreSkipped() {
        assertTrue(SweepBlockDecoder().decode(ByteArray(SweepBlockDecoder.BYTES_PER_BLOCK), 0, 0.0, "drone").isEmpty())
    }

    @Test
    fun assemblerStartsANewSweepOnlyOnALargeDrop() {
        val d = SweepBlockDecoder()
        val asm = SweepAssembler()
        var done: Sweep? = null
        for (pass in 0 until 2) {
            for (step in 0 until 5) {
                val f = 2_400_000_000L + step * 20_000_000L
                for (s in d.decode(block(f, f + 1e6), 0, pass.toDouble(), "drone")) done = asm.feed(s) ?: done
            }
        }
        assertNotNull(done)
        assertEquals(5 * 2 * 64, done!!.freqs.size)
        assertTrue((1 until done.freqs.size).all { done.freqs[it - 1] < done.freqs[it] })
        val (bf, _) = done.band(2400e6, 2420e6)
        assertEquals(128, bf.size)                                      // two 5 MHz slices per 20 MHz step
    }
}
