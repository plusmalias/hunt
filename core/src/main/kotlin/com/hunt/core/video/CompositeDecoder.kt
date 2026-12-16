package com.hunt.core.video

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Composite video samples (output of [FmVideoDemod], any scale/polarity) → grayscale frames.
 *
 * - Acquisition: per-block level percentiles give a sync slicer threshold; polarity (some transmitters
 *   deviate the other way) is picked by which extreme carries line-rate ~4.7 µs pulses.
 * - Horizontal: sync leading edges (sub-sample interpolated) drive a second-order flywheel PLL on the
 *   line period; missed or noisy pulses are bridged by prediction, a long run of misses re-acquires.
 * - Vertical: the first broad pulse of a field (>12 µs) marks vertical sync; its phase against the line
 *   grid gives field parity; lines between vertical syncs give PAL (312/313) vs NTSC (262/263).
 * - Levels: sync tip and blanking (back porch) tracked per picture line; white = blanking + 7/3·sync
 *   amplitude (sync-referenced AGC, independent of scene content).
 *
 * Output: ARGB_8888 `IntArray` [width]×[height] passed to [onFrame] at the end of every field (the buffer is
 * reused: copy it before returning). Not thread-safe: one feeding thread.
 */
class CompositeDecoder(val videoFs: Double) {
    var stdMode: StdMode = StdMode.AUTO
        set(v) { field = v; when (v) { StdMode.PAL -> setStandard(VideoStandard.PAL, true); StdMode.NTSC -> setStandard(VideoStandard.NTSC, true); StdMode.AUTO -> stdConfirmed = false } }
    var polarity: Polarity = Polarity.AUTO
        set(v) { field = v; if (v != Polarity.AUTO) { sign = if (v == Polarity.INVERTED) -1f else 1f; unlock() } }
    var deinterlace: Deinterlace = Deinterlace.BOB
    /** -0.5..0.5 of full scale. */
    var brightness: Float = 0f
    var contrast: Float = 1f
    var onFrame: ((IntArray, Int, Int) -> Unit)? = null

    val width = 640
    var standard: VideoStandard = VideoStandard.PAL
        private set
    var height: Int = standard.frameHeight
        private set
    private var frame = IntArray(width * height)

    // ---- status (read from any thread; approximate is fine) ----
    @Volatile var locked = false; private set
    @Volatile var vsyncLocked = false; private set
    @Volatile var inverted = false; private set
    @Volatile var fields = 0L; private set
    /** Fraction of lines in the last field whose sync pulse was found where expected. */
    @Volatile var syncQuality = 0f; private set
    /** Sync pulses accepted by the line PLL since creation (used to score a channel). */
    @Volatile var hitsTotal = 0L; private set
    private var stdConfirmed = false

    private val us = videoFs / 1e6
    private val ring = FloatArray(RING)
    private var abs = 0L
    private var sign = 1f

    // levels / slicer
    private var syncLvl = 0f
    private var blankLvl = 1f
    private var thr = 0.5f
    private var hyst = 0.05f
    private var levelLines = 0

    // pulse detector
    private var inPulse = false
    private var pulseStart = 0.0
    private var prev = 0f

    // line timing
    private var period = 64.0 * us
    private var nextLine = 0.0
    private var missAt = Long.MAX_VALUE
    private var acqGood = 0
    private var acqSum = 0.0
    private var lastHs = -1e18
    private var missRun = 0
    private var hits = 0
    private var misses = 0
    private var fl = 0
    private var parity = 0
    private var lastLineStart = 0.0
    private var lastVsync = -1e18
    private var linesSinceVsync = 0
    private var lastVote: VideoStandard? = null

    // deferred line render queue (a line is drawn once all its samples are in the ring)
    private val qPos = DoubleArray(Q)
    private val qFl = IntArray(Q)
    private val qPar = IntArray(Q)
    private val qAt = LongArray(Q)
    private var qHead = 0
    private var qN = 0

