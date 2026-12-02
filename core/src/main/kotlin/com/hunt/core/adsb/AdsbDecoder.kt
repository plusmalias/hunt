package com.hunt.core.adsb

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/** ADS-B emitter category (from TC 1–4 + CA subfield). */
enum class EmitterCategory(val label: String) {
    UNKNOWN("Aircraft"),
    LIGHT("Light aircraft"),
    SMALL("Small aircraft"),
    LARGE("Large airliner"),
    HIGH_VORTEX("High-vortex jet"),
    HEAVY("Heavy airliner"),
    HIGH_PERF("High-performance / fighter"),
    ROTORCRAFT("Helicopter / rotorcraft"),
    GLIDER("Glider / sailplane"),
    LIGHTER_THAN_AIR("Balloon / airship"),
    UAV("Unmanned aerial vehicle"),
    SURFACE_EMERGENCY("Airport emergency vehicle"),
    SURFACE_SERVICE("Airport service vehicle"),
}

/** ADS-B TC 28 emergency / priority status. */
enum class EmergencyStatus(val label: String, val squawkHint: String = "") {
    NONE(""),
    GENERAL("General emergency", "7700"),
    LIFEGUARD("Lifeguard / medical", ""),
    MIN_FUEL("Minimum fuel", ""),
    NO_COMM("No communications", "7600"),
    UNLAWFUL("Unlawful interference", "7500"),
    DOWNED("Downed aircraft", ""),
}

/** Decoded ADS-B Mode S Extended Squitter message (DF17 / DF18). */
sealed class AdsbMessage {
    abstract val icao: String
    abstract val df: Int
    abstract val typeCode: Int
    abstract val levelDbfs: Double

    data class Identification(
        override val icao: String,
        override val df: Int,
        override val typeCode: Int,
        override val levelDbfs: Double,
        val callsign: String,
        val category: EmitterCategory,
    ) : AdsbMessage()

    data class AirbornePosition(
        override val icao: String,
        override val df: Int,
        override val typeCode: Int,
        override val levelDbfs: Double,
        val altitudeFt: Int?,
        val gnssAltitude: Boolean,
        val cprOdd: Boolean,
        val cprLat: Int,
        val cprLon: Int,
    ) : AdsbMessage()

    data class SurfacePosition(
        override val icao: String,
        override val df: Int,
        override val typeCode: Int,
        override val levelDbfs: Double,
        val speedKt: Int?,
        val trackDeg: Double?,
        val cprOdd: Boolean,
        val cprLat: Int,
        val cprLon: Int,
    ) : AdsbMessage()

    data class AirborneVelocity(
        override val icao: String,
        override val df: Int,
        override val typeCode: Int,
        override val levelDbfs: Double,
        val speedKt: Int?,
        val headingDeg: Double?,
        val verticalRateFpm: Int?,
        val isGroundSpeed: Boolean,
    ) : AdsbMessage()

    data class AircraftStatus(
        override val icao: String,
        override val df: Int,
        override val typeCode: Int,
        override val levelDbfs: Double,
        val emergency: EmergencyStatus,
        val squawk: String?,
    ) : AdsbMessage()

    data class Other(
        override val icao: String,
        override val df: Int,
        override val typeCode: Int,
        override val levelDbfs: Double,
    ) : AdsbMessage()
}

/**
 * ICAO Annex 10 / RTCA DO-260B 1090 MHz ADS-B Extended Squitter (DF17 / DF18) frame decoder:
 * 24-bit Mode S CRC, single-bit syndrome table, Identification, Airborne/Surface CPR Position (Global + Local),
 * Airborne Velocity, Emergency Status & ICAO 24-bit country/military block identification.
 */
object AdsbDecoder {
    private const val GENERATOR = 0xFFF409
    private const val CALLSIGN_CHARSET = "#ABCDEFGHIJKLMNOPQRSTUVWXYZ##### ###############0123456789######"

