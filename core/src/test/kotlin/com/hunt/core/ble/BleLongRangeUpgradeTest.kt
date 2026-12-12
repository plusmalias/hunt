package com.hunt.core.ble

import com.hunt.core.ident.AdvParser
import com.hunt.core.ident.BleFingerprinter
import com.hunt.core.ident.DeviceKind
import com.hunt.core.ident.RemoteId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * TDD tests for Long-Range Bluetooth (HackRF) sensitivity & range upgrades:
 *  1. 15-tap linear-phase FIR channel filter (adjacent Wi-Fi rejection + DC spike rejection + weak-signal SNR).
 *  2. Soft-correlation Access Address matching + Chase 1-bit soft CRC recovery (plus 0 false positives on pure noise).
 *  3. BLE 5 Extended Advertising (ADV_EXT_IND, PDU type 7, >37-byte payloads) on 1M PHY.
 *  4. BLE 5 LE Coded PHY (S=8 125 kbps & S=2 500 kbps) decoded in parallel at low SNR + large CFO,
 *     preserving full Remote ID & BleFingerprinter compatibility.
 *  5. HackRF BLE Auto-AGC (clipping backoff + quiet-band recovery).
 */
class BleLongRangeUpgradeTest {

    // Axon-style police / Apple / Remote ID payloads
    private val appleAdv = byteArrayOf(0x02, 0x01, 0x06, 0x07, 0xFF.toByte(), 0x4C, 0x00, 0x12, 0x02, 0x00, 0x01)

    private fun astmRemoteIdAd(serial: String, lat: Double, lon: Double): ByteArray {
        val m0 = ByteArray(25).apply {
            this[0] = 0x02; this[1] = 0x12 // Basic ID, Serial, Multirotor
            val s = serial.toByteArray(Charsets.US_ASCII)
            System.arraycopy(s, 0, this, 2, minOf(20, s.size))
        }
        val m1 = ByteArray(25).apply {
            this[0] = 0x12; this[1] = 0x24 // Location, Airborne, AGL
            val bb = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(5, (lat * 1e7).toInt())
            bb.putInt(9, (lon * 1e7).toInt())
            bb.putShort(15, ((120.0 + 1000.0) / 0.5).toInt().toShort())
            bb.putShort(17, ((55.0 + 1000.0) / 0.5).toInt().toShort())
        }
        // Message Pack (2 + 3 + 50 = 55 bytes) — exceeds legacy 31-byte AD limit, requires BLE 5 ADV_EXT_IND!
        val sd = ByteArray(2 + 3 + 50)
        sd[0] = 0x0D; sd[1] = 0x01
        sd[2] = 0xF2.toByte(); sd[3] = 25; sd[4] = 2
        System.arraycopy(m0, 0, sd, 5, 25)
        System.arraycopy(m1, 0, sd, 30, 25)
        // AD structure: [len][0x16][0xFA][0xFF][sd...]
        return ByteArray(4 + sd.size).apply {
            this[0] = (3 + sd.size).toByte()
            this[1] = 0x16
            this[2] = 0xFA.toByte(); this[3] = 0xFF.toByte()
            System.arraycopy(sd, 0, this, 4, sd.size)
        }
    }

    /** Places baseband IQ onto +1.0 MHz IF with DC spike, crystal offset, optional strong adjacent Wi-Fi jammer, and AWGN. */
    private fun impairIf(
        iq: ByteArray,
        seed: Int,
        noiseStd: Double = 10.0,
        offsetHz: Double = 45_000.0,
        ifHz: Double = BleRx.IF_OFFSET_HZ.toDouble(),
        jammerAmp: Double = 0.0,
        jammerHz: Double = -400_000.0, // 1.4 MHz away from +1.0 MHz BLE carrier!
        fs: Double = 4e6,
    ): ByteArray {
        val r = Random(seed)
        val lead = 6000 + r.nextInt(4)
        val total = lead + iq.size / 2 + 6000
        val out = ByteArray(total * 2)
        for (s in 0 until total) {
            var i = 0.0; var q = 0.0
            val k = s - lead
            if (k >= 0 && k < iq.size / 2) {
                val a = iq[2 * k].toDouble(); val b = iq[2 * k + 1].toDouble()
                val ph = 2.0 * Math.PI * (ifHz + offsetHz) * s / fs
                i = a * cos(ph) - b * sin(ph)
                q = a * sin(ph) + b * cos(ph)
            }
            if (jammerAmp > 0.0) {
                val jph = 2.0 * Math.PI * jammerHz * s / fs
                i += jammerAmp * cos(jph)
                q += jammerAmp * sin(jph)
            }
            // Box-Muller AWGN + HackRF LO DC spike
            val u1 = (r.nextDouble().coerceAtLeast(1e-6))
            val u2 = r.nextDouble()
            val mag = kotlin.math.sqrt(-2.0 * kotlin.math.ln(u1)) * noiseStd
            val ni = mag * cos(2.0 * Math.PI * u2)
            val nq = mag * sin(2.0 * Math.PI * u2)
            i += 18.0 + ni
            q += -14.0 + nq
            out[2 * s] = i.toInt().coerceIn(-127, 127).toByte()
            out[2 * s + 1] = q.toInt().coerceIn(-127, 127).toByte()
        }
        return out
    }

