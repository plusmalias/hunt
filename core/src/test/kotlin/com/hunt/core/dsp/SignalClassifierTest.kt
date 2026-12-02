package com.hunt.core.dsp

import com.hunt.core.detect.Finding
import com.hunt.core.detect.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class SignalClassifierTest {

    private val sampleRate = 50_000.0 // Baseband channel rate

    /** Generates unmodulated carrier (CW) with small background noise. */
    private fun generateCw(seconds: Double = 0.1, amp: Double = 0.8, noiseAmp: Double = 0.02): Pair<FloatArray, FloatArray> {
        val n = (seconds * sampleRate).toInt()
        val i = FloatArray(n)
        val q = FloatArray(n)
        val rnd = Random(42)
        for (k in 0 until n) {
            i[k] = (amp + (rnd.nextDouble() - 0.5) * noiseAmp).toFloat()
            q[k] = ((rnd.nextDouble() - 0.5) * noiseAmp).toFloat()
        }
        return i to q
    }

    /** Generates AM voice signal (speech-like multi-tone modulation: 450 Hz, 1100 Hz, 2400 Hz). */
    private fun generateAmVoice(seconds: Double = 0.1, amp: Double = 0.8, m: Double = 0.6): Pair<FloatArray, FloatArray> {
        val n = (seconds * sampleRate).toInt()
        val i = FloatArray(n)
        val q = FloatArray(n)
        val rnd = Random(42)
        for (k in 0 until n) {
            val t = k / sampleRate
            // multi-tone speech approximation
            val audio = 0.5 * sin(2 * PI * 450 * t) + 0.35 * sin(2 * PI * 1100 * t) + 0.15 * sin(2 * PI * 2400 * t)
            val envelope = amp * (1.0 + m * audio).coerceAtLeast(0.0)
            i[k] = (envelope + (rnd.nextDouble() - 0.5) * 0.02).toFloat()
            q[k] = ((rnd.nextDouble() - 0.5) * 0.02).toFloat()
        }
        return i to q
    }

    /** Generates analog FM voice signal (speech-like multi-tone modulation with ~2.5 kHz peak deviation). */
    private fun generateFmVoice(seconds: Double = 0.1, amp: Double = 0.8, peakDevHz: Double = 2500.0): Pair<FloatArray, FloatArray> {
        val n = (seconds * sampleRate).toInt()
        val i = FloatArray(n)
        val q = FloatArray(n)
        var phase = 0.0
        val rnd = Random(42)
        for (k in 0 until n) {
            val t = k / sampleRate
            // speech audio modulating frequency
            val audio = 0.5 * sin(2 * PI * 500 * t) + 0.35 * sin(2 * PI * 1200 * t) + 0.15 * sin(2 * PI * 2200 * t)
            val instFreq = peakDevHz * audio
            phase += 2 * PI * instFreq / sampleRate
            i[k] = (amp * cos(phase) + (rnd.nextDouble() - 0.5) * 0.02).toFloat()
            q[k] = (amp * sin(phase) + (rnd.nextDouble() - 0.5) * 0.02).toFloat()
        }
        return i to q
    }

    /** Generates 4-level FSK / C4FM digital signal (P25 / DMR) at 4800 baud (±1.8 kHz, ±0.6 kHz deviations). */
    private fun generateP25Dmr(seconds: Double = 0.1, baud: Double = 4800.0, amp: Double = 0.8): Pair<FloatArray, FloatArray> {
        val n = (seconds * sampleRate).toInt()
        val i = FloatArray(n)
        val q = FloatArray(n)
        val samplesPerSymbol = sampleRate / baud
        val levels = doubleArrayOf(-1800.0, -600.0, 600.0, 1800.0)
        val rnd = Random(12345)
        val numSymbols = (n / samplesPerSymbol).toInt() + 2
        val symbols = IntArray(numSymbols) { rnd.nextInt(4) }

        var phase = 0.0
        for (k in 0 until n) {
            val symIdx = (k / samplesPerSymbol).toInt()
            val targetDev = levels[symbols[symIdx]]
            phase += 2 * PI * targetDev / sampleRate
            i[k] = (amp * cos(phase)).toFloat()
            q[k] = (amp * sin(phase)).toFloat()
        }
        return i to q
    }

    /** Generates 2-level FSK POCSAG pager signal (1200 baud, ±4.5 kHz deviation). */
    private fun generatePocsag(seconds: Double = 0.1, baud: Double = 1200.0, devHz: Double = 4500.0, amp: Double = 0.8): Pair<FloatArray, FloatArray> {
        val n = (seconds * sampleRate).toInt()
        val i = FloatArray(n)
        val q = FloatArray(n)
        val samplesPerSymbol = sampleRate / baud
        val rnd = Random(54321)
        val numSymbols = (n / samplesPerSymbol).toInt() + 2
        // Mix preamble (010101) with data symbols
        val symbols = IntArray(numSymbols) { if (it < 32) it % 2 else rnd.nextInt(2) }

        var phase = 0.0
        for (k in 0 until n) {
            val symIdx = (k / samplesPerSymbol).toInt()
            val targetDev = if (symbols[symIdx] == 1) devHz else -devHz
            phase += 2 * PI * targetDev / sampleRate
            i[k] = (amp * cos(phase)).toFloat()
            q[k] = (amp * sin(phase)).toFloat()
        }
        return i to q
    }

    /** Generates 2-level FSK FLEX pager signal (1600 baud, ±4.8 kHz deviation). */
    private fun generateFlex(seconds: Double = 0.1, baud: Double = 1600.0, devHz: Double = 4800.0, amp: Double = 0.8): Pair<FloatArray, FloatArray> {
        val n = (seconds * sampleRate).toInt()
        val i = FloatArray(n)
        val q = FloatArray(n)
        val samplesPerSymbol = sampleRate / baud
        val rnd = Random(9876)
        val numSymbols = (n / samplesPerSymbol).toInt() + 2
        val symbols = IntArray(numSymbols) { rnd.nextInt(2) }

        var phase = 0.0
        for (k in 0 until n) {
            val symIdx = (k / samplesPerSymbol).toInt()
            val targetDev = if (symbols[symIdx] == 1) devHz else -devHz
            phase += 2 * PI * targetDev / sampleRate
            i[k] = (amp * cos(phase)).toFloat()
            q[k] = (amp * sin(phase)).toFloat()
        }
        return i to q
    }

    /** Generates noise-only signal. */
    private fun generateNoise(seconds: Double = 0.1, amp: Double = 0.005): Pair<FloatArray, FloatArray> {
        val n = (seconds * sampleRate).toInt()
        val i = FloatArray(n)
        val q = FloatArray(n)
        val rnd = Random(42)
        for (k in 0 until n) {
            i[k] = ((rnd.nextDouble() - 0.5) * amp).toFloat()
            q[k] = ((rnd.nextDouble() - 0.5) * amp).toFloat()
        }
        return i to q
    }

    /** Converts baseband (I, Q) at sampleRate into 2 Msps HackRF IQ byte format with OFFSET_HZ shift. */
    private fun toHackRfIqBytes(iChan: FloatArray, qChan: FloatArray, seconds: Double = 0.1): ByteArray {
        val fsHackRf = ChannelRx.FS
        val n = (seconds * fsHackRf).toInt()
        val bytes = ByteArray(n * 2)
        val ratio = sampleRate / fsHackRf
        var phase = 0.0
        val offsetHz = ChannelRx.OFFSET_HZ.toDouble()

        for (k in 0 until n) {
            val chanIdx = (k * ratio).toInt().coerceIn(0, iChan.size - 1)
            val ci = iChan[chanIdx].toDouble()
            val cq = qChan[chanIdx].toDouble()

            // Frequency shift by +OFFSET_HZ (so tuning radio OFFSET_HZ below reconstructs channel)
            phase += 2 * PI * offsetHz / fsHackRf
            val cosP = cos(phase)
            val sinP = sin(phase)

            val rfI = (ci * cosP - cq * sinP) * 90.0
            val rfQ = (ci * sinP + cq * cosP) * 90.0

            bytes[2 * k] = rfI.toInt().coerceIn(-128, 127).toByte()
            bytes[2 * k + 1] = rfQ.toInt().coerceIn(-128, 127).toByte()
        }
        return bytes
    }

    @Test
    fun classifiesUnmodulatedCarrier() {
        val (i, q) = generateCw(seconds = 0.1)
        val res = SignalClassifier.classifyChannel(i, q, sampleRate)
        assertEquals(SignalClass.UNMODULATED_CARRIER, res.signalClass)
        assertTrue("Confidence high: ${res.confidence}", res.confidence >= 0.8)
        assertTrue("AM index low: ${res.amModulationIndex}", res.amModulationIndex < 0.15)
        assertTrue("Freq deviation low: ${res.freqDevHz}", res.freqDevHz < 200.0)
    }

    @Test
    fun classifiesAmVoice() {
        val (i, q) = generateAmVoice(seconds = 0.1, m = 0.6)
        val res = SignalClassifier.classifyChannel(i, q, sampleRate)
        assertEquals(SignalClass.AM_VOICE, res.signalClass)
        assertTrue("Confidence high: ${res.confidence}", res.confidence >= 0.75)
        assertTrue("AM index pronounced: ${res.amModulationIndex}", res.amModulationIndex > 0.20)
    }

    @Test
    fun classifiesAnalogFmVoice() {
        val (i, q) = generateFmVoice(seconds = 0.1, peakDevHz = 2500.0)
        val res = SignalClassifier.classifyChannel(i, q, sampleRate)
        assertEquals(SignalClass.ANALOG_FM_VOICE, res.signalClass)
        assertTrue("Confidence high: ${res.confidence}", res.confidence >= 0.7)
        assertTrue("AM index low: ${res.amModulationIndex}", res.amModulationIndex < 0.15)
        assertTrue("Dev tracks peak: ${res.freqDevHz}", res.freqDevHz in 1500.0..3500.0)
    }

    @Test
    fun classifiesDigitalP25Dmr() {
        val (i, q) = generateP25Dmr(seconds = 0.1, baud = 4800.0)
        val res = SignalClassifier.classifyChannel(i, q, sampleRate)
        assertEquals(SignalClass.DIGITAL_P25_DMR, res.signalClass)
        assertEquals(4800.0, res.symbolRate ?: 0.0, 100.0)
        assertTrue("Confidence high: ${res.confidence}", res.confidence >= 0.75)
        assertTrue("Deviation around 1.8 kHz: ${res.freqDevHz}", res.freqDevHz in 1400.0..2200.0)
    }

    @Test
    fun classifiesPocsagPager1200() {
        val (i, q) = generatePocsag(seconds = 0.1, baud = 1200.0, devHz = 4500.0)
        val res = SignalClassifier.classifyChannel(i, q, sampleRate)
        assertEquals(SignalClass.PAGER_POCSAG, res.signalClass)
        assertEquals(1200.0, res.symbolRate ?: 0.0, 50.0)
        assertTrue("Deviation around 4.5 kHz: ${res.freqDevHz}", res.freqDevHz in 3800.0..5200.0)
    }

    @Test
    fun classifiesFlexPager1600() {
        val (i, q) = generateFlex(seconds = 0.1, baud = 1600.0, devHz = 4800.0)
        val res = SignalClassifier.classifyChannel(i, q, sampleRate)
        assertEquals(SignalClass.PAGER_FLEX, res.signalClass)
        assertEquals(1600.0, res.symbolRate ?: 0.0, 50.0)
    }

    @Test
    fun classifiesNoiseAsUnknown() {
        val (i, q) = generateNoise(seconds = 0.1)
        val res = SignalClassifier.classifyChannel(i, q, sampleRate)
        assertEquals(SignalClass.UNKNOWN, res.signalClass)
    }

    @Test
    fun classifiesHackRfRawIqStream() {
        val (i, q) = generateP25Dmr(seconds = 0.1, baud = 4800.0)
        val rawBytes = toHackRfIqBytes(i, q, seconds = 0.1)

        val res = SignalClassifier.classifyHackRfIq(rawBytes, rawBytes.size)
        assertEquals(SignalClass.DIGITAL_P25_DMR, res.signalClass)
        assertNotNull(res.symbolRate)
        assertEquals(4800.0, res.symbolRate!!, 150.0)
    }

    @Test
    fun refineFindingUpdatesVhfRadioToPager() {
        val finding = Finding(
            key = "vhf-1",
            kind = "vhf_radio",
            title = "Someone transmitting on VHF two-way radio nearby",
            detail = "Transmissions at 148.500 MHz",
            tier = Tier.NOTIFY,
            confidence = 0.6,
            freqMHz = 148.5,
            strengthDb = 25.0,
            t = 1000.0,
            protocol = "Two-way radio"
        )

        val classification = ClassificationResult(
            signalClass = SignalClass.PAGER_POCSAG,
            confidence = 0.92,
            label = "Pager transmitter (POCSAG, 1200 baud)",
            symbolRate = 1200.0,
            snrDb = 22.0,
            freqDevHz = 4500.0,
            amModulationIndex = 0.05,
            detail = "Constant envelope 2FSK, 1200 baud, deviation ±4500 Hz"
        )

        SignalClassifier.refineFinding(finding, classification)

        assertEquals("POCSAG Pager (1200 baud)", finding.protocol)
        assertTrue("Title reflects pager: ${finding.title}", finding.title.contains("pager", ignoreCase = true))
        assertTrue("Detail mentions verified pager: ${finding.detail}", finding.detail.contains("POCSAG"))
        assertTrue("Threat factors added: ${finding.threatFactors}", finding.threatFactors.any { "POCSAG" in it })
    }

    @Test
    fun refineFindingUpdatesGovRadioToDigital() {
        val finding = Finding(
            key = "gov-1",
            kind = "gov_radio",
            title = "Emergency-services transmitting nearby",
            detail = "Transmissions at 420.125 MHz",
            tier = Tier.LOUD,
            confidence = 0.8,
            freqMHz = 420.125,
            strengthDb = 35.0,
            t = 1000.0,
            protocol = "Two-way radio"
        )

        val classification = ClassificationResult(
            signalClass = SignalClass.DIGITAL_P25_DMR,
            confidence = 0.88,
            label = "Digital radio (P25 / DMR, 4800 baud)",
            symbolRate = 4800.0,
            snrDb = 28.0,
            freqDevHz = 1800.0,
            amModulationIndex = 0.04,
            detail = "Constant envelope 4FSK/C4FM, 4800 baud, deviation ±1800 Hz"
        )

        SignalClassifier.refineFinding(finding, classification)

        assertEquals("Digital radio (P25 / DMR)", finding.protocol)
        assertTrue("Detail mentions P25 / DMR: ${finding.detail}", finding.detail.contains("P25") || finding.detail.contains("DMR"))
        assertTrue("Threat factors added: ${finding.threatFactors}", finding.threatFactors.any { "P25" in it || "DMR" in it })
    }
}
