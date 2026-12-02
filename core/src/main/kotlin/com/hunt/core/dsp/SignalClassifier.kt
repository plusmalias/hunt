package com.hunt.core.dsp

import com.hunt.core.detect.Describe
import com.hunt.core.detect.Finding
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

enum class SignalClass(val displayName: String) {
    ANALOG_FM_VOICE("Analog FM voice"),
    AM_VOICE("AM voice"),
    DIGITAL_P25_DMR("Digital radio (P25 / DMR)"),
    PAGER_POCSAG("Pager transmitter (POCSAG)"),
    PAGER_FLEX("Pager transmitter (FLEX)"),
    UNMODULATED_CARRIER("Unmodulated carrier"),
    UNKNOWN("Unknown / noise")
}

data class ClassificationResult(
    val signalClass: SignalClass,
    val confidence: Double,
    val label: String,
    val symbolRate: Double? = null,
    val snrDb: Double,
    val freqDevHz: Double,
    val amModulationIndex: Double,
    val detail: String
)

/**
 * Signal classification ("Verify") from IQ samples.
 *
 * Classifies narrowband RF signals (voice channels, pagers, emergency radios, telemetry)
 * by extracting physical modulation traits:
 * - Envelope dynamics (AM modulation depth / constant envelope check)
 * - Instantaneous frequency distribution & peak deviation
 * - Cyclostationary symbol clock recovery (transition periodicity at 4800, 1200, 1600, 3200, 512 baud)
 * - Demodulated baseband audio spectral roll-off (speech band 300-3000 Hz)
 *
 * Classification only — no message or voice content is decoded, and encrypted traffic is never touched.
 */
object SignalClassifier {

    private val CANDIDATE_BAUD_RATES = doubleArrayOf(4800.0, 1200.0, 1600.0, 3200.0, 512.0, 2400.0)

