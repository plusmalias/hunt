package com.hunt.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class CompositeDecoderTest {

    private class Run(val rx: FpvVideoRx) {
        var frames = 0
        var last: IntArray? = null
        val history = ArrayList<IntArray>()
    }

    /** Feeds [iq] in uneven USB-sized chunks; keeps a copy of every emitted frame. */
    private fun decode(iq: ByteArray, fs: Int, setup: (CompositeDecoder) -> Unit = {}): Run {
        val rx = FpvVideoRx(fs)
        setup(rx.decoder)
        val run = Run(rx)
        rx.decoder.onFrame = { px, _, _ -> run.frames++; val c = px.copyOf(); run.last = c; run.history += c }
        var off = 0
        var turn = 0
        val chunk = ByteArray(262_144)
        while (off < iq.size) {
            val len = minOf(chunk.size - 2 * (turn++ % 7) * 1024, iq.size - off)
            System.arraycopy(iq, off, chunk, 0, len)
            rx.feed(chunk, len)
            off += len
        }
        return run
    }

    /** Pearson correlation of decoded luma with the test pattern over the frame centre (static bars + ramp only). */
    private fun correlation(px: IntArray, w: Int, h: Int): Double {
        val a = ArrayList<Double>(); val b = ArrayList<Double>()
        for (y in (h * 0.06).toInt() until (h * 0.94).toInt()) {
            if (y in h * 2 / 5 - 2 until h / 2 + 2) continue          // skip the moving block rows
            for (x in (w * 0.04).toInt() until (w * 0.96).toInt()) {
                a += (px[y * w + x] and 0xFF).toDouble()
                b += VideoTestSignal.luma((x + 0.5) / w, y, h, 0)
            }
        }
        val ma = a.average(); val mb = b.average()
        var sab = 0.0; var saa = 0.0; var sbb = 0.0
        for (i in a.indices) { val da = a[i] - ma; val db = b[i] - mb; sab += da * db; saa += da * da; sbb += db * db }
        return sab / sqrt(saa * sbb)
    }

    private fun check(std: VideoStandard, fs: Int, minCorr: Double, sig: VideoTestSignal = VideoTestSignal(std, fs), seconds: Double = 0.30,
                      setup: (CompositeDecoder) -> Unit = {}): Run {
        val run = decode(sig.generate(seconds), fs, setup)
        val d = run.rx.decoder
        assertTrue("locked", d.locked)
        assertEquals(std, d.standard)
        assertTrue("vsync locked", d.vsyncLocked)
        assertTrue("fields emitted ${run.frames}", run.frames >= (seconds * std.fieldHz * 0.6).toInt())
        val c = correlation(run.last!!, d.width, d.height)
        println("$std @ ${fs / 1e6} Msps: corr=${"%.3f".format(c)} sync=${"%.2f".format(d.syncQuality)} inverted=${d.inverted} fields=${run.frames}")
        assertTrue("picture correlation $c < $minCorr", c > minCorr)
        return run
    }

    @Test fun palAt20Msps() { check(VideoStandard.PAL, 20_000_000, 0.9) }
    @Test fun ntscAt20Msps() { check(VideoStandard.NTSC, 20_000_000, 0.9) }
    @Test fun palAt16Msps() { check(VideoStandard.PAL, 16_000_000, 0.9) }
    @Test fun ntscAt12_5Msps() { check(VideoStandard.NTSC, 12_500_000, 0.85) }

    @Test fun palAt10MspsSmallerDeviation() {
        check(VideoStandard.PAL, 10_000_000, 0.8, VideoTestSignal(VideoStandard.PAL, 10_000_000, devHzPerVolt = 5e6))
    }

    @Test fun invertedPolarityIsDetected() {
        val run = check(VideoStandard.PAL, 20_000_000, 0.9, VideoTestSignal(VideoStandard.PAL, 20_000_000, invert = true))
        assertTrue(run.rx.decoder.inverted)
    }

    @Test fun carrierOffsetDoesNotMatter() {
        check(VideoStandard.NTSC, 20_000_000, 0.9, VideoTestSignal(VideoStandard.NTSC, 20_000_000, offsetHz = 1.2e6))
    }

    // Analog VTX audio subcarrier (6.5 MHz FM): must be filtered before decimation or it folds into the luma band.
    @Test fun audioSubcarrier6M5At20Msps() {
        check(VideoStandard.PAL, 20_000_000, 0.99, VideoTestSignal(VideoStandard.PAL, 20_000_000, audioSubcarrierHz = 6.5e6))
    }
    @Test fun audioSubcarrier6M5At16Msps() {
        check(VideoStandard.PAL, 16_000_000, 0.99, VideoTestSignal(VideoStandard.PAL, 16_000_000, audioSubcarrierHz = 6.5e6))
    }
    // At 12.5 Msps the carrier must stay inside +-6.25 MHz (smaller deviation, as at 10 Msps); the 6.0 MHz subcarrier is then filtered.
    @Test fun audioSubcarrier6M0At12_5Msps() {
        check(VideoStandard.NTSC, 12_500_000, 0.95, VideoTestSignal(VideoStandard.NTSC, 12_500_000, devHzPerVolt = 5e6, audioSubcarrierHz = 6.0e6, audioLevel = 0.15))
    }

    @Test fun locksInNoise() {
        check(VideoStandard.PAL, 20_000_000, 0.7, VideoTestSignal(VideoStandard.PAL, 20_000_000, snrDb = 12.0))
    }

    @Test fun forcedStandardHonoured() {
        val run = check(VideoStandard.NTSC, 20_000_000, 0.9, setup = { it.stdMode = StdMode.NTSC })
        assertEquals(480, run.rx.decoder.height)
    }

    @Test fun recoversAfterDroppedUsbData() {
        val fs = 20_000_000
        val sig = VideoTestSignal(VideoStandard.PAL, fs)
        val a = sig.generate(0.12)
        sig.generate(0.0213)                        // 21.3 ms lost (arbitrary phase jump)
        val b = sig.generate(0.20)
        val run = decode(a + b, fs)
        val d = run.rx.decoder
        assertTrue(d.locked && d.vsyncLocked)
        val c = correlation(run.last!!, d.width, d.height)
        println("after drop: corr=${"%.3f".format(c)}")
        assertTrue("corr after drop $c", c > 0.9)
    }

    @Test fun framesAreLiveNotStale() {
        val run = check(VideoStandard.PAL, 20_000_000, 0.9, seconds = 0.4)
        val d = run.rx.decoder
        // The counter block moves every frame: the last few fields must not all be identical.
        val tail = run.history.takeLast(4)
        val distinct = tail.map { it.contentHashCode() }.toSet().size
        assertTrue("frames change over time ($distinct distinct of ${tail.size})", distinct >= 2)
        assertEquals(576, d.height)
    }

    @Test fun noVideoInNoiseOnly() {
        val fs = 20_000_000
        val rnd = java.util.Random(7)
        val iq = ByteArray(fs / 5 * 2) { (rnd.nextGaussian() * 20).toInt().coerceIn(-127, 127).toByte() }
        val s = VideoScan.score(iq, iq.size, fs, "X", 5800.0)
        println("noise score: $s")
        assertTrue("noise must not look like video: ${s.syncFrac}", !s.hasVideo)
    }

    @Test fun scanScoresVideoChannel() {
        val fs = 20_000_000
        val iq = VideoTestSignal(VideoStandard.PAL, fs, snrDb = 20.0).generate(0.06)
        val s = VideoScan.score(iq, iq.size, fs, "R1", 5658.0)
        println("video score: $s")
        assertTrue(s.hasVideo)
    }

    @Test fun realTimeFactor() {
        val fs = 20_000_000
        val iq = VideoTestSignal(VideoStandard.PAL, fs).generate(0.5)
        decode(iq, fs)                               // warm-up (JIT)
        val t0 = System.nanoTime()
        decode(iq, fs)
        val ms = (System.nanoTime() - t0) / 1e6
        println("JVM decode: ${"%.0f".format(ms)} ms for 0.5 s of 20 Msps IQ -> real-time x${"%.2f".format(500 / ms)}")
    }
}
