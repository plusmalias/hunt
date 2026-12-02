package com.hunt.desktop

import com.hunt.core.adsb.Aircraft
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.map.Layer
import com.hunt.core.map.MapAgg
import com.hunt.core.map.MapEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class OvernightReportTest {

    @Test
    fun overnightReportBuildsHourlyHeatmapQuietStretchAndMarkdownBriefing() {
        // Simulated 8-hour sleep window: 23:00 -> 07:00 UTC
        val t0 = Instant.parse("2026-11-24T23:00:00Z").epochSecond.toDouble()
        val tEnd = t0 + 8 * 3600.0

        val events = listOf(
            MapEvent(t0 + 1800, "gov_radio", "NOTIFY", "Government radio burst", 415.25, -48.0, 0.0, 0.0, "415.25 MHz P25", "", "", ""),
            // Peak activity around 01:00–02:00 UTC (two LOUD events + repeat gov burst)
            MapEvent(t0 + 2 * 3600 + 300, "drone_link", "LOUD", "DJI OcuSync drone link", 5785.0, -42.0, 0.0, 0.0, "5.785 GHz 20 MHz", "", "", "FP:1A2B"),
            MapEvent(t0 + 2 * 3600 + 900, "drone_link", "LOUD", "DJI OcuSync drone link", 5785.0, -39.0, 0.0, 0.0, "5.785 GHz 20 MHz", "", "", "FP:1A2B"),
            MapEvent(t0 + 2 * 3600 + 1500, "aircraft_orbit", "LOUD", "Circling police aircraft", 1090.0, -28.0, -33.86, 151.21, "POLAIR1 orbiting", "", "", "7C4F10"),
            // 02:00..06:00 -> 4 consecutive quiet hours!
            // 06:15 -> quiet info event
            MapEvent(t0 + 7 * 3600 + 900, "uhf_cb", "QUIET", "UHF CB traffic", 477.4, -62.0, 0.0, 0.0, "Ch 40", "", "", ""),
        )

        val tracker = MapAgg.merge(
            null, Layer.BLE, "AA:BB:CC:DD:EE:FF", "AirTag (away from its owner)", "tracker",
            "Apple", "Separated tracker", -64, -33.8688, 151.2093, t0 + 2 * 3600 + 400, group = "Trackers",
        )
        val polair = Aircraft(
            icao = "7C4F10", callsign = "POLAIR1", country = "Australia",
            role = AircraftRole.POLICE, lat = -33.86, lon = 151.21, altitudeFt = 1400,
            speedKt = 85, headingDeg = 180.0, messages = 42, firstSeen = t0 + 2 * 3600,
            lastSeen = t0 + 2 * 3600 + 1800, circling = true,
        )

        val report = OvernightReport.build(
            sessionName = "20261124-230000",
            events = events,
            items = listOf(tracker),
            aircraft = listOf(polair),
            startedT = t0,
            endedT = tEnd,
            sweepsTotal = 14_200L,
            zone = ZoneOffset.UTC,
        )

        assertEquals("ALERT", report.severity)
        assertEquals(3, report.loudEvents)
        assertEquals(1, report.notifyEvents)
        assertEquals(1, report.quietEvents)
        assertEquals(1, report.threatDevices)
        assertEquals(1, report.watchAircraft)
        assertEquals(9, report.hourly.size) // 23:00 through 07:00 inclusive
        assertNotNull(report.peakHourLabel)
        assertTrue("Peak hour should be 1 AM–2 AM, was ${report.peakHourLabel}", report.peakHourLabel!!.startsWith("1 AM"))
        assertNotNull(report.longestQuietWindow)
        assertTrue("Expected multi-hour quiet stretch, was ${report.longestQuietWindow}", report.longestQuietWindow!!.contains("h)"))

        // Repeat emitter grouping: the 2 drone_link hits at 5785 MHz with FP:1A2B merge into 1 highlight with count=2 & peak=-39 dB
        val droneHi = report.highlights.firstOrNull { it.title.contains("DJI OcuSync") }
        assertNotNull(droneHi)
        assertEquals(2, droneHi!!.count)
        assertEquals(-39.0, droneHi.peakStrengthDb, 0.01)

        val md = report.toMarkdown(ZoneOffset.UTC)
        assertTrue(md.contains("# Hunt Overnight Morning Briefing"))
        assertTrue(md.contains("11:00 PM"))
        assertTrue(md.contains("POLAIR1"))
        assertTrue(md.contains("DJI OcuSync"))

        val json = report.toJson()
        assertTrue(json.contains("\"severity\":\"ALERT\""))
        assertTrue(json.contains("\"loud_events\":3"))
    }
}
