package com.hunt.core.flipper

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubGhzSettingsTest {
    private val file = """
        Filetype: Flipper SubGhz Setting File
        Version: 1

        Add_standard_frequencies: true
        Default_frequency: 433920000

        Frequency: 433920000
        Frequency: 315000000
        Frequency: 868350000

        Hopper_frequency: 433920000
        Hopper_frequency: 868350000

        Custom_preset_name: FM476
        Custom_preset_module: CC1101
        Custom_preset_data: 02 0D 0B 06 08 32
    """.trimIndent()

    @Test fun parsesFrequenciesHopperAndPreset() {
        val s = SubGhzSettingsParser.parse(file)
        assertEquals(433920000L, s.defaultFrequency)
        assertEquals(listOf(433920000L, 315000000L, 868350000L), s.frequencies)
        assertEquals(listOf(433920000L, 868350000L), s.hopperFrequencies)
        assertEquals(1, s.customPresets.size)
        assertEquals("FM476", s.customPresets[0].name)
        assertEquals("CC1101", s.customPresets[0].module)
        assertTrue(!s.isEmpty)
    }

    @Test fun invalidHeaderGivesEmptySettings() {
        assertTrue(SubGhzSettingsParser.parse("not a flipper file\nFrequency: 433920000").isEmpty)
    }

    @Test fun toleratesStorageReadSizePrefix() {
        // `storage read` prints a size line before the file body.
        val s = SubGhzSettingsParser.parse("Size: 180\n$file")
        assertEquals(433920000L, s.defaultFrequency)
        assertEquals(3, s.frequencies.size)
    }
}