    // acquisition scratch
    private val sortBuf = FloatArray(4096)

    fun reset() {
        abs = 0; inPulse = false; prev = 0f; qN = 0; qHead = 0; fl = 0
        lastVsync = -1e18; linesSinceVsync = 0; lastVote = null
        if (stdMode == StdMode.AUTO) stdConfirmed = false
        unlock()
    }

    private fun unlock() {
        locked = false; vsyncLocked = false; acqGood = 0; acqSum = 0.0; lastHs = -1e18; missRun = 0; missAt = Long.MAX_VALUE
    }

    fun feed(v: FloatArray, n: Int) {
        if (n <= 0) return
        if (!locked) acquire(v, n)
        // Hot loop (10-12.5 M samples/s on a phone): locals only; timing/render work happens at the next event.
        val r = ring
        val sg = sign
        var x0 = prev
        var a = abs
        var wi = (a and MASK).toInt()
        var t = thr
        var tUp = thr + hyst
        var inP = inPulse
        var next = nextEvent()
        var k = 0
        while (k < n) {
            val x = v[k] * sg
            r[wi] = x
            wi = (wi + 1) and MASKI
            if (!inP) {
                if (x < t) {
                    inP = true
                    val d = x0 - x
                    pulseStart = (a - 1) + (if (d > 1e-12f) ((x0 - t) / d).toDouble() else 1.0)
                }
            } else if (x > tUp) {
                inP = false
                val d = x - x0
                val end = (a - 1) + (if (d > 1e-12f) ((tUp - x0) / d).toDouble() else 1.0)
                abs = a
                onPulse(pulseStart, end - pulseStart)
                next = nextEvent(); t = thr; tUp = thr + hyst
            }
            x0 = x
            a++
            if (a >= next) {
                abs = a
                if (a >= missAt) flywheel()
                while (qN > 0 && a >= qAt[qHead]) renderHead()
                next = nextEvent(); t = thr; tUp = thr + hyst
            }
            k++
        }
        abs = a
        prev = x0
        inPulse = inP
    }

    private fun nextEvent(): Long = if (qN > 0) minOf(missAt, qAt[qHead]) else missAt

    // ------------------------------------------------------------------ acquisition

    private fun acquire(v: FloatArray, n: Int) {
        val step = maxOf(1, n / sortBuf.size)
        var m = 0
        var k = 0
        while (k < n && m < sortBuf.size) { sortBuf[m++] = v[k]; k += step }
        if (m < 64) return
        java.util.Arrays.sort(sortBuf, 0, m)
        val lo = sortBuf[(m * 0.005).toInt()]
        val hi = sortBuf[minOf(m - 1, (m * 0.995).toInt())]
        val range = hi - lo
        if (range <= 1e-6f) return
        if (polarity == Polarity.AUTO) {
            val cn = countLineSyncs(v, n, 1f, lo + 0.15f * range)
            val ci = countLineSyncs(v, n, -1f, -hi + 0.15f * range)
            val cur = if (sign > 0) cn else ci
            val other = if (sign > 0) ci else cn
            if (other > cur * 3 / 2 + 3) sign = -sign
        }
        inverted = sign < 0
        val base = if (sign > 0) lo else -hi
        syncLvl = base
        blankLvl = base + 0.3f * range
        thr = base + 0.15f * range
        hyst = 0.05f * range
    }

    /** Counts ~4.7 µs pulses (below [t] after applying [sgn]) spaced one line apart. */
    private fun countLineSyncs(v: FloatArray, n: Int, sgn: Float, t: Float): Int {
        var inP = false
        var start = 0
        var lastStart = -1_000_000
        var count = 0
        val wMin = 3.2 * us; val wMax = 7.5 * us
        val sMin = 62.8 * us; val sMax = 65.0 * us
        for (k in 0 until n) {
            val x = v[k] * sgn
            if (!inP) { if (x < t) { inP = true; start = k } }
            else if (x > t) {
                inP = false
                val w = k - start
                if (w.toDouble() in wMin..wMax) {
                    val sp = start - lastStart
                    if (sp.toDouble() in sMin..sMax) count++
                    lastStart = start
                }
            }
        }
        return count
    }

