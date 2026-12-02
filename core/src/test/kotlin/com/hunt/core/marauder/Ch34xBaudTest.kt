package com.hunt.core.marauder

import org.junit.Assert.assertEquals
import org.junit.Test

class Ch34xBaudTest {
    // Known-good register values for the CH34x (usb-serial-for-android algorithm).
    @Test fun baud115200() {
        val r = Ch34xBaud.regsFor(115200)
        // factor 1532620800/115200 = 13304 → 0x10000-13304 = 0xCC08; divisor 3 | 0x80 = 0x83.
        assertEquals(0xCC83, r.reg1312)
        assertEquals(0x08, r.reg0f2c)
    }

    @Test fun divisorAlwaysHasBufferFlushBit() {
        // The 0x80 bit must always be set (else the ch341a holds short replies until its buffer fills).
        for (b in listOf(9600, 19200, 38400, 57600, 115200, 230400, 460800, 921600, 307200))
            assertEquals("0x80 flush bit for $b", 0x80, Ch34xBaud.regsFor(b).reg1312 and 0x80)
    }

    @Test fun prescalerStaysInRange() {
        for (b in listOf(9600, 19200, 38400, 57600, 115200, 230400, 460800)) {
            val d = Ch34xBaud.regsFor(b).reg1312 and 0x07
            assert(d in 0..3) { "divisor out of range for $b: $d" }
        }
    }
}
