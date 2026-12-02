package com.hunt.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

class DesktopServerTest {

    private fun httpGet(url: String): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 4000
        conn.readTimeout = 4000
        val code = conn.responseCode
        val body = (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        return code to body
    }

    private fun httpPost(url: String, json: String): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(json.toByteArray()) }
        val code = conn.responseCode
        val body = (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        return code to body
    }

    @Test
    fun localServerServesUiMetadataAndSimulationSessionEndToEnd() {
        val tmp = Files.createTempDirectory("hunt-server-test-").toFile()
        val ctrl = OvernightController(tmp)
        val rev = CaptureReviewStore(tmp)
        val server = DesktopServer(ctrl, rev, requestedPort = 0)
        server.start()
        try {
            assertTrue("Server must bind loopback 127.0.0.1", server.baseUrl.startsWith("http://127.0.0.1:"))

            // Bundled tactical UI assets
            val (cHtml, html) = httpGet("${server.baseUrl}/")
            assertEquals(200, cHtml)
            assertTrue(html.contains("HUNT DESKTOP"))

            val (cJs, js) = httpGet("${server.baseUrl}/app.js")
            assertEquals(200, cJs)
            assertTrue(js.contains("EventSource('/api/stream')"))

            // Metadata exposes all 11 scan profiles and all 40+ Hunt categories
            val (cMeta, meta) = httpGet("${server.baseUrl}/api/meta")
            assertEquals(200, cMeta)
            assertTrue(meta.contains("\"overnight_full\""))
            assertTrue(meta.contains("\"DIRECTED_ENERGY\""))
            assertTrue(meta.contains("\"AIRCRAFT_WATCH\""))

            // Start Simulation Mode overnight scan, let it produce sweeps & aircraft, then stop cleanly
            val (cStart, startRes) = httpPost(
                "${server.baseUrl}/api/scan/start",
                """{"profile":"overnight_full","demo":true,"keep_awake":false,"home_lat":-33.8688,"home_lon":151.2093}""",
            )
            assertEquals(200, cStart)
            assertTrue(startRes.contains("\"ok\":true"))

            Thread.sleep(1600)
            val (cLive, liveJson) = httpGet("${server.baseUrl}/api/live")
            assertEquals(200, cLive)
            assertTrue("Expected simulation sweeps in live telemetry", liveJson.contains("\"freqs_mhz\""))
            assertTrue("Expected simulated POLAIR3 aircraft", liveJson.contains("POLAIR3"))

            val (cStop, stopRes) = httpPost("${server.baseUrl}/api/scan/stop", "{}")
            assertEquals(200, cStop)
            assertTrue(stopRes.contains("\"ok\":true"))

            // Verify session folder & morning-briefing.md were persisted on disk
            val sessions = rev.listSessions()
            assertEquals(1, sessions.size)
            assertTrue("Expected morning-briefing.md saved on stop", File(sessions.first().path, "morning-briefing.md").isFile)

            // Verify Markdown Morning Briefing download endpoint
            val (cRep, repMd) = httpGet("${server.baseUrl}/api/export/report")
            assertEquals(200, cRep)
            assertTrue(repMd.contains("# Hunt Overnight Morning Briefing"))

            // Verify local pre-darkened tile cache serves cached PNG tiles offline & rejects bad coords
            val tileFile = File(tmp, "tiles-dark/12/3768/2456.png").apply { parentFile.mkdirs() }
            tileFile.writeBytes(ByteArray(128) { 0x42 })
            val (cTileOk, _) = httpGet("${server.baseUrl}/api/tiles/12/3768/2456.png?offline=1")
            assertEquals(200, cTileOk)
            val (cTileMiss, _) = httpGet("${server.baseUrl}/api/tiles/12/1/1.png?offline=1")
            assertEquals(404, cTileMiss)
            val (cTileBad, _) = httpGet("${server.baseUrl}/api/tiles/99/1/1.png")
            assertEquals(400, cTileBad)

            // Verify fast server-paginated /api/devices & viewport-culled /api/map/clusters endpoints
            val (cDev, devJson) = httpGet("${server.baseUrl}/api/devices?limit=20")
            assertEquals(200, cDev)
            assertTrue(devJson.contains("\"category_counts\""))

            val (cClust, clustJson) = httpGet("${server.baseUrl}/api/map/clusters?zoom=14&minLat=-34&maxLat=-33&minLon=151&maxLon=152")
            assertEquals(200, cClust)
            assertTrue(clustJson.contains("\"singles\""))
            assertTrue(clustJson.contains("\"events\""))

            // Verify Mark-as-Mine, Notes, Listen status, Forensics, Playback ?until=, and Evidence Case Export
            val (cMine, mineJson) = httpPost("${server.baseUrl}/api/annotations/mine", """{"id":"POLAIR3","mine":true}""")
            assertEquals(200, cMine)
            assertTrue(mineJson.contains("POLAIR3"))

            val (cNote, noteJson) = httpPost("${server.baseUrl}/api/annotations/note", """{"id":"AA:BB:CC:DD:EE:FF","tag":"INVESTIGATING","note":"Seen twice near driveway"}""")
            assertEquals(200, cNote)
            assertTrue(noteJson.contains("Seen twice near driveway"))

            val (cListen, listenJson) = httpGet("${server.baseUrl}/api/listen/status")
            assertEquals(200, cListen)
            assertTrue(listenJson.contains("\"active\":false"))

            val (cFor, forJson) = httpGet("${server.baseUrl}/api/forensics/repeats")
            assertEquals(200, cFor)
            assertTrue(forJson.contains("\"sessions_scanned\""))

            val (cCase, caseMd) = httpGet("${server.baseUrl}/api/export/case")
            assertEquals(200, cCase)
            assertTrue(caseMd.contains("# Hunt Overnight Morning Briefing"))
            assertTrue(caseMd.contains("Seen twice near driveway"))

            // Playback time-scrubber (?until=1) filters out future devices cleanly
            val (cScrub, scrubJson) = httpGet("${server.baseUrl}/api/map/clusters?zoom=14&until=1&hideMine=1")
            assertEquals(200, cScrub)
            assertTrue(scrubJson.contains("\"total_singles\":0"))
            assertTrue(scrubJson.contains("\"total_clusters\":0"))
        } finally {
            ctrl.stop()
            server.stop()
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }
}