    /** Precomputed byte-level CRC-24 lookup table for polynomial 0x1FFF409. */
    private val crcTable = IntArray(256) { i ->
        var c = i shl 16
        repeat(8) {
            c = if ((c and 0x800000) != 0) ((c shl 1) xor GENERATOR) and 0xFFFFFF else (c shl 1) and 0xFFFFFF
        }
        c
    }

    /** Single-bit error syndrome -> bit index (0..111) for 112-bit DF17/DF18 frames. */
    private val singleBitSyndromes: Map<Int, Int> = run {
        val m = HashMap<Int, Int>(128)
        val tmp = ByteArray(14)
        for (bit in 0 until 112) {
            tmp.fill(0)
            tmp[bit ushr 3] = (1 shl (7 - (bit and 7))).toByte()
            m[crc24Remainder(tmp, 14)] = bit
        }
        m
    }

    /** Computes the 24-bit Mode S CRC remainder of a frame (0 = valid CRC). */
    fun crc24Remainder(msg: ByteArray, lenBytes: Int = 14): Int {
        if (msg.size < lenBytes || lenBytes < 4) return -1
        var c = 0
        for (i in 0 until lenBytes - 3) {
            c = ((c shl 8) xor crcTable[((c ushr 16) xor (msg[i].toInt() and 0xFF)) and 0xFF]) and 0xFFFFFF
        }
        val parity = ((msg[lenBytes - 3].toInt() and 0xFF) shl 16) or
            ((msg[lenBytes - 2].toInt() and 0xFF) shl 8) or
            (msg[lenBytes - 1].toInt() and 0xFF)
        return c xor parity
    }

    /** Computes and writes the 24-bit Mode S CRC into bytes 11..13 of a 14-byte DF17/DF18 frame. */
    fun writeCrc24(msg: ByteArray) {
        var c = 0
        for (i in 0 until 11) {
            c = ((c shl 8) xor crcTable[((c ushr 16) xor (msg[i].toInt() and 0xFF)) and 0xFF]) and 0xFFFFFF
        }
        msg[11] = ((c ushr 16) and 0xFF).toByte()
        msg[12] = ((c ushr 8) and 0xFF).toByte()
        msg[13] = (c and 0xFF).toByte()
    }

    /** Returns the single flipped bit index (0..111) matching [syndrome], or -1 if none. */
    fun singleBitErrorIndex(syndrome: Int): Int = singleBitSyndromes[syndrome] ?: -1

    /** Extracts the 24-bit uppercase ICAO hex address from bytes 1..3 of a DF17/DF18 frame. */
    fun icaoHex(msg: ByteArray): String =
        "%02X%02X%02X".format(msg[1].toInt() and 0xFF, msg[2].toInt() and 0xFF, msg[3].toInt() and 0xFF)

    /** Decodes a 14-byte hex string (test/logging convenience). */
    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Odd hex length" }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /**
     * Decodes a CRC-verified 14-byte DF17 or DF18 ADS-B Extended Squitter frame.
     * Returns null if CRC fails or DF is not an ADS-B Extended Squitter.
     */
    fun decodeFrame(msg: ByteArray, levelDbfs: Double = -30.0, checkCrc: Boolean = true): AdsbMessage? {
        if (msg.size < 14) return null
        val df = (msg[0].toInt() and 0xFF) ushr 3
        if (df != 17 && df != 18) return null
        if (df == 18) {
            val cf = msg[0].toInt() and 0x07
            // Only CF 0, 1 (ADS-B ES/NT) and CF 6 (ADS-R rebroadcast) carry real aircraft ICAO addresses.
            if (cf != 0 && cf != 1 && cf != 6) return null
        }
        if (checkCrc && crc24Remainder(msg, 14) != 0) return null

        val icao = icaoHex(msg)
        val me0 = msg[4].toInt() and 0xFF
        val tc = me0 ushr 3

        return when (tc) {
            in 1..4 -> decodeIdentification(icao, df, tc, msg, levelDbfs)
            in 5..8 -> decodeSurfacePosition(icao, df, tc, msg, levelDbfs)
            in 9..18 -> decodeAirbornePosition(icao, df, tc, msg, gnss = false, levelDbfs = levelDbfs)
            19 -> decodeAirborneVelocity(icao, df, tc, msg, levelDbfs)
            in 20..22 -> decodeAirbornePosition(icao, df, tc, msg, gnss = true, levelDbfs = levelDbfs)
            28 -> decodeStatus(icao, df, tc, msg, levelDbfs)
            else -> AdsbMessage.Other(icao, df, tc, levelDbfs)
        }
    }

