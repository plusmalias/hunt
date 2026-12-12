package com.hunt.core.flipper

/**
 * Decodes a Flipper screen frame (128×64, 1bpp, vertical byte packing) into a pixel on/off grid. Pure and
 * android-free so it unit-tests on the JVM; the app maps the booleans to ARGB + a Bitmap.
 *
 * Packing: each byte covers 8 vertical pixels. `byteIndex = (y/8)*128 + x`, `bit = y%8`, bit set = ON
 * (black on the Flipper LCD). Four orientations, as the firmware reports them.
 *
 * Adapted from the ARF Android companion's ScreenDecoder (D4C1-Labs, GPL-3.0; Hunt is GPL-3.0).
 */
object FlipperScreenDecode {
    const val WIDTH = 128
    const val HEIGHT = 64
    const val DATA_SIZE = WIDTH * HEIGHT / 8   // 1024

    /** Returns a WIDTH*HEIGHT grid (row-major), true = pixel ON, or null if the frame is too small. */
    fun decode(data: ByteArray, orientation: Int): BooleanArray? {
        if (data.size < DATA_SIZE) return null
        val out = BooleanArray(WIDTH * HEIGHT)
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
            val (sx, sy) = source(x, y, orientation)
            if (sx < 0 || sx >= WIDTH || sy < 0 || sy >= HEIGHT) continue
            val byteIndex = (sy / 8) * WIDTH + sx
            if (byteIndex >= data.size) continue
            out[y * WIDTH + x] = (data[byteIndex].toInt() ushr (sy % 8)) and 1 == 1
        }
        return out
    }

    private fun source(x: Int, y: Int, orientation: Int): Pair<Int, Int> = when (orientation) {
        1 -> (WIDTH - 1 - x) to (HEIGHT - 1 - y)          // horizontal flip
        2 -> (HEIGHT - 1 - y) to x                        // vertical
        3 -> y to (WIDTH - 1 - x)                         // vertical flip
        else -> x to y                                    // horizontal (default)
    }
}
