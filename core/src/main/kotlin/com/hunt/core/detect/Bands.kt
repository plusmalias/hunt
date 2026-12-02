package com.hunt.core.detect

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Python-style round (half to even), so keys and labels match Sentinel exactly. */
fun pyRound(x: Double): Long = Math.rint(x).toLong()
fun pyRound(x: Double, digits: Int): Double {
    val m = Math.pow(10.0, digits.toDouble())
    return Math.rint(x * m) / m
}

/** Frequency plans (Australia). Receive only. Port of sentinel/bands.py. */
object Bands {
    val droneRangesMHz = listOf(900 to 940, 2400 to 2500, 5640 to 5940)
    val cellRangesMHz = listOf(758 to 803, 870 to 890, 935 to 960, 1805 to 1880, 2110 to 2170, 2620 to 2690)

    /** Drone sub-bands in sweep order (900 MHz stops at 932 MHz so AU B8 LTE downlink at 935 MHz never pollutes it). */
    val subbands = listOf(Triple("900", 900e6, 932e6), Triple("2g4", 2400e6, 2500e6), Triple("5g8", 5640e6, 5940e6))

    val wifiCentresMHz: DoubleArray = run {
        val s = sortedSetOf(2412, 2437, 2462, 2472, 2422, 2452)
        for (c in 5180 until 5325 step 20) s.add(c)
        for (c in 5500 until 5725 step 20) s.add(c)
        for (c in 5745 until 5890 step 20) s.add(c)
        listOf(5190, 5230, 5270, 5310, 5510, 5550, 5590, 5630, 5670, 5710, 5755, 5795, 5835, 5875,
            5210, 5290, 5530, 5610, 5690, 5775, 5855, 5250, 5570, 5815).forEach { s.add(it) }
        s.map { it.toDouble() }.toDoubleArray()
    }

    val wifiByWidth: List<Pair<Double, DoubleArray>> = listOf(
        20.0 to (listOf(2412, 2422, 2437, 2462, 2472) + (5180 until 5325 step 20) + (5500 until 5725 step 20) + (5745 until 5890 step 20))
            .map { it.toDouble() }.toDoubleArray(),
        40.0 to doubleArrayOf(2422.0, 2452.0, 5190.0, 5230.0, 5270.0, 5310.0, 5510.0, 5550.0, 5590.0, 5630.0, 5670.0, 5710.0, 5755.0, 5795.0, 5835.0, 5875.0),
        80.0 to doubleArrayOf(5210.0, 5290.0, 5530.0, 5610.0, 5690.0, 5775.0, 5855.0),
        160.0 to doubleArrayOf(5250.0, 5570.0, 5815.0),
    )

    /** Analog FPV video channels (MHz): bands A, B, E, F (FatShark), R (RaceBand). */
    val fpvChannelsMHz: DoubleArray = sortedSetOf(
        5865, 5845, 5825, 5805, 5785, 5765, 5745, 5725,
        5733, 5752, 5771, 5790, 5809, 5828, 5847, 5866,
        5705, 5685, 5665, 5645, 5885, 5905, 5925, 5945,
        5740, 5760, 5780, 5800, 5820, 5840, 5860, 5880,
        5658, 5695, 5732, 5769, 5806, 5843, 5880, 5917,
    ).map { it.toDouble() }.toDoubleArray()

    val fpvNamedChannels: List<Pair<String, Double>> = listOf(
        "R1" to 5658.0, "R2" to 5695.0, "R3" to 5732.0, "R4" to 5769.0, "R5" to 5806.0, "R6" to 5843.0, "R7" to 5880.0, "R8" to 5917.0,
        "F1" to 5740.0, "F2" to 5760.0, "F3" to 5780.0, "F4" to 5800.0, "F5" to 5820.0, "F6" to 5840.0, "F7" to 5860.0, "F8" to 5880.0,
        "A1" to 5865.0, "A2" to 5845.0, "A3" to 5825.0, "A4" to 5805.0, "A5" to 5785.0, "A6" to 5765.0, "A7" to 5745.0, "A8" to 5725.0,
        "E1" to 5705.0, "E2" to 5685.0, "E3" to 5665.0, "E4" to 5645.0, "E5" to 5885.0, "E6" to 5905.0, "E7" to 5925.0, "E8" to 5945.0,
    )

    /** FPV channel label(s); channels sharing a frequency (5880 = R7 and F8) are all returned, "/"-joined. */
    fun fpvChannelName(mhz: Double, tol: Double = 2.5): String? {
        val errs = fpvNamedChannels.map { abs(mhz - it.second) to it.first }
        val best = errs.minOf { it.first }
        if (best > tol) return null
        val names = mutableListOf<String>()
        for ((e, name) in errs) if (e <= tol && e <= best + 0.5 && name !in names) names.add(name)
        return names.joinToString("/")
    }

    fun djiBwMode(widthMHz: Double): Int = if (widthMHz >= 28.0) 40 else if (widthMHz >= 15.0) 20 else 10

    /** Where drone video downlinks transmit in Australia: DJI 2.4 GHz ISM and 5725–5850 MHz. */
    val droneVideoBandsMHz = listOf(2400.0 to 2483.5, 5725.0 to 5850.0)