    private fun decodeIdentification(icao: String, df: Int, tc: Int, msg: ByteArray, levelDbfs: Double): AdsbMessage.Identification {
        val ca = msg[4].toInt() and 0x07
        val cat = when (tc) {
            4 -> when (ca) {
                1 -> EmitterCategory.LIGHT
                2 -> EmitterCategory.SMALL
                3 -> EmitterCategory.LARGE
                4 -> EmitterCategory.HIGH_VORTEX
                5 -> EmitterCategory.HEAVY
                6 -> EmitterCategory.HIGH_PERF
                7 -> EmitterCategory.ROTORCRAFT
                else -> EmitterCategory.UNKNOWN
            }
            3 -> when (ca) {
                1 -> EmitterCategory.GLIDER
                2 -> EmitterCategory.LIGHTER_THAN_AIR
                6 -> EmitterCategory.UAV
                else -> EmitterCategory.UNKNOWN
            }
            2 -> when (ca) {
                1 -> EmitterCategory.SURFACE_EMERGENCY
                3 -> EmitterCategory.SURFACE_SERVICE
                else -> EmitterCategory.UNKNOWN
            }
            else -> EmitterCategory.UNKNOWN
        }
        val b5 = msg[5].toInt() and 0xFF
        val b6 = msg[6].toInt() and 0xFF
        val b7 = msg[7].toInt() and 0xFF
        val b8 = msg[8].toInt() and 0xFF
        val b9 = msg[9].toInt() and 0xFF
        val b10 = msg[10].toInt() and 0xFF
        val chars = intArrayOf(
            b5 ushr 2,
            ((b5 and 0x03) shl 4) or (b6 ushr 4),
            ((b6 and 0x0F) shl 2) or (b7 ushr 6),
            b7 and 0x3F,
            b8 ushr 2,
            ((b8 and 0x03) shl 4) or (b9 ushr 4),
            ((b9 and 0x0F) shl 2) or (b10 ushr 6),
            b10 and 0x3F,
        )
        val sb = StringBuilder(8)
        for (c in chars) {
            val ch = CALLSIGN_CHARSET[c and 0x3F]
            if (ch != '#') sb.append(ch)
        }
        val callsign = sb.toString().trim()
        return AdsbMessage.Identification(icao, df, tc, levelDbfs, callsign, cat)
    }

    private fun decodeAirbornePosition(
        icao: String,
        df: Int,
        tc: Int,
        msg: ByteArray,
        gnss: Boolean,
        levelDbfs: Double,
    ): AdsbMessage.AirbornePosition {
        val altCode = ((msg[5].toInt() and 0xFF) shl 4) or ((msg[6].toInt() and 0xF0) ushr 4)
        val altFt = if (altCode == 0) null else if (gnss) {
            // TC 20–22 GNSS altitude is direct metres above ellipsoid (12-bit unsigned) -> feet
            (altCode * 3.28084).roundToInt()
        } else {
            decodeBaroAltitude(altCode)
        }
        val b6 = msg[6].toInt() and 0xFF
        val b7 = msg[7].toInt() and 0xFF
        val b8 = msg[8].toInt() and 0xFF
        val b9 = msg[9].toInt() and 0xFF
        val b10 = msg[10].toInt() and 0xFF
        val cprOdd = ((b6 ushr 2) and 1) == 1
        val cprLat = ((b6 and 0x03) shl 15) or (b7 shl 7) or (b8 ushr 1)
        val cprLon = ((b8 and 0x01) shl 16) or (b9 shl 8) or b10
        return AdsbMessage.AirbornePosition(icao, df, tc, levelDbfs, altFt, gnss, cprOdd, cprLat, cprLon)
    }

