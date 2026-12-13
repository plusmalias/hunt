package com.hunt.core.flipper

import java.util.Locale
import kotlin.math.abs

/**
 * Structured, read-only decoded metadata for Flipper Zero signal files (`.sub`, `.nfc`, `.rfid`, `.ir`),
 * allowing Hunt's Flipper file inspector to show human-readable RF parameters and one-tap HackRF tuning.
 */
sealed class FlipperSignal {
    data class SubGhz(
        val filetype: String,
        val frequencyHz: Long,
        val presetRaw: String,
        val modulation: String,
        val protocol: String,
        val bitLength: Int? = null,
        val keyHex: String? = null,
        val teUs: Int? = null,
        val rawPulseCount: Int = 0,
        val rawDurationMs: Double = 0.0,
    ) : FlipperSignal() {
        val frequencyMHz: Double get() = frequencyHz / 1_000_000.0
    }

    data class Nfc(
        val deviceType: String,
        val subtype: String? = null,
        val uid: String,
        val atqa: String? = null,
        val sak: String? = null,
        val blockOrPageCount: Int = 0,
    ) : FlipperSignal()

    data class Rfid(
        val keyType: String,
        val dataHex: String,
    ) : FlipperSignal()

    data class Infrared(
        val signalCount: Int,
        val buttonNames: List<String>,
        val protocols: List<String>,
    ) : FlipperSignal()
}

object FlipperSignalParser {

    fun parse(rawText: String): FlipperSignal? {
        val lines = rawText.lineSequence().map { it.trim() }.toList()
        val filetypeLine = lines.firstOrNull { it.startsWith("Filetype:", ignoreCase = true) } ?: return null
        val filetype = filetypeLine.substringAfter(':').trim()
        return when {
            filetype.startsWith("Flipper SubGhz", ignoreCase = true) -> parseSubGhz(filetype, lines)
            filetype.equals("Flipper NFC device", ignoreCase = true) -> parseNfc(lines)
            filetype.equals("Flipper RFID key", ignoreCase = true) -> parseRfid(lines)
            filetype.equals("Flipper IR Signals file", ignoreCase = true) -> parseInfrared(lines)
            else -> null
        }
    }

    fun formatSummaryLine(sig: FlipperSignal): String = when (sig) {
        is FlipperSignal.SubGhz -> buildString {
            append("%.4f MHz · %s · %s".format(Locale.US, sig.frequencyMHz, sig.modulation, sig.protocol))
            if (sig.bitLength != null) append(" (${sig.bitLength}-bit)")
            if (sig.rawPulseCount > 0) append(" (${sig.rawPulseCount} pulses · ${"%.0f".format(Locale.US, sig.rawDurationMs)} ms)")
        }
        is FlipperSignal.Nfc -> listOfNotNull(
            sig.subtype ?: sig.deviceType,
            "UID ${sig.uid}".takeIf { sig.uid.isNotBlank() },
            sig.blockOrPageCount.takeIf { it > 0 }?.let { "$it pages/blocks" },
        ).joinToString(" · ")
        is FlipperSignal.Rfid -> "${sig.keyType} · ${sig.dataHex}".trim(' ', '·')
        is FlipperSignal.Infrared -> "${sig.signalCount} button${if (sig.signalCount == 1) "" else "s"} · ${sig.protocols.joinToString(", ")}"
    }

    fun humanSubGhzPreset(preset: String): String = when (preset.trim()) {
        "FuriHalSubGhzPresetOok650Async" -> "AM650 (OOK 650 kHz)"
        "FuriHalSubGhzPresetOok270Async" -> "AM270 (OOK 270 kHz)"
        "FuriHalSubGhzPreset2FSKDev238Async" -> "FM238 (2-FSK 2.38 kHz)"
        "FuriHalSubGhzPreset2FSKDev476Async" -> "FM476 (2-FSK 47.6 kHz)"
        "FuriHalSubGhzPreset2FSKDev12KAsync" -> "FM12K (2-FSK 12 kHz)"
        "FuriHalSubGhzPresetMSK99_97KbAsync" -> "MSK 100 kbps"
        "FuriHalSubGhzPresetGFSK9_99KbAsync" -> "GFSK 10 kbps"
        "FuriHalSubGhzPresetCustom" -> "Custom CC1101"
        "" -> "Unknown preset"
        else -> preset.removePrefix("FuriHalSubGhzPreset")
    }

