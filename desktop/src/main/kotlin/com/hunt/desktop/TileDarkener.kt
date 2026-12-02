package com.hunt.desktop

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/**
 * Converts bright OpenStreetMap PNG tiles into Hunt's tactical dark palette ONCE on disk cache.
 *
 * Eliminates expensive per-frame `ctx.filter` software pixel shaders inside WKWebView/Canvas2D so
 * map panning and zooming stay locked at 60 FPS even with 20+ tiles on screen.
 */
object TileDarkener {

    /**
     * Transforms an OSM PNG into a cool dark navy/slate tactical map tile:
     * inverts luminance, applies a 180° hue rotation (so water stays deep ocean blue and parks stay muted teal-green
     * instead of turning orange/magenta), and tunes contrast for crisp road legibility behind glowing pins.
     */
    fun darkenPng(pngBytes: ByteArray): ByteArray? = runCatching {
        val src = ImageIO.read(ByteArrayInputStream(pngBytes)) ?: return null
        val w = src.width
        val h = src.height
        val dst = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val pixels = IntArray(w * h)
        src.getRGB(0, 0, w, h, pixels, 0, w)

        for (i in pixels.indices) {
            val argb = pixels[i]
            val a = argb ushr 24
            // Invert + 180 deg hue-preserving dark shift (equivalent to invert(92%) hue-rotate(180deg) dark slate tint)
            val r0 = 255 - ((argb ushr 16) and 0xFF)
            val g0 = 255 - ((argb ushr 8) and 0xFF)
            val b0 = 255 - (argb and 0xFF)
            // Hue rotate 180° in linear RGB: preserve luma L, flip chroma (c -> 2*L - c)
            val lum = 0.299 * r0 + 0.587 * g0 + 0.114 * b0
            // Soften saturation (0.68) and lift deep darks into Hunt's #070D15 slate-blue floor
            val r1 = (lum + (lum - r0) * 0.65) * 0.80 + 6.0
            val g1 = (lum + (lum - g0) * 0.65) * 0.85 + 11.0
            val b1 = (lum + (lum - b0) * 0.65) * 0.94 + 17.0
            val r = r1.roundToInt().coerceIn(0, 255)
            val g = g1.roundToInt().coerceIn(0, 255)
            val b = b1.roundToInt().coerceIn(0, 255)
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }

        dst.setRGB(0, 0, w, h, pixels, 0, w)
        val out = ByteArrayOutputStream(pngBytes.size)
        ImageIO.write(dst, "png", out)
        out.toByteArray()
    }.getOrNull()
}
