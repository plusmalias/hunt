package com.hunt.core.hackrf

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The app's recorder is killed without closing its gzip stream (Android stops the process). With syncFlush the
 * lines written before the last flush() must be readable; without it nothing is (the old "truncated gzip" walks).
 */
class KilledRecordingTest {
    private fun linesAfterKill(syncFlush: Boolean): Int {
        val bytes = ByteArrayOutputStream()
        val w = GZIPOutputStream(bytes, 1 shl 16, syncFlush).writer()
        repeat(3) { w.write("#drone 2026-11-10, 12:00:0$it.000, 2400000000, 2420000000, 1000000.0, 3, -60.0, -61.0, -62.0\n") }
        w.flush()                                   // ... and the process dies here: no close()
        // Read byte-wise and keep what arrived before the stream ends abruptly (a line reader would throw away
        // its whole last buffer when the end-of-stream error hits).
        val got = ByteArrayOutputStream()
        try {
            val gz = GZIPInputStream(ByteArrayInputStream(bytes.toByteArray()))
            val buf = ByteArray(4096)
            while (true) { val k = gz.read(buf); if (k < 0) break; got.write(buf, 0, k) }
        } catch (_: java.io.IOException) { }        // unexpected end of stream after the last complete block
        val n = got.toString(Charsets.UTF_8.name()).lineSequence().count { it.startsWith("#") && it.endsWith("-62.0") }
        return n
    }

    @Test fun flushedLinesSurviveAKill() {
        assertEquals(3, linesAfterKill(syncFlush = true))
        assertEquals(0, linesAfterKill(syncFlush = false))
    }
}
