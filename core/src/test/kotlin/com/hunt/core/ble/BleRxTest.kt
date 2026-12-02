package com.hunt.core.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BleRxTest {
    // Flags + Apple Find My-style manufacturer data (shape only).
    private val adv = byteArrayOf(0x02, 0x01, 0x06, 0x07, 0xFF.toByte(), 0x4C, 0x00, 0x12, 0x02, 0x00, 0x01)

    /** Real-world impairments: noise, the HackRF DC spike, a crystal offset, and a random start. */
    private fun impair(iq: ByteArray, seed: Int, noise: Double = 8.0, offsetHz: Double = 30_000.0, fs: Double = 4e6): ByteArray {
        val r = Random(seed)
        val lead = 4000 + r.nextInt(7)
        val total = lead + iq.size / 2 + 4000
        val out = ByteArray(total * 2)
        for (s in 0 until total) {
            var i = 0.0; var q = 0.0
            val k = s - lead
            if (k >= 0 && k < iq.size / 2) {
                val a = iq[2 * k].toDouble(); val b = iq[2 * k + 1].toDouble()
                val ph = 2 * Math.PI * offsetHz * s / fs
                i = a * Math.cos(ph) - b * Math.sin(ph); q = a * Math.sin(ph) + b * Math.cos(ph)
            }
            i += 12 + r.nextDouble(-noise, noise); q += -9 + r.nextDouble(-noise, noise)
            out[2 * s] = i.toInt().coerceIn(-127, 127).toByte(); out[2 * s + 1] = q.toInt().coerceIn(-127, 127).toByte()
        }
        return out
    }

    private fun decode(iq: ByteArray, channel: Int, chunk: Int = 16384): List<BlePacket> {
        val rx = BleRx().apply { this.channel = channel }
        val got = ArrayList<BlePacket>()
        var o = 0
        while (o < iq.size) {
            val n = minOf(chunk, iq.size - o)
            rx.feed(iq.copyOfRange(o, o + n), n) { got += it }
            o += n
        }
        return got
    }

    @Test fun decodesAdvertOnEachChannel() {
        for (ch in 37..39) {
            val iq = impair(BleRx.modulate(ch, 0, "C1:22:33:44:55:66", adv), seed = ch)
            val got = decode(iq, ch)
            assertEquals("channel $ch", 1, got.size)
            val p = got[0]
            assertEquals("C1:22:33:44:55:66", p.address)
            assertEquals(0, p.pduType)
            assertTrue(p.randomAddress)
            assertArrayEquals(adv, p.advData)
        }
    }

    @Test fun wrongChannelWhiteningFailsCrc() {
        val iq = impair(BleRx.modulate(37, 0, "C1:22:33:44:55:66", adv), seed = 1)
        assertEquals(0, decode(iq, 38).size)
    }

    @Test fun pureNoiseGivesNothing() {
        val r = Random(5)
        val iq = ByteArray(8_000_000) { r.nextInt(-40, 40).toByte() }
        assertEquals(0, decode(iq, 37).size)
    }

    @Test fun backToBackPacketsAcrossChunkBoundaries() {
        val a = BleRx.modulate(38, 2, "11:22:33:44:55:66", adv)
        val b = BleRx.modulate(38, 4, "AA:BB:CC:DD:EE:01", byteArrayOf(0x05, 0x09, 0x48, 0x75, 0x6E, 0x74))
        val got = decode(impair(a + b, seed = 9), 38, chunk = 1000)
        assertEquals(listOf("11:22:33:44:55:66", "AA:BB:CC:DD:EE:01"), got.map { it.address })
    }
}