    /**
     * Classifies baseband channel IQ samples centered at 0 Hz.
     *
     * @param i In-phase samples
     * @param q Quadrature samples
     * @param sampleRate Sampling frequency in Hz (typically 50_000 Hz)
     */
    fun classifyChannel(i: FloatArray, q: FloatArray, sampleRate: Double): ClassificationResult {
        val n = minOf(i.size, q.size)
        if (n < 64) {
            return ClassificationResult(
                signalClass = SignalClass.UNKNOWN,
                confidence = 0.0,
                label = "Insufficient samples",
                snrDb = 0.0,
                freqDevHz = 0.0,
                amModulationIndex = 0.0,
                detail = "Need at least 64 samples for classification"
            )
        }

        // 1. Power and Envelope (AM) Analysis
        var powerSum = 0.0
        var ampSum = 0.0
        val amp = DoubleArray(n)
        for (k in 0 until n) {
            val p = (i[k] * i[k] + q[k] * q[k]).toDouble()
            powerSum += p
            val a = sqrt(p)
            amp[k] = a
            ampSum += a
        }

        val meanPower = powerSum / n
        val meanAmp = ampSum / n
        if (meanPower < 1e-4 || meanAmp < 1e-3) {
            return ClassificationResult(
                signalClass = SignalClass.UNKNOWN,
                confidence = 0.1,
                label = "Noise / signal absent",
                snrDb = 0.0,
                freqDevHz = 0.0,
                amModulationIndex = 0.0,
                detail = "Mean signal power below detection threshold"
            )
        }

        var ampVarSum = 0.0
        for (k in 0 until n) {
            val diff = amp[k] - meanAmp
            ampVarSum += diff * diff
        }
        val ampStd = sqrt(ampVarSum / n)
        val amIndex = (ampStd / meanAmp).coerceAtLeast(0.0)

        // Estimate SNR roughly (relative to full scale and noise variance)
        val powerDb = 10.0 * log10(meanPower)
        val snrDb = (powerDb + 60.0).coerceIn(0.0, 60.0)

        // 2. Instantaneous Frequency Analysis
        val instFreq = DoubleArray(n - 1)
        var freqSum = 0.0
        for (k in 1 until n) {
            val re = i[k] * i[k - 1] + q[k] * q[k - 1]
            val im = q[k] * i[k - 1] - i[k] * q[k - 1]
            val dTheta = atan2(im.toDouble(), re.toDouble())
            val f = (dTheta / (2 * PI)) * sampleRate
            instFreq[k - 1] = f
            freqSum += f
        }

        val meanFreq = freqSum / (n - 1)
        val absDev = DoubleArray(n - 1)
        var devVarSum = 0.0
        for (k in 0 until n - 1) {
            val centered = instFreq[k] - meanFreq
            absDev[k] = abs(centered)
            devVarSum += centered * centered
        }
        val devStd = sqrt(devVarSum / (n - 1))

        // 98th percentile peak deviation
        absDev.sort()
        val p98Idx = ((n - 1) * 0.98).toInt().coerceIn(0, n - 2)
        val peakDev = absDev[p98Idx]

        // 3. Check for Unmodulated Carrier (CW / Beacon / Keyed dead carrier)
        if (amIndex < 0.15 && devStd < 150.0 && peakDev < 300.0) {
            val conf = (1.0 - (devStd / 150.0) * 0.3 - (amIndex / 0.15) * 0.2).coerceIn(0.75, 0.99)
            return ClassificationResult(
                signalClass = SignalClass.UNMODULATED_CARRIER,
                confidence = conf,
                label = "Unmodulated carrier",
                symbolRate = null,
                snrDb = snrDb,
                freqDevHz = peakDev,
                amModulationIndex = amIndex,
                detail = "Constant envelope (index %.2f), deviation std %.0f Hz < 150 Hz".format(amIndex, devStd)
            )
        }

        // 4. Check for AM Voice
        // AM signals have high envelope variation and low/moderate frequency deviation
        if (amIndex > 0.20 && peakDev < 1500.0) {
            // Check speech frequency content in envelope: energy in 300 - 3000 Hz
            var speechEnergy = 0.0
            val testFreqs = doubleArrayOf(450.0, 800.0, 1100.0, 1800.0, 2400.0)
            for (tf in testFreqs) {
                var re = 0.0
                var im = 0.0
                for (k in 0 until n) {
                    val w = 2 * PI * tf * k / sampleRate
                    val env = amp[k] - meanAmp
                    re += env * cos(w)
                    im += env * sin(w)
                }
                speechEnergy += (re * re + im * im)
            }
            // high frequency envelope check at 8000 Hz
            var hfRe = 0.0; var hfIm = 0.0
            for (k in 0 until n) {
                val w = 2 * PI * 8000.0 * k / sampleRate
                val env = amp[k] - meanAmp
                hfRe += env * cos(w); hfIm += env * sin(w)
            }
            val totalEnvelopeEnergy = speechEnergy + (hfRe * hfRe + hfIm * hfIm)

            if (totalEnvelopeEnergy > 0 && speechEnergy / totalEnvelopeEnergy > 0.6) {
                val conf = (0.7 + (amIndex - 0.2).coerceIn(0.0, 0.25)).coerceIn(0.7, 0.95)
                return ClassificationResult(
                    signalClass = SignalClass.AM_VOICE,
                    confidence = conf,
                    label = "AM voice",
                    symbolRate = null,
                    snrDb = snrDb,
                    freqDevHz = peakDev,
                    amModulationIndex = amIndex,
                    detail = "AM envelope modulation index %.2f, audio energy concentrated in speech band".format(amIndex)
                )
            }
        }

        // 5. Clock Recovery / Cyclostationary Symbol Rate Detection for Constant-Envelope Digital
        // Transition amplitude signal: |f_inst[k] - f_inst[k-1]|
        val transN = n - 2
        var transMean = 0.0
        val trans = DoubleArray(transN)
        for (k in 0 until transN) {
            val d = abs(instFreq[k + 1] - instFreq[k])
            trans[k] = d
            transMean += d
        }
        transMean /= transN

        val baudRatios = HashMap<Double, Double>()
        for (baud in CANDIDATE_BAUD_RATES) {
            if (baud * 2 > sampleRate) continue
            // Evaluate DFT of zero-mean transition sequence at target baud rate
            var re = 0.0; var im = 0.0
            for (k in 0 until transN) {
                val w = 2 * PI * baud * k / sampleRate
                val v = trans[k] - transMean
                re += v * cos(w); im += v * sin(w)
            }
            val magTarget = sqrt(re * re + im * im)

            // Measure background reference floor at offset frequencies (+-15%)
            var refSum = 0.0
            for (offRatio in doubleArrayOf(0.85, 1.15)) {
                val offF = baud * offRatio
                var rRe = 0.0; var rIm = 0.0
                for (k in 0 until transN) {
                    val w = 2 * PI * offF * k / sampleRate
                    val v = trans[k] - transMean
                    rRe += v * cos(w); rIm += v * sin(w)
                }
                refSum += sqrt(rRe * rRe + rIm * rIm)
            }
            val refMag = refSum / 2.0 + 1e-6
            baudRatios[baud] = magTarget / refMag
        }

        var bestBaud = 0.0
        var maxClockRatio = 0.0
        // Resolve fundamental clock over harmonics: if candidate has subharmonic baud/2 with ratio >= 2.5, prefer fundamental
        for (baud in CANDIDATE_BAUD_RATES) {
            val ratio = baudRatios[baud] ?: continue
            val halfBaud = baud / 2.0
            val subRatio = baudRatios[halfBaud]
            val effectiveRatio = if (subRatio != null && subRatio >= 2.5) 0.0 else ratio
            if (effectiveRatio > maxClockRatio) {
                maxClockRatio = effectiveRatio
                bestBaud = baud
            }
        }

        // Digital modulation detected if transition clock spike is distinct (ratio >= 2.8) and constant envelope
        if (amIndex < 0.22 && maxClockRatio >= 2.8) {
            when {
                // P25 / DMR: 4800 baud, 4FSK/C4FM, peak deviation ~1.4 - 2.5 kHz
                abs(bestBaud - 4800.0) < 200.0 && peakDev in 1200.0..2600.0 -> {
                    val conf = (0.75 + (maxClockRatio - 2.8) * 0.04).coerceIn(0.75, 0.98)
                    return ClassificationResult(
                        signalClass = SignalClass.DIGITAL_P25_DMR,
                        confidence = conf,
                        label = "Digital radio (P25 / DMR, 4800 baud)",
                        symbolRate = 4800.0,
                        snrDb = snrDb,
                        freqDevHz = peakDev,
                        amModulationIndex = amIndex,
                        detail = "Constant envelope 4FSK/C4FM, symbol clock peak at 4800 baud (ratio %.1f), deviation ±%.0f Hz".format(maxClockRatio, peakDev)
                    )
                }

                // POCSAG Pager: 1200, 512, or 2400 baud, 2FSK with wide deviation (~4.5 kHz)
                (abs(bestBaud - 1200.0) < 100.0 || abs(bestBaud - 512.0) < 50.0 || abs(bestBaud - 2400.0) < 150.0) && peakDev >= 3200.0 -> {
                    val conf = (0.80 + (maxClockRatio - 2.8) * 0.04).coerceIn(0.80, 0.99)
                    return ClassificationResult(
                        signalClass = SignalClass.PAGER_POCSAG,
                        confidence = conf,
                        label = "Pager transmitter (POCSAG, ${bestBaud.toInt()} baud)",
                        symbolRate = bestBaud,
                        snrDb = snrDb,
                        freqDevHz = peakDev,
                        amModulationIndex = amIndex,
                        detail = "Constant envelope 2FSK, symbol clock at ${bestBaud.toInt()} baud (ratio %.1f), deviation ±%.0f Hz".format(maxClockRatio, peakDev)
                    )
                }

                // FLEX Pager: 1600 or 3200 baud
                (abs(bestBaud - 1600.0) < 100.0 || abs(bestBaud - 3200.0) < 150.0) -> {
                    val conf = (0.75 + (maxClockRatio - 2.8) * 0.04).coerceIn(0.75, 0.95)
                    return ClassificationResult(
                        signalClass = SignalClass.PAGER_FLEX,
                        confidence = conf,
                        label = "Pager transmitter (FLEX, ${bestBaud.toInt()} baud)",
                        symbolRate = bestBaud,
                        snrDb = snrDb,
                        freqDevHz = peakDev,
                        amModulationIndex = amIndex,
                        detail = "Constant envelope FSK, symbol clock at ${bestBaud.toInt()} baud (ratio %.1f), deviation ±%.0f Hz".format(maxClockRatio, peakDev)
                    )
                }
            }
        }

        // 6. Check for Analog FM Voice (continuous speech modulation without discrete clock)
        if (amIndex < 0.20 && peakDev in 1000.0..5500.0) {
            // Verify continuous speech spectrum (energy rolls off steeply above 3.5 kHz)
            var speechAudioSum = 0.0
            for (fAudio in doubleArrayOf(500.0, 1000.0, 1800.0, 2400.0)) {
                var re = 0.0; var im = 0.0
                for (k in 0 until n - 1) {
                    val w = 2 * PI * fAudio * k / sampleRate
                    val v = instFreq[k] - meanFreq
                    re += v * cos(w); im += v * sin(w)
                }
                speechAudioSum += (re * re + im * im)
            }

            var highAudioSum = 0.0
            for (fAudio in doubleArrayOf(6000.0, 8000.0)) {
                var re = 0.0; var im = 0.0
                for (k in 0 until n - 1) {
                    val w = 2 * PI * fAudio * k / sampleRate
                    val v = instFreq[k] - meanFreq
                    re += v * cos(w); im += v * sin(w)
                }
                highAudioSum += (re * re + im * im)
            }

            val speechRatio = if (highAudioSum > 0) speechAudioSum / highAudioSum else 10.0
            if (speechRatio > 3.0) {
                val conf = (0.70 + (speechRatio / 20.0).coerceIn(0.0, 0.25)).coerceIn(0.70, 0.95)
                return ClassificationResult(
                    signalClass = SignalClass.ANALOG_FM_VOICE,
                    confidence = conf,
                    label = "Analog FM voice",
                    symbolRate = null,
                    snrDb = snrDb,
                    freqDevHz = peakDev,
                    amModulationIndex = amIndex,
                    detail = "Continuous FM speech audio, deviation ±%.0f Hz, audio energy in 300-3000 Hz band".format(peakDev)
                )
            }
        }

        // Fallback: Unknown modulation
        return ClassificationResult(
            signalClass = SignalClass.UNKNOWN,
            confidence = 0.3,
            label = "Unclassified modulation",
            symbolRate = null,
            snrDb = snrDb,
            freqDevHz = peakDev,
            amModulationIndex = amIndex,
            detail = "Deviation ±%.0f Hz, AM index %.2f".format(peakDev, amIndex)
        )
    }