    /** Decodes 12-bit Mode S barometric altitude (Q-bit=1: 25 ft increments; Q-bit=0: Gillham 100 ft). */
    internal fun decodeBaroAltitude(altCode: Int): Int? {
        if (altCode == 0) return null
        val qBit = (altCode ushr 4) and 1
        return if (qBit == 1) {
            val n = ((altCode and 0xFE0) ushr 1) or (altCode and 0x00F)
            n * 25 - 1000
        } else {
            // Gillham Gray code (100 ft increments above 50,175 ft or older Mode C transponders)
            val c1 = (altCode ushr 11) and 1
            val a1 = (altCode ushr 10) and 1
            val c2 = (altCode ushr 9) and 1
            val a2 = (altCode ushr 8) and 1
            val c4 = (altCode ushr 7) and 1
            val a4 = (altCode ushr 6) and 1
            val b1 = (altCode ushr 5) and 1
            val b2 = (altCode ushr 3) and 1
            val d2 = (altCode ushr 2) and 1
            val b4 = (altCode ushr 1) and 1
            val d4 = altCode and 1
            val fiveHundredGray = (d2 shl 7) or (d4 shl 6) or (a1 shl 5) or (a2 shl 4) or (a4 shl 3) or (b1 shl 2) or (b2 shl 1) or b4
            var fiveHundred = grayToBinary(fiveHundredGray)
            val oneHundredGray = (c1 shl 2) or (c2 shl 1) or c4
            var oneHundred = grayToBinary(oneHundredGray)
            if (oneHundred == 0 || oneHundred == 5 || oneHundred == 6) return null
            if (oneHundred == 7) oneHundred = 5
            if ((fiveHundred and 1) != 0) oneHundred = 6 - oneHundred
            fiveHundred * 500 + oneHundred * 100 - 1300
        }
    }

    private fun grayToBinary(g: Int): Int {
        var x = g
        x = x xor (x ushr 8)
        x = x xor (x ushr 4)
        x = x xor (x ushr 2)
        x = x xor (x ushr 1)
        return x
    }

    private fun decodeSurfacePosition(icao: String, df: Int, tc: Int, msg: ByteArray, levelDbfs: Double): AdsbMessage.SurfacePosition {
        val b4 = msg[4].toInt() and 0xFF
        val b5 = msg[5].toInt() and 0xFF
        val b6 = msg[6].toInt() and 0xFF
        val b7 = msg[7].toInt() and 0xFF
        val b8 = msg[8].toInt() and 0xFF
        val b9 = msg[9].toInt() and 0xFF
        val b10 = msg[10].toInt() and 0xFF
        val mov = ((b4 and 0x07) shl 4) or (b5 ushr 4)
        val speedKt: Int? = when (mov) {
            0 -> null
            1 -> 0
            in 2..8 -> ((mov - 2) * 0.125 + 0.125).roundToInt()
            in 9..12 -> ((mov - 9) * 0.25 + 1.0).roundToInt()
            in 13..38 -> ((mov - 13) * 0.5 + 2.0).roundToInt()
            in 39..93 -> (mov - 39) + 15
            in 94..108 -> (mov - 94) * 2 + 70
            in 109..123 -> (mov - 109) * 5 + 100
            124 -> 175
            else -> null
        }
        val trackStatus = (b5 ushr 3) and 1
        val trackRaw = ((b5 and 0x07) shl 4) or (b6 ushr 4)
        val trackDeg = if (trackStatus == 1) trackRaw * (360.0 / 128.0) else null
        val cprOdd = ((b6 ushr 2) and 1) == 1
        val cprLat = ((b6 and 0x03) shl 15) or (b7 shl 7) or (b8 ushr 1)
        val cprLon = ((b8 and 0x01) shl 16) or (b9 shl 8) or b10
        return AdsbMessage.SurfacePosition(icao, df, tc, levelDbfs, speedKt, trackDeg, cprOdd, cprLat, cprLon)
    }

