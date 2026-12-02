package com.hunt.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ForensicsAndAnnotationsTest {

    @Test
    fun userAnnotationsPersistMineNotesAndBookmarksAcrossReload() {
        val tmp = Files.createTempDirectory("hunt-ann-test-").toFile()
        try {
            val ann1 = UserAnnotations(tmp)
            assertTrue("Default radio bookmarks should be pre-populated", ann1.bookmarks().isNotEmpty())

            ann1.setMine("AA:BB:CC:11:22:33", true)
            assertTrue(ann1.isMine("AA:BB:CC:11:22:33"))

            val savedNote = ann1.setNote("DD:EE:FF:44:55:66", "THREAT", "Followed near supermarket")
            assertNotNull(savedNote)
            assertEquals("THREAT", savedNote!!.tag)
            assertEquals("Followed near supermarket", savedNote.note)

            // Tagging MINE should also add to mine list automatically
            ann1.setNote("11:22:33:44:55:66", "MINE", "My own tablet")
            assertTrue(ann1.isMine("11:22:33:44:55:66"))

            // Toggle a custom frequency bookmark on
            val bmsAfterAdd = ann1.toggleBookmark(433.9200, "ISM 433.92 MHz", false)
            assertTrue(bmsAfterAdd.any { kotlin.math.abs(it.freqMHz - 433.92) < 0.001 })

            // Reload from disk in a fresh instance
            val ann2 = UserAnnotations(tmp)
            assertTrue(ann2.isMine("AA:BB:CC:11:22:33"))
            assertTrue(ann2.isMine("11:22:33:44:55:66"))
            assertEquals("THREAT", ann2.noteFor("DD:EE:FF:44:55:66")?.tag)
            assertEquals("Followed near supermarket", ann2.noteFor("DD:EE:FF:44:55:66")?.note)
            assertTrue(ann2.bookmarks().any { kotlin.math.abs(it.freqMHz - 433.92) < 0.001 })

            // Clearing note & removing mine persists too
            assertNull(ann2.setNote("DD:EE:FF:44:55:66", "CLEAR", ""))
            ann2.setMine("AA:BB:CC:11:22:33", false)
            val ann3 = UserAnnotations(tmp)
            assertFalse(ann3.isMine("AA:BB:CC:11:22:33"))
            assertNull(ann3.noteFor("DD:EE:FF:44:55:66"))
        } finally {
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }

    @Test
    fun crossSessionForensicsDetectsRepeatVisitorsAndCrossWalkCoTravelEvenWithChattyWalk() {
        val tmp = Files.createTempDirectory("hunt-forensics-test-").toFile()
        try {
            // Walk 1 at Location A (-33.8688, 151.2093) — 25 hits for tracker + 2 hits for stationary home router
            val w1 = File(tmp, "imports/android-20261124/sessions/20261123-090000").apply { mkdirs() }
            File(w1, "track.csv").writeText(
                "t,lat,lon,acc_m,speed_mps\n1700000100.0,-33.8688,151.2093,5.0,0.5\n"
            )
            val w1Radios = StringBuilder("t,source,id,label,rssi,kind\n")
            for (i in 0 until 25) {
                w1Radios.append("170000010${i % 9}.0,ble,TR:AC:KE:R0:00:01,AirTag Tracker,-62,tracker\n")
            }
            w1Radios.append("1700000105.0,wifi,AA:11:22:33:44:55,NeighbourAP,-58,ap\n")
            w1Radios.append("1700000106.0,ble,MY:OW:N0:00:00:99,My Headphones,-55,audio\n")
            File(w1, "radios.csv").writeText(w1Radios.toString())

            // Walk 2 at Location B (-33.8630, 151.2093) — ~645 m North of Walk 1
            val w2 = File(tmp, "imports/android-20261124/sessions/20261124-140000").apply { mkdirs() }
            File(w2, "track.csv").writeText(
                "t,lat,lon,acc_m,speed_mps\n1700086400.0,-33.8630,151.2093,6.0,1.2\n"
            )
            File(w2, "radios.csv").writeText(
                "t,source,id,label,rssi,kind\n" +
                    "1700086402.0,ble,TR:AC:KE:R0:00:01,AirTag Tracker,-60,tracker\n" +
                    "1700086404.0,ble,MY:OW:N0:00:00:99,My Headphones,-52,audio\n"
            )

            // Overnight desktop session back at Location A (sees NeighbourAP again, plus aircraft)
            val n1 = File(tmp, "sessions/20261124-220000").apply { mkdirs() }
            File(n1, "track.csv").writeText(
                "t,lat,lon,acc_m,speed_mps\n1700110000.0,-33.8688,151.2093,10.0,0.0\n"
            )
            File(n1, "radios.csv").writeText(
                "t,source,id,label,rssi,kind\n" +
                    "1700110001.0,wifi,AA:11:22:33:44:55,NeighbourAP,-59,ap\n"
            )

            // Mark My Headphones as mine so forensics filters it out
            val report = CaptureForensics.analyzeCrossSessionRepeats(
                dataDir = tmp,
                mine = setOf("MY:OW:N0:00:00:99"),
                minSessions = 2,
            )

            assertEquals(3, report.sessionsScanned)
            assertEquals("My Headphones must be excluded via mine set", 2, report.repeatCount)
            assertEquals(1, report.coTravelCount)

            // Co-travel tracker must be ranked first and flagged!
            val first = report.visitors.first()
            assertEquals("TR:AC:KE:R0:00:01", first.id)
            assertTrue("Tracker seen 645 m apart across 2 walks must trigger CO-TRAVEL", first.coTravelFlag)
            assertTrue("Spread should be >= 600 m (got ${first.maxSpreadM})", first.maxSpreadM >= 600.0)
            assertEquals(2, first.sessionsCount)
            assertEquals(26, first.totalHits)

            // Stationary NeighbourAP is a repeat visitor, NOT co-travel
            val router = report.visitors.first { it.id == "AA:11:22:33:44:55" }
            assertFalse(router.coTravelFlag)
            assertTrue(router.maxSpreadM < 10.0)

            // Evidence Case Report Markdown merges Morning Briefing + Notes + Forensics
            val ann = UserAnnotations(tmp)
            ann.setNote("TR:AC:KE:R0:00:01", "THREAT", "Check wheel arches")
            val overnightRep = OvernightReport.build(
                sessionName = "20261124-220000",
                events = emptyList(),
                items = emptyList(),
                aircraft = emptyList(),
                startedT = 1700110000.0,
                endedT = 1700113600.0,
                sweepsTotal = 100L,
            )
            val md = CaptureForensics.buildEvidenceCaseMarkdown(overnightRep, ann, report)
            assertTrue(md.contains("# Hunt Overnight Morning Briefing"))
            assertTrue(md.contains("## Analyst Investigation Notes & Evidence Tags"))
            assertTrue(md.contains("Check wheel arches"))
            assertTrue(md.contains("## Cross-Session Repeat Visitors & Co-Travel Forensics"))
            assertTrue(md.contains("CO-TRAVEL"))
            assertTrue(md.contains("TR:AC:KE:R0:00:01"))
        } finally {
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }

    @Test
    fun listenControllerReportsIdleStatusAndSquelchUpdatesSafely() {
        val tmp = Files.createTempDirectory("hunt-listen-test-").toFile()
        try {
            val listen = ListenController(tmp, explicitHackRfBin = "/nonexistent-hackrf-dir")
            val s0 = listen.snapshot()
            assertFalse(s0.active)
            assertEquals(477.400, s0.freqMHz, 0.001)

            listen.squelchDb = -55.0
            assertEquals(-55.0, listen.snapshot().squelchDb, 0.001)

            // Saving IQ before any live Listen buffer exists returns a clean diagnostic without touching USB hardware
            val (okIq, iqMsg) = listen.saveIqSnapshot()
            assertFalse(okIq)
            assertTrue(iqMsg.contains("Start Listen", ignoreCase = true))

            val json = listen.statusJson()
            assertTrue(json.contains("\"active\":false"))
            assertTrue(json.contains("\"squelch_db\":-55"))
        } finally {
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }
}