    /**
     * Classifies raw HackRF IQ bytes (2 Msps interleaved signed 8-bit I/Q, tuned with [offsetHz]).
     * Decimates down to 50 kSps baseband channel and runs classification.
     */
    fun classifyHackRfIq(
        iqBytes: ByteArray,
        numBytes: Int = iqBytes.size,
        channelHz: Double = 12_500.0,
        offsetHz: Int = ChannelRx.OFFSET_HZ
    ): ClassificationResult {
        val fs = ChannelRx.FS
        val targetFs = ChannelRx.CHANNEL_FS
        val decimationFactor = fs / targetFs // 40 (8 * 5)
        val maxChannelSamples = numBytes / 2 / decimationFactor + 32

        val chanI = FloatArray(maxChannelSamples)
        val chanQ = FloatArray(maxChannelSamples)
        var chanCount = 0

        val customOffset = offsetHz != ChannelRx.OFFSET_HZ
        val dPhase = if (customOffset) -2.0 * PI * offsetHz / fs else 0.0
        var phaseAcc = 0.0
        var phase = 0
        var accI = 0
        var accQ = 0
        var accN = 0
        var dec5 = 0

        val taps = FloatArray(45).also { h ->
            val fc = minOf(14_000.0, channelHz * 1.2) / 250_000.0
            var sum = 0.0
            for (k in 0 until 45) {
                val m = k - 22.0
                val sinc = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
                val w = 0.42 - 0.5 * cos(2 * PI * k / 44.0) + 0.08 * cos(4 * PI * k / 44.0)
                h[k] = (sinc * w).toFloat(); sum += h[k]
            }
            for (k in 0 until 45) h[k] = (h[k] / sum).toFloat()
        }
        val histI = FloatArray(45)
        val histQ = FloatArray(45)
        var hPos = 0

        var k = 0
        while (k + 1 < numBytes) {
            val i = iqBytes[k].toInt()
            val q = iqBytes[k + 1].toInt()
            k += 2

            // Demix by -offsetHz
            if (customOffset) {
                phaseAcc += dPhase
                val c = cos(phaseAcc)
                val s = sin(phaseAcc)
                accI += (i * c - q * s).toInt()
                accQ += (i * s + q * c).toInt()
            } else {
                when (phase) {
                    0 -> { accI += i; accQ += q }
                    1 -> { accI += q; accQ -= i }
                    2 -> { accI -= i; accQ -= q }
                    else -> { accI -= q; accQ += i }
                }
                phase = (phase + 1) and 3
            }

            if (++accN < 8) continue
            histI[hPos] = accI / 1024f
            histQ[hPos] = accQ / 1024f
            hPos = if (hPos + 1 == 45) 0 else hPos + 1
            accI = 0; accQ = 0; accN = 0

            if (++dec5 < 5) continue
            dec5 = 0

            var ai = 0f; var aq = 0f
            var p = hPos
            for (t in 0 until 45) {
                ai += taps[t] * histI[p]
                aq += taps[t] * histQ[p]
                p = if (p + 1 == 45) 0 else p + 1
            }

            if (chanCount < maxChannelSamples) {
                chanI[chanCount] = ai
                chanQ[chanCount] = aq
                chanCount++
            }
        }

        return classifyChannel(chanI.copyOf(chanCount), chanQ.copyOf(chanCount), targetFs.toDouble())
    }

