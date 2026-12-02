package com.hunt.core.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * In-place radix-2 complex FFT with precomputed twiddles and a Hann window — everything the
 * HackRF sweep decoder needs, with no allocation per call (it runs ~1000 times a second).
 */
class Fft(val size: Int) {
    init {
        require(size >= 8 && size and (size - 1) == 0) { "FFT size must be a power of two >= 8" }
    }

    private val cosT = DoubleArray(size / 2) { cos(-2.0 * PI * it / size) }
    private val sinT = DoubleArray(size / 2) { sin(-2.0 * PI * it / size) }
    private val rev = IntArray(size).also { r ->
        val bits = Integer.numberOfTrailingZeros(size)
        for (i in 0 until size) r[i] = Integer.reverse(i) ushr (32 - bits)
    }

    /** Hann window, same definition as hackrf_sweep: 0.5 * (1 - cos(2 pi i / (N - 1))). */
    val window = DoubleArray(size) { 0.5 * (1.0 - cos(2.0 * PI * it / (size - 1))) }

    fun transform(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until size) {
            val j = rev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= size) {
            val half = len / 2
            val step = size / len
            var start = 0
            while (start < size) {
                var k = 0
                for (m in 0 until half) {
                    val wr = cosT[k]; val wi = sinT[k]
                    val a = start + m; val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                    k += step
                }
                start += len
            }
            len *= 2
        }
    }

    companion object {
        /** hackrf_sweep's logPower: 20*log10(|x| * scale) computed as 10*log10(|x|^2 * scale^2). */
        fun powerDb(re: Double, im: Double, scale: Double): Double {
            val p = (re * re + im * im) * scale * scale
            return if (p <= 1e-20) -200.0 else 10.0 * log10(p)
        }
    }
}