    private fun decodeAirborneVelocity(icao: String, df: Int, tc: Int, msg: ByteArray, levelDbfs: Double): AdsbMessage.AirborneVelocity {
        val subtype = msg[4].toInt() and 0x07
        val b5 = msg[5].toInt() and 0xFF
        val b6 = msg[6].toInt() and 0xFF
        val b7 = msg[7].toInt() and 0xFF
        val b8 = msg[8].toInt() and 0xFF
        val b9 = msg[9].toInt() and 0xFF

        var speedKt: Int? = null
        var headingDeg: Double? = null
        val isGround = subtype == 1 || subtype == 2

        if (isGround) {
            val ewDir = (b5 ushr 2) and 1
            val ewRaw = ((b5 and 0x03) shl 8) or b6
            val nsDir = (b7 ushr 7) and 1
            val nsRaw = ((b7 and 0x7F) shl 3) or (b8 ushr 5)
            if (ewRaw > 0 && nsRaw > 0) {
                val scale = if (subtype == 2) 4 else 1
                val vEw = (ewRaw - 1) * scale * (if (ewDir == 1) -1 else 1)
                val vNs = (nsRaw - 1) * scale * (if (nsDir == 1) -1 else 1)
                speedKt = hypot(vEw.toDouble(), vNs.toDouble()).roundToInt()
                var hdg = Math.toDegrees(atan2(vEw.toDouble(), vNs.toDouble()))
                if (hdg < 0.0) hdg += 360.0
                headingDeg = hdg
            }
        } else if (subtype == 3 || subtype == 4) {
            val hdgStatus = (b5 ushr 2) and 1
            val hdgRaw = ((b5 and 0x03) shl 8) or b6
            if (hdgStatus == 1) headingDeg = hdgRaw * (360.0 / 1024.0)
            val asRaw = ((b7 and 0x7F) shl 3) or (b8 ushr 5)
            if (asRaw > 0) speedKt = (asRaw - 1) * (if (subtype == 4) 4 else 1)
        }

        val vrSign = (b8 ushr 3) and 1
        val vrRaw = ((b8 and 0x07) shl 6) or (b9 ushr 2)
        val verticalRateFpm = if (vrRaw > 0) (vrRaw - 1) * 64 * (if (vrSign == 1) -1 else 1) else null

        return AdsbMessage.AirborneVelocity(icao, df, tc, levelDbfs, speedKt, headingDeg, verticalRateFpm, isGround)
    }

    private fun decodeStatus(icao: String, df: Int, tc: Int, msg: ByteArray, levelDbfs: Double): AdsbMessage.AircraftStatus {
        val subtype = msg[4].toInt() and 0x07
        if (subtype != 1) return AdsbMessage.AircraftStatus(icao, df, tc, levelDbfs, EmergencyStatus.NONE, null)
        val b5 = msg[5].toInt() and 0xFF
        val b6 = msg[6].toInt() and 0xFF
        val emCode = b5 ushr 5
        val em = when (emCode) {
            1 -> EmergencyStatus.GENERAL
            2 -> EmergencyStatus.LIFEGUARD
            3 -> EmergencyStatus.MIN_FUEL
            4 -> EmergencyStatus.NO_COMM
            5 -> EmergencyStatus.UNLAWFUL
            6 -> EmergencyStatus.DOWNED
            else -> EmergencyStatus.NONE
        }
        // Mode A squawk (13 bits across b5[4:0] + b6[7:0], Gillham bit-interleaved C1 A1 C2 A2 C4 A4 0 B1 D1 B2 D2 B4 D4)
        val id13 = ((b5 and 0x1F) shl 8) or b6
        val squawk = if (id13 == 0) null else decodeSquawk13(id13)
        return AdsbMessage.AircraftStatus(icao, df, tc, levelDbfs, em, squawk)
    }

