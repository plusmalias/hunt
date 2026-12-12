package com.hunt.core.flipper

/**
 * The Flipper's sub-GHz user settings — which frequencies it scans, the frequency-hopper list, and any
 * custom presets. Parsed read-only from `/ext/subghz/assets/setting_user` (an ARF/Unleashed feature; stock
 * firmware may not have the file). Shown in Hunt's Flipper tab so you can see what the Flipper is tuned to.
 *
 * Adapted from the ARF Android companion's SubGhzSettingsParser (D4C1-Labs, GPL-3.0; Hunt is GPL-3.0).
 */
data class SubGhzSettings(
    val addStandardFrequencies: Boolean = true,
    val defaultFrequency: Long? = null,
    val frequencies: List<Long> = emptyList(),
    val hopperFrequencies: List<Long> = emptyList(),
    val customPresets: List<SubGhzPreset> = emptyList(),
    val hoppingPresets: List<String> = emptyList(),
) {
    val isEmpty get() = frequencies.isEmpty() && hopperFrequencies.isEmpty() && customPresets.isEmpty() && defaultFrequency == null
}

data class SubGhzPreset(val name: String, val module: String, val data: String)

object SubGhzSettingsParser {
    private const val HEADER_FILETYPE = "Filetype: Flipper SubGhz Setting File"

    /**
     * Parse a setting_user file. Returns empty settings if the Filetype header is absent. Tolerant of a
     * leading `Size: N` line (as `storage read` prints) and of blank/comment lines before the header.
     */
    fun parse(text: String): SubGhzSettings {
        val lines = text.lines()
        if (lines.none { it.trim() == HEADER_FILETYPE }) return SubGhzSettings()

        var addStandard = true
        var defaultFreq: Long? = null
        val freqs = ArrayList<Long>()
        val hopper = ArrayList<Long>()
        val presets = ArrayList<SubGhzPreset>()
        val hopping = ArrayList<String>()
        var pName: String? = null
        var pModule: String? = null

        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("Filetype:") || line.startsWith("Version:")) continue
            val c = line.indexOf(':'); if (c < 0) continue
            val key = line.substring(0, c).trim(); val value = line.substring(c + 1).trim()
            when (key) {
                "Add_standard_frequencies" -> addStandard = value.equals("true", true)
                "Default_frequency" -> value.toLongOrNull()?.let { defaultFreq = it }
                "Frequency" -> value.toLongOrNull()?.let { freqs.add(it) }
                "Hopper_frequency" -> value.toLongOrNull()?.let { hopper.add(it) }
                "Custom_preset_name" -> { pName = value; pModule = null }
                "Custom_preset_module" -> pModule = value
                "Custom_preset_data" -> pName?.let { presets.add(SubGhzPreset(it, pModule ?: "CC1101", value)); pName = null; pModule = null }
                "Hopping_Preset" -> if (value.isNotBlank()) hopping.add(value)
            }
        }
        return SubGhzSettings(addStandard, defaultFreq, freqs, hopper, presets, hopping)
    }
}
