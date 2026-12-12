package com.hunt.core.flipper

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlipperCliTest {
    // REAL device_info bytes captured from Jorden's Flipper (ARF fork on Unleashed) over the CLI, wrapped with the
    // echoed command + trailing prompt that the raw CDC path sees (devhub strips those; the port does not).
    private val deviceInfo = """
        device_info
        hardware_model                : Flipper Zero
        hardware_uid                  : 3024610127E18000
        hardware_name                 : El1a7te
        firmware_commit               : 21819b83
        firmware_branch               : restore-bad-usb-latest
        firmware_version              : Flipper-ARF
        firmware_origin_fork          : Official
        firmware_origin_git           : https://github.com/DarkFlippers/unleashed-firmware.git
        radio_stack_major             : 1
        radio_ble_mac                 : 30246126E180
        >:
    """.trimIndent()

    @Test fun completeWhenPromptPresent() {
        assertTrue(FlipperCli.isComplete("hardware_model: x\r\n>: "))
        assertFalse(FlipperCli.isComplete("hardware_model: x\r\n"))
    }

    @Test fun cleanStripsEchoAndPrompt() {
        val cleaned = FlipperCli.cleanResponse("device_info", deviceInfo + "\n")
        assertFalse(cleaned.contains(">:"))
        assertFalse(cleaned.lineSequence().first().trim() == "device_info")
        assertTrue(cleaned.startsWith("hardware_model"))
    }

    @Test fun parsesInfoKeyValues() {
        val info = FlipperCli.parseInfo(deviceInfo)
        assertEquals("Flipper Zero", info["hardware_model"])
        assertEquals("Flipper-ARF", info["firmware_version"])
        assertEquals("21819b83", info["firmware_commit"])
        // a value containing ':' (a URL) keeps everything after the first colon
        assertEquals("https://github.com/DarkFlippers/unleashed-firmware.git", info["firmware_origin_git"])
        assertFalse(info.containsKey("device_info"))   // echoed command isn't a field
    }

    @Test fun summaryReadsModelNameAndFirmware() {
        val s = FlipperCli.summary(FlipperCli.parseInfo(deviceInfo))
        assertTrue(s.contains("Flipper Zero"))
        assertTrue(s.contains("El1a7te"))
    }

    @Test fun parsesStorageListFromRealOutput() {
        // Real `storage list /ext` bytes (tab-indented markers, file sizes suffixed 'b').
        val raw = """
            [D] .int
            [D] apps
            [F] Manifest 29995b
            [F] favorites.txt 0b
            [F] keystore_decrypted.txt 6640b
            >:
        """.trimIndent()
        val e = FlipperCli.parseStorageList(raw)
        assertEquals(5, e.size)
        assertTrue(e[0].isDir && e[0].name == ".int")
        val manifest = e.first { it.name == "Manifest" }
        assertFalse(manifest.isDir)
        assertEquals(29995L, manifest.sizeBytes)
        assertEquals(0L, e.first { it.name == "favorites.txt" }.sizeBytes)
    }

    @Test fun parsesLoaderListSections() {
        val raw = """
            Apps:
            	Sub-GHz
            Int Settings:
            	Power
            	Storage
            Ext Settings:
            	About
            	Bluetooth
            >:
        """.trimIndent()
        val m = FlipperCli.parseLoaderList(raw)
        assertEquals(listOf("Sub-GHz"), m["Apps"])
        assertTrue(m["Int Settings"]!!.contains("Storage"))
        assertTrue(m["Ext Settings"]!!.contains("Bluetooth"))
    }

    @Test fun stripsAnsiColourFromRealCliOutput() {
        // `help` on real hardware wraps output in ANSI SGR escapes.
        val raw = "\u001B[32mbt    nfc    subghz\u001B[0m\r\n>: "
        assertEquals("bt    nfc    subghz", FlipperCli.cleanResponse("help", raw))
    }
}
