package com.hunt.core.adsb

import com.hunt.core.detect.Tier
import com.hunt.core.engine.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor

class AdsbTest {

    @Test fun decodesPublishedIcaoDf17VectorsWithExactCrcAndCpr() {
        // 1. Identification: KLM1023 (ICAO 4840D6)
        val idBytes = AdsbDecoder.hexToBytes("8D4840D6202CC371C32CE0576098")
        assertEquals(0, AdsbDecoder.crc24Remainder(idBytes))
        val id = AdsbDecoder.decodeFrame(idBytes) as? AdsbMessage.Identification
        assertNotNull(id)
        assertEquals("4840D6", id!!.icao)
        assertEquals("KLM1023", id.callsign)

        // 2. Airborne Position Even + Odd: ICAO 40621D, 38,000 ft, 52.25720 N, 3.91937 E
        val evenBytes = AdsbDecoder.hexToBytes("8D40621D58C382D690C8AC2863A7")
        val oddBytes = AdsbDecoder.hexToBytes("8D40621D58C386435CC412692AD6")
        assertEquals(0, AdsbDecoder.crc24Remainder(evenBytes))
        assertEquals(0, AdsbDecoder.crc24Remainder(oddBytes))
        val even = AdsbDecoder.decodeFrame(evenBytes) as AdsbMessage.AirbornePosition
        val odd = AdsbDecoder.decodeFrame(oddBytes) as AdsbMessage.AirbornePosition
        assertEquals("40621D", even.icao)
        assertEquals(38000, even.altitudeFt)
        assertFalse(even.cprOdd)
        assertTrue(odd.cprOdd)

        val globalPos = AdsbDecoder.decodeCprGlobalAirborne(even.cprLat, even.cprLon, odd.cprLat, odd.cprLon, oddNewer = false)
        assertNotNull(globalPos)
        assertEquals(52.25720, globalPos!!.first, 0.001)
        assertEquals(3.91937, globalPos.second, 0.001)

        // Local CPR from ONE single frame using receiver ~60 km away (Schiphol / Rotterdam)
        val localPos = AdsbDecoder.decodeCprLocal(even.cprLat, even.cprLon, odd = false, refLat = 51.92, refLon = 4.48)
        assertNotNull(localPos)
        assertEquals(52.25720, localPos!!.first, 0.001)
        assertEquals(3.91937, localPos.second, 0.001)

        // 3. Airborne Velocity: ICAO 485020, 159 kt, 182.88 deg, -832 fpm
        val velBytes = AdsbDecoder.hexToBytes("8D485020994409940838175B284F")
        assertEquals(0, AdsbDecoder.crc24Remainder(velBytes))
        val vel = AdsbDecoder.decodeFrame(velBytes) as AdsbMessage.AirborneVelocity
        assertEquals("485020", vel.icao)
        assertEquals(159, vel.speedKt)
        assertEquals(182.88, vel.headingDeg!!, 0.2)
        assertEquals(-832, vel.verticalRateFpm)
    }

