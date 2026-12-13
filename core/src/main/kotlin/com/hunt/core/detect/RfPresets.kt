package com.hunt.core.detect

import kotlin.math.roundToInt

/**
 * Curated receive-only analog/ISM Listen presets for quick one-tap HackRF tuning in the field,
 * plus exact Wi-Fi centre-frequency-to-channel mapping for the Wi-Fi Inspector.
 */
object RfPresets {
    data class ListenPreset(
        val shortLabel: String,
        val detail: String,
        val freqMHz: Double,
        val am: Boolean,
    )

    val fieldListenPresets: List<ListenPreset> = listOf(
        ListenPreset("UHF CB 40", "AU Highway / Truck Ch 40", 477.4000, am = false),
        ListenPreset("UHF CB 5", "AU Emergency Ch 5", 476.5250, am = false),
        ListenPreset("433.92 ISM", "Keyfobs / Gates / Sensors", 433.9200, am = true),
        ListenPreset("Marine 16", "VHF Marine Calling / Distress", 156.8000, am = false),
        ListenPreset("Air 121.5", "Aviation Guard (AM)", 121.5000, am = true),
        ListenPreset("915 ISM", "AU 915 MHz LoRa / Telemetry", 915.0000, am = false),
        ListenPreset("UHF CB 11", "AU Call Channel 11", 476.6750, am = false),
    )

    /** Default modulation when user hasn't forced AM/NFM: Airband (108-137) and OOK Sub-GHz ISM (315/433.92) default to AM; voice LMR defaults to NFM. */
    fun defaultAm(mhz: Double): Boolean =
        mhz in 108.0..137.0 || mhz in 314.8..315.2 || mhz in 433.75..434.10
}

data class WifiChannelInfo(
    val channel: Int,
    val band: String,
    val subBand: String,
) {
    fun format(): String = "$band · Ch $channel" + if (subBand.isNotEmpty()) " ($subBand)" else ""

    companion object {
        fun fromFreqMHz(freqMHz: Double): WifiChannelInfo? {
            val f = freqMHz.roundToInt()
            return when {
                f == 2484 -> WifiChannelInfo(14, "2.4 GHz", "")
                f in 2412..2472 -> WifiChannelInfo((f - 2407) / 5, "2.4 GHz", "")
                f in 5160..5885 -> {
                    val ch = (f - 5000) / 5
                    val sub = when (f) {
                        in 5160..5250 -> "UNII-1"
                        in 5251..5350 -> "UNII-2A DFS"
                        in 5470..5725 -> "UNII-2C DFS"
                        in 5726..5885 -> "UNII-3"
                        else -> ""
                    }
                    WifiChannelInfo(ch, "5 GHz", sub)
                }
                f in 5955..7115 -> WifiChannelInfo((f - 5950) / 5, "6 GHz", "Wi-Fi 6E/7")
                else -> null
            }
        }
    }
}