    private fun decodeSquawk13(id13: Int): String {
        val c1 = (id13 ushr 12) and 1
        val a1 = (id13 ushr 11) and 1
        val c2 = (id13 ushr 10) and 1
        val a2 = (id13 ushr 9) and 1
        val c4 = (id13 ushr 8) and 1
        val a4 = (id13 ushr 7) and 1
        val b1 = (id13 ushr 5) and 1
        val d1 = (id13 ushr 4) and 1
        val b2 = (id13 ushr 3) and 1
        val d2 = (id13 ushr 2) and 1
        val b4 = (id13 ushr 1) and 1
        val d4 = id13 and 1
        val a = (a4 shl 2) or (a2 shl 1) or a1
        val b = (b4 shl 2) or (b2 shl 1) or b1
        val c = (c4 shl 2) or (c2 shl 1) or c1
        val d = (d4 shl 2) or (d2 shl 1) or d1
        return "$a$b$c$d"
    }

    // ---------------- Compact Position Reporting (CPR) ----------------

    private fun mod(x: Double, y: Double): Double = x - y * floor(x / y)

    /** ICAO Annex 10 NL(lat): number of longitude zones at [lat] degrees (1..59). */
    fun nl(lat: Double): Int {
        val a = abs(lat)
        if (a >= 87.0) return 1
        if (a == 0.0) return 59
        val num = 1.0 - cos(Math.PI / 30.0)
        val c = cos(Math.toRadians(lat))
        val ratio = 1.0 - num / (c * c)
        if (ratio <= -1.0) return 1
        if (ratio >= 1.0) return 59
        return floor(2.0 * Math.PI / acos(ratio)).toInt().coerceIn(1, 59)
    }

    /**
     * Global airborne CPR decode from an Even (0) + Odd (1) frame pair received within ~10 s.
     * [oddNewer] selects which frame gives the final position. Returns (lat, lon) or null if zone mismatch.
     */
    fun decodeCprGlobalAirborne(
        cprLatEven: Int, cprLonEven: Int,
        cprLatOdd: Int, cprLonOdd: Int,
        oddNewer: Boolean,
    ): Pair<Double, Double>? {
        val lat0 = cprLatEven / 131072.0
        val lon0 = cprLonEven / 131072.0
        val lat1 = cprLatOdd / 131072.0
        val lon1 = cprLonOdd / 131072.0

        val dLat0 = 360.0 / 60.0
        val dLat1 = 360.0 / 59.0
        val j = floor(59.0 * lat0 - 60.0 * lat1 + 0.5)
        var rLat0 = dLat0 * (mod(j, 60.0) + lat0)
        var rLat1 = dLat1 * (mod(j, 59.0) + lat1)
        if (rLat0 >= 270.0) rLat0 -= 360.0
        if (rLat1 >= 270.0) rLat1 -= 360.0
        if (abs(rLat0) > 90.0 || abs(rLat1) > 90.0) return null

        val nl0 = nl(rLat0)
        val nl1 = nl(rLat1)
        if (nl0 != nl1) return null

        val lat = if (oddNewer) rLat1 else rLat0
        val ni = max(1, nl0 - if (oddNewer) 1 else 0)
        val dLon = 360.0 / ni
        val m = floor(lon0 * (nl0 - 1) - lon1 * nl0 + 0.5)
        var lon = dLon * (mod(m, ni.toDouble()) + if (oddNewer) lon1 else lon0)
        if (lon >= 180.0) lon -= 360.0
        if (lon < -180.0) lon += 360.0
        return lat to lon
    }

