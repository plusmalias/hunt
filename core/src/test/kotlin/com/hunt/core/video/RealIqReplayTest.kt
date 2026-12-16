package com.hunt.core.video

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Replays a REAL analog-FPV IQ recording (signed 8-bit I/Q, e.g. Hunt's "Save 2 s IQ" .sigmf-data) through the
 * decoder and writes every emitted frame as PNG. Skipped unless -Dfpv.iq=<file> is given (recordings are not
 * committed). Options: -Dfpv.fs=<samples/s> (default 20000000), -Dfpv.out=<dir>, -Dfpv.std=AUTO|PAL|NTSC.
 *
 *   gradle :core:test --tests '*RealIqReplayTest*' -Dfpv.iq=/path/x.cs8 -Dfpv.fs=10000000
 */
class RealIqReplayTest {
    @Test fun replay() {
        val path = System.getProperty("fpv.iq") ?: System.getenv("FPV_IQ")
        assumeTrue("no -Dfpv.iq recording given", path != null && File(path).isFile)
        val fs = (System.getProperty("fpv.fs") ?: System.getenv("FPV_FS") ?: "20000000").toInt()
        val outDir = File(System.getProperty("fpv.out") ?: System.getenv("FPV_OUT") ?: (File(path!!).parent + "/frames")).apply { mkdirs() }
        val iq = File(path!!).readBytes()
        val rx = FpvVideoRx(fs)
        (System.getProperty("fpv.std") ?: System.getenv("FPV_STD"))?.let { rx.decoder.stdMode = StdMode.valueOf(it) }
        var n = 0
        rx.decoder.onFrame = { px, w, h ->
            val img = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
            img.setRGB(0, 0, w, h, px, 0, w)
            javax.imageio.ImageIO.write(img, "png", File(outDir, "frame%03d.png".format(n++)))
        }
        var off = 0
        val chunk = ByteArray(262_144)
        while (off < iq.size) {
            val len = minOf(chunk.size, iq.size - off)
            System.arraycopy(iq, off, chunk, 0, len)
            rx.feed(chunk, len); off += len
        }
        val d = rx.decoder
        println("REPLAY ${File(path).name}: ${iq.size / 2} samples @ ${fs / 1e6} Msps (${"%.3f".format(iq.size / 2.0 / fs)} s) " +
            "locked=${d.locked} vsync=${d.vsyncLocked} std=${d.standard} inverted=${d.inverted} fields=${d.fields} " +
            "lastSync=${(d.syncQuality * 100).toInt()}% hsyncHits=${d.hitsTotal} power=${"%.1f".format(rx.demod.powerDb)} dB -> $outDir")
    }
}