    @Test fun iqLoopbackDecodesAcrossChunkBoundariesAndRejectsCorruptUnknownIcaos() {
        val f1 = AdsbDecoder.hexToBytes("8D4840D6202CC371C32CE0576098")
        val f2 = AdsbDecoder.hexToBytes("8D40621D58C382D690C8AC2863A7")
        val f3 = AdsbDecoder.hexToBytes("8D485020994409940838175B284F")

        // Corrupt 1 bit in a frame from an UNKNOWN ICAO -> must be rejected (zero phantom ghosts)
        val unknownCorrupt = f3.copyOf()
        unknownCorrupt[6] = (unknownCorrupt[6].toInt() xor 0x04).toByte()

        // Corrupt 1 bit in a second frame from ALREADY-CONFIRMED ICAO 4840D6 -> must recover cleanly
        val knownCorrupt = f1.copyOf()
        knownCorrupt[7] = (knownCorrupt[7].toInt() xor 0x08).toByte()

        val stream = AdsbRx.modulate(f1, amp = 75.0) +
            AdsbRx.modulate(unknownCorrupt, amp = 70.0) +
            AdsbRx.modulate(f2, amp = 65.0) +
            AdsbRx.modulate(knownCorrupt, amp = 70.0)

        // Inject realistic HackRF static DC offset (+5 I, -4 Q)
        for (k in stream.indices step 2) {
            stream[k] = (stream[k].toInt() + 5).coerceIn(-127, 127).toByte()
            stream[k + 1] = (stream[k + 1].toInt() - 4).coerceIn(-127, 127).toByte()
        }

        val rx = AdsbRx()
        val got = ArrayList<AdsbMessage>()
        // Feed in awkward odd-sized chunks (130 bytes) so every frame straddles chunk boundaries!
        var off = 0
        while (off < stream.size) {
            val len = minOf(130, stream.size - off)
            rx.feed(stream.copyOfRange(off, off + len), len) { got += it }
            off += len
        }

        assertEquals("Should decode f1, f2, and 1-bit-recovered knownCorrupt while rejecting unknownCorrupt", 3, got.size)
        assertEquals("4840D6", got[0].icao)
        assertEquals("40621D", got[1].icao)
        assertEquals("4840D6", got[2].icao)
        assertEquals("KLM1023", (got[2] as AdsbMessage.Identification).callsign)
    }

    @Test fun trackerIdentifiesAuMilitaryPoliceAndDetectsLowCirclingSurveillance() {
        val (auCountry, auMil) = AdsbDecoder.icaoInfo("7C1234")
        assertEquals("Australia", auCountry)
        assertFalse(auMil)

        val (raafCountry, raafMil) = AdsbDecoder.icaoInfo("7CF8A2")
        assertTrue(raafCountry.contains("RAAF"))
        assertTrue(raafMil)

        val tracker = AdsbTracker()
        val userLoc = Location(-27.4705, 153.0260, 5.0) // Brisbane reference

        // 1. Commercial airliner cruising high -> tracked with position, ZERO alerts
        val airliner = buildIdentFrame("7C5100", "QFA512", tc = 4, ca = 5)
        val (ac1, al1) = tracker.observe(AdsbDecoder.decodeFrame(airliner)!!, 100.0, userLoc)
        assertEquals(AircraftRole.COMMERCIAL, ac1.role)
        assertNull(al1)

        // 2. Police helicopter POLAIR1 circling overhead at 1,400 ft -> triggers LOUD / NOTIFY police orbit alert
        val polId = buildIdentFrame("7C4F2A", "POLAIR1", tc = 4, ca = 7)
        val (pol0, _) = tracker.observe(AdsbDecoder.decodeFrame(polId)!!, 200.0, userLoc)
        assertEquals(AircraftRole.POLICE, pol0.role)
        assertEquals(EmitterCategory.ROTORCRAFT, pol0.category)

        // Feed position near user at 1,400 ft (Local CPR) + 8 heading updates completing a 315° orbit
        val polPos = buildAirbornePosFrame("7C4F2A", altFt = 1400, lat = -27.4600, lon = 153.0350, odd = false)
        tracker.observe(AdsbDecoder.decodeFrame(polPos)!!, 201.0, userLoc)

        var orbitFinding: com.hunt.core.detect.Finding? = null
        val headings = listOf(0.0, 45.0, 90.0, 135.0, 180.0, 225.0, 270.0, 315.0)
        headings.forEachIndexed { idx, hdg ->
            val vel = AdsbMessage.AirborneVelocity("7C4F2A", 17, 19, -22.0, speedKt = 75, headingDeg = hdg, verticalRateFpm = 0, isGroundSpeed = true)
            val (_, f) = tracker.observe(vel, 202.0 + idx * 5.0, userLoc)
            if (f != null) orbitFinding = f
        }

        val live = tracker.snapshot(245.0)
        val polLive = live.first { it.icao == "7C4F2A" }
        assertTrue("POLAIR1 must have decoded Local CPR coordinates", polLive.hasPosition)
        assertEquals(-27.4600, polLive.lat!!, 0.002)
        assertEquals(153.0350, polLive.lon!!, 0.002)
        assertEquals(1400, polLive.altitudeFt)
        assertTrue("Sustained 315° turn must flag circling", polLive.circling)
        assertNotNull("Police aircraft overhead must emit a Finding", orbitFinding)
        assertEquals("aircraft_police", orbitFinding!!.kind)
        assertTrue(orbitFinding!!.tier == Tier.LOUD || orbitFinding!!.tier == Tier.NOTIFY)
    }