    // ------------------------------------------------------------------ timing

    private fun onPulse(start: Double, w: Double) {
        val wUs = w / us
        if (wUs >= 3.2 && wUs <= 7.5) hsync(start)
        else if (wUs > 12.0 && wUs < 35.0) broad(start)
    }

    private fun hsync(start: Double) {
        if (!locked) {
            val sp = start - lastHs
            lastHs = start
            val spUs = sp / us
            if (spUs in 62.8..65.0) { acqGood++; acqSum += sp } else { acqGood = 0; acqSum = 0.0 }
            if (acqGood >= 10) {
                period = acqSum / acqGood
                locked = true; missRun = 0; hits = 0; misses = 0; levelLines = 0
                if (stdMode == StdMode.AUTO && !stdConfirmed) setStandard(if (period / us > 63.78) VideoStandard.PAL else VideoStandard.NTSC, false)
                scheduleLine(start)
                nextLine = start + period
                setMissAt()
            }
            return
        }
        val err = start - nextLine
        val win = (if (missRun > 4) 6.0 else 2.5) * us
        if (abs(err) <= win) {
            val pos = nextLine + 0.5 * err
            period = (period + 0.02 * err).coerceIn(62.5 * us, 65.5 * us)
            scheduleLine(pos)
            nextLine = pos + period
            missRun = 0; hits++; hitsTotal++
            setMissAt()
        }
    }

    private fun setMissAt() {
        val win = (if (missRun > 4) 6.0 else 2.5) * us
        missAt = ceil(nextLine + win + 8.0 * us).toLong()
    }

    private fun flywheel() {
        if (!locked) { missAt = Long.MAX_VALUE; return }
        scheduleLine(nextLine)
        nextLine += period
        misses++; missRun++
        if (missRun > 40) { unlock(); return }
        setMissAt()
    }

    private fun broad(start: Double) {
        if (!locked) return
        if (start - lastVsync < 200 * period) return      // one vertical sync per field
        val d = (start - lastLineStart) / period
        val frac = d - floor(d)
        val vote = when (linesSinceVsync) {
            in 300..325 -> VideoStandard.PAL
            in 250..275 -> VideoStandard.NTSC
            else -> null
        }
        val haveField = lastVsync > 0
        vsyncLocked = haveField && vote != null
        if (stdMode == StdMode.AUTO && vote != null && vote == lastVote && (vote != standard || !stdConfirmed)) setStandard(vote, true)
        lastVote = vote
        emitField()
        parity = if (frac in 0.25..0.75) 1 else 0
        fl = standard.vsyncLine
        linesSinceVsync = 0
        lastVsync = start
    }

    private fun scheduleLine(pos: Double) {
        fl++; linesSinceVsync++
        if (fl > standard.linesPerField + 20) {   // vertical sync lost: free-run so the picture rolls instead of freezing
            emitField(); fl = 0; vsyncLocked = false
        }
        lastLineStart = pos
        if (qN == Q) { qHead = (qHead + 1) % Q; qN-- }
        val i = (qHead + qN) % Q
        qPos[i] = pos; qFl[i] = fl; qPar[i] = parity
        qAt[i] = ceil(pos + (standard.activeStartUs + standard.activeUs + 0.5) * us).toLong()
        qN++
    }

    // ------------------------------------------------------------------ render

    private fun mean(from: Double, to: Double): Float {
        val i0 = from.toLong()
        val c = (to.toLong() - i0).toInt()
        if (c <= 0) return 0f
        var j = (i0 and MASK).toInt()
        var s = 0f
        for (q in 0 until c) { s += ring[j]; j = (j + 1) and MASKI }
        return s / c
    }