    private fun parseSubGhz(filetype: String, lines: List<String>): FlipperSignal.SubGhz? {
        var freqHz = 0L
        var preset = ""
        var customPresetName: String? = null
        var protocol = ""
        var bits: Int? = null
        var keyHex: String? = null
        var te: Int? = null
        var pulses = 0
        var totalUs = 0L

        for (line in lines) {
            if (line.isEmpty() || line.startsWith("#")) continue
            val c = line.indexOf(':')
            if (c <= 0) continue
            val k = line.substring(0, c).trim()
            val v = line.substring(c + 1).trim()
            when (k) {
                "Frequency" -> v.toLongOrNull()?.let { freqHz = it }
                "Preset" -> preset = v
                "Custom_preset_name" -> if (v.isNotEmpty()) customPresetName = v
                "Protocol" -> protocol = v
                "Bit" -> bits = v.toIntOrNull()
                "Key" -> if (v.isNotEmpty()) keyHex = v
                "TE" -> te = v.toIntOrNull()
                "RAW_Data" -> {
                    for (tok in v.split(' ', '\t')) {
                        val us = tok.toLongOrNull() ?: continue
                        pulses++
                        totalUs += abs(us)
                    }
                }
            }
        }
        if (freqHz <= 0L && protocol.isEmpty()) return null
        val mod = customPresetName?.let { "Custom ($it)" } ?: humanSubGhzPreset(preset)
        return FlipperSignal.SubGhz(
            filetype = filetype,
            frequencyHz = freqHz,
            presetRaw = preset,
            modulation = mod,
            protocol = protocol.ifEmpty { "Unknown" },
            bitLength = bits,
            keyHex = keyHex,
            teUs = te,
            rawPulseCount = pulses,
            rawDurationMs = totalUs / 1000.0,
        )
    }

    private fun parseNfc(lines: List<String>): FlipperSignal.Nfc {
        var devType = "NFC Tag"
        var subtype: String? = null
        var uid = ""
        var atqa: String? = null
        var sak: String? = null
        var blocksOrPages = 0
        for (line in lines) {
            if (line.isEmpty() || line.startsWith("#")) continue
            val c = line.indexOf(':')
            if (c <= 0) continue
            val k = line.substring(0, c).trim()
            val v = line.substring(c + 1).trim()
            when {
                k.equals("Device type", ignoreCase = true) -> devType = v
                k.endsWith(" type", ignoreCase = true) && !k.equals("Device type", ignoreCase = true) ->
                    if (v.isNotEmpty()) subtype = v
                k.equals("UID", ignoreCase = true) -> uid = v
                k.equals("ATQA", ignoreCase = true) -> atqa = v
                k.equals("SAK", ignoreCase = true) -> sak = v
                k.startsWith("Page ", ignoreCase = true) || k.startsWith("Block ", ignoreCase = true) -> blocksOrPages++
            }
        }
        return FlipperSignal.Nfc(devType, subtype, uid, atqa, sak, blocksOrPages)
    }

    private fun parseRfid(lines: List<String>): FlipperSignal.Rfid {
        var keyType = "LF RFID"
        var data = ""
        for (line in lines) {
            val c = line.indexOf(':')
            if (c <= 0) continue
            val k = line.substring(0, c).trim()
            val v = line.substring(c + 1).trim()
            when {
                k.equals("Key type", ignoreCase = true) -> keyType = v
                k.equals("Data", ignoreCase = true) -> data = v
            }
        }
        return FlipperSignal.Rfid(keyType, data)
    }

    private fun parseInfrared(lines: List<String>): FlipperSignal.Infrared {
        val names = ArrayList<String>()
        val protocols = LinkedHashSet<String>()
        var currentType: String? = null
        for (line in lines) {
            if (line.isEmpty() || line.startsWith("#")) continue
            val c = line.indexOf(':')
            if (c <= 0) continue
            val k = line.substring(0, c).trim().lowercase(Locale.US)
            val v = line.substring(c + 1).trim()
            when (k) {
                "name" -> if (v.isNotEmpty()) names += v
                "type" -> currentType = v.lowercase(Locale.US)
                "protocol" -> if (v.isNotEmpty()) protocols += v
                "frequency" -> if (currentType == "raw") {
                    val khz = v.toLongOrNull()?.let { it / 1000 } ?: 38L
                    protocols += "RAW ($khz kHz)"
                }
            }
        }
        return FlipperSignal.Infrared(
            signalCount = names.size,
            buttonNames = names,
            protocols = protocols.toList(),
        )
    }
}
