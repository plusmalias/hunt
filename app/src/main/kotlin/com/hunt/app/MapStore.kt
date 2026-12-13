package com.hunt.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.hunt.core.engine.Location
import com.hunt.core.engine.LogEntry
import com.hunt.core.map.Layer
import com.hunt.core.map.MapAgg
import com.hunt.core.map.MapEvent
import com.hunt.core.map.MapItem
import com.hunt.core.ident.RemoteId
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The capture map: every Wi-Fi network, Bluetooth device, cell and logged event seen on any walk, with where it was,
 * kept across restarts in files/map.db until cleared in Settings. Merging happens in memory (cheap, any thread);
 * a single background thread loads, imports old sessions and saves changes every 10 s.
 */
class MapStore(ctx: Context, private val currentSession: String?) {
    private val helper = object : SQLiteOpenHelper(ctx, "map.db", null, 3) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE item(k TEXT PRIMARY KEY, layer TEXT, id TEXT, label TEXT, kind TEXT, vendor TEXT, detail TEXT," +
                " best INTEGER, lat REAL, lon REAL, first_t REAL, last_t REAL, n INTEGER, w_lat REAL, w_lon REAL, w_sum REAL, flag TEXT, grp TEXT, adv TEXT," +
                " ex_lat REAL, ex_lon REAL, min_lat REAL, max_lat REAL, min_lon REAL, max_lon REAL, weak INTEGER, fixes TEXT)")
            db.execSQL("CREATE TABLE event(t REAL, kind TEXT, tier TEXT, title TEXT, freq REAL, strength REAL, lat REAL, lon REAL," +
                " detail TEXT, most_likely TEXT, likelihood TEXT, device TEXT)")
            db.execSQL("CREATE TABLE imported(session TEXT PRIMARY KEY)")
        }
        // Only ever adds columns: saved captures are kept.
        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
            if (old < 2) { db.execSQL("ALTER TABLE item ADD COLUMN grp TEXT"); db.execSQL("ALTER TABLE item ADD COLUMN adv TEXT") }
            if (old < 3) for (c in listOf("ex_lat REAL", "ex_lon REAL", "min_lat REAL", "max_lat REAL", "min_lon REAL", "max_lon REAL", "weak INTEGER", "fixes TEXT"))
                db.execSQL("ALTER TABLE item ADD COLUMN $c")
        }
    }
    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "hunt-map").apply { isDaemon = true } }
    private val lock = Any()
    private val items = HashMap<String, MapItem>()
    private val events = ArrayList<MapEvent>()
    private val dirty = HashSet<String>()
    private val newEvents = ArrayList<MapEvent>()
    private val lastMerge = HashMap<String, Double>()
    private val lastMergePos = HashMap<String, Pair<Double, Double>>()
    private val sessionsDir = File(ctx.getExternalFilesDir(null), "sessions")

    /** Start of this run: "This walk" on the map shows what was seen since then. */
    val sessionStart = System.currentTimeMillis() / 1000.0
    /** Bumped when the map should redraw (at most every few seconds while walking). */
    val version = MutableStateFlow(0L)
    @Volatile var loaded = false; private set
    private var lastBump = 0L

    init {
        io.execute { runCatching { load(); importOldSessions() }.onFailure { android.util.Log.e("Hunt", "map load failed", it) }; loaded = true; bump(true) }
        io.scheduleWithFixedDelay({ runCatching { flush() }.onFailure { android.util.Log.e("Hunt", "map save failed", it) } }, 10, 10, TimeUnit.SECONDS)
    }

    private fun bump(now: Boolean) {
        val ms = System.currentTimeMillis()
        if (now || ms - lastBump > 4000) { lastBump = ms; version.value = version.value + 1 }
    }

    // Recent GPS fixes (oldest first): a device is placed where the phone was when it was heard, not where it is now.
    private val recentFixes = ArrayDeque<MapAgg.Fix>()

    /** Every GPS fix, as it arrives. */
    fun fix(t: Double, l: Location) = synchronized(lock) {
        recentFixes.addLast(MapAgg.Fix(t, l.lat, l.lon, l.accM))
        while (recentFixes.size > 1 && t - recentFixes.first().t > 90) recentFixes.removeFirst()   // the newest always stays
    }

    /** One sensor poll: everything the phone radios heard since the last one, each at the position it was heard from. */
    fun observe(t: Double, loc: Location?, s: SensorState, mine: Set<String>) {
        if (loc == null || loc.accM > 100) return              // no fix / a coarse network fix would misplace everything
        val recentMs = System.currentTimeMillis() - 15_000
        var changed = false
        synchronized(lock) {
            val track = recentFixes.toList().ifEmpty { listOf(MapAgg.Fix(t, loc.lat, loc.lon, loc.accM)) }
            for (d in s.ble) {
                if (d.lastSeen < recentMs || d.addr in mine) continue
                val heard = d.lastSeen / 1000.0
                val at = MapAgg.positionAt(track, heard) ?: continue
                if (put(Layer.BLE, d.addr, d.label, d.kind, d.vendor, d.detail, d.rssi, at, heard, null, d.group, d.adv, d.rid)) changed = true
                Hub.locate.observe(d.addr, d.rssi, at.lat, at.lon, at.accM, d.lastSeen)
                d.rid?.let { if (pilot(d.addr, it, d.rssi, at, heard)) changed = true }
            }
            for (w in s.wifi) {
                if (w.bssid.isEmpty() || w.bssid in mine || w.seenMs < recentMs) continue   // an old scan result: not heard from here
                val ssid = w.ssid.ifEmpty { "(hidden network)" }
                val heard = w.seenMs / 1000.0
                val at = MapAgg.positionAt(track, heard) ?: continue
                if (put(Layer.WIFI, w.bssid, w.label ?: ssid, w.kind ?: "ap", w.vendor,
                        listOfNotNull(w.ident, "“$ssid” · ${w.bssid} · ${w.centreMHz.toInt()} MHz").joinToString("\n"), w.rssi, at, heard, null, rid = w.rid)) changed = true
                w.rid?.let { if (pilot(w.bssid, it, w.rssi, at, heard)) changed = true }
            }
            val here = MapAgg.Fix(t, loc.lat, loc.lon, loc.accM)
            for (c in s.cells) {
                val id = cellId(c) ?: continue
                val flag = MapAgg.cellFlag(c.rat, c.mccMnc, c.serving, s.roaming, c.earfcnInt)
                val key = MapAgg.key(Layer.CELL, id)
                val wasFlagged = items[key]?.flag != null
                val band = c.bandLabel?.let { " · $it" } ?: ""
                val ta = c.timingAdvance?.let { " · TA $it (~${(it * 78.12).toInt()} m)" } ?: ""
                if (put(Layer.CELL, id, "${MapAgg.network(c.mccMnc)} ${c.rat}", c.rat, null,
                        "TAC/LAC ${c.tacLac} · cell ${c.cellId} · ${c.pciPsc} · ${c.channel}$band$ta", c.dbm, here, t, flag)) changed = true
                if (flag != null && !wasFlagged) {
                    val e = MapEvent(t, "cell_sim", "LOUD", "Possible cell-site simulator", 0.0, c.dbm.toDouble(), loc.lat, loc.lon,
                        "$flag. ${MapAgg.network(c.mccMnc)} ${c.rat}, TAC/LAC ${c.tacLac}, cell ${c.cellId}, ${c.channel}, ${c.dbm} dBm.",
                        "", "", id)
                    events += e; newEvents += e; changed = true
                }
            }
        }
        if (changed) bump(false)
    }

    /**
     * Ingest live Wi-Fi / BLE captures from the ESP32 Marauder into the capture map, stamped with interpolated GPS
     * (ESP GPS if present, else phone GPS). Unthrottled 2.4 GHz promiscuous captures tighten wardrive localization
     * while preserving richer phone-side WPS/IE fingerprints and threat kinds.
     */
    fun observeEsp(
        t: Double,
        loc: Location?,
        wifi: List<com.hunt.core.marauder.EspWifiCapture>,
        ble: List<com.hunt.core.marauder.EspBleCapture>,
        mine: Set<String>,
    ) {
        if (loc == null || loc.accM > 100 || (wifi.isEmpty() && ble.isEmpty())) return
        val recentMs = System.currentTimeMillis() - 15_000
        var changed = false
        synchronized(lock) {
            val track = recentFixes.toList().ifEmpty { listOf(MapAgg.Fix(t, loc.lat, loc.lon, loc.accM)) }
            for (w in wifi) {
                if (w.bssid.isEmpty() || w.bssid in mine || w.seenMs < recentMs) continue
                val ssid = w.ssid.ifEmpty { "(hidden network)" }
                val heard = w.seenMs / 1000.0
                val at = MapAgg.positionAt(track, heard) ?: continue
                val detail = "“$ssid” · ${w.bssid} · ch${w.channel} (${w.freqMHz.toInt()} MHz) · ESP32"
                if (put(Layer.WIFI, w.bssid, w.label ?: ssid, w.kind ?: "ap", w.vendor, detail, w.rssi, at, heard, null)) changed = true
            }
            for (b in ble) {
                if (b.id.isEmpty() || b.id in mine || b.seenMs < recentMs) continue
                val heard = b.seenMs / 1000.0
                val at = MapAgg.positionAt(track, heard) ?: continue
                val grp = com.hunt.core.map.MapAgg.bleGroupFor(b.kind, b.label)
                if (put(Layer.BLE, b.id, b.label, b.kind, b.vendor, b.detail, b.rssi, at, heard, null, grp)) changed = true
                if (':' in b.id) Hub.locate.observe(b.id, b.rssi, at.lat, at.lon, at.accM, b.seenMs)
            }
        }
        if (changed) bump(false)
    }

    /** Ingest opt-in Bluetooth Classic (BR/EDR) inquiry hits into the persistent capture map + LocateTracker. */
    fun observeClassic(
        t: Double,
        loc: Location?,
        classic: List<ClassicDev>,
        mine: Set<String>,
    ) {
        if (loc == null || loc.accM > 100 || classic.isEmpty()) return
        val recentMs = System.currentTimeMillis() - 90_000
        var changed = false
        synchronized(lock) {
            val track = recentFixes.toList().ifEmpty { listOf(MapAgg.Fix(t, loc.lat, loc.lon, loc.accM)) }
            for (d in classic) {
                if (d.mac.isEmpty() || d.mac in mine || d.lastMs < recentMs) continue
                val heard = d.lastMs / 1000.0
                val at = MapAgg.positionAt(track, heard, stillS = 60.0) ?: MapAgg.Fix(t, loc.lat, loc.lon, loc.accM)
                val grp = MapAgg.bleGroupFor(d.kind, d.label)
                val vendor = com.hunt.core.ident.Vendors.ouiName(d.mac)
                val detail = "Classic BR/EDR · ${d.cls}" + (d.name?.takeIf { it.isNotBlank() && it != d.label }?.let { " · “$it”" } ?: "")
                if (put(Layer.BLE, d.mac, d.label, d.kind, vendor, detail, d.rssi, at, heard, null, grp)) changed = true
                Hub.locate.observe(d.mac, d.rssi, at.lat, at.lon, at.accM, d.lastMs)
            }
        }
        if (changed) bump(false)
    }

    /**
     * Record positioned 1090 MHz ADS-B aircraft in the capture map (Layer.AIRCRAFT) using the aircraft's own
     * broadcast GPS coordinates (exactLat/exactLon), so flights persist across walk history and GeoJSON/KML exports.
     */
    fun observeAircraft(t: Double, aircraft: List<com.hunt.core.adsb.Aircraft>) {
        if (aircraft.isEmpty()) return
        var changed = false
        synchronized(lock) {
            for (ac in aircraft) {
                val lat = ac.lat ?: continue
                val lon = ac.lon ?: continue
                val kind = when {
                    ac.role == com.hunt.core.adsb.AircraftRole.POLICE -> "aircraft_police"
                    ac.circling || ac.emergency != com.hunt.core.adsb.EmergencyStatus.NONE -> "aircraft_orbit"
                    ac.role == com.hunt.core.adsb.AircraftRole.MILITARY -> "aircraft_mil"
                    ac.role == com.hunt.core.adsb.AircraftRole.ROTORCRAFT -> "aircraft_heli"
                    else -> "aircraft"
                }
                val label = if (ac.callsign.isNotEmpty()) "${ac.callsign} (${ac.icao})" else "Aircraft ${ac.icao}"
                val detail = listOfNotNull(
                    ac.role.label,
                    ac.country.ifEmpty { null },
                    ac.telemetryLine().ifEmpty { null },
                ).joinToString(" · ")
                val flag = when {
                    ac.emergency != com.hunt.core.adsb.EmergencyStatus.NONE -> "Emergency: ${ac.emergency.label}"
                    ac.circling -> "Circling overhead"
                    else -> null
                }
                val rssiInt = ac.levelDbfs.toInt().coerceIn(-120, 0)
                val key = MapAgg.key(Layer.AIRCRAFT, ac.icao)
                val dt = t - (lastMerge[key] ?: 0.0)
                if (dt < 4.0) continue
                lastMerge[key] = t
                lastMergePos[key] = lat to lon
                items[key] = MapAgg.merge(
                    items[key], Layer.AIRCRAFT, ac.icao, label, kind, ac.country.ifEmpty { null },
                    detail, rssiInt, lat, lon, t, flag = flag, group = ac.role.label,
                    goodFix = true, exactLat = lat, exactLon = lon, accM = 15.0,
                )
                dirty += key
                changed = true
            }
        }
        if (changed) bump(false)
    }

    companion object {
        /** The store's cell id: the real tower identity, or for a 2G cell without one its channel + BSIC (still evidence). */
        fun cellId(c: CellObs): String? = when {
            MapAgg.validCellId(c.cellId) -> MapAgg.cellKey(c.rat, c.mccMnc, c.tacLac, c.cellId)
            c.rat.startsWith("2G") -> MapAgg.cellKey(c.rat, c.mccMnc, c.channel, c.pciPsc)
            else -> null
        }
    }

    /** A drone's Remote ID also gives its pilot's position: a second point on the map. */
    private fun pilot(id: String, r: RemoteId.Rid, rssi: Int, at: MapAgg.Fix, t: Double): Boolean {
        val lat = r.pilotLat ?: return false; val lon = r.pilotLon ?: return false
        return put(Layer.BLE, "$id|pilot", "Drone pilot: ${r.title}", "remote_id", null, "Position broadcast by the drone.", rssi, at, t, null, "Drones", "",
            RemoteId.Rid(r.title, r.detail, r.serial, lat, lon))
    }

    private fun put(layer: Layer, id: String, label: String, kind: String, vendor: String?, detail: String, rssi: Int,
                    loc: MapAgg.Fix, t: Double, flag: String?, group: String = "", adv: String = "", rid: RemoteId.Rid? = null): Boolean {
        val key = MapAgg.key(layer, id)
        // Merge whenever >= 2 s elapsed OR phone moved >= 6 m since last hearing (so driving/walking captures tight spatial contours).
        val dt = t - (lastMerge[key] ?: 0.0)
        val prevPos = lastMergePos[key]
        val movedM = if (prevPos != null) MapAgg.distanceBearing(prevPos.first, prevPos.second, loc.lat, loc.lon).first else 999.0
        if (dt < 2.0 && movedM < 6.0) return false
        lastMerge[key] = t
        lastMergePos[key] = loc.lat to loc.lon
        if (lastMerge.size > 20000) {
            val stale = lastMerge.filterValues { t - it > 60 }.keys
            lastMerge.keys.removeAll(stale)
            lastMergePos.keys.removeAll(stale)
        }
        items[key] = MapAgg.merge(items[key], layer, id, label, kind, vendor, detail, rssi, loc.lat, loc.lon, t, flag, group, adv,
            goodFix = loc.accM <= MapAgg.MAX_FIX_M, exactLat = rid?.lat ?: 0.0, exactLon = rid?.lon ?: 0.0, accM = loc.accM)
        dirty += key
        return true
    }

    /** A logged engine event (only those with a position go on the map). */
    fun event(e: LogEntry) {
        val lat = e.lat ?: return
        val lon = e.lon ?: return
        val f = e.finding
        val m = MapEvent(e.t, f.kind, f.tier.name, f.title, f.freqMHz, f.strengthDb, lat, lon, f.detail,
            f.assessment?.mostLikely ?: "", f.assessment?.likelihood ?: "", f.deviceId)
        synchronized(lock) { events += m; newEvents += m }
        bump(true)
    }

    fun snapshot(): Pair<List<MapItem>, List<MapEvent>> = synchronized(lock) { items.values.toList() to events.toList() }

    /** O(1) lookup across map layers for a specific device ID (BLE MAC, Wi-Fi BSSID, Cell key, or Aircraft ICAO). */
    fun findByDeviceId(deviceId: String): MapItem? {
        if (deviceId.isBlank()) return null
        synchronized(lock) {
            for (layer in Layer.entries) {
                items[MapAgg.key(layer, deviceId)]?.let { return it }
                items[MapAgg.key(layer, deviceId.uppercase())]?.let { return it }
                items[MapAgg.key(layer, deviceId.lowercase())]?.let { return it }
            }
        }
        return null
    }

    /** Wipes the map (old sessions are not re-imported). */
    fun clear() {
        synchronized(lock) { items.clear(); events.clear(); dirty.clear(); newEvents.clear(); lastMerge.clear(); lastMergePos.clear() }
        io.execute { runCatching { helper.writableDatabase.apply { delete("item", null, null); delete("event", null, null) } } }
        bump(true)
    }

    /** Wipes the map and re-imports every recorded walk (e.g. after a clear, or to pick up better names). */
    fun rebuild() {
        // radios.csv has no groups, advert ids or broadcast coordinates: carry them over the rebuild.
        // Today's running session isn't in the recordings it re-imports either: keep what it has captured so far.
        val keep = synchronized(lock) { items.filterValues { it.group.isNotEmpty() || it.adv.isNotEmpty() || it.exactLat != 0.0 || it.lastT >= sessionStart } }
        val keepEvents = synchronized(lock) { events.filter { it.t >= sessionStart } }
        synchronized(lock) { items.clear(); events.clear(); dirty.clear(); newEvents.clear(); lastMerge.clear(); lastMergePos.clear() }
        loaded = false; bump(true)
        io.execute {
            runCatching {
                helper.writableDatabase.apply { delete("item", null, null); delete("event", null, null); delete("imported", null, null) }
                importOldSessions()
                synchronized(lock) {
                    for ((k, v) in keep) {
                        val now = items[k]
                        items[k] = now?.copy(group = v.group, adv = v.adv, exactLat = v.exactLat, exactLon = v.exactLon) ?: v
                        dirty += k
                    }
                    events += keepEvents; newEvents += keepEvents
                    events.sortBy { it.t }
                }
                flush()
            }.onFailure { android.util.Log.e("Hunt", "map rebuild failed", it) }
            loaded = true; bump(true)
        }
    }

    fun close() {
        runCatching {
            io.submit {
                flush()
                // Only mark the running session imported after a clean flush, so a crash/LMK kill recovers it on restart.
                currentSession?.let {
                    runCatching {
                        helper.writableDatabase.insertWithOnConflict("imported", null, ContentValues().apply { put("session", it) }, SQLiteDatabase.CONFLICT_IGNORE)
                    }
                }
            }.get(5, TimeUnit.SECONDS)
        }
        io.shutdown()
    }

    private fun load() {
        val db = helper.readableDatabase
        val its = HashMap<String, MapItem>()
        val prunedKeys = ArrayList<String>()
        db.rawQuery("SELECT k, layer, id, label, kind, vendor, detail, best, lat, lon, first_t, last_t, n, w_lat, w_lon, w_sum, flag, grp, adv, ex_lat, ex_lon, min_lat, max_lat, min_lon, max_lon, weak, fixes FROM item", null).use { c ->
            while (c.moveToNext()) {
                val layer = runCatching { Layer.valueOf(c.getString(1)) }.getOrNull() ?: continue
                val key = c.getString(0)
                val raw = MapItem(layer, c.getString(2), MapAgg.cleanLabel(c.getString(3) ?: ""), c.getString(4) ?: "", c.getString(5),
                    c.getString(6) ?: "", c.getInt(7), c.getDouble(8), c.getDouble(9), c.getDouble(10), c.getDouble(11), c.getInt(12),
                    c.getDouble(13), c.getDouble(14), c.getDouble(15), c.getString(16), c.getString(17) ?: "", c.getString(18) ?: "",
                    c.getDouble(19), c.getDouble(20), c.getDouble(21), c.getDouble(22), c.getDouble(23), c.getDouble(24), c.getInt(25), MapAgg.readingsFromText(c.getString(26)))
                val cleaned = MapAgg.pruneOutlierReadings(raw)
                if (cleaned !== raw) prunedKeys += key
                its[key] = cleaned
            }
        }
        val evs = ArrayList<MapEvent>()
        db.rawQuery("SELECT t, kind, tier, title, freq, strength, lat, lon, detail, most_likely, likelihood, device FROM event ORDER BY t", null).use { c ->
            while (c.moveToNext()) evs += MapEvent(c.getDouble(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "",
                c.getDouble(4), c.getDouble(5), c.getDouble(6), c.getDouble(7), c.getString(8) ?: "", c.getString(9) ?: "",
                c.getString(10) ?: "", c.getString(11) ?: "")
        }
        synchronized(lock) {
            if (prunedKeys.isNotEmpty()) {
                dirty.addAll(prunedKeys)
                android.util.Log.i("Hunt", "map: pruned far-outlier readings from ${prunedKeys.size} items")
            }
            // Anything merged live while loading wins over the stored copy only for what it saw; merge both.
            for ((k, v) in its) {
                val live = items[k]
                items[k] = if (live == null) v else v.copy(
                    bestRssi = maxOf(v.bestRssi, live.bestRssi),
                    lat = if (live.bestRssi > v.bestRssi) live.lat else v.lat, lon = if (live.bestRssi > v.bestRssi) live.lon else v.lon,
                    lastT = maxOf(v.lastT, live.lastT), n = v.n + live.n,
                    wLat = v.wLat + live.wLat, wLon = v.wLon + live.wLon, wSum = v.wSum + live.wSum, flag = v.flag ?: live.flag,
                    group = live.group.ifEmpty { v.group }, adv = live.adv.ifEmpty { v.adv },
                    readings = MapAgg.mergeReadings(v.readings, live.readings, if (v.layer == Layer.CELL) MapAgg.CELL_BUCKET_M else MapAgg.BUCKET_M),
                    minLat = if (v.minLat != 0.0 && live.minLat != 0.0) minOf(v.minLat, live.minLat) else if (v.minLat != 0.0) v.minLat else live.minLat,
                    maxLat = if (v.maxLat != 0.0 && live.maxLat != 0.0) maxOf(v.maxLat, live.maxLat) else if (v.maxLat != 0.0) v.maxLat else live.maxLat,
                    minLon = if (v.minLon != 0.0 && live.minLon != 0.0) minOf(v.minLon, live.minLon) else if (v.minLon != 0.0) v.minLon else live.minLon,
                    maxLon = if (v.maxLon != 0.0 && live.maxLon != 0.0) maxOf(v.maxLon, live.maxLon) else if (v.maxLon != 0.0) v.maxLon else live.maxLon,
                    weakRssi = if (v.weakRssi != 0 && live.weakRssi != 0) minOf(v.weakRssi, live.weakRssi) else if (v.weakRssi != 0) v.weakRssi else live.weakRssi)
            }
            events.addAll(0, evs)
        }
    }

    /** Once per old session folder: place its recorded sightings and events on the map. */
    private fun importOldSessions() {
        val db = helper.writableDatabase
        val done = HashSet<String>()
        db.rawQuery("SELECT session FROM imported", null).use { c -> while (c.moveToNext()) done += c.getString(0) }
        val dirs = sessionsDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
        val byName = dirs.associateBy { it.name }
        for (name in MapAgg.sessionsToImport(dirs.map { it.name }, done, currentSession)) {
            val d = byName[name] ?: continue
            val ok = runCatching {
                val track = File(d, "track.csv").takeIf { it.exists() }?.useLines { MapAgg.parseTrack(it) }.orEmpty()
                val radios = File(d, "radios.csv").takeIf { it.exists() }?.useLines { MapAgg.parseRadios(it) }.orEmpty()
                val evs = File(d, "events.jsonl").takeIf { it.exists() }?.useLines { l -> l.mapNotNull { MapAgg.parseEvent(it) }.toList() }.orEmpty()
                synchronized(lock) {
                    val tmp = HashMap<String, MapItem>()
                    MapAgg.importSession(tmp, track, radios)
                    for ((k, v) in tmp) {
                        val old = items[k]
                        items[k] = if (old == null) v else old.copy(
                            label = if (old.kind == "other" || old.kind == "ap") v.label else old.label,
                            kind = if (old.kind == "other" || old.kind == "ap") v.kind else old.kind,
                            bestRssi = maxOf(old.bestRssi, v.bestRssi),
                            lat = if (v.bestRssi > old.bestRssi && v.readings.isNotEmpty()) v.lat else old.lat,
                            lon = if (v.bestRssi > old.bestRssi && v.readings.isNotEmpty()) v.lon else old.lon,
                            firstT = minOf(old.firstT, v.firstT), lastT = maxOf(old.lastT, v.lastT), n = old.n + v.n,
                            wLat = old.wLat + v.wLat, wLon = old.wLon + v.wLon, wSum = old.wSum + v.wSum, flag = old.flag ?: v.flag,
                            group = old.group.ifEmpty { v.group }, adv = old.adv.ifEmpty { v.adv },
                            minLat = if (old.minLat != 0.0 && v.minLat != 0.0) minOf(old.minLat, v.minLat) else if (old.minLat != 0.0) old.minLat else v.minLat,
                            maxLat = if (old.maxLat != 0.0 && v.maxLat != 0.0) maxOf(old.maxLat, v.maxLat) else if (old.maxLat != 0.0) old.maxLat else v.maxLat,
                            minLon = if (old.minLon != 0.0 && v.minLon != 0.0) minOf(old.minLon, v.minLon) else if (old.minLon != 0.0) old.minLon else v.minLon,
                            maxLon = if (old.maxLon != 0.0 && v.maxLon != 0.0) maxOf(old.maxLon, v.maxLon) else if (old.maxLon != 0.0) old.maxLon else v.maxLon,
                            weakRssi = if (old.weakRssi != 0 && v.weakRssi != 0) minOf(old.weakRssi, v.weakRssi) else if (old.weakRssi != 0) old.weakRssi else v.weakRssi,
                            readings = MapAgg.mergeReadings(old.readings, v.readings))
                        dirty += k
                    }
                    val freshEvs = MapAgg.dedupeEvents(events, evs)
                    if (freshEvs.isNotEmpty()) {
                        events += freshEvs; newEvents += freshEvs
                        events.sortBy { it.t }
                    }
                }
                android.util.Log.i("Hunt", "map: imported ${d.name}: ${radios.size} sightings, ${evs.size} events")
            }.onFailure { android.util.Log.w("Hunt", "map: import of ${d.name} failed", it) }.isSuccess
            if (ok) {
                db.insertWithOnConflict("imported", null, ContentValues().apply { put("session", d.name) }, SQLiteDatabase.CONFLICT_IGNORE)
                flush()
            }
        }
    }

    private fun flush() {
        val rows: List<MapItem>
        val evs: List<MapEvent>
        synchronized(lock) {
            rows = dirty.mapNotNull { items[it] }; dirty.clear()
            evs = newEvents.toList(); newEvents.clear()
        }
        if (rows.isEmpty() && evs.isEmpty()) return
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            for (m in rows) db.insertWithOnConflict("item", null, ContentValues().apply {
                put("k", MapAgg.key(m.layer, m.id)); put("layer", m.layer.name); put("id", m.id); put("label", m.label); put("kind", m.kind)
                put("vendor", m.vendor); put("detail", m.detail); put("best", m.bestRssi); put("lat", m.lat); put("lon", m.lon)
                put("first_t", m.firstT); put("last_t", m.lastT); put("n", m.n); put("w_lat", m.wLat); put("w_lon", m.wLon)
                put("w_sum", m.wSum); put("flag", m.flag); put("grp", m.group); put("adv", m.adv)
                put("ex_lat", m.exactLat); put("ex_lon", m.exactLon); put("min_lat", m.minLat); put("max_lat", m.maxLat); put("min_lon", m.minLon)
                put("max_lon", m.maxLon); put("weak", m.weakRssi); put("fixes", MapAgg.readingsToText(m.readings))
            }, SQLiteDatabase.CONFLICT_REPLACE)
            for (e in evs) db.insert("event", null, ContentValues().apply {
                put("t", e.t); put("kind", e.kind); put("tier", e.tier); put("title", e.title); put("freq", e.freqMHz)
                put("strength", e.strengthDb); put("lat", e.lat); put("lon", e.lon); put("detail", e.detail)
                put("most_likely", e.mostLikely); put("likelihood", e.likelihood); put("device", e.device)
            })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}
