package com.hunt.core.adsb

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 1090 MHz ADS-B Mode S Extended Squitter (DF17 / DF18) receiver for HackRF IQ
 * (interleaved signed 8-bit I/Q at 2.0 Msps = 0.5 µs per sample / chip).
 *
 * Uses a 64 KB integer magnitude LUT + cross-chunk carry-over buffer (zero float math in the hot loop),
 * dump1090-style 8 µs preamble gating, 112-bit PPM Manchester demodulation, strict 24-bit CRC verification,
 * and safe 1-bit syndrome correction restricted strictly to already CRC-confirmed ICAO addresses
 * (boosts weak-signal range without ever creating phantom aircraft).
 */
class AdsbRx {
    companion object {
        const val FREQ_HZ = 1_090_000_000L
        const val SAMPLE_RATE_HZ = 2_000_000L
        const val FILTER_HZ = 2_500_000
        private const val PREAMBLE_SAMPLES = 16
        private const val DATA_BITS = 112
        private const val FRAME_SAMPLES = PREAMBLE_SAMPLES + DATA_BITS * 2   // 240 samples = 120 µs
        private const val MIN_PREAMBLE_LEVEL = 6 * 256                        // rejects digital quantization silence

        /** Fast lookup table: unsigned(i+128)<<8 | unsigned(q+128) -> round(hypot(i, q) * 256). */
        private val magLut = IntArray(65536) { idx ->
            val i = (idx ushr 8) - 128
            val q = (idx and 0xFF) - 128
            (hypot(i.toDouble(), q.toDouble()) * 256.0).roundToInt()
        }

        /**
         * Test / loopback helper: modulates a 14-byte DF17/DF18 ADS-B frame into 2 Msps signed 8-bit IQ
         * (8 µs Mode S preamble + 112 µs PPM data bits, with leading/trailing silence and optional carrier offset).
         */
        fun modulate(
            frame: ByteArray,
            amp: Double = 70.0,
            carrierFreqHz: Double = 45_000.0,
            leadSamples: Int = 32,
            trailSamples: Int = 32,
        ): ByteArray {
            require(frame.size == 14) { "ADS-B Extended Squitter frame must be 14 bytes" }
            val total = leadSamples + FRAME_SAMPLES + trailSamples
            val chips = BooleanArray(total)
            // Mode S 8 µs preamble pulses at 0, 2, 7, 9 half-microseconds
            val p0 = leadSamples
            chips[p0 + 0] = true
            chips[p0 + 2] = true
            chips[p0 + 7] = true
            chips[p0 + 9] = true
            // 112 PPM bits: 1 = [HIGH, LOW], 0 = [LOW, HIGH]
            for (bit in 0 until DATA_BITS) {
                val v = ((frame[bit ushr 3].toInt() ushr (7 - (bit and 7))) and 1) != 0
                val pos = p0 + PREAMBLE_SAMPLES + bit * 2
                if (v) chips[pos] = true else chips[pos + 1] = true
            }
            val iq = ByteArray(total * 2)
            val dPhase = 2.0 * Math.PI * carrierFreqHz / SAMPLE_RATE_HZ
            var phase = 0.0
            for (s in 0 until total) {
                if (chips[s]) {
                    iq[s * 2] = (amp * cos(phase)).roundToInt().coerceIn(-127, 127).toByte()
                    iq[s * 2 + 1] = (amp * sin(phase)).roundToInt().coerceIn(-127, 127).toByte()
                }
                phase += dPhase
            }
            return iq
        }
    }

    private var magBuf = IntArray(131_072 + FRAME_SAMPLES)
    private var carry = 0
    private val frameBytes = ByteArray(14)
    private var dcI = 0f
    private var dcQ = 0f

    /** ICAOs already confirmed via 0-bit-error CRC-24 (eligible for safe 1-bit syndrome recovery). */
    private val confirmedIcaos = HashMap<String, Long>()
    private var sampleCounter = 0L

    /** Total CRC-valid ADS-B frames decoded since creation/reset. */
    var framesDecoded: Long = 0L; private set

    fun reset() {
        carry = 0
        dcI = 0f
        dcQ = 0f
    }

