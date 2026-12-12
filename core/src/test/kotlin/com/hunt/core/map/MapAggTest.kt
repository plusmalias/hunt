package com.hunt.core.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapAggTest {
    @Test fun positionFollowsStrongestSighting() {
        var w = MapAgg.merge(null, Layer.WIFI, "aa", "Net", "ap", "TP-Link", "", -80, 1.0, 1.0, 10.0)
        w = MapAgg.merge(w, Layer.WIFI, "aa", "Net", "ap", null, "", -55, 2.0, 2.0, 20.0)
        w = MapAgg.merge(w, Layer.WIFI, "aa", "Net", "ap", null, "", -70, 3.0, 3.0, 30.0)
        assertEquals(-55, w.bestRssi)
        assertEquals(2.0, w.lat, 0.0); assertEquals(2.0, w.lon, 0.0)
        assertEquals(10.0, w.firstT, 0.0); assertEquals(30.0, w.lastT, 0.0)
        assertEquals(3, w.n)
        assertEquals("TP-Link", w.vendor)        // a later sighting without vendor keeps it
    }

    @Test fun identifiedKindIsNotDowngraded() {
        var b = MapAgg.merge(null, Layer.BLE, "m", "AirTag", "tracker", null, "", -70, 0.0, 0.0, 1.0)
        b = MapAgg.merge(b, Layer.BLE, "m", "Unknown Bluetooth device", "other", null, "", -60, 0.0, 0.0, 2.0)
        assertEquals("tracker", b.kind); assertEquals("AirTag", b.label)
    }

    @Test fun towerCentreLeansToStrongSide() {
        var c = MapAgg.merge(null, Layer.CELL, "k", "Telstra 4G", "4G LTE", null, "", -110, 0.0, 0.0, 1.0)
        c = MapAgg.merge(c, Layer.CELL, "k", "Telstra 4G", "4G LTE", null, "", -70, 1.0, 1.0, 2.0)
        // -70 is 40 dB stronger = weight x100: the centre sits ~99% of the way to the strong fix.
        assertTrue(c.drawLat > 0.98 && c.drawLat < 1.0)
    }

    @Test fun cellSimFlagsOnlyOnStrongEvidence() {
        assertNotNull(MapAgg.cellFlag("2G GSM", "50501", false, false))
        assertNotNull(MapAgg.cellFlag("4G LTE", "31026", serving = true, roaming = false))
        assertNull(MapAgg.cellFlag("4G LTE", "31026", serving = true, roaming = true))     // genuinely roaming
        assertNull(MapAgg.cellFlag("4G LTE", "31026", serving = false, roaming = false))   // neighbour list noise
        assertNull(MapAgg.cellFlag("4G LTE", "50502", serving = true, roaming = false))
        assertNull(MapAgg.cellFlag("5G NR", "", serving = true, roaming = false))
    }

    @Test fun invalidCellIdsRejected() {
        assertTrue(MapAgg.validCellId("134567890"))
        for (bad in listOf("", "?", "0", "2147483647", "9223372036854775807")) assertTrue(!MapAgg.validCellId(bad))
    }

    @Test fun importPlacesSightingsOnNearestFix() {
        val track = MapAgg.parseTrack(sequenceOf("t,lat,lon,acc_m", "100.0,-1.000000,2.000000,8", "160.0,-1.001000,2.001000,9",
            "200.0,-1.002000,2.002000,900"))
        val radios = MapAgg.parseRadios(sequenceOf("t,source,id,kind,rssi,label",
            "105.0,ble,AA:BB,tracker,-60,\"AirTag, “Keys”\"",
            "150.0,wifi,11:22,ap,-70,\"Cafe\"",
            "199.0,ble,CC:DD,other,-50,\"x\"",      // the 900 m fix is ignored: kept at the last good fix
            "400.0,ble,EE:FF,other,-50,\"y\"",      // long after the last fix: kept, but can't set a position
            "10.0,ble,00:11,other,-50,\"z\""))      // long before any fix: skipped
        val items = HashMap<String, MapItem>()
        assertEquals(4, MapAgg.importSession(items, track, radios))
        assertTrue(items[MapAgg.key(Layer.BLE, "EE:FF")]!!.readings.isEmpty())
        val tag = items[MapAgg.key(Layer.BLE, "AA:BB")]!!
        assertEquals("AirTag, “Keys”", tag.label)
        assertEquals(-1.0, tag.lat, 1e-9)
        assertEquals(-1.001, items[MapAgg.key(Layer.WIFI, "11:22")]!!.lat, 1e-9)
    }

    @Test fun importFlags2gCells() {
        val track = MapAgg.parseTrack(sequenceOf("t,lat,lon,acc_m", "100.0,-1.0,2.0,8"))
        val radios = MapAgg.parseRadios(sequenceOf("t,source,id,kind,rssi,label", "101.0,cell,2G GSM|50501|123|456,2G GSM,-60,\"x\""))
        val items = HashMap<String, MapItem>()
        MapAgg.importSession(items, track, radios)
        assertNotNull(items.values.single().flag)
    }

    @Test fun parsesRecorderEvents() {
        val e = MapAgg.parseEvent("{\"t\":1762650000.5,\"kind\":\"police_ble\",\"tier\":\"LOUD\",\"title\":\"Police \\\"Axon\\\" nearby\"," +
            "\"freq_mhz\":2440.0,\"strength_db\":-70.0,\"lat\":-1.5,\"lon\":2.5,\"device\":\"AA\",\"most_likely\":\"\",\"likelihood\":\"\",\"detail\":\"d\"}")!!
        assertEquals("police_ble", e.kind); assertEquals("Police \"Axon\" nearby", e.title)
        assertEquals(-1.5, e.lat, 0.0)
        assertNull(MapAgg.parseEvent("{\"t\":1.0,\"kind\":\"x\",\"lat\":null,\"lon\":null}"))
    }

    @org.junit.Test fun oldCapturesGetAStrictGroupFromTheirLabel() {
        val g = { k: String, l: String -> MapAgg.bleGroupFor(k, l) }
        org.junit.Assert.assertEquals("Phones & tablets", g("other", "Apple iPhone / iPad / Mac"))
        org.junit.Assert.assertEquals("Phones & tablets", g("other", "Google / Android device"))
        org.junit.Assert.assertEquals("Phones & tablets", g("other", "Samsung Galaxy device"))
        org.junit.Assert.assertEquals("Computers", g("other", "Microsoft Windows desktop"))
        org.junit.Assert.assertEquals("Phones & tablets", g("apple", "Apple device"))
        org.junit.Assert.assertEquals("Headphones & speakers", g("apple", "AirPods Pro"))
        org.junit.Assert.assertEquals("Headphones & speakers", g("other", "Galaxy Buds2"))
        org.junit.Assert.assertEquals("Watches & fitness", g("other", "Galaxy Watch6"))
        org.junit.Assert.assertEquals("TVs & streaming", g("other", "Samsung TV 55"))
        org.junit.Assert.assertEquals("Unnamed", g("other", "BLE device (no payload)"))
        org.junit.Assert.assertEquals("Unnamed", g("other", "Acme device"))
        org.junit.Assert.assertEquals("Other named devices", g("other", "C20_Pro"))
        org.junit.Assert.assertEquals("Trackers", g("notice", "Tile tracker"))
        org.junit.Assert.assertEquals("Police gear", g("police", "Axon Body 3"))
        org.junit.Assert.assertEquals("Emergency services", g("public_safety", "APX radio"))
    }

    @org.junit.Test fun aFlipperIsAHackingToolNotATracker() {
        org.junit.Assert.assertEquals("Hacking tools", MapAgg.bleGroupFor("notice", "Flipper Zero “Flipper”"))
        org.junit.Assert.assertEquals("Trackers", MapAgg.bleGroupFor("notice", "Tile tracker"))
        org.junit.Assert.assertEquals("Other named devices", MapAgg.bleGroupFor("notice", "Acme Widget"))
    }

    @org.junit.Test fun everyStrictGroupNameIsARealCategory() {
        for (n in listOf("Phones & tablets", "Computers", "Headphones & speakers", "Watches & fitness", "TVs & streaming", "Smart home", "Vehicles",
            "Keyboards & controllers", "Beacons", "Other named devices", "Unnamed", "Trackers", "Police gear", "Emergency services", "Drones",
            "Camera glasses", "Licence-plate cameras", "Cameras", "Hacking tools", "Fleet & GPS trackers"))
            org.junit.Assert.assertTrue(n, com.hunt.core.detect.Category.isGroup(n))
        org.junit.Assert.assertFalse("old broad name", com.hunt.core.detect.Category.isGroup("Home, TV & other"))
    }

    @org.junit.Test fun aSpecificGroupIsNeverLostAndBadNamesAreCleaned() {
        val a = MapAgg.merge(null, Layer.BLE, "A", "Pixel 9", "other", null, "", -60, 1.0, 2.0, 10.0, group = "Phones & tablets", adv = "c:00E0")
        val b = MapAgg.merge(a, Layer.BLE, "A", "Unknown", "other", null, "", -70, 1.0, 2.0, 20.0, group = "Unnamed")
        org.junit.Assert.assertEquals("Phones & tablets", b.group)
        org.junit.Assert.assertEquals("c:00E0", b.adv)
        org.junit.Assert.assertEquals(com.hunt.core.detect.Category.PHONES, b.category)
        org.junit.Assert.assertEquals("Unnamed device", MapAgg.merge(null, Layer.BLE, "B", "\u0000", "other", null, "", -70, 1.0, 2.0, 1.0).label)
    }

    @org.junit.Test fun capturesFallIntoTheSharedCategories() {
        val cam = MapAgg.merge(null, Layer.WIFI, "W", "Cam", "camera", null, "", -60, 1.0, 2.0, 1.0)
        val ap = MapAgg.merge(null, Layer.WIFI, "X", "Home", "ap", null, "", -60, 1.0, 2.0, 1.0)
        val sim = MapAgg.merge(null, Layer.CELL, "C", "2G", "2G", null, "", -60, 1.0, 2.0, 1.0, flag = "2G cell")
        val tower = MapAgg.merge(null, Layer.CELL, "D", "4G", "4G", null, "", -60, 1.0, 2.0, 1.0)
        org.junit.Assert.assertEquals(com.hunt.core.detect.Category.CAMERAS, cam.category)
        org.junit.Assert.assertEquals(com.hunt.core.detect.Category.ROUTERS, ap.category)
        org.junit.Assert.assertEquals(com.hunt.core.detect.Category.FAKE_CELLS, sim.category)
        org.junit.Assert.assertEquals(com.hunt.core.detect.Category.TOWERS, tower.category)
    }

    private val mPerDeg = 111_320.0
    /** Signal a device at (0,0) would give at [m] metres (log-distance, no noise). */
    private fun rssiAt(m: Double) = (-59 - 24 * kotlin.math.log10(maxOf(1.0, m))).toInt()

    private fun walkPast(offsetM: Double, from: Double, to: Double, step: Double = 7.0): MapItem {
        var m: MapItem? = null; var x = from; var t = 0.0
        while (x <= to) {
            m = MapAgg.merge(m, Layer.BLE, "A", "Tag", "other", null, "", rssiAt(kotlin.math.hypot(x, offsetM)),
                offsetM / mPerDeg, x / mPerDeg, t, accM = 8.0); x += step; t += 5.0
        }
        return m!!
    }

    @org.junit.Test fun walkingPastPlacesItAtClosestApproachNotWhereYouStarted() {
        val p = walkPast(5.0, -120.0, 120.0).place
        org.junit.Assert.assertEquals(com.hunt.core.map.PlaceKind.LIKELY, p.kind)
        org.junit.Assert.assertTrue("off by ${p.lon * mPerDeg} m along the route", kotlin.math.abs(p.lon * mPerDeg) < 12)
        org.junit.Assert.assertTrue("radius ${p.radiusM}", p.radiusM in 3.0..40.0)
    }

    @org.junit.Test fun standingStillNeverClaimsADirection() {
        var m: MapItem? = null
        for (k in 0 until 20) m = MapAgg.merge(m, Layer.BLE, "A", "Tag", "other", null, "", -70 - k % 3, 1.0, 2.0, k * 5.0)
        org.junit.Assert.assertEquals(com.hunt.core.map.PlaceKind.NEAR, m!!.place.kind)
    }

    @org.junit.Test fun aBadGpsFixCantDragThePosition() {
        val good = walkPast(5.0, -60.0, 60.0)
        val bad = MapAgg.merge(good, Layer.BLE, "A", "Tag", "other", null, "", -40, 400 / mPerDeg, 400 / mPerDeg, 999.0, goodFix = false, accM = 200.0)
        org.junit.Assert.assertEquals(good.place.lat, bad.place.lat, 1e-9)
        org.junit.Assert.assertEquals(good.place.lon, bad.place.lon, 1e-9)
        org.junit.Assert.assertTrue(bad.readings.size <= MapAgg.MAX_READINGS)
    }

    @org.junit.Test fun droneCoordinatesBeatAnyEstimate() {
        val m = MapAgg.merge(null, Layer.BLE, "D", "Remote ID", "remote_id", null, "", -80, 1.0, 2.0, 1.0, exactLat = -33.86, exactLon = 151.2)
        val later = MapAgg.merge(m, Layer.BLE, "D", "Remote ID", "remote_id", null, "", -70, 1.1, 2.1, 9.0)
        org.junit.Assert.assertEquals(com.hunt.core.map.PlaceKind.EXACT, later.place.kind)
        org.junit.Assert.assertEquals(-33.86, later.drawLat, 1e-9)
    }

    @org.junit.Test fun aReadingIsPlacedWhereThePhoneWasWhenItWasHeard() {
        val track = listOf(MapAgg.Fix(100.0, 1.0, 2.0, 5.0), MapAgg.Fix(110.0, 1.001, 2.0, 9.0))
        val p = MapAgg.positionAt(track, 105.0)!!
        org.junit.Assert.assertEquals(1.0005, p.lat, 1e-9)
        org.junit.Assert.assertEquals(9.0, p.accM, 1e-9)
        org.junit.Assert.assertNull("no GPS at all", MapAgg.positionAt(emptyList(), 130.0))
    }

    @org.junit.Test fun aStandingPhoneKeepsCapturing() {
        val track = listOf(MapAgg.Fix(100.0, 1.0, 2.0, 5.0))                     // no new fixes: the phone hasn't moved
        val soon = MapAgg.positionAt(track, 280.0)!!
        org.junit.Assert.assertEquals(5.0, soon.accM, 1e-9)
        org.junit.Assert.assertTrue("usable for the estimate", soon.accM <= MapAgg.MAX_FIX_M)
        val late = MapAgg.positionAt(track, 100.0 + MapAgg.STILL_S + 600)!!
        org.junit.Assert.assertEquals("still captured, but can't move the estimate", MapAgg.UNUSABLE_ACC_M, late.accM, 1e-9)
        val gap = MapAgg.positionAt(listOf(MapAgg.Fix(100.0, 1.0, 2.0, 5.0), MapAgg.Fix(400.0, 3.0, 4.0, 5.0)), 250.0)!!
        org.junit.Assert.assertEquals("stood still until it moved again", 1.0, gap.lat, 1e-9)
    }

    @org.junit.Test fun readingsSurviveSaving() {
        val r = listOf(com.hunt.core.map.Reading(-33.861234, 151.209876, -71, 12.0))
        org.junit.Assert.assertEquals(r, MapAgg.readingsFromText(MapAgg.readingsToText(r)))
        org.junit.Assert.assertTrue(MapAgg.readingsFromText(null).isEmpty())
    }

    @org.junit.Test fun crashedSessionIsRecoveredOnNextLaunch() {
        val dirs = listOf("20261121-100000", "20261122-192934", "20261123-111227")
        val imported = setOf("20261121-100000")
        // 20261122-192934 crashed before clean close -> not in imported -> must be recovered.
        // 20261123-111227 is the currently running session -> must be skipped now (and NOT marked imported).
        org.junit.Assert.assertEquals(listOf("20261122-192934"), MapAgg.sessionsToImport(dirs, imported, "20261123-111227"))
    }

    @org.junit.Test fun crashRecoveryDoesNotDuplicateFlushedEvents() {
        val e1 = com.hunt.core.map.MapEvent(100.0, "drone_ble", "LOUD", "Drone", 2400.0, -60.0, -33.8, 151.0, "", "", "", "AA:BB")
        val e2 = com.hunt.core.map.MapEvent(120.0, "tracker_burst", "NOTE", "Tracker", 920.0, -50.0, -33.8, 151.0, "", "", "", "T1")
        val fresh = MapAgg.dedupeEvents(listOf(e1), listOf(e1, e2))
        org.junit.Assert.assertEquals(listOf(e2), fresh)
    }

    @org.junit.Test fun anonymousPhonesBecomeOneRowButThreatsStaySeparate() {
        val phones = (1..5).map { MapAgg.merge(null, Layer.BLE, "P$it", "Apple iPhone / iPad / Mac", "apple", null, "", -60 - it, 1.0, 2.0, it.toDouble(), group = "Phones & computers") }
        val tags = (1..2).map { MapAgg.merge(null, Layer.BLE, "T$it", "Tile tracker", "notice", null, "", -70, 1.0, 2.0, 1.0, group = "Trackers") }
        val rows = MapAgg.dbRows(phones + tags, MapAgg.DbSort.NEWEST)
        org.junit.Assert.assertEquals(3, rows.size)
        org.junit.Assert.assertEquals(5, rows.first { it.rep.label.startsWith("Apple") }.addresses)
    }

    @org.junit.Test fun distanceAndBearingComputeAndFormatCleanly() {
        // 111.32 m directly North
        val (dN, bN) = MapAgg.distanceBearing(0.0, 0.0, 0.001, 0.0)
        assertEquals(111.32, dN, 1.0)
        assertEquals(0.0, bN, 1.0)
        assertEquals("~111 m N", MapAgg.formatDistanceBearing(dN, bN))

        // ~1.57 km Northeast
        val (dNE, bNE) = MapAgg.distanceBearing(0.0, 0.0, 0.01, 0.01)
        assertEquals(1574.3, dNE, 10.0)
        assertEquals(45.0, bNE, 1.0)
        assertEquals("~1.6 km NE", MapAgg.formatDistanceBearing(dNE, bNE))

        // Very close (<5 m)
        assertEquals("<5 m", MapAgg.formatDistanceBearing(2.3, 180.0))

        // Directly West (270 deg)
        val (dW, bW) = MapAgg.distanceBearing(-33.8, 151.0, -33.8, 150.999)
        assertTrue("west distance $dW", dW in 85.0..105.0)
        assertEquals(270.0, bW, 1.5)
        assertTrue(MapAgg.formatDistanceBearing(dW, bW).endsWith(" W"))
    }

    @org.junit.Test fun threatsOnlyPresetHidesEverydayAndKeepsThreats() {
        val h = MapAgg.threatsOnlyHidden()
        assertTrue(MapAgg.isThreatsOnly(h))
        assertTrue(com.hunt.core.detect.Category.PHONES.name in h)
        assertTrue(com.hunt.core.detect.Category.ROUTERS.name in h)
        assertTrue(com.hunt.core.detect.Category.TOWERS.name in h)
        assertTrue(com.hunt.core.detect.Category.DRONES.name !in h)
        assertTrue(com.hunt.core.detect.Category.TRACKERS.name !in h)
        assertTrue(com.hunt.core.detect.Category.FAKE_CELLS.name !in h)
        assertTrue(!MapAgg.isThreatsOnly(emptySet()))
        // If every category is hidden (including threats), it is NOT threats-only focus.
        val allHidden = com.hunt.core.detect.Category.entries.map { it.name }.toSet()
        assertTrue(!MapAgg.isThreatsOnly(allHidden))
    }

    @org.junit.Test fun fiveNewCategoriesMapAndHideInThreatsOnly() {
        val newGroups = listOf("Health & medical", "Locks & access", "Retail & POS", "Tools & trade", "Solar & energy")
        for (g in newGroups) assertTrue("Expected real category group: $g", com.hunt.core.detect.Category.isGroup(g))
        assertEquals("Health & medical", MapAgg.bleGroupFor("other", "ResMed AirSense 11 CPAP"))
        assertEquals("Locks & access", MapAgg.bleGroupFor("other", "Inner Range access control"))
        assertEquals("Retail & POS", MapAgg.bleGroupFor("other", "VusionGroup electronic shelf label"))
        assertEquals("Tools & trade", MapAgg.bleGroupFor("other", "Milwaukee ONE-KEY drill"))
        assertEquals("Solar & energy", MapAgg.bleGroupFor("other", "REDARC RedVision 4WD power"))
        val hidden = MapAgg.threatsOnlyHidden()
        assertTrue(com.hunt.core.detect.Category.MEDICAL.name in hidden)
        assertTrue(com.hunt.core.detect.Category.LOCKS.name in hidden)
        assertTrue(com.hunt.core.detect.Category.RETAIL.name in hidden)
        assertTrue(com.hunt.core.detect.Category.TOOLS.name in hidden)
        assertTrue(com.hunt.core.detect.Category.ENERGY.name in hidden)

        // Historical captures stored under older broad groups automatically upgrade into the new specific categories.
        val oldLock = MapAgg.merge(null, Layer.BLE, "L1", "Schlage smart lock", "other", null, "", -65, 1.0, 2.0, 10.0, group = "Smart home")
        assertEquals(com.hunt.core.detect.Category.LOCKS, oldLock.category)
        val oldCpap = MapAgg.merge(null, Layer.BLE, "M1", "ResMed AirSense 11", "other", null, "", -65, 1.0, 2.0, 10.0, group = "Watches & fitness")
        assertEquals(com.hunt.core.detect.Category.MEDICAL, oldCpap.category)
        val oldSolar = MapAgg.merge(null, Layer.BLE, "E1", "Victron SmartSolar MPPT", "other", null, "", -65, 1.0, 2.0, 10.0, group = "Smart home")
        assertEquals(com.hunt.core.detect.Category.ENERGY, oldSolar.category)
    }

    @org.junit.Test fun perDeviceMapVisibilityOverridesCategoryToggle() {
        val cat = com.hunt.core.detect.Category.ROUTERS
        val k1 = MapAgg.key(Layer.WIFI, "AA:BB:CC:80:7a:80")
        val k2 = MapAgg.key(Layer.WIFI, "AA:BB:CC:09:cd:67")
        // Category ON, k1 specifically hidden -> k1 hidden, k2 visible
        assertTrue(!MapAgg.isItemVisible(k1, cat, emptySet(), setOf(k1), emptySet()))
        assertTrue(MapAgg.isItemVisible(k2, cat, emptySet(), setOf(k1), emptySet()))
        // Category OFF, k1 specifically pinned ON -> k1 visible, k2 hidden
        assertTrue(MapAgg.isItemVisible(k1, cat, setOf(cat.name), emptySet(), setOf(k1)))
        assertTrue(!MapAgg.isItemVisible(k2, cat, setOf(cat.name), emptySet(), setOf(k1)))
        // Grouped DbRow exposes all underlying device keys for toggling
        val p1 = MapAgg.merge(null, Layer.BLE, "P1", "Apple iPhone / iPad / Mac", "apple", null, "", -60, 1.0, 2.0, 1.0, group = "Phones & tablets")
        val p2 = MapAgg.merge(null, Layer.BLE, "P2", "Apple iPhone / iPad / Mac", "apple", null, "", -65, 1.0, 2.0, 2.0, group = "Phones & tablets")
        val row = MapAgg.dbRows(listOf(p1, p2), MapAgg.DbSort.NEWEST).single()
        assertEquals(setOf(MapAgg.key(Layer.BLE, "P1"), MapAgg.key(Layer.BLE, "P2")), row.keys.toSet())
    }

    @org.junit.Test fun trilaterationPinpointsOffRoadBuildingTransmitterRegardlessOfUnknownTxPower() {
        // Transmitter sits inside a house at (east=0m, north=22m) with unknown high TX power (-36 dBm @ 1m, n=2.7).
        // Phone walks an L-shape along two streets (never enters the house; closest approach is 22 m away!).
        val trueE = 0.0; val trueN = 22.0
        val p0Unknown = -36.0; val nExp = 2.7
        fun simRssi(e: Double, n: Double): Int {
            val d = kotlin.math.sqrt((e - trueE) * (e - trueE) + (n - trueN) * (n - trueN) + 4.0)
            return kotlin.math.round(p0Unknown - 10.0 * nExp * kotlin.math.log10(d)).toInt()
        }
        var item: MapItem? = null; var t = 0.0
        // Walk east along South street (y = 0)
        for (e in -40..36 step 8) {
            item = MapAgg.merge(item, Layer.WIFI, "W-HOUSE", "InsideRouter", "ap", null, "",
                simRssi(e.toDouble(), 0.0), 0.0 / mPerDeg, e.toDouble() / mPerDeg, t, accM = 6.0)
            t += 3.0
        }
        // Turn north along East street (x = 36)
        for (n in 8..48 step 8) {
            item = MapAgg.merge(item, Layer.WIFI, "W-HOUSE", "InsideRouter", "ap", null, "",
                simRssi(36.0, n.toDouble()), n.toDouble() / mPerDeg, 36.0 / mPerDeg, t, accM = 6.0)
            t += 3.0
        }
        val p = item!!.place
        assertEquals(PlaceKind.LIKELY, p.kind)
        assertEquals(PlaceMethod.TRILATERATED, p.method)
        val estN = p.lat * mPerDeg; val estE = p.lon * mPerDeg
        val errM = kotlin.math.hypot(estE - trueE, estN - trueN)
        assertTrue("Expected trilaterated house position within 5 m of (0,22), got ($estE, $estN) err=$errM m", errM < 5.0)
        assertTrue("Expected tight fit residual < 2 dB, got ${p.fitErrorDb}", p.fitErrorDb < 2.0)
    }

    @org.junit.Test fun spatialBucketingPreservesFlankAnglesWhenStandingStillAtPeak() {
        val trueE = 0.0; val trueN = 0.0
        fun simRssi(e: Double, n: Double): Int {
            val d = kotlin.math.sqrt(e * e + n * n + 4.0)
            return kotlin.math.round(-52.0 - 25.0 * kotlin.math.log10(d)).toInt()
        }
        var item: MapItem? = null; var t = 0.0
        // Walk around all 4 sides of the target
        val ring = listOf(-20.0 to 0.0, 20.0 to 0.0, 0.0 to -20.0, 0.0 to 20.0, 15.0 to 15.0, -15.0 to -15.0)
        for ((e, n) in ring) {
            item = MapAgg.merge(item, Layer.BLE, "B-TAG", "Tracker", "tracker", null, "",
                simRssi(e, n), n / mPerDeg, e / mPerDeg, t, accM = 5.0)
            t += 3.0
        }
        // Now stand still at one corner (10 m East) for 30 repeated strong hearings!
        for (k in 0 until 30) {
            item = MapAgg.merge(item, Layer.BLE, "B-TAG", "Tracker", "tracker", null, "",
                simRssi(10.0, 0.0) + (k % 2), 0.0 / mPerDeg, 10.0 / mPerDeg, t, accM = 5.0)
            t += 3.0
        }
        val resolved = item!!
        val p = resolved.place
        assertTrue("Spatial bucketing must keep all distinct angles (>=6), got ${resolved.readings.size}", resolved.readings.size >= 6)
        assertEquals(PlaceMethod.TRILATERATED, p.method)
        val errM = kotlin.math.hypot(p.lon * mPerDeg - trueE, p.lat * mPerDeg - trueN)
        assertTrue("Standing at one corner must not drag trilateration away (err=$errM m)", errM < 5.0)
    }

    @org.junit.Test fun huberRobustnessResistsSingleMultipathSpike() {
        fun simRssi(e: Double, n: Double): Int {
            val d = kotlin.math.sqrt(e * e + n * n + 4.0)
            return kotlin.math.round(-55.0 - 25.0 * kotlin.math.log10(d)).toInt()
        }
        var item: MapItem? = null; var t = 0.0
        val pts = listOf(
            -18.0 to 0.0, 18.0 to 0.0, 0.0 to -18.0, 0.0 to 18.0,
            -12.0 to 12.0, 12.0 to -12.0, 12.0 to 12.0, -12.0 to -12.0,
        )
        for ((e, n) in pts) {
            item = MapAgg.merge(item, Layer.BLE, "B-ROBUST", "Beacon", "other", null, "",
                simRssi(e, n), n / mPerDeg, e / mPerDeg, t, accM = 5.0)
            t += 3.0
        }
        // Inject one nasty +18 dB multipath spike 45 m away
        val spiked = MapAgg.merge(item, Layer.BLE, "B-ROBUST", "Beacon", "other", null, "",
            simRssi(45.0, 0.0) + 18, 0.0 / mPerDeg, 45.0 / mPerDeg, t, accM = 12.0)
        val p = spiked.place
        assertEquals(PlaceMethod.TRILATERATED, p.method)
        val errM = kotlin.math.hypot(p.lon * mPerDeg, p.lat * mPerDeg)
        assertTrue("Single multipath spike should not wreck trilateration (err=$errM m)", errM < 7.0)
    }

    @org.junit.Test fun wifiAndAircraftCategoriesMapStrictlyAcrossAllDomains() {
        assertEquals(com.hunt.core.detect.Category.DRONES, MapAgg.wifiCategory("drone", "DJI-Mavic"))
        assertEquals(com.hunt.core.detect.Category.FLEET, MapAgg.wifiCategory("fleet", "Geotab-WiFi"))
        assertEquals(com.hunt.core.detect.Category.HACKING, MapAgg.wifiCategory("ap", "WiFi Pineapple"))
        assertEquals(com.hunt.core.detect.Category.PLATE_READERS, MapAgg.wifiCategory("alpr", "Flock-AP"))
        assertEquals(com.hunt.core.detect.Category.HOTSPOTS, MapAgg.wifiCategory("ap", "Alex iPhone", "Phone hotspot"))
        assertEquals(com.hunt.core.detect.Category.HIDDEN_NETS, MapAgg.wifiCategory("ap", "(hidden network)"))
        assertEquals(com.hunt.core.detect.Category.ROUTERS, MapAgg.wifiCategory("ap", "HomeNet"))

        val civil = MapAgg.merge(null, Layer.AIRCRAFT, "7C5100", "QFA512 (7C5100)", "aircraft", "Australia", "32,000 ft", -28, -27.4, 153.0, 10.0, exactLat = -27.4, exactLon = 153.0)
        val police = MapAgg.merge(null, Layer.AIRCRAFT, "7C4F2A", "POLAIR1 (7C4F2A)", "aircraft_police", "Australia", "1,400 ft", -18, -27.4, 153.0, 10.0, exactLat = -27.4, exactLon = 153.0)
        val mil = MapAgg.merge(null, Layer.AIRCRAFT, "7CF8A2", "ASY01 (7CF8A2)", "aircraft_mil", "Australia (ADF / RAAF)", "18,000 ft", -22, -27.4, 153.0, 10.0, exactLat = -27.4, exactLon = 153.0)
        assertEquals(com.hunt.core.detect.Category.AIRCRAFT, civil.category)
        assertEquals(PlaceMethod.EXACT_GPS, civil.place.method)
        assertEquals(com.hunt.core.detect.Category.POLICE, police.category)
        assertEquals(com.hunt.core.detect.Category.AIRCRAFT_WATCH, mil.category)
    }

    @org.junit.Test fun adaptivePathLossSolvesBothBrickWall5GhzAndOpenFieldBle() {
        // 1. 5 GHz Wi-Fi router deep behind brick walls (steep n = 3.7, P0 = -28 dBm) at (22 m E, 18 m N)
        val trueE = 22.0; val trueN = 18.0
        fun brickRssi(e: Double, n: Double): Int {
            val d = kotlin.math.sqrt((e - trueE) * (e - trueE) + (n - trueN) * (n - trueN) + 4.0)
            return kotlin.math.round(-28.0 - 37.0 * kotlin.math.log10(d)).toInt()
        }
        val walk = listOf(
            0.0 to -20.0, 0.0 to 0.0, 0.0 to 18.0, 0.0 to 36.0, 0.0 to 52.0,
            12.0 to 0.0, 24.0 to 0.0, 38.0 to 0.0, 50.0 to 0.0,
            15.0 to 40.0, 30.0 to 38.0, 45.0 to 25.0,
        )
        var ap: MapItem? = null; var t = 10.0
        for ((e, n) in walk) {
            ap = MapAgg.merge(ap, Layer.WIFI, "5G:BRICK", "Office5G", "ap", null, "5180 MHz",
                brickRssi(e, n), n / mPerDeg, e / mPerDeg, t, accM = 5.0)
            t += 3.0
        }
        val pAp = ap!!.place
        assertEquals(PlaceMethod.TRILATERATED, pAp.method)
        assertTrue("Fitted path-loss n should adapt upward for brick walls (got ${pAp.pathLossN})", pAp.pathLossN > 3.1)
        val errAp = kotlin.math.hypot(pAp.lon * mPerDeg - trueE, pAp.lat * mPerDeg - trueN)
        assertTrue("5 GHz brick-wall AP should pinpoint within 6 m (got $errAp m)", errAp < 6.0)

        // 2. Macro Cell tower 350 m off an L-shaped highway intersection (n = 3.2, z = 25 m)
        val mastE = 350.0; val mastN = 320.0
        fun cellRssi(e: Double, n: Double): Int {
            val d = kotlin.math.sqrt((e - mastE) * (e - mastE) + (n - mastN) * (n - mastN) + 625.0)
            return kotlin.math.round(-10.0 - 32.0 * kotlin.math.log10(d)).toInt()
        }
        val drive = listOf(
            0.0 to -100.0, 0.0 to 100.0, 0.0 to 300.0, 0.0 to 500.0, 0.0 to 700.0,
            150.0 to 0.0, 350.0 to 0.0, 550.0 to 0.0, 750.0 to 0.0,
            700.0 to 250.0, 650.0 to 500.0,
        )
        var cell: MapItem? = null; t = 100.0
        for ((e, n) in drive) {
            cell = MapAgg.merge(cell, Layer.CELL, "4G|50501|1|9", "Telstra 4G", "4G LTE", null, "EARFCN 9410",
                cellRssi(e, n), n / mPerDeg, e / mPerDeg, t, accM = 12.0)
            t += 10.0
        }
        val pCell = cell!!.place
        assertEquals(PlaceMethod.TRILATERATED, pCell.method)
        val errCell = kotlin.math.hypot(pCell.lon * mPerDeg - mastE, pCell.lat * mPerDeg - mastN)
        assertTrue("Off-road cell mast should trilaterate within 65 m (got $errCell m)", errCell < 65.0)
    }

    @org.junit.Test fun straightNorthSouthWalkGivesEastWestTriangulationGuidance() {
        // Walk purely North-South along x = 0 past a device 18 m East -> 1D ALONG_WALK with E or W tip
        var item: MapItem? = null
        for (k in -4..4) {
            val y = k * 10.0
            val d = kotlin.math.hypot(18.0, y)
            val rssi = kotlin.math.round(-45.0 - 25.0 * kotlin.math.log10(d)).toInt()
            item = MapAgg.merge(item, Layer.BLE, "NS-WALK", "Beacon", "other", null, "", rssi, y / mPerDeg, 0.0, k * 3.0 + 50.0, accM = 5.0)
        }
        val p = item!!.place
        assertEquals(PlaceMethod.ALONG_WALK, p.method)
        assertTrue("Straight N-S walk should recommend walking E or W (got '${p.guidance}')", p.guidance.contains("E or W"))
    }

    @org.junit.Test fun trilaterationDoesNotThrowFlatNoisyReadingsFarOffPath() {
        // Flat 2 dB reading span (-86..-88) with wider bestRssi/weakRssi must never cause
        // far-field P0 runaway throwing the pin 150+ m into empty space.
        val baseLat = -27.47000; val baseLon = 153.02000
        val readings = listOf(
            Reading(baseLat + 0.00002, baseLon - 0.00003, -86, 2.0),
            Reading(baseLat - 0.00018, baseLon - 0.00025, -86, 2.0),
            Reading(baseLat + 0.00007, baseLon - 0.00042, -86, 33.0),
            Reading(baseLat + 0.00006, baseLon - 0.00005, -87, 2.0),
            Reading(baseLat - 0.00029, baseLon - 0.00026, -87, 1.0),
            Reading(baseLat + 0.00034, baseLon + 0.00028, -87, 2.0),
            Reading(baseLat - 0.00054, baseLon - 0.00039, -88, 2.0),
            Reading(baseLat + 0.00016, baseLon - 0.00048, -88, 30.0),
            Reading(baseLat - 0.00147, baseLon - 0.00026, -88, 1.0),
            Reading(baseLat + 0.00032, baseLon + 0.00012, -88, 60.0),
        )
        val item = MapItem(
            layer = Layer.WIFI, id = "02:00:00:86:99:4f", label = "TestRouter_5G", kind = "ap",
            vendor = null, detail = "5180 MHz", bestRssi = -83, lat = baseLat, lon = baseLon,
            firstT = 100.0, lastT = 200.0, n = 263, minLat = baseLat - 0.00147, maxLat = baseLat + 0.00034,
            minLon = baseLon - 0.00048, maxLon = baseLon + 0.00028, weakRssi = -89, readings = readings,
        )
        val p = item.place
        val (distFromRaw, _) = MapAgg.distanceBearing(baseLat, baseLon, p.lat, p.lon)
        assertTrue("Flat 2 dB noisy readings must never throw pin far away (was ${distFromRaw.toInt()} m, method=${p.method})", distFromRaw < 60.0)
    }

    @org.junit.Test fun trilaterationDoesNotThrowStrongLocalDeviceFarAway() {
        // Strong local BLE device (best=-52 dBm) with noisy indoor/walk readings
        // must never have P0 runaway throw it 100+ m down the street.
        val baseLat = -27.47000; val baseLon = 153.02000
        val readings = listOf(
            Reading(baseLat - 0.00001, baseLon + 0.00011, -83, 14.0),
            Reading(baseLat + 0.00001, baseLon + 0.00006, -86, 2.0),
            Reading(baseLat + 0.00024, baseLon + 0.00007, -87, 31.0),
            Reading(baseLat + 0.00034, baseLon + 0.00013, -88, 23.0),
            Reading(baseLat + 0.00002, baseLon - 0.00053, -88, 26.0),
            Reading(baseLat + 0.00023, baseLon + 0.00009, -90, 30.0),
            Reading(baseLat + 0.00037, baseLon + 0.00014, -90, 19.0),
            Reading(baseLat - 0.00018, baseLon - 0.00039, -90, 6.0),
            Reading(baseLat + 0.00006, baseLon + 0.00008, -91, 2.0),
            Reading(baseLat - 0.00012, baseLon - 0.00014, -91, 4.0),
            Reading(baseLat + 0.00027, baseLon + 0.00029, -95, 1.0),
        )
        val item = MapItem(
            layer = Layer.BLE, id = "02:00:00:aa:fd:4a", label = "TestWatch", kind = "other",
            vendor = null, detail = "", bestRssi = -52, lat = baseLat, lon = baseLon,
            firstT = 100.0, lastT = 200.0, n = 2632, minLat = baseLat - 0.00018, maxLat = baseLat + 0.00037,
            minLon = baseLon - 0.00053, maxLon = baseLon + 0.00029, weakRssi = -98, readings = readings,
        )
        val p = item.place
        val (distFromRaw, _) = MapAgg.distanceBearing(baseLat, baseLon, p.lat, p.lon)
        assertTrue("Close BLE device must not be thrown 100+ m away (was ${distFromRaw.toInt()} m, method=${p.method})", distFromRaw < 55.0)
    }

    @org.junit.Test fun mergeReadingsPreservesPeakRssiAgainstIndoorFades() {
        val baseLat = -27.47000; val baseLon = 153.02000
        var item = MapAgg.merge(null, Layer.WIFI, "02:00:00:64:97:c9", "HomeAP", "ap", null, "", -57, baseLat, baseLon, 10.0, accM = 5.0)
        // Repeated weaker multipath fades in the same 6 m cell (even with tighter accM) must not crush the -57 peak down to -76.
        for (k in 1..12) {
            item = MapAgg.merge(item, Layer.WIFI, "02:00:00:64:97:c9", "HomeAP", "ap", null, "", -78, baseLat, baseLon, 10.0 + k * 5.0, accM = 1.5)
        }
        val topReading = item.readings.maxOf { it.rssi }
        assertTrue("Peak reading inside cell should stay near -57 dBm, got $topReading", topReading >= -62)
    }

    @org.junit.Test fun mobileDeviceSeenAcrossTownsIsNotAveragedIntoEmptySpace() {
        // Mobile Wi-Fi router seen in two towns ~15 km apart at -84 and -86 dBm.
        var item: MapItem? = null
        item = MapAgg.merge(item, Layer.WIFI, "02:00:00:84:38:1e", "MobileRouter", "ap", null, "", -84, -27.47000, 153.02000, 10.0, accM = 4.0)
        item = MapAgg.merge(item, Layer.WIFI, "02:00:00:84:38:1e", "MobileRouter", "ap", null, "", -85, -27.46993, 153.01998, 20.0, accM = 4.0)
        item = MapAgg.merge(item, Layer.WIFI, "02:00:00:84:38:1e", "MobileRouter", "ap", null, "", -86, -27.40920, 152.88510, 1000.0, accM = 4.0)
        item = MapAgg.merge(item, Layer.WIFI, "02:00:00:84:38:1e", "MobileRouter", "ap", null, "", -86, -27.40927, 152.88515, 1010.0, accM = 4.0)
        val p = item.place
        val (dTownA, _) = MapAgg.distanceBearing(-27.47000, 153.02000, p.lat, p.lon)
        val (dTownB, _) = MapAgg.distanceBearing(-27.40920, 152.88510, p.lat, p.lon)
        assertTrue("Mobile device must place near an actual sighting, not halfway between towns (dA=${dTownA.toInt()}m, dB=${dTownB.toInt()}m)",
            minOf(dTownA, dTownB) < 60.0)
    }

    @org.junit.Test fun badInitialFixIsNotPromotedAndDoesNotBlockFirstGoodFix() {
        val firstBad = MapAgg.merge(null, Layer.BLE, "BAD1", "Dev", "other", null, "", -50, -27.36000, 152.90000, 10.0, goodFix = false, accM = 9999.0)
        val secondGood = MapAgg.merge(firstBad, Layer.BLE, "BAD1", "Dev", "other", null, "", -70, -27.47000, 153.02000, 20.0, goodFix = true, accM = 4.0)
        assertEquals(1, secondGood.readings.size)
        assertEquals(-27.47000, secondGood.lat, 1e-6)
        assertEquals(-27.47000, secondGood.place.lat, 1e-6)
    }

    @org.junit.Test fun pruneOutlierReadingsDropsFarJumpsAndKeepsCoherentLocalCluster() {
        val readings = listOf(
            Reading(-27.47000, 153.02000, -62, 3.0),
            Reading(-27.47005, 153.02005, -68, 3.0),
            Reading(-27.46995, 153.01995, -72, 4.0),
            Reading(-27.41000, 152.88500, -85, 5.0), // 15 km away
            Reading(-27.47680, 153.02000, -90, 5.0), // 750 m away
        )
        val dirty = MapItem(
            Layer.WIFI, "02:00:00:5a:fb:7f", "Router", "ap", null, "", -62, -27.47000, 153.02000,
            10.0, 200.0, 10, minLat = -27.47680, maxLat = -27.41000, minLon = 152.88500, maxLon = 153.02005,
            weakRssi = -90, readings = readings,
        )
        val cleaned = MapAgg.pruneOutlierReadings(dirty)
        assertEquals(3, cleaned.readings.size)
        assertTrue(cleaned.readings.all { MapAgg.distanceBearing(-27.47000, 153.02000, it.lat, it.lon).first < 50.0 })
    }

    @org.junit.Test fun positionAtMarksMovingLongGapUnusable() {
        // Driving 670 m during a 35 s GPS dropout must NOT stamp mid-gap sightings as goodFix.
        val track = listOf(
            MapAgg.Fix(100.0, -27.47000, 153.02000, 3.0),
            MapAgg.Fix(135.0, -27.47600, 153.02000, 3.0),
        )
        val mid = MapAgg.positionAt(track, 117.5)!!
        assertEquals(MapAgg.UNUSABLE_ACC_M, mid.accM, 0.0)
    }

    @org.junit.Test fun collapseMapClutterMergesRotatingGenericBleWhilePreservingNamedAndThreats() {
        val baseLat = -27.47000; val baseLon = 153.02000
        val genericPhones = (1..15).map { i ->
            // Mix of BLE NRPA (0x04, bit 1 = 0) and BLE RPA (0x52, bit 1 = 1) — both rotate every ~15 min.
            val b0 = if (i % 2 == 0) 0x04 else 0x52
            val mac = "%02X:11:22:33:44:%02X".format(b0, i)
            MapAgg.merge(null, Layer.BLE, mac, "Google / Android device", "other", null, "", -70 - (i % 10),
                baseLat + i * 0.00001, baseLon + i * 0.00001, 100.0 + i, group = if (i % 3 == 0) "Other named devices" else "Phones & tablets")
        }
        val named = MapAgg.merge(null, Layer.BLE, "52:AA:BB:BE:5F:98", "JBL Flip 6", "other", "Harman", "", -65, baseLat, baseLon, 120.0, group = "Headphones & speakers")
        val threat = MapAgg.merge(null, Layer.BLE, "52:AA:BB:22:B8:A0", "AirTag (away from its owner)", "tracker", "Apple", "", -62, baseLat, baseLon, 121.0, group = "Trackers")
        val wifi = MapAgg.merge(null, Layer.WIFI, "02:00:00:cc:48:4f", "HomeNet", "ap", null, "", -60, baseLat, baseLon, 122.0)

        val collapsed = MapAgg.collapseMapClutter(genericPhones + named + threat + wifi)
        // All 15 rotating generic Android pins (NRPA + RPA, legacy Other + Phones) collapse to 1; named, threat, and Wi-Fi stay 1:1 -> 4 total.
        assertEquals(4, collapsed.size)
        assertTrue(collapsed.any { it.id == threat.id })
        assertTrue(collapsed.any { it.id == named.id })
        assertTrue(collapsed.any { it.id == wifi.id })
    }

    @org.junit.Test fun noPayloadBleRebucketsToUnnamedCategory() {
        val legacyOther = MapAgg.merge(null, Layer.BLE, "52:00:00:80:7a:80", "BLE device (no payload)", "other", null, "", -80, 1.0, 2.0, 10.0, group = "Other named devices")
        val legacyPhone = MapAgg.merge(null, Layer.BLE, "52:00:00:09:cd:67", "BLE device (no payload)", "other", null, "", -80, 1.0, 2.0, 10.0, group = "Phones & tablets")
        assertEquals(com.hunt.core.detect.Category.UNNAMED, legacyOther.category)
        assertEquals(com.hunt.core.detect.Category.UNNAMED, legacyPhone.category)
    }

    @org.junit.Test fun cleanMapHidesEmptyAndWeakOneOffsButKeepsThreatsAndRealDevices() {
        fun ble(id: String, label: String, kind: String, rssi: Int) =
            MapAgg.merge(null, Layer.BLE, id, label, kind, null, "", rssi, 1.0, 2.0, 10.0)
        // Hidden from a clean map: no-payload, unknown, and an edge-of-range (<-95 dBm) one-off.
        assertTrue(MapAgg.isHideableNoise(ble("52:00:00:c6:16:2b", "BLE device (no payload)", "other", -70)))
        assertTrue(MapAgg.isHideableNoise(ble("52:00:00:84:02:ad", "Unknown Bluetooth device", "other", -60)))
        assertTrue(MapAgg.isHideableNoise(ble("52:00:00:24:0b:6d", "Apple device", "other", -98)))
        // Always kept: a strong generic phone, and any threat/tracker even when weak or heard once.
        assertTrue(!MapAgg.isHideableNoise(ble("52:00:00:d1:05:ee", "Apple iPhone / iPad / Mac", "other", -40)))
        assertTrue(!MapAgg.isHideableNoise(ble("52:00:00:52:0d:07", "Tile tracker", "tracker", -98)))
        assertTrue(!MapAgg.isHideableNoise(ble("52:00:00:46:0d:0f", "Axon camera", "police", -99)))
    }
}
