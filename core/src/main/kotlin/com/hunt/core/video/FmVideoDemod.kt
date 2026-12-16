package com.hunt.core.video

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** IQ → composite video stage; [FmVideoDemod] is the reference, the app can plug in a native equivalent. */
interface VideoDemod {
    val videoFs: Int
    val powerDb: Float
    fun maxOut(iqBytes: Int): Int
    fun feed(iq: ByteArray, n: Int, out: FloatArray): Int
    fun reset()
}

/**
 * Wideband FM demodulator for analog FPV video: interleaved signed 8-bit HackRF I/Q at [fs] in, composite
 * video samples at [videoFs] out (instantaneous frequency in radians per input sample, unscaled — the
 * composite decoder levels it from the sync pulses).
 *
 * Chain: block DC removal (the HackRF's own DC spike at the tuned centre), polar discriminator
 * arg(x[n]·conj(x[n-1])) with a fast polynomial atan2, a windowed-sinc low-pass at ~3.6 MHz at the input rate
 * (luma; rejects the 6-6.5 MHz audio subcarrier and damps chroma), then 2:1 decimation at 14 Msps and above.
 * Allocation-free per block; one instance per stream (keeps filter state between blocks).
 */
class FmVideoDemod(val fs: Int) : VideoDemod {
    val decim: Int = decimFor(fs)
    override val videoFs: Int = fs / decim

    private val taps: FloatArray = tapsFor(fs)
    private val nt = taps.size
    private val hist = FloatArray(2 * nt)
    private var hp = 0
    private var dcI = 0f
    private var dcQ = 0f
    private var pI = 0f
    private var pQ = 0f
    private var acc = 0f
    private var accN = 0

    /** Mean IQ power of the last block, dB relative to full scale (0 dB = a full-scale carrier). */
    @Volatile override var powerDb: Float = -99f
        private set

    /** Upper bound on video samples produced for [iqBytes] bytes of IQ. */
    override fun maxOut(iqBytes: Int): Int = iqBytes / 2 / decim + 2

    override fun reset() {
        hist.fill(0f); hp = 0; dcI = 0f; dcQ = 0f; pI = 0f; pQ = 0f; acc = 0f; accN = 0
    }

    /** Demodulates [n] bytes of [iq] into [out]; returns the number of video samples written. */
    override fun feed(iq: ByteArray, n: Int, out: FloatArray): Int {
        val m = n / 2
        if (m == 0) return 0
        var o = 0
        var sumI = 0L
        var sumQ = 0L
        var pw = 0.0
        var lpI = pI
        var lpQ = pQ
        var a = acc
        var an = accN
        val dI = dcI
        val dQ = dcQ
        val dec = decim
        val t = taps
        val h = hist
        val tn = nt
        var hpos = hp
        var k = 0
        while (k < m) {
            val ri = iq[2 * k].toInt()
            val rq = iq[2 * k + 1].toInt()
            sumI += ri; sumQ += rq
            val i = ri - dI
            val q = rq - dQ
            pw += (i * i + q * q).toDouble()
            val re = i * lpI + q * lpQ
            val im = q * lpI - i * lpQ
            lpI = i; lpQ = q
            // Low-pass at the INPUT rate before keeping every dec-th sample: the analog VTX audio subcarrier
            // (6.0-6.5 MHz) would otherwise fold into the luma band.
            val dphi = fastAtan2(im, re)
            h[hpos] = dphi; h[hpos + tn] = dphi
            hpos++
            if (hpos == tn) hpos = 0
            if (++an == dec) {
                an = 0
                var y = 0f
                var j = 0
                while (j < tn) { y += t[j] * h[hpos + j]; j++ }
                out[o++] = y
            }
            k++
        }
        pI = lpI; pQ = lpQ; acc = a; accN = an; hp = hpos
        dcI = 0.9f * dcI + 0.1f * (sumI.toFloat() / m)
        dcQ = 0.9f * dcQ + 0.1f * (sumQ.toFloat() / m)
        powerDb = (10 * log10(max(pw / m, 1e-9) / (127.0 * 127.0))).toFloat()
        return o
    }

    companion object {
        /** 2:1 decimation at 14 Msps and above (video stays at 8-12.5 Msps). */
        fun decimFor(fs: Int): Int = if (fs >= 14_000_000) 2 else 1
        /** Luma low-pass at the INPUT rate, applied before decimation (shared with native implementations). */
        fun tapsFor(fs: Int): FloatArray = lowpass(fs.toDouble(), 3_600_000.0, if (fs >= 14_000_000) 31 else 21)

        /** Linear-phase windowed-sinc (Blackman) low-pass, unity DC gain. */
        fun lowpass(fs: Double, cutoffHz: Double, n: Int): FloatArray {
            val fc = cutoffHz / fs
            val h = FloatArray(n)
            var sum = 0.0
            for (k in 0 until n) {
                val m = k - (n - 1) / 2.0
                val sinc = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
                val w = 0.42 - 0.5 * cos(2 * PI * k / (n - 1)) + 0.08 * cos(4 * PI * k / (n - 1))
                h[k] = (sinc * w).toFloat(); sum += h[k]
            }
            for (k in 0 until n) h[k] = (h[k] / sum).toFloat()
            return h
        }

        /** atan2 to ~1e-5 rad (3rd-order minimax on the octant), no transcendental calls. */
        @Suppress("NOTHING_TO_INLINE")
        inline fun fastAtan2(y: Float, x: Float): Float {
            val ax = abs(x)
            val ay = abs(y)
            val mx = max(ax, ay)
            if (mx == 0f) return 0f
            val a = min(ax, ay) / mx
            val s = a * a
            var r = ((-0.0464964749f * s + 0.15931422f) * s - 0.327622764f) * s * a + a
            if (ay > ax) r = 1.5707964f - r
            if (x < 0) r = 3.1415927f - r
            return if (y < 0) -r else r
        }
    }
}
