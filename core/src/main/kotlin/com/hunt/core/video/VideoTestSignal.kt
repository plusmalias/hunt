package com.hunt.core.video

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Synthetic analog FPV transmission: an interlaced PAL/NTSC composite test pattern (grey bars, ramp and a
 * moving frame-counter block), FM-modulated to HackRF-style signed 8-bit I/Q at [fs]. Used by the decoder
 * tests and by the app's "Test pattern" mode (checks the render path on a phone without a radio).
 *
 * Composite levels: sync −0.3, blanking 0, white +0.7 (1 V p-p); instantaneous frequency =
 * [offsetHz] ± [devHzPerVolt]·composite (sign flipped when [invert]).
 */
class VideoTestSignal(
    val std: VideoStandard,
    val fs: Int,
    val devHzPerVolt: Double = 7e6,
    val offsetHz: Double = 0.0,
    val invert: Boolean = false,
    val snrDb: Double = 40.0,
    val amp: Double = 60.0,
    seed: Long = 1L,
    /** FM audio subcarrier most analog VTXs add above the video (e.g. 6.5e6), 0 = none. */
    val audioSubcarrierHz: Double = 0.0,
    /** Subcarrier level in composite volts (deviation = this × [devHzPerVolt]). */
    val audioLevel: Double = 0.25,
) {
    private enum class H { HS_ACTIVE, HS_BLANK, CONT, EQ, BROAD, NONE }

    private val rnd = java.util.Random(seed)
    private var phase = 0.0
    private var t = 0L     // samples generated so far

    private val lineS = std.lineUs * 1e-6
    private val frameLines = (std.linesPerField * 2).toInt()

    /** Half-line kinds for broadcast line [line] (1-based), as (first half, second half). */
    private fun kinds(line: Int): Pair<H, H> = if (std == VideoStandard.PAL) when (line) {
        1, 2 -> H.BROAD to H.BROAD
        3 -> H.BROAD to H.EQ
        4, 5 -> H.EQ to H.EQ
        in 6..22 -> H.HS_BLANK to H.NONE
        in 23..310 -> H.HS_ACTIVE to H.CONT
        311, 312 -> H.EQ to H.EQ
        313 -> H.EQ to H.BROAD
        314, 315 -> H.BROAD to H.BROAD
        316, 317 -> H.EQ to H.EQ
        318 -> H.EQ to H.NONE
        in 319..335 -> H.HS_BLANK to H.NONE
        in 336..623 -> H.HS_ACTIVE to H.CONT
        else -> H.EQ to H.EQ          // 624, 625
    } else when (line) {
        1, 2, 3 -> H.EQ to H.EQ
        4, 5, 6 -> H.BROAD to H.BROAD
        7, 8, 9 -> H.EQ to H.EQ
        in 10..20 -> H.HS_BLANK to H.NONE
        in 21..262 -> H.HS_ACTIVE to H.CONT
        263 -> H.HS_ACTIVE to H.EQ
        264, 265 -> H.EQ to H.EQ
        266 -> H.EQ to H.BROAD
        267, 268 -> H.BROAD to H.BROAD
        269 -> H.BROAD to H.EQ
        270, 271 -> H.EQ to H.EQ
        272 -> H.EQ to H.NONE
        in 273..282 -> H.HS_BLANK to H.NONE
        else -> H.HS_ACTIVE to H.CONT   // 283..525
    }

    /** Frame row (0 until frameHeight) shown by broadcast line [line], or -1. */
    fun rowOf(line: Int): Int {
        val f1 = std.firstActiveLine
        val f2 = if (std == VideoStandard.PAL) 336 else 283
        val n = std.activeLines
        return when {
            line in f1 until f1 + n -> 2 * (line - f1)
            line in f2 until f2 + n -> 2 * (line - f2) + 1
            else -> -1
        }
    }

    /** Composite volts at sample time [sec] since start. */
    private fun composite(sec: Double): Double {
        val frameS = lineS * frameLines
        val frameNo = (sec / frameS).toInt()
        val inFrame = sec - frameNo * frameS
        val line0 = (inFrame / lineS).toInt()
        val tl = inFrame - line0 * lineS            // seconds into the line
        val line = line0 + 1
        val (k1, k2) = kinds(line)
        val half = tl >= lineS / 2
        val kind = if (half) k2 else k1
        val th = if (half) tl - lineS / 2 else tl    // seconds into the half line
        val tlUs = tl * 1e6
        return when (kind) {
            H.EQ -> if (th * 1e6 < 2.35) -0.3 else 0.0
            H.BROAD -> if (th * 1e6 < std.lineUs / 2 - 4.7) -0.3 else 0.0
            H.HS_BLANK -> if (tlUs < 4.7) -0.3 else 0.0
            H.NONE -> 0.0
            H.HS_ACTIVE, H.CONT -> when {
                tlUs < 4.7 -> -0.3
                tlUs >= std.activeStartUs && tlUs < std.activeStartUs + std.activeUs -> {
                    val row = rowOf(line)
                    if (row < 0) 0.0 else 0.7 * luma((tlUs - std.activeStartUs) / std.activeUs, row, std.frameHeight, frameNo)
                }
                else -> 0.0
            }
        }
    }

    /** Next [seconds] of the transmission as interleaved signed 8-bit I/Q. */
    fun generate(seconds: Double): ByteArray {
        val n = (seconds * fs).toInt()
        val out = ByteArray(n * 2)
        val sgn = if (invert) -1.0 else 1.0
        val sigma = if (snrDb >= 99) 0.0 else amp / sqrt(2 * 10.0.pow(snrDb / 10))
        for (k in 0 until n) {
            val sec = (t + k).toDouble() / fs
            var c = composite(sec)
            if (audioSubcarrierHz > 0) c += audioLevel * cos(2 * PI * audioSubcarrierHz * sec + 0.7 * sin(2 * PI * 1000.0 * sec))
            val f = offsetHz + sgn * devHzPerVolt * c
            phase += 2 * PI * f / fs
            if (phase > PI) phase -= 2 * PI else if (phase < -PI) phase += 2 * PI
            val i = amp * cos(phase) + sigma * rnd.nextGaussian()
            val q = amp * sin(phase) + sigma * rnd.nextGaussian()
            out[2 * k] = i.toInt().coerceIn(-127, 127).toByte()
            out[2 * k + 1] = q.toInt().coerceIn(-127, 127).toByte()
        }
        t += n
        return out
    }

    companion object {
        /**
         * Test-pattern brightness 0..1 at horizontal position [x] (0..1) of frame row [row] of [rows]:
         * top half 8 grey bars, bottom half a left→right ramp, plus a white block that moves with [frame].
         */
        fun luma(x: Double, row: Int, rows: Int, frame: Int): Double {
            val blockX = (frame % 8) / 8.0
            if (row in rows * 2 / 5 until rows / 2 && x >= blockX + 0.02 && x < blockX + 0.10) return 1.0
            return if (row < rows / 2) minOf(7, (x * 8).toInt()) / 7.0 else x
        }
    }
}
