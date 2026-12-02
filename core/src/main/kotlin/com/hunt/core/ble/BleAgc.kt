package com.hunt.core.ble

import kotlin.math.abs

/**
 * Automatic Gain Control (AGC) for HackRF Long-Range Bluetooth reception.
 *
 * Narrowband 2.4 GHz BLE reception benefits strongly from enabling the HackRF's +14 dB RF amp
 * and higher LNA/VGA (dropping front-end noise figure by ~6-7 dB -> ~2x open-air range), while
 * backing down automatically whenever nearby Wi-Fi/cellular transmitters drive the 8-bit ADC
 * toward clipping (|I| or |Q| >= 120).
 */
class BleAgc(
    val targetLna: Int = 40,
    val targetVga: Int = 36,
    val targetAmp: Boolean = true,
) {
    data class Gains(val lna: Int, val vga: Int, val amp: Boolean) {
        fun label(): String = "${if (amp) "AMP ON · " else "AMP OFF · "}LNA $lna · VGA $vga"
    }

    var lna: Int = targetLna; private set
    var vga: Int = targetVga; private set
    var amp: Boolean = targetAmp; private set
    var lastClipPct: Double = 0.0; private set

    private var lastChangeMs = -10_000L
    private var quietStreak = 0

    fun current(): Gains = Gains(lna, vga, amp)

    fun reset() {
        lna = targetLna
        vga = targetVga
        amp = targetAmp
        lastClipPct = 0.0
        lastChangeMs = -10_000L
        quietStreak = 0
    }

    /**
     * Inspects a strided sample of [iq] bytes and returns updated [Gains] only when a step change
     * is needed (returns `null` when current gain is optimal or within cooldown).
     */
    fun observe(iq: ByteArray, len: Int, nowMs: Long): Gains? {
        if (len < 1024) return null
        val stride = 16
        var samples = 0
        var clipped = 0
        var sumAbs = 0L
        var k = 0
        while (k < len) {
            val v = abs(iq[k].toInt())
            if (v >= 120) clipped++
            sumAbs += v
            samples++
            k += stride
        }
        if (samples == 0) return null
        val clipFrac = clipped.toDouble() / samples
        val meanAbs = sumAbs.toDouble() / samples
        lastClipPct = clipFrac * 100.0

        // Severe saturation (>= 8% clipped): turn off +14 dB RF amp immediately, else drop LNA/VGA.
        if (clipFrac >= 0.08 && nowMs - lastChangeMs >= 350L) {
            quietStreak = 0
            val changed = when {
                amp -> { amp = false; true }
                lna > 16 -> { lna = maxOf(16, lna - 8); true }
                vga > 12 -> { vga = maxOf(12, vga - 6); true }
                else -> false
            }
            if (changed) {
                lastChangeMs = nowMs
                return current()
            }
            return null
        }

        // Mild clipping (>= 1.5%): step VGA down first to preserve front-end noise figure, then LNA, then AMP.
        if (clipFrac >= 0.015 && nowMs - lastChangeMs >= 450L) {
            quietStreak = 0
            val changed = when {
                vga > 16 -> { vga = maxOf(16, vga - 6); true }
                lna > 16 -> { lna = maxOf(16, lna - 8); true }
                amp -> { amp = false; true }
                else -> false
            }
            if (changed) {
                lastChangeMs = nowMs
                return current()
            }
            return null
        }

        // Clean quiet band: gently recover gain after 4 consecutive quiet windows.
        if (clipFrac < 0.0005 && meanAbs < 24.0) {
            quietStreak++
            if (quietStreak >= 4 && nowMs - lastChangeMs >= 1_500L) {
                val changed = when {
                    vga < targetVga -> { vga = minOf(targetVga, vga + 4); true }
                    lna < targetLna -> { lna = minOf(targetLna, lna + 8); true }
                    !amp && targetAmp && meanAbs < 12.0 -> { amp = true; true }
                    else -> false
                }
                if (changed) {
                    quietStreak = 0
                    lastChangeMs = nowMs
                    return current()
                }
            }
        } else {
            quietStreak = 0
        }
        return null
    }
}