    /** Feeds [len] bytes of 2 Msps signed 8-bit IQ; invokes [out] for every CRC-verified DF17/DF18 message. */
    fun feed(iq: ByteArray, len: Int, out: (AdsbMessage) -> Unit) {
        val nSamples = len ushr 1
        if (nSamples <= 0) return

        val total = carry + nSamples
        if (magBuf.size < total) magBuf = magBuf.copyOf(maxOf(total, magBuf.size * 2))

        // Estimate DC offset over a coarse stride (fast & suppresses HackRF LO spike without distorting short pulses)
        var sumI = 0L
        var sumQ = 0L
        var cnt = 0
        var sIdx = 0
        while (sIdx < nSamples) {
            sumI += iq[sIdx shl 1].toInt()
            sumQ += iq[(sIdx shl 1) + 1].toInt()
            cnt++
            sIdx += 32
        }
        if (cnt > 0) {
            val meanI = sumI.toFloat() / cnt
            val meanQ = sumQ.toFloat() / cnt
            dcI = if (sampleCounter == 0L) meanI else dcI + (meanI - dcI) * 0.25f
            dcQ = if (sampleCounter == 0L) meanQ else dcQ + (meanQ - dcQ) * 0.25f
        }
        val offI = dcI.roundToInt()
        val offQ = dcQ.roundToInt()

        val lut = magLut
        var dst = carry
        var b = 0
        while (b + 1 < len) {
            val ii = (iq[b].toInt() - offI).coerceIn(-128, 127) + 128
            val qq = (iq[b + 1].toInt() - offQ).coerceIn(-128, 127) + 128
            magBuf[dst++] = lut[(ii shl 8) or qq]
            b += 2
        }

        val m = magBuf
        val limit = total - FRAME_SAMPLES
        var i = 0
        while (i <= limit) {
            // Fast 8 µs Mode S preamble gate (pulses at 0, 2, 7, 9; quiet at 1, 3, 4, 5, 6, 8, 10..15)
            val m0 = m[i]
            val m1 = m[i + 1]
            val m2 = m[i + 2]
            val m3 = m[i + 3]
            if (m0 > m1 && m1 < m2 && m2 > m3 && m3 < m0) {
                val m7 = m[i + 7]
                val m8 = m[i + 8]
                val m9 = m[i + 9]
                if (m7 > m[i + 6] && m7 > m8 && m8 < m9 && m9 > m[i + 10]) {
                    val high = (m0 + m2 + m7 + m9) / 6
                    if (high >= MIN_PREAMBLE_LEVEL &&
                        m[i + 4] < high && m[i + 5] < high &&
                        m[i + 11] < high && m[i + 12] < high && m[i + 13] < high && m[i + 14] < high
                    ) {
                        val decoded = tryDecodeAt(m, i)
                        if (decoded != null) {
                            framesDecoded++
                            out(decoded)
                            // Skip past the decoded frame so we don't re-trigger inside its payload
                            i += FRAME_SAMPLES
                            continue
                        }
                    }
                }
            }
            i++
        }

        // Preserve trailing FRAME_SAMPLES-1 magnitudes so frames crossing USB chunk boundaries still decode
        val keep = minOf(total, FRAME_SAMPLES - 1)
        if (keep > 0) System.arraycopy(magBuf, total - keep, magBuf, 0, keep)
        carry = keep
        sampleCounter += nSamples
    }

    private fun tryDecodeAt(m: IntArray, start: Int): AdsbMessage? {
        val fb = frameBytes
        var sigSum = 0.0
        var base = start + PREAMBLE_SAMPLES
        for (byteIdx in 0 until 14) {
            var v = 0
            for (bit in 0 until 8) {
                val a = m[base]
                val b = m[base + 1]
                base += 2
                v = (v shl 1) or (if (a > b) 1 else 0)
                val hi = if (a > b) a else b
                val scaled = hi / 256.0
                sigSum += scaled * scaled
            }
            fb[byteIdx] = v.toByte()
        }

        val df = (fb[0].toInt() and 0xFF) ushr 3
        if (df != 17 && df != 18) return null

        val rem = AdsbDecoder.crc24Remainder(fb, 14)
        val exact = rem == 0
        if (!exact) {
            val errBit = AdsbDecoder.singleBitErrorIndex(rem)
            if (errBit < 0) return null
            // Tentatively flip the 1 bit; only accept if the resulting ICAO was ALREADY CRC-0 confirmed!
            val byteIdx = errBit ushr 3
            val mask = 1 shl (7 - (errBit and 7))
            fb[byteIdx] = (fb[byteIdx].toInt() xor mask).toByte()
            val fixedDf = (fb[0].toInt() and 0xFF) ushr 3
            if (fixedDf != 17 && fixedDf != 18) return null
            val icao = AdsbDecoder.icaoHex(fb)
            if (icao !in confirmedIcaos) return null
        }

        val meanPower = sigSum / DATA_BITS
        val dbfs = 10.0 * log10(meanPower / (127.0 * 127.0) + 1e-12)
        val parsed = AdsbDecoder.decodeFrame(fb, levelDbfs = dbfs, checkCrc = false) ?: return null
        if (exact) {
            confirmedIcaos[parsed.icao] = sampleCounter
            if (confirmedIcaos.size > 512) {
                val cutoff = sampleCounter - SAMPLE_RATE_HZ * 600L
                confirmedIcaos.entries.removeAll { it.value < cutoff }
            }
        }
        return parsed
    }
}