    @Test
    fun firFilterRejectsStrongAdjacentInterfererAndDecodesWeakSignalWithCfo() {
        // BLE packet amp=28 buried next to a +10 dB stronger interferer (amp=60 at 1.4 MHz offset) + DC spike + 70 kHz CFO!
        val raw = BleRx.modulate(39, 0, "C1:AA:BB:7C:0F:66", appleAdv, sps = 4, amp = 28.0)
        val iq = impairIf(raw, seed = 42, noiseStd = 5.0, offsetHz = 70_000.0, jammerAmp = 55.0, jammerHz = -400_000.0)
        val rx = BleRx(sps = 4, ifOffsetHz = BleRx.IF_OFFSET_HZ).apply { channel = 39 }
        val got = ArrayList<BlePacket>()
        rx.feed(iq, iq.size) { got += it }
        assertEquals("Expected clean decode despite +6 dB adjacent-channel interferer", 1, got.size)
        assertEquals("C1:AA:BB:7C:0F:66", got[0].address)
        assertArrayEquals(appleAdv, got[0].advData)
        assertEquals("1M", got[0].phy)
    }

    @Test
    fun chaseSoftOneBitRecoveryRescuesMarginalPacketWithoutFalsePositivesOnNoise() {
        // Modulate a packet and corrupt ONE bit in the middle of the payload with an opposite-polarity impulse
        // (simulates a single edge-of-range noise click that flips 1 symbol!).
        val raw = BleRx.modulate(37, 2, "D2:11:22:33:44:55", appleAdv, sps = 4, amp = 45.0)
        // Corrupt a single payload symbol ~100 bits into the packet by partially collapsing its amplitude (low soft margin + flipped phase)
        val badBit = 8 + 8 + 32 + 48 // inside payload
        val startSample = badBit * 4
        for (s in startSample until startSample + 4) {
            // Invert Q sign slightly with reduced amplitude -> creates a weak flipped discriminator sample
            raw[2 * s] = (raw[2 * s].toInt() / 4).toByte()
            raw[2 * s + 1] = (-raw[2 * s + 1].toInt() / 4).toByte()
        }
        val iq = impairIf(raw, seed = 7, noiseStd = 4.0, offsetHz = 25_000.0)
        val rx = BleRx(sps = 4, ifOffsetHz = BleRx.IF_OFFSET_HZ).apply { channel = 37 }
        val got = ArrayList<BlePacket>()
        rx.feed(iq, iq.size) { got += it }
        assertEquals("Chase soft 1-bit CRC recovery must rescue single-bit edge-of-range error", 1, got.size)
        assertEquals("D2:11:22:33:44:55", got[0].address)
        assertArrayEquals(appleAdv, got[0].advData)
        assertTrue("Recovered packet must fingerprint identically",
            BleFingerprinter.fingerprint(AdvParser.fromRawAdvBytes(got[0].advData, got[0].address, -80, 0L), null).kind == DeviceKind.TRACKER)

        // Pure white noise must still yield ZERO false packets!
        val r = Random(99)
        val noise = ByteArray(4_000_000) { r.nextInt(-60, 60).toByte() }
        val noiseHits = ArrayList<BlePacket>()
        rx.resetDemod()
        rx.feed(noise, noise.size) { noiseHits += it }
        assertEquals("Pure noise must produce 0 false packets even with soft AA + Chase CRC", 0, noiseHits.size)
    }

    @Test
    fun decodesBle5AdvExtIndExtendedPayloadWithFullRemoteIdOn1mPhy() {
        val ridAd = astmRemoteIdAd("1581F5B234567890", -27.4705, 153.0260)
        assertTrue("Extended Remote ID AD must exceed 31 bytes (got ${ridAd.size})", ridAd.size > 31)
        val raw = BleRx.modulateExt(channel = 37, address = "E4:55:66:77:88:99", randomAddress = true, advData = ridAd, sps = 4, amp = 55.0)
        val iq = impairIf(raw, seed = 11, noiseStd = 6.0, offsetHz = 35_000.0)
        val rx = BleRx(sps = 4, ifOffsetHz = BleRx.IF_OFFSET_HZ).apply { channel = 37 }
        val got = ArrayList<BlePacket>()
        rx.feed(iq, iq.size) { got += it }
        assertEquals("Expected BLE 5 ADV_EXT_IND packet decode", 1, got.size)
        assertEquals(7, got[0].pduType)
        assertEquals("E4:55:66:77:88:99", got[0].address)
        assertArrayEquals(ridAd, got[0].advData)

        // Verify decoded BLE 5 extended advert flows cleanly into Hunt's Remote ID & Fingerprinter!
        val adv = AdvParser.fromRawAdvBytes(got[0].advData, got[0].address, -75, 0L)
        val sd = adv.serviceData16[0xFFFA]
        assertNotNull("Expected 0xFFFA Remote ID service data", sd)
        val rid = RemoteId.parse(sd!!)
        assertNotNull(rid)
        assertEquals("1581F5B234567890", rid!!.serial)
        assertEquals(-27.4705, rid.lat!!, 1e-4)
    }

