package com.hunt.core.marauder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EspEvidenceTest {
    private val aps = listOf(
        ApRecord("aa:bb:cc:dd:ee:ff", "HomeNet", 6, -55, "Acme", true, false, 2),
        ApRecord("11:22:33:44:55:66", "Open, Cafe", 6, -70, null, false, true, 0),
    )

    @Test fun apsCsvHasHeaderAndEscapesCommas() {
        val csv = EspExport.apsCsv(aps)
        assertTrue(csv.startsWith("bssid,ssid,channel,rssi,vendor,encrypted,wps,clients\n"))
        assertTrue("comma-bearing SSID is quoted", csv.contains("\"Open, Cafe\""))
        assertEquals("3 lines (header + 2)", 3, csv.trim().lines().size)
    }

    @Test fun credsCsvRoundTripsFields() {
        val csv = EspExport.credsCsv(listOf(CredRecord("bob", "hunter2", "Free WiFi", 1_700_000_000_000)))
        assertTrue(csv.contains("bob") && csv.contains("hunter2") && csv.contains("Free WiFi"))
    }

    @Test fun reportSummarisesCounts() {
        val r = EspExport.report(1000, 61_000, "ESP32", aps, listOf(StaRecord("de:ad", "HomeNet")),
            listOf(CredRecord("u", "p", "portal", 2000)),
            listOf(ThreatRecord("deauth_attack", "Deauth", "burst", 3, 5000)), emptyList())
        assertTrue(r.contains("Access points seen: 2"))
        assertTrue(r.contains("Credentials captured: 1"))
        assertTrue(r.contains("Duration: 60 s"))
        assertTrue(r.contains("HomeNet"))
    }

    @Test fun logCapsAndCounts() {
        val log = EspLog(max = 3)
        repeat(5) { log.add(it.toLong(), EspLogKind.COMMAND, "cmd$it") }
        assertEquals("capped to 3", 3, log.all().size)
        assertEquals("oldest dropped", "cmd2", log.all().first().text)
        log.add(99, EspLogKind.CAPTURE, "got one")
        assertEquals(1, log.count(EspLogKind.CAPTURE))
    }

    @Test fun channelLoadsAndSummary() {
        val loads = EspIntel.channelLoads(aps)
        assertEquals(1, loads.size)                 // both on ch6
        assertEquals(6, loads.first().channel)
        assertEquals(2, loads.first().aps)
        assertEquals(-55, loads.first().strongestRssi)
        val s = EspIntel.summary(aps)
        assertEquals(1, s.open); assertEquals(1, s.wps); assertEquals(6, s.busiestChannel)
    }

    @Test fun playbooksAreWellFormed() {
        assertTrue(EspPlaybooks.all.size >= 4)
        for (p in EspPlaybooks.all) {
            assertTrue("playbook '${p.id}' has steps", p.steps.size >= 2)
            assertFalse("playbook '${p.id}' goal", p.goal.isBlank())
            for (st in p.steps) assertFalse("step title", st.title.isBlank())
        }
        // Every action that looks like a command id must resolve to a real command (tab:/export are UI hints).
        for (p in EspPlaybooks.all) for (st in p.steps) {
            val a = st.action ?: continue
            if (a.startsWith("tab:") || a == "export") continue
            assertTrue("playbook action '$a' is a real command", MarauderCommands.byId.containsKey(a))
        }
    }
}
