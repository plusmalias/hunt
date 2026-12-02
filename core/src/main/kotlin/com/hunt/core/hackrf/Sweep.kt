package com.hunt.core.hackrf

import com.hunt.core.dsp.Fft

/** One 5 MHz piece of a sweep: [lowHz, lowHz + binHz * db.size). */
class Slice(val tSec: Double, val lowHz: Long, val binHz: Double, val db: DoubleArray, val mode: String)

/** One full pass over the configured ranges: bin centre frequencies (Hz) and power (dB). */
class Sweep(val t: Double, val freqs: DoubleArray, val power: DoubleArray, val binHz: Double, val mode: String) {
    /** Bins with lo <= f < hi (freqs are sorted). Mirrors sentinel.sweep.Sweep.band(). */
    fun band(lo: Double, hi: Double): Pair<DoubleArray, DoubleArray> {
        var a = java.util.Arrays.binarySearch(freqs, lo).let { if (it < 0) -it - 1 else it }
        var b = java.util.Arrays.binarySearch(freqs, hi).let { if (it < 0) -it - 1 else it }
        if (a > b) a = b.also { b = a }
        return freqs.copyOfRange(a, b) to power.copyOfRange(a, b)
    }

    /** The bins inside [rangesMHz] as a sweep of another plan (splits a combined "all" sweep). */
    fun subset(rangesMHz: List<Pair<Int, Int>>, newMode: String): Sweep {
        val f = ArrayList<Double>(freqs.size); val p = ArrayList<Double>(freqs.size)
        for (i in freqs.indices) {
            val mhz = freqs[i] / 1e6
            if (rangesMHz.any { mhz >= it.first && mhz < it.second }) { f += freqs[i]; p += power[i] }
        }
        return Sweep(t, f.toDoubleArray(), p.toDoubleArray(), binHz, newMode)
    }
}

/**
 * Turns HackRF sweep-mode USB data into [Slice]s, exactly like hackrf_sweep (interleaved mode):
 *
 *   - data arrives in 16384-byte blocks; a block starts with 0x7F 0x7F and the tuned frequency (u64 LE, Hz),
 *     followed by signed 8-bit I/Q;
 *   - the LAST [fftSize] samples of the block are windowed (Hann), FFT'd and converted to dB;
 *   - two 5 MHz slices per block: [f, f+5 MHz] from bins 1+5N/8.. and [f+10, f+15 MHz] from bins 1+N/8..
 *     (the firmware tunes 7.5 MHz above f, so these are the clean parts of the 20 MHz band).
 */
class SweepBlockDecoder(val fftSize: Int = 256, val sampleRate: Double = 20e6) {
    private val fft = Fft(fftSize)
    private val re = DoubleArray(fftSize)
    private val im = DoubleArray(fftSize)
    private val pwr = DoubleArray(fftSize)
    val binHz = sampleRate / fftSize

    /** Decodes one block; returns its two slices, or empty if the block has no sweep header. */
    fun decode(block: ByteArray, offset: Int, tSec: Double, mode: String): List<Slice> {
        if (block[offset].toInt() != 0x7F || block[offset + 1].toInt() != 0x7F) return emptyList()
        var freq = 0L
        for (i in 7 downTo 0) freq = (freq shl 8) or (block[offset + 2 + i].toLong() and 0xFF)
        val start = offset + BYTES_PER_BLOCK - fftSize * 2
        for (i in 0 until fftSize) {
            val w = fft.window[i] / 128.0
            re[i] = block[start + 2 * i].toDouble() * w
            im[i] = block[start + 2 * i + 1].toDouble() * w
        }
        fft.transform(re, im)
        val scale = 1.0 / fftSize
        for (i in 0 until fftSize) pwr[i] = Fft.powerDb(re[i], im[i], scale)
        val q = fftSize / 4
        val a = DoubleArray(q) { pwr[it + 1 + (fftSize * 5) / 8] }
        val b = DoubleArray(q) { pwr[it + 1 + fftSize / 8] }
        val quarter = (sampleRate / 4).toLong()
        return listOf(
            Slice(tSec, freq, binHz, a, mode),
            Slice(tSec, freq + 2 * quarter, binHz, b, mode),
        )
    }

    companion object {
        const val BYTES_PER_BLOCK = 16384

        /** The tuned frequency in a block header (Hz), or null when [offset] doesn't start with 0x7F 0x7F. */
        fun headerFreqHz(block: ByteArray, offset: Int): Long? {
            if (offset < 0 || offset + 10 > block.size) return null
            if (block[offset].toInt() != 0x7F || block[offset + 1].toInt() != 0x7F) return null
            var freq = 0L
            for (i in 7 downTo 0) freq = (freq shl 8) or (block[offset + 2 + i].toLong() and 0xFF)
            return freq
        }

        /**
         * True when [offset] holds a real sweep header for this plan: 0x7F 0x7F followed by a tuned frequency the
         * firmware could actually be at (inside a planned range, with a margin for the 20 MHz tuning steps).
         * After a lost-alignment resync, a stray 0x7F 0x7F inside I/Q data would otherwise decode as a block at a
         * random frequency.
         */
        fun isPlausibleHeader(block: ByteArray, offset: Int, rangesMHz: List<Pair<Int, Int>>): Boolean {
            val f = headerFreqHz(block, offset) ?: return false
            val mhz = f / 1_000_000.0
            return rangesMHz.any { (lo, hi) -> mhz >= lo - 30 && mhz <= hi + 30 }
        }
    }
}

/**
 * Collects slices into whole sweeps (mirrors sentinel.sweep.SweepAssembler): slices step through the
 * configured ranges and only a drop of more than [newSweepDropHz] starts a new sweep.
 */
class SweepAssembler(private val newSweepDropHz: Double = 12e6) {
    private val cur = java.util.TreeMap<Double, Double>()
    private var t0 = 0.0
    private var lastLow = Long.MIN_VALUE
    private var binHz = 0.0
    private var mode = ""

    fun feed(s: Slice): Sweep? {
        var done: Sweep? = null
        if (cur.isNotEmpty() && (s.lowHz < lastLow - newSweepDropHz || s.mode != mode)) done = finish()
        if (cur.isEmpty()) {
            t0 = s.tSec; mode = s.mode
        }
        binHz = s.binHz
        lastLow = s.lowHz
        // Whole-hertz keys, like sentinel.sweep (round(lo + (i + 0.5) * bw)): baselines are keyed by them.
        for (i in s.db.indices) cur[Math.rint(s.lowHz + (i + 0.5) * s.binHz)] = s.db[i]
        return done
    }

    fun flush(): Sweep? = if (cur.isEmpty()) null else finish()

    /** Discard any partially accumulated sweep (e.g., before/after an ADS-B slice or USB stall re-arm). */
    fun clear() {
        cur.clear()
        lastLow = Long.MIN_VALUE
    }

    private fun finish(): Sweep {
        val f = DoubleArray(cur.size)
        val p = DoubleArray(cur.size)
        var i = 0
        for ((k, v) in cur) { f[i] = k; p[i] = v; i++ }
        cur.clear()
        lastLow = Long.MIN_VALUE
        return Sweep(t0, f, p, binHz, mode)
    }
}