    /**
     * Refines a [Finding] using the verified [ClassificationResult].
     * Updates protocol, title, detail, and threat factors, and reapplies [Describe] assessment.
     */
    fun refineFinding(finding: Finding, result: ClassificationResult): Finding {
        when (result.signalClass) {
            SignalClass.PAGER_POCSAG -> {
                val baudStr = result.symbolRate?.toInt()?.let { "$it baud" } ?: "1200 baud"
                finding.protocol = "POCSAG Pager ($baudStr)"
                if (finding.kind == "vhf_radio" || finding.kind == "gov_radio") {
                    finding.title = "VHF pager transmitter"
                }
                finding.detail += " [Verified via IQ: POCSAG pager, $baudStr, ±${"%.0f".format(result.freqDevHz)} Hz deviation]"
                finding.threatFactors.add("+Verified by IQ: POCSAG pager ($baudStr)")
            }

            SignalClass.PAGER_FLEX -> {
                val baudStr = result.symbolRate?.toInt()?.let { "$it baud" } ?: "1600 baud"
                finding.protocol = "FLEX Pager ($baudStr)"
                if (finding.kind == "vhf_radio" || finding.kind == "gov_radio") {
                    finding.title = "Pager transmitter (FLEX)"
                }
                finding.detail += " [Verified via IQ: FLEX pager, $baudStr]"
                finding.threatFactors.add("+Verified by IQ: FLEX pager ($baudStr)")
            }

            SignalClass.DIGITAL_P25_DMR -> {
                finding.protocol = "Digital radio (P25 / DMR)"
                finding.detail += " [Verified via IQ: 4800 baud digital radio (P25 / DMR)]"
                finding.threatFactors.add("+Verified by IQ: P25 / DMR digital radio (4800 baud)")
            }

            SignalClass.ANALOG_FM_VOICE -> {
                finding.protocol = "Analog FM voice"
                finding.detail += " [Verified via IQ: Analog FM voice, ±${"%.0f".format(result.freqDevHz)} Hz deviation]"
                finding.threatFactors.add("+Verified by IQ: Analog FM voice")
            }

            SignalClass.AM_VOICE -> {
                finding.protocol = "AM voice"
                finding.detail += " [Verified via IQ: AM voice, modulation index ${"%.2f".format(result.amModulationIndex)}]"
                finding.threatFactors.add("+Verified by IQ: AM voice")
            }

            SignalClass.UNMODULATED_CARRIER -> {
                finding.protocol = "Unmodulated carrier"
                finding.detail += " [Verified via IQ: Unmodulated carrier]"
                finding.threatFactors.add("+Verified by IQ: Unmodulated carrier / beacon")
            }

            SignalClass.UNKNOWN -> {
                finding.detail += " [IQ dwell unclassified: ${result.detail}]"
            }
        }

        finding.confidence = maxOf(finding.confidence, result.confidence)
        Describe.apply(finding)
        return finding
    }
}
