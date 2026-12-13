package com.hunt.core.flipper

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlipperSignalParserTest {

    @Test fun parsesDecodedSubGhzKeyFile() {
        val raw = """
            Filetype: Flipper SubGhz Key File
            Version: 1
            Frequency: 433920000
            Preset: FuriHalSubGhzPresetOok650Async
            Protocol: Princeton
            Bit: 24
            Key: 00 00 00 00 00 55 AA 11
            TE: 350
        """.trimIndent()

        val sig = FlipperSignalParser.parse(raw)
        assertIs<FlipperSignal.SubGhz>(sig)
        assertEquals(433_920_000L, sig.frequencyHz)
        assertEquals(433.92, sig.frequencyMHz, 0.0001)
        assertEquals("AM650 (OOK 650 kHz)", sig.modulation)
        assertEquals("Princeton", sig.protocol)
        assertEquals(24, sig.bitLength)
        assertEquals("00 00 00 00 00 55 AA 11", sig.keyHex)
        assertEquals(350, sig.teUs)
        assertEquals(0, sig.rawPulseCount)
    }

    @Test fun parsesRawSubGhzFileWithPulseCountAndDuration() {
        val raw = """
            Size: 312
            Filetype: Flipper SubGhz RAW File
            Version: 1
            Frequency: 315000000
            Preset: FuriHalSubGhzPreset2FSKDev476Async
            Protocol: RAW
            RAW_Data: 500 -500 1000 -1000
            RAW_Data: 250 -750
        """.trimIndent()

        val sig = FlipperSignalParser.parse(raw)
        assertIs<FlipperSignal.SubGhz>(sig)
        assertEquals(315.0, sig.frequencyMHz, 0.0001)
        assertEquals("FM476 (2-FSK 47.6 kHz)", sig.modulation)
        assertEquals("RAW", sig.protocol)
        assertEquals(6, sig.rawPulseCount)
        assertEquals(4.0, sig.rawDurationMs, 0.01)
    }

    @Test fun parsesNfcDeviceFile() {
        val raw = """
            Filetype: Flipper NFC device
            Version: 4
            Device type: NTAG/Ultralight
            UID: 04 11 22 33 44 55 66
            ATQA: 00 44
            SAK: 00
            NTAG/Ultralight type: NTAG215
            Page 0: 04 11 22 0F
            Page 1: 33 44 55 66
            Page 2: 42 48 00 00
        """.trimIndent()

        val sig = FlipperSignalParser.parse(raw)
        assertIs<FlipperSignal.Nfc>(sig)
        assertEquals("NTAG215", sig.subtype ?: sig.deviceType)
        assertEquals("04 11 22 33 44 55 66", sig.uid)
        assertEquals("00 44", sig.atqa)
        assertEquals("00", sig.sak)
        assertEquals(3, sig.blockOrPageCount)
    }

    @Test fun parsesRfidKeyAndIrSignalsFiles() {
        val rfidRaw = """
            Filetype: Flipper RFID key
            Version: 1
            Key type: EM4100
            Data: 01 02 03 04 05
        """.trimIndent()
        val rfid = FlipperSignalParser.parse(rfidRaw)
        assertIs<FlipperSignal.Rfid>(rfid)
        assertEquals("EM4100", rfid.keyType)
        assertEquals("01 02 03 04 05", rfid.dataHex)

        val irRaw = """
            Filetype: Flipper IR Signals file
            Version: 1
            #
            name: Power
            type: parsed
            protocol: NEC
            address: 04 00 00 00
            command: 08 00 00 00
            #
            name: Vol_up
            type: parsed
            protocol: Samsung32
            address: 07 07 00 00
            command: 07 00 00 00
            #
            name: Mute_raw
            type: raw
            frequency: 38000
            duty_cycle: 0.330000
            data: 9000 4500 560 560
        """.trimIndent()
        val ir = FlipperSignalParser.parse(irRaw)
        assertIs<FlipperSignal.Infrared>(ir)
        assertEquals(3, ir.signalCount)
        assertEquals(listOf("Power", "Vol_up", "Mute_raw"), ir.buttonNames)
        assertTrue("NEC" in ir.protocols)
        assertTrue("Samsung32" in ir.protocols)
        assertTrue("RAW (38 kHz)" in ir.protocols)
    }

    @Test fun returnsNullForOrdinaryTextFile() {
        assertNull(FlipperSignalParser.parse("hello world\njust a notes file"))
        assertNotNull(FlipperSignalParser.formatSummaryLine(FlipperSignal.Rfid("EM4100", "01 02 03 04 05")))
    }
}
