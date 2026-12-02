package com.hunt.core.marauder

/**
 * CH340/CH341 baud-rate register maths (pure, so it can be unit-tested off-device). Same algorithm as the
 * widely-used usb-serial-for-android Ch34xSerialDriver: factor = 1532620800 / baud, scaled down by the prescaler
 * (divisor 0..3) until it fits 16 bits, then stored as 0x10000 - factor. Returns the two register bytes the
 * CH34x wants for reg 0x1312 (prescaler/factor high) and 0x0f2c (factor low).
 */
object Ch34xBaud {
    private const val FACTOR = 1_532_620_800L
    private const val DIVMAX = 3

    data class Regs(val reg1312: Int, val reg0f2c: Int)

    fun regsFor(baud: Int): Regs {
        require(baud > 0)
        var factor: Long
        var divisor: Int
        when (baud) {
            921600 -> { divisor = 7; factor = 0xf300 }
            307200 -> { divisor = 7; factor = 0xd900 }
            else -> {
                factor = FACTOR / baud
                divisor = DIVMAX
                while (factor > 0xfff0 && divisor > 0) { factor = factor shr 3; divisor-- }
                require(factor <= 0xfff0) { "Unsupported baud rate: $baud" }
                factor = 0x10000 - factor
            }
        }
        divisor = divisor or 0x0080   // else the ch341a waits until its buffer is full before sending (short replies never arrive)
        val reg1312 = ((factor.toInt() and 0xff00) or divisor)
        val reg0f2c = (factor.toInt() and 0xff)
        return Regs(reg1312, reg0f2c)
    }
}
