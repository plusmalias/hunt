package com.hunt.core.dsp

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One narrow voice channel out of HackRF IQ: interleaved signed 8-bit I/Q at [FS] in, 16-bit mono audio at
 * [AUDIO_HZ] out. Narrowband FM (two-way radio) or AM (airband).
 *
 * The HackRF is tuned [OFFSET_HZ] BELOW the wanted frequency (its own DC spike then sits outside the channel);
 * the chain undoes that: shift by -fs/4 (sign flips only), average 8 (2 Msps -> 250 k), windowed-sinc low-pass
 * and take every 5th (-> 50 k, the channel), demodulate, de-emphasis (FM) / carrier removal (AM), low-pass,
 * take every 2nd (-> 25 k audio). Receive only. Analog voice only: digital radio comes out as noise.
 */
class ChannelRx(val am: Boolean, channelHz: Double = 12_500.0) {
    companion object {
        const val FS = 2_000_000
        const val OFFSET_HZ = FS / 4          // tune the radio to (wanted - OFFSET_HZ)
        const val CHANNEL_FS = 50_000
        const val AUDIO_HZ = 25_000
        private const val TAPS = 45
        private const val CH_TAPS = 65
        /** Audio samples produced for [iqBytes] bytes of IQ (upper bound, for sizing the output buffer). */
        fun maxAudio(iqBytes: Int) = iqBytes / 2 / (FS / AUDIO_HZ) + 2
    }

    // Channel filter: half the channel width, a little wider for AM's two sidebands of ~3 kHz speech.
    private val taps = FloatArray(TAPS).also { h ->
        val fc = 14_000.0 / 250_000.0      // anti-alias only (cutoff / sample rate at 250 k); the channel filter follows at 50 k
        var sum = 0.0
        for (k in 0 until TAPS) {
            val m = k - (TAPS - 1) / 2.0
            val sinc = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
            val w = 0.42 - 0.5 * cos(2 * PI * k / (TAPS - 1)) + 0.08 * cos(4 * PI * k / (TAPS - 1))   // Blackman
            h[k] = (sinc * w).toFloat(); sum += h[k]
        }
        for (k in 0 until TAPS) h[k] = (h[k] / sum).toFloat()
    }
    // Channel filter at 50 k: sharp enough to reject the neighbouring channel (65 taps = ~4 kHz transition).
    private val chTaps = FloatArray(CH_TAPS).also { h ->
        val fc = (if (am) 4_500.0 else channelHz * 0.40) / CHANNEL_FS
        var sum = 0.0
        for (k in 0 until CH_TAPS) {
            val m = k - (CH_TAPS - 1) / 2.0
            val sinc = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
            val w = 0.42 - 0.5 * cos(2 * PI * k / (CH_TAPS - 1)) + 0.08 * cos(4 * PI * k / (CH_TAPS - 1))
            h[k] = (sinc * w).toFloat(); sum += h[k]
        }
        for (k in 0 until CH_TAPS) h[k] = (h[k] / sum).toFloat()
    }
    private val chI = FloatArray(CH_TAPS)
    private val chQ = FloatArray(CH_TAPS)
    private var chPos = 0
    private val histI = FloatArray(TAPS)
    private val histQ = FloatArray(TAPS)
    private var hPos = 0
    private var phase = 0          // sample index mod 4 for the -fs/4 shift
    private var accI = 0; private var accQ = 0; private var accN = 0
    private var dec5 = 0
    private var prevI = 0f; private var prevQ = 0f
    private var deemph = 0f
    private var amMean = 0f
    private var dcBlock = 0f
    private var lp = 0f
    private var dec2 = 0
    private var power = 1e-9
    // FM: full scale at the channel's peak deviation (2.5 kHz in a 12.5 kHz channel, 5 kHz in 25 kHz).
    private val fmGain = (CHANNEL_FS / (2 * PI * (channelHz / 5.0))).toFloat()
    private val deemphA = (1 - exp(-1.0 / (CHANNEL_FS * 530e-6))).toFloat()    // ~300 Hz corner (land mobile)
    private val lpA = (1 - exp(-2 * PI * 3_400.0 / CHANNEL_FS)).toFloat()
    private val dcA = (1 - exp(-2 * PI * 200.0 / CHANNEL_FS)).toFloat()        // also takes most of a CTCSS tone out

    /** Channel power in dB relative to full scale (smoothed ~20 ms): the squelch / signal meter. */
    val levelDb: Double get() = 10 * log10(power)

    /**
     * Process [n] bytes of IQ; audio is written to [out] (silence when [mute]) and the count returned.
     * [out] must hold at least [maxAudio] (n) samples.
     */
    fun feed(iq: ByteArray, n: Int, out: ShortArray, mute: Boolean = false): Int {
        var o = 0
        var k = 0
        while (k + 1 < n) {
            val i = iq[k].toInt(); val q = iq[k + 1].toInt(); k += 2
            // x * (-j)^phase
            when (phase) {
                0 -> { accI += i; accQ += q }
                1 -> { accI += q; accQ -= i }
                2 -> { accI -= i; accQ -= q }
                else -> { accI -= q; accQ += i }
            }
            phase = (phase + 1) and 3
            if (++accN < 8) continue
            histI[hPos] = accI / 1024f; histQ[hPos] = accQ / 1024f      // 8 samples of +-128 -> +-1
            hPos = if (hPos + 1 == TAPS) 0 else hPos + 1
            accI = 0; accQ = 0; accN = 0
            if (++dec5 < 5) continue
            dec5 = 0
            var ai = 0f; var aq = 0f
            var p = hPos
            for (t in 0 until TAPS) { ai += taps[t] * histI[p]; aq += taps[t] * histQ[p]; p = if (p + 1 == TAPS) 0 else p + 1 }
            chI[chPos] = ai; chQ[chPos] = aq
            chPos = if (chPos + 1 == CH_TAPS) 0 else chPos + 1
            var ci = 0f; var cq = 0f
            p = chPos
            for (t in 0 until CH_TAPS) { ci += chTaps[t] * chI[p]; cq += chTaps[t] * chQ[p]; p = if (p + 1 == CH_TAPS) 0 else p + 1 }
            power += 0.001 * ((ci * ci + cq * cq).toDouble() - power)
            var a: Float
            if (am) {
                val mag = sqrt(ci * ci + cq * cq)
                amMean += 0.0005f * (mag - amMean)                         // carrier level (slow): AGC + DC removal
                a = if (amMean > 1e-6f) (mag - amMean) / amMean else 0f
            } else {
                // Phase step between consecutive samples = instantaneous frequency.
                val re = ci * prevI + cq * prevQ
                val im = cq * prevI - ci * prevQ
                prevI = ci; prevQ = cq
                val d = atan2(im, re) * fmGain
                deemph += deemphA * (d - deemph)
                a = deemph * 4f                                            // de-emphasis costs level at speech frequencies
            }
            dcBlock += dcA * (a - dcBlock)
            a -= dcBlock
            lp += lpA * (a - lp)
            if (++dec2 < 2) continue
            dec2 = 0
            val s = if (mute) 0f else (lp * 16000f).coerceIn(-32767f, 32767f)
            out[o++] = s.toInt().toShort()
        }
        return o
    }
}