    // ---- Test frame encoders (exact ICAO Annex 10 DF17) ----

    private fun buildIdentFrame(icaoHex: String, callsign: String, tc: Int = 4, ca: Int = 0): ByteArray {
        val charset = "#ABCDEFGHIJKLMNOPQRSTUVWXYZ##### ###############0123456789######"
        val icao = icaoHex.toInt(16)
        val b = ByteArray(14)
        b[0] = ((17 shl 3) or 5).toByte()
        b[1] = ((icao ushr 16) and 0xFF).toByte()
        b[2] = ((icao ushr 8) and 0xFF).toByte()
        b[3] = (icao and 0xFF).toByte()
        b[4] = ((tc shl 3) or (ca and 7)).toByte()
        val padded = callsign.uppercase().padEnd(8, ' ').take(8)
        val codes = IntArray(8) { charset.indexOf(padded[it]).let { idx -> if (idx < 0) 32 else idx } }
        b[5] = ((codes[0] shl 2) or (codes[1] ushr 4)).toByte()
        b[6] = (((codes[1] and 0x0F) shl 4) or (codes[2] ushr 2)).toByte()
        b[7] = (((codes[2] and 0x03) shl 6) or codes[3]).toByte()
        b[8] = ((codes[4] shl 2) or (codes[5] ushr 4)).toByte()
        b[9] = (((codes[5] and 0x0F) shl 4) or (codes[6] ushr 2)).toByte()
        b[10] = (((codes[6] and 0x03) shl 6) or codes[7]).toByte()
        AdsbDecoder.writeCrc24(b)
        return b
    }

    private fun buildAirbornePosFrame(icaoHex: String, altFt: Int, lat: Double, lon: Double, odd: Boolean): ByteArray {
        val icao = icaoHex.toInt(16)
        val b = ByteArray(14)
        b[0] = ((17 shl 3) or 5).toByte()
        b[1] = ((icao ushr 16) and 0xFF).toByte()
        b[2] = ((icao ushr 8) and 0xFF).toByte()
        b[3] = (icao and 0xFF).toByte()
        b[4] = (11 shl 3).toByte()
        // 12-bit Q-bit=1 altitude
        val n = ((altFt + 1000) / 25).coerceIn(0, 2047)
        val altCode = ((n and 0x7F0) shl 1) or 0x10 or (n and 0x0F)
        // Encode CPR lat/lon
        val dLat = 360.0 / (if (odd) 59.0 else 60.0)
        fun mod(x: Double, y: Double) = x - y * floor(x / y)
        val cprLat = (floor(131072.0 * (mod(lat, dLat) / dLat) + 0.5).toInt()) and 0x1FFFF
        val ni = maxOf(1, AdsbDecoder.nl(lat) - if (odd) 1 else 0)
        val dLon = 360.0 / ni
        val cprLon = (floor(131072.0 * (mod(lon, dLon) / dLon) + 0.5).toInt()) and 0x1FFFF

        b[5] = ((altCode ushr 4) and 0xFF).toByte()
        b[6] = (((altCode and 0x0F) shl 4) or (if (odd) 0x04 else 0x00) or ((cprLat ushr 15) and 0x03)).toByte()
        b[7] = ((cprLat ushr 7) and 0xFF).toByte()
        b[8] = (((cprLat and 0x7F) shl 1) or ((cprLon ushr 16) and 0x01)).toByte()
        b[9] = ((cprLon ushr 8) and 0xFF).toByte()
        b[10] = (cprLon and 0xFF).toByte()
        AdsbDecoder.writeCrc24(b)
        return b
    }
}