    @Test
    fun decodesBle5CodedPhyS8AndS2LongRangeDroneRemoteIdInHeavyNoise() {
        val ridAd = astmRemoteIdAd("1581F99A00112233", -27.4698, 153.0251)
        // 1. LE Coded PHY S=8 (125 kbps) buried in heavy noise (amp=24, noiseStd=16 -> SNR ~+3.5 dB, where 1M PHY fails completely!) + 80 kHz CFO!
        val s8Iq = impairIf(
            BleRx.modulateCoded(channel = 39, address = "DA:12:34:79:9A:CA", randomAddress = true, advData = ridAd, s = 8, sps = 4, amp = 24.0),
            seed = 21, noiseStd = 16.0, offsetHz = 80_000.0,
        )
        val rx = BleRx(sps = 4, ifOffsetHz = BleRx.IF_OFFSET_HZ).apply { channel = 39 }
        val gotS8 = ArrayList<BlePacket>()
        rx.feed(s8Iq, s8Iq.size) { gotS8 += it }
        assertEquals("Expected BLE 5 Coded PHY S=8 decode in heavy noise", 1, gotS8.size)
        assertEquals("Coded S=8", gotS8[0].phy)
        assertEquals("DA:12:34:79:9A:CA", gotS8[0].address)
        assertArrayEquals(ridAd, gotS8[0].advData)
        val rid = RemoteId.parse(AdvParser.fromRawAdvBytes(gotS8[0].advData, gotS8[0].address, -92, 0L).serviceData16[0xFFFA]!!)
        assertEquals("1581F99A00112233", rid!!.serial)

        // 2. LE Coded PHY S=2 (500 kbps)
        rx.resetDemod()
        rx.channel = 38
        val s2Iq = impairIf(
            BleRx.modulateCoded(channel = 38, address = "DB:AA:BB:BE:5F:98", randomAddress = true, advData = appleAdv, s = 2, sps = 4, amp = 32.0),
            seed = 22, noiseStd = 10.0, offsetHz = -60_000.0,
        )
        val gotS2 = ArrayList<BlePacket>()
        rx.feed(s2Iq, s2Iq.size) { gotS2 += it }
        assertEquals("Expected BLE 5 Coded PHY S=2 decode", 1, gotS2.size)
        assertEquals("Coded S=2", gotS2[0].phy)
        assertEquals("DB:AA:BB:BE:5F:98", gotS2[0].address)
        assertArrayEquals(appleAdv, gotS2[0].advData)
    }

    @Test
    fun bleAutoAgcBacksOffOnClippingAndRecoversInQuietBand() {
        val agc = BleAgc()
        // Starts at high-sensitivity preset (AMP ON, LNA 40, VGA 36)
        assertTrue(agc.amp)
        assertEquals(40, agc.lna)
        assertEquals(36, agc.vga)

        // Severe ADC saturation (20% clipped at ±127) -> immediately turns AMP off / steps down gain
        val clipped = ByteArray(262_144) { i -> if (i % 5 == 0) 127 else 30 }
        val step1 = agc.observe(clipped, clipped.size, nowMs = 1_000L)
        assertNotNull("Expected gain reduction on severe ADC clipping", step1)
        assertFalse("Severe clipping must disable RF AMP first", step1!!.amp)

        // Still mildly clipping (3%) -> steps VGA down
        val mildClip = ByteArray(262_144) { i -> if (i % 30 == 0) 125 else 40 }
        val step2 = agc.observe(mildClip, mildClip.size, nowMs = 1_600L)
        assertNotNull("Expected VGA step-down on mild clipping", step2)
        assertTrue(step2!!.vga < 36)

        // Quiet band (mean |s| ~ 6, 0% clipping) over several windows -> gently recovers gain back up
        val quiet = ByteArray(262_144) { i -> if (i % 2 == 0) 6 else -5 }
        var recovered = false
        for (k in 0 until 8) {
            val g = agc.observe(quiet, quiet.size, nowMs = 3_000L + k * 500L)
            if (g != null && (g.vga > step2.vga || g.amp)) recovered = true
        }
        assertTrue("AGC must recover sensitivity when interference clears", recovered)
    }
}