    /**
     * Local CPR decode from ONE single frame using the receiver's GPS ([refLat], [refLon]).
     * Valid within ±180 NM (~333 km) airborne or ±45 NM (~83 km) surface.
     */
    fun decodeCprLocal(
        cprLat: Int, cprLon: Int, odd: Boolean,
        refLat: Double, refLon: Double,
        surface: Boolean = false,
    ): Pair<Double, Double>? {
        val latCpr = cprLat / 131072.0
        val lonCpr = cprLon / 131072.0
        val span = if (surface) 90.0 else 360.0
        val dLat = span / (if (odd) 59.0 else 60.0)
        val j = floor(refLat / dLat) + floor(0.5 + mod(refLat, dLat) / dLat - latCpr)
        val lat = dLat * (j + latCpr)
        if (abs(lat) > 90.0) return null

        val ni = max(1, nl(lat) - if (odd) 1 else 0)
        val dLon = span / ni
        val m = floor(refLon / dLon) + floor(0.5 + mod(refLon, dLon) / dLon - lonCpr)
        var lon = dLon * (m + lonCpr)
        while (lon >= 180.0) lon -= 360.0
        while (lon < -180.0) lon += 360.0
        return lat to lon
    }

    // ---------------- ICAO 24-bit Country & Military Blocks ----------------

    private data class IcaoBlock(val start: Int, val end: Int, val country: String, val military: Boolean = false)

    private val icaoBlocks = listOf(
        // Specific military / defence sub-blocks first (ordered before parent civil country block)
        IcaoBlock(0x7CF800, 0x7CFFFF, "Australia (ADF / RAAF)", military = true),
        IcaoBlock(0xADF7C8, 0xAFFFFF, "United States (Military)", military = true),
        IcaoBlock(0x43C000, 0x43CFFF, "United Kingdom (RAF / Mil)", military = true),
        IcaoBlock(0xC87F00, 0xC87FFF, "New Zealand (RNZAF)", military = true),
        IcaoBlock(0x3E8000, 0x3EBFFF, "Germany (Military)", military = true),
        IcaoBlock(0x3F4000, 0x3FBFFF, "Germany (Military)", military = true),
        IcaoBlock(0x3AA000, 0x3AFFFF, "France (Military)", military = true),
        IcaoBlock(0x3B7000, 0x3BFFFF, "France (Military)", military = true),
        // Major country blocks
        IcaoBlock(0x7C0000, 0x7FFFFF, "Australia"),
        IcaoBlock(0xC80000, 0xC87FFF, "New Zealand"),
        IcaoBlock(0xA00000, 0xADF7C7, "United States"),
        IcaoBlock(0xC00000, 0xC3FFFF, "Canada"),
        IcaoBlock(0x400000, 0x43FFFF, "United Kingdom"),
        IcaoBlock(0x760000, 0x767FFF, "Singapore"),
        IcaoBlock(0x840000, 0x87FFFF, "Japan"),
        IcaoBlock(0x780000, 0x7BFFFF, "China"),
        IcaoBlock(0x8A0000, 0x8A7FFF, "Indonesia"),
        IcaoBlock(0x750000, 0x757FFF, "Malaysia"),
        IcaoBlock(0x880000, 0x887FFF, "Thailand"),
        IcaoBlock(0x718000, 0x71FFFF, "South Korea"),
        IcaoBlock(0x800000, 0x83FFFF, "India"),
        IcaoBlock(0x896000, 0x896FFF, "UAE"),
        IcaoBlock(0x06A000, 0x06A3FF, "Qatar"),
        IcaoBlock(0x3C0000, 0x3FFFFF, "Germany"),
        IcaoBlock(0x380000, 0x3BFFFF, "France"),
        IcaoBlock(0x480000, 0x487FFF, "Netherlands"),
    )

    fun icaoInfo(icaoHex: String): Pair<String, Boolean> {
        val v = icaoHex.toIntOrNull(16) ?: return "" to false
        for (b in icaoBlocks) if (v in b.start..b.end) return b.country to b.military
        return "" to false
    }
}
