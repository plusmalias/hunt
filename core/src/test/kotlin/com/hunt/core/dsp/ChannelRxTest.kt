package com.hunt.core.dsp

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class ChannelRxTest {
    /** IQ as the HackRF would deliver it with the radio tuned OFFSET_HZ below the wanted channel. */
    private fun iq(seconds: Double, offHz: Double, amp: Double, fmDevHz: Double = 0.0, amDepth: Double = 0.0, toneHz: Double = 1000.0): ByteArray {
        val n = (seconds * ChannelRx.FS).toInt()
        val b = ByteArray(n * 2)
        var ph = 0.0
        val f0 = ChannelRx.OFFSET_HZ + offHz
        for (k in 0 until n) {
            val t = k.toDouble() / ChannelRx.FS
            val m = sin(2 * PI * toneHz * t)
            ph += 2 * PI * (f0 + fmDevHz * m) / ChannelRx.FS
            val a = amp * (1 + amDepth * m)
            b[2 * k] = (a * cos(ph)).toInt().toByte(); b[2 * k + 1] = (a * sin(ph)).toInt().toByte()
        }
        return b
    }

    private fun run(rx: ChannelRx, b: ByteArray): ShortArray {
        val out = ShortArray(ChannelRx.maxAudio(b.size) + 64)
        var n = 0
        var off = 0
        val chunk = ByteArray(16384)
        val tmp = ShortArray(ChannelRx.maxAudio(chunk.size))
        var turn = 0
        while (off < b.size) {                       // uneven chunk sizes, as USB delivers them
            val len = minOf(chunk.size - 2 * (turn++ % 3), b.size - off)
            System.arraycopy(b, off, chunk, 0, len)
            val k = rx.feed(chunk, len, tmp)
            System.arraycopy(tmp, 0, out, n, k); n += k; off += len
        }
        return out.copyOf(n)
    }

    /** Amplitude of one frequency in the audio, skipping the filters' settling time. */
    private fun tone(a: ShortArray, hz: Double): Double {
        val skip = ChannelRx.AUDIO_HZ / 10
        var re = 0.0; var im = 0.0
        for (k in skip until a.size) {
            val w = 2 * PI * hz * k / ChannelRx.AUDIO_HZ
            re += a[k] * cos(w); im += a[k] * sin(w)
        }
        return 2 * sqrt(re * re + im * im) / (a.size - skip)
    }

    @Test fun audioRateIsExact() {
        val a = run(ChannelRx(am = false), iq(0.5, 0.0, 60.0))
        assertTrue("got ${a.size}", abs(a.size - ChannelRx.AUDIO_HZ / 2) <= 2)
    }

    @Test fun nfmToneComesOutAsThatTone() {
        val a = run(ChannelRx(am = false), iq(0.5, 0.0, 60.0, fmDevHz = 1500.0))
        val t1 = tone(a, 1000.0)
        assertTrue("1 kHz tone level $t1", t1 > 3000)
        assertTrue("other frequencies are quiet: ${tone(a, 2300.0)} ${tone(a, 400.0)}", tone(a, 2300.0) < t1 / 8 && tone(a, 400.0) < t1 / 8)
        assertTrue("no clipping", a.drop(2500).all { abs(it.toInt()) < 32000 })
    }

    @Test fun amToneComesOutAsThatTone() {
        val a = run(ChannelRx(am = true), iq(0.6, 0.0, 50.0, amDepth = 0.5))
        val t1 = tone(a, 1000.0)
        assertTrue("1 kHz tone level $t1", t1 > 2000)
        assertTrue(tone(a, 2300.0) < t1 / 8)
    }

    @Test fun adjacentChannelIsRejectedAndLevelTracksSignal() {
        val on = ChannelRx(am = false); run(on, iq(0.2, 0.0, 60.0))
        val next = ChannelRx(am = false); run(next, iq(0.2, 12_500.0, 60.0))      // the neighbouring 12.5 kHz channel
        val far = ChannelRx(am = false); run(far, iq(0.2, 100_000.0, 60.0))
        val weak = ChannelRx(am = false); run(weak, iq(0.2, 0.0, 6.0))
        assertTrue("on ${on.levelDb} next ${next.levelDb}", on.levelDb - next.levelDb > 25)
        assertTrue("far ${far.levelDb}", on.levelDb - far.levelDb > 40)
        assertTrue("10x weaker = ~20 dB lower: ${on.levelDb - weak.levelDb}", abs(on.levelDb - weak.levelDb - 20) < 3)
    }

    @Test fun radioDcSpikeStaysOutOfTheChannel() {
        // The HackRF's own DC offset sits at 0 Hz in the IQ, i.e. OFFSET_HZ below the wanted channel.
        val rx = ChannelRx(am = false)
        val b = ByteArray(ChannelRx.FS / 5 * 2) { if (it % 2 == 0) 40 else 25 }
        run(rx, b)
        assertTrue("dc leak ${rx.levelDb}", rx.levelDb < -60)
    }

    @Test fun muteGivesSilenceButKeepsMeasuring() {
        val rx = ChannelRx(am = false)
        val b = iq(0.2, 0.0, 60.0, fmDevHz = 1500.0)
        val out = ShortArray(ChannelRx.maxAudio(b.size))
        val n = rx.feed(b, b.size, out, mute = true)
        assertTrue(n > 0 && out.take(n).all { it.toInt() == 0 })
        assertTrue(rx.levelDb > -20)
    }
}
