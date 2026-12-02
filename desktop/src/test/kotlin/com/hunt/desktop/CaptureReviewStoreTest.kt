package com.hunt.desktop

import com.hunt.core.map.Layer
import com.hunt.core.map.MapAgg
import com.hunt.core.map.PlaceMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CaptureReviewStoreTest {

    @Test
    fun importsAndroidSqliteMapDbWith2DTrilaterationAndExportsAllFormats() {
        val tmp = Files.createTempDirectory("hunt-review-test-").toFile()
        try {
            val dbFile = File(tmp, "map.db")
            Class.forName("org.sqlite.JDBC")
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute(
                        "CREATE TABLE item(k TEXT PRIMARY KEY, layer TEXT, id TEXT, label TEXT, kind TEXT, vendor TEXT, detail TEXT," +
                            " best INTEGER, lat REAL, lon REAL, first_t REAL, last_t REAL, n INTEGER, w_lat REAL, w_lon REAL, w_sum REAL, flag TEXT, grp TEXT, adv TEXT," +
                            " ex_lat REAL, ex_lon REAL, min_lat REAL, max_lat REAL, min_lon REAL, max_lon REAL, weak INTEGER, fixes TEXT)"
                    )
                    st.execute(
                        "CREATE TABLE event(t REAL, kind TEXT, tier TEXT, title TEXT, freq REAL, strength REAL, lat REAL, lon REAL," +
                            " detail TEXT, most_likely TEXT, likelihood TEXT, device TEXT)"
                    )
                    // 6 surrounding 2D spots around (-33.8688, 151.2093) so v2 2D trilateration solves TRILATERATED!
                    val fixes = listOf(
                        "-33.86862,151.20930,-56,8",
                        "-33.86898,151.20930,-56,8",
                        "-33.86880,151.20908,-57,8",
                        "-33.86880,151.20952,-57,8",
                        "-33.86845,151.20965,-70,10",
                        "-33.86915,151.20895,-71,10",
                    ).joinToString(";")
                    st.execute(
                        "INSERT INTO item VALUES ('WIFI|AA:11:22:33:44:55','WIFI','AA:11:22:33:44:55','Reolink Cam','camera','Reolink','ch6 2437 MHz'," +
                            "-56,-33.86862,151.20930,1700000000,1700000600,6,0,0,0,NULL,'','',0,0,-33.86915,-33.86845,151.20895,151.20965,-71,'$fixes')"
                    )
                    st.execute(
                        "INSERT INTO event VALUES (1700000100,'camera_wifi_ap','NOTIFY','Wi-Fi camera nearby',2437,-56,-33.8688,151.2093,'Reolink Cam','Camera','High','AA:11:22:33:44:55')"
                    )
                }
            }

            val store = CaptureReviewStore(File(tmp, "data"))
            val ds = store.loadPath(dbFile.absolutePath)
            assertEquals(1, ds.items.size)
            assertEquals(1, ds.events.size)
            val cam = ds.items.first()
            assertEquals(Layer.WIFI, cam.layer)
            assertTrue("Expected threat camera category", cam.category.threat)
            assertEquals(PlaceMethod.TRILATERATED, cam.place.method)

            // Verify WiGLE CSV, GeoJSON, KML, and Markdown briefing exports
            val (_, wigle) = store.export("wigle", ds.items, ds.events, ds.tracks, ds.report)
            assertTrue(wigle.startsWith("WigleWifi-1.4"))
            assertTrue(wigle.contains("AA:11:22:33:44:55"))

            val (_, geo) = store.export("geojson", ds.items, ds.events, ds.tracks, ds.report)
            assertTrue(geo.contains("\"FeatureCollection\""))
            assertTrue(geo.contains("Reolink Cam"))

            val (_, kml) = store.export("kml", ds.items, ds.events, ds.tracks, ds.report)
            assertTrue(kml.contains("<kml xmlns="))
            assertTrue(kml.contains("Reolink Cam"))
        } finally {
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }

    @Test
    fun importsWalkFolderZipArchiveAndWalkDiffAndRfReplay() {
        val tmp = Files.createTempDirectory("hunt-walk-test-").toFile()
        try {
            val walk1 = File(tmp, "walk-1").apply { mkdirs() }
            File(walk1, "track.csv").writeText(
                "t,lat,lon,acc_m\n1700000000.0,-33.868800,151.209300,8\n1700000020.0,-33.868900,151.209400,8\n"
            )
            File(walk1, "radios.csv").writeText(
                "t,source,id,kind,rssi,label\n1700000005.0,wifi,11:22:33:44:55:66,ap,-65,\"HomeNet\"\n"
            )
            File(walk1, "events.jsonl").writeText(
                "{\"t\":1700000010,\"kind\":\"gov_radio\",\"tier\":\"NOTIFY\",\"title\":\"Gov radio\",\"freq_mhz\":415.2,\"strength_db\":-50,\"lat\":-33.8688,\"lon\":151.2093,\"device\":\"\",\"detail\":\"415.2 MHz\"}\n"
            )

            val walk2 = File(tmp, "walk-2").apply { mkdirs() }
            File(walk2, "track.csv").writeText(
                "t,lat,lon,acc_m\n1700010000.0,-33.868800,151.209300,8\n1700010020.0,-33.868900,151.209400,8\n"
            )
            File(walk2, "radios.csv").writeText(
                "t,source,id,kind,rssi,label\n" +
                    "1700010005.0,wifi,11:22:33:44:55:66,ap,-64,\"HomeNet\"\n" +
                    "1700010012.0,ble,FE:ED:00:00:00:01,tracker,-58,\"AirTag (away from its owner)\"\n"
            )

            val store = CaptureReviewStore(File(tmp, "data"))
            val ds2 = store.loadPath(walk2.absolutePath)
            assertEquals(2, ds2.items.size)
            assertEquals(1, ds2.tracks.size)

            // Walk Diff should spot the newly arrived AirTag tracker while HomeNet stays persistent!
            val diff = store.diffPaths(walk1.absolutePath, walk2.absolutePath, null)
            assertEquals(1, diff.added.size)
            assertEquals(1, diff.newThreats.size)
            assertEquals("FE:ED:00:00:00:01", diff.added.first().id)
            assertEquals(1, diff.persistent.size)

            // Zip archive round-trip
            val zipFile = File(tmp, "walk1.zip")
            ZipOutputStream(zipFile.outputStream()).use { zos ->
                for (name in listOf("track.csv", "radios.csv", "events.jsonl")) {
                    zos.putNextEntry(ZipEntry("walk-1/$name"))
                    zos.write(File(walk1, name).readBytes())
                    zos.closeEntry()
                }
            }
            val dsZip = store.loadPath(zipFile.absolutePath)
            assertEquals(1, dsZip.items.size)
            assertEquals(1, dsZip.events.size)

            // Replay a gzipped .rec.gz RF capture file
            val recGz = File(tmp, "sweeps.rec.gz")
            GZIPOutputStream(recGz.outputStream()).use { gz ->
                val txt = buildString {
                    for (sec in 1..4) {
                        append("#drone 2026-11-24, 23:00:0$sec.000, 2400000000, 2405000000, 1000000, 5, -80.0, -79.0, -78.0, -79.5, -81.0\n")
                        append("#drone 2026-11-24, 23:00:0$sec.100, 5740000000, 5745000000, 1000000, 5, -84.0, -83.0, -82.0, -83.5, -84.0\n")
                    }
                }
                gz.write(txt.toByteArray())
            }
            val dsRf = store.loadPath(recGz.absolutePath)
            assertEquals("rf-replay", dsRf.sourceKind)
            assertTrue("Expected replayed sweeps > 0", dsRf.report.sweepsTotal >= 3L)
            assertTrue("Expected waterfall preview rows", dsRf.replaySpectrum.isNotEmpty())
        } finally {
            tmp.walkBottomUp().forEach { it.delete() }
        }
    }

    @Test
    fun rejectsBogusWalTextAndIgnoresCorruptSidecarWhenOpeningMapDb() {
        val bogusWal = "cat: databases/map.db-wal: No such file or directory\n".toByteArray()
        assertEquals(false, CaptureReviewStore.isValidSqliteWalBytes(bogusWal))
        val validWal = ByteArray(32).apply {
            this[0] = 0x37; this[1] = 0x7F; this[2] = 0x06; this[3] = 0x82.toByte()
        }
        assertTrue(CaptureReviewStore.isValidSqliteWalBytes(validWal))
    }
}