    private fun renderHead() {
        val pos = qPos[qHead]
        val l = qFl[qHead]
        val par = qPar[qHead]
        qHead = (qHead + 1) % Q; qN--
        if (abs - pos > RING - 8) return
        val std = standard
        val row = l - std.firstActiveLine
        if (row < 0 || row >= std.activeLines) return
        // Track sync tip and blanking on picture lines only (vertical interval has broad/equalising pulses there).
        val s = mean(pos + 1.0 * us, pos + 3.5 * us)
        val b = mean(pos + 5.8 * us, pos + (std.activeStartUs - 0.5) * us)
        if (b - s > 1e-6f) {
            val a = if (levelLines < 50) 0.3f else 0.05f
            levelLines++
            syncLvl += a * (s - syncLvl)
            blankLvl += a * (b - blankLvl)
            val amp = blankLvl - syncLvl
            if (amp > 1e-6f) { thr = syncLvl + 0.5f * amp; hyst = 0.08f * amp }
        }
        val amp = blankLvl - syncLvl
        if (amp <= 1e-6f) return
        val span = amp * (0.7f / 0.3f)
        val g = 255f * contrast / span
        val off = brightness * 255f
        val blank = blankLvl
        val a0 = pos + std.activeStartUs * us
        val baseD = floor(a0)
        val ib = (baseD.toLong() and MASK).toInt()
        val fa = (a0 - baseD).toFloat()
        val step = (std.activeUs * us / width).toFloat()
        val h = height
        val y0 = if (deinterlace == Deinterlace.BOB) 2 * row else 2 * row + par
        if (y0 >= h) return
        val base = y0 * width
        val f = frame
        val r = ring
        for (x in 0 until width) {
            val p = fa + x * step
            val i = p.toInt()
            val fr = p - i
            val j = (ib + i) and MASKI
            val v0 = r[j]
            val v1 = r[(j + 1) and MASKI]
            var y = ((v0 + (v1 - v0) * fr - blank) * g + off).toInt()
            if (y < 0) y = 0 else if (y > 255) y = 255
            f[base + x] = (0xFF shl 24) or (y * 0x010101)
        }
        if (deinterlace == Deinterlace.BOB && y0 + 1 < h) System.arraycopy(f, base, f, base + width, width)
    }

    private fun emitField() {
        fields++
        val tot = hits + misses
        syncQuality = if (tot > 0) hits.toFloat() / tot else 0f
        hits = 0; misses = 0
        onFrame?.invoke(frame, width, height)
    }

    private fun setStandard(s: VideoStandard, confirmed: Boolean) {
        stdConfirmed = confirmed
        if (s == standard) return
        standard = s
        height = s.frameHeight
        frame = IntArray(width * height)
        fl = 0
    }

    companion object {
        private const val RING = 1 shl 15
        private const val MASK = (RING - 1).toLong()
        private const val MASKI = RING - 1
        private const val Q = 8
    }
}

/** Demodulator + decoder for one HackRF stream at [fs] samples/s. */
class FpvVideoRx(val fs: Int, val demod: VideoDemod = FmVideoDemod(fs)) {
    val decoder = CompositeDecoder(demod.videoFs.toDouble())
    private var vbuf = FloatArray(0)

    /** Time spent in the demodulator / composite decoder (ns), for profiling on the phone. */
    @Volatile var demodNs = 0L
    @Volatile var decodeNs = 0L

    fun feed(iq: ByteArray, n: Int) {
        val need = demod.maxOut(n)
        if (vbuf.size < need) vbuf = FloatArray(need)
        val t0 = System.nanoTime()
        val m = demod.feed(iq, n, vbuf)
        val t1 = System.nanoTime()
        decoder.feed(vbuf, m)
        demodNs += t1 - t0; decodeNs += System.nanoTime() - t1
    }

    fun reset() { demod.reset(); decoder.reset() }
}