    fun inDroneVideoBand(centreMHz: Double, widthMHz: Double): Boolean {
        val lo = centreMHz - widthMHz / 2
        val hi = centreMHz + widthMHz / 2
        return droneVideoBandsMHz.any { lo >= it.first - 2.0 && hi <= it.second + 2.0 }
    }

    fun near(mhz: Double, table: DoubleArray, tol: Double): Boolean = table.any { abs(mhz - it) <= tol }

    /** True if a block of this width sits where a Wi-Fi channel of (about) that width would. */
    fun onWifiChannel(centreMHz: Double, widthMHz: Double, tol: Double = 3.0): Boolean {
        for ((w, centres) in wifiByWidth) {
            if (abs(widthMHz - w) <= max(4.0, w * 0.2) && near(centreMHz, centres, tol)) return true
        }
        if (centreMHz in 2400.0..2484.0 && widthMHz in 8.0..28.0 &&
            near(centreMHz, doubleArrayOf(2412.0, 2422.0, 2437.0, 2462.0, 2472.0), 5.5)) return true
        return false
    }

    /** Primary channel number -> centre MHz (2.4 GHz ch 1-14, 5 GHz ch 32-177, 6 GHz with band "6"). */
    fun wifiChannelCentreMHz(channel: Int, band: String? = null): Double? {
        if (band in setOf("6", "6GHz", "6 GHz") && channel in 1..233) return 5950.0 + 5.0 * channel
        if (channel in 1..13) return 2407.0 + 5.0 * channel
        if (channel == 14) return 2484.0
        if (channel in 32..177) return 5000.0 + 5.0 * channel
        return null
    }

    /** Centre of the 40/80/160 MHz channel containing a 5 GHz primary channel (2.4 GHz unchanged). */
    fun wifiBondedCentreMHz(primaryMHz: Double, widthMHz: Double): Double {
        if (primaryMHz < 5000 || widthMHz <= 20) return primaryMHz
        val centres = wifiByWidth.firstOrNull { it.first == widthMHz }?.second ?: return primaryMHz
        return centres.firstOrNull { abs(primaryMHz - it) < widthMHz / 2 } ?: primaryMHz
    }

    private val cellBandNames = listOf(
        (758 to 803) to "B28 700", (870 to 890) to "B5 850", (935 to 960) to "B8 900",
        (1805 to 1880) to "B3 1800", (2110 to 2170) to "B1 2100", (2620 to 2690) to "B7 2600",
    )

    fun cellBandName(hz: Double): String {
        val mhz = hz / 1e6
        for ((r, name) in cellBandNames) if (r.first <= mhz && mhz < r.second) return name
        return String.format("%.0f MHz", mhz)
    }

    fun gsmArfcn(hz: Double): String? {
        if (hz in 935.0e6..960.0e6) {
            val mhz = hz / 1e6
            if (mhz >= 935.2) {
                val n = pyRound((mhz - 935.0) / 0.2)
                if (n in 1..124) return "ARFCN $n"
            } else if (abs(mhz - 935.0) < 0.1) {
                return "E-GSM ARFCN 0"
            } else {
                val n = pyRound((mhz - 925.0) / 0.2) + 975
                if (n in 975..1023) return "E-GSM ARFCN $n"
            }
        }
        if (hz in 1805.0e6..1880.0e6) {
            val n = pyRound((hz / 1e6 - 1805.2) / 0.2) + 512
            if (n in 512..885) return "DCS ARFCN $n"
        }
        return null
    }

    fun lteEarfcn(hz: Double): String? {
        val mhz = hz / 1e6
        return when {
            mhz in 758.0..803.0 -> "EARFCN ${9210 + pyRound((mhz - 758.0) * 10.0)}"
            mhz in 870.0..890.0 -> "EARFCN ${2400 + pyRound((mhz - 869.0) * 10.0)}"
            mhz in 935.0..960.0 -> "EARFCN ${3450 + pyRound((mhz - 925.0) * 10.0)}"
            mhz in 1805.0..1880.0 -> "EARFCN ${1200 + pyRound((mhz - 1805.0) * 10.0)}"
            mhz in 2110.0..2170.0 -> "EARFCN ${pyRound((mhz - 2110.0) * 10.0)}"
            mhz in 2620.0..2690.0 -> "EARFCN ${2750 + pyRound((mhz - 2620.0) * 10.0)}"
            else -> null
        }
    }

    val bleAdvCentresMHz = doubleArrayOf(2402.0, 2426.0, 2480.0)

    val cta2063Manufacturers = mapOf(
        "1581F" to "DJI", "1807C" to "DJI Enterprise", "1588E" to "Parrot",
        "1668B" to "Skydio", "1748C" to "Autel", "1790F" to "Wing",
    )

    val droneWifiOuis = mapOf(
        "60:60:1F" to "DJI", "34:D2:62" to "DJI", "48:1C:B9" to "DJI", "E4:7A:2C" to "DJI",
        "D8:7A:3B" to "DJI", "04:A8:5A" to "DJI", "58:B8:58" to "DJI",
        "90:3A:E6" to "Parrot", "A0:14:3D" to "Parrot", "00:12:1C" to "Parrot", "00:26:7E" to "Parrot",
        "38:1D:14" to "Skydio", "B4:6D:83" to "Skydio", "78:8C:B5" to "Autel", "1C:69:7A" to "Autel",
    )

    fun clamp(x: Double, lo: Double, hi: Double) = min(hi, max(lo, x))
}
