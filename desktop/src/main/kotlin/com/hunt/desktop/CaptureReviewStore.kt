package com.hunt.desktop

import com.hunt.core.adsb.Aircraft
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.adsb.EmergencyStatus
import com.hunt.core.adsb.TrailPoint
import com.hunt.core.detect.Category
import com.hunt.core.engine.HuntEngine
import com.hunt.core.engine.Location
import com.hunt.core.hackrf.RecFile
import com.hunt.core.hackrf.Sweep
import com.hunt.core.hackrf.SweepAssembler
import com.hunt.core.map.Layer
import com.hunt.core.map.MapAgg
import com.hunt.core.map.MapCluster
import com.hunt.core.map.MapEvent
import com.hunt.core.map.MapExports
import com.hunt.core.map.MapItem
import com.hunt.core.map.WalkDiff
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.sql.DriverManager
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot

/** Metadata entry for one discoverable session (Desktop overnight or Android import). */
data class SessionSummary(
    val id: String,
    val name: String,
    val kind: String,      // "desktop" | "android-import" | "map-db" | "rf-file"
    val path: String,
    val modifiedMs: Long,
    val hasSweeps: Boolean,
    val hasDb: Boolean,
    val hasBriefing: Boolean,
    val eventsCount: Int,
    val profileTitle: String = "",
    val startedT: Double? = null,
    val endedT: Double? = null,
    val sweepsTotal: Long = 0L,
    val blePackets: Long = 0L,
    val adsbFrames: Long = 0L,
    val radiosRecorded: Long = 0L,
    val aircraftRecorded: Long = 0L,
)

/** Compact pre-indexed map pin for O(1) Earth-locked clustering, hover tooltips & time filtering on 40k+ devices. */
data class FastPin(
    val key: String,
    val layer: Layer,
    val id: String,
    val label: String,
    val vendor: String?,
    val bestRssi: Int,
    val n: Int,
    val lat: Double,
    val lon: Double,
    val firstT: Double,
    val lastT: Double,
    val catId: String,
    val catShort: String,
    val threat: Boolean,
)

/** One cached Earth-locked cluster at a discrete integer zoom tier (carries top members for Cluster Picker!). */
data class FastCluster(
    val lat: Double,
    val lon: Double,
    val count: Int,
    val threats: Int,
    val topLabel: String,
    val topCat: String,
    val firstT: Double,
    val lastT: Double,
    val members: List<FastPin> = emptyList(),
)

/** Cached result of Earth-locked clustering at one discrete zoom tier. */
data class FastTierResult(
    val singles: List<FastPin>,
    val clusters: List<FastCluster>,
)

/** Geographic bounding box for fast map fit-all & viewport culling. */
data class GeoBounds(val minLat: Double, val maxLat: Double, val minLon: Double, val maxLon: Double)

/** Loaded capture review dataset ready for 60 FPS map inspection, Devices filtering, Diff, and Exports. */
data class ReviewDataset(
    val name: String,
    val sourcePath: String,
    val sourceKind: String,
    val items: List<MapItem>,
    val events: List<MapEvent>,
    val tracks: List<List<Location>>,
    val aircraft: List<Aircraft>,
    val report: OvernightReport,
    val replaySpectrum: List<Pair<Double, List<Double>>> = emptyList(),
    val replayFreqsMHz: List<Double> = emptyList(),
) {
    /** Fast key lookup for on-demand Map Inspector (runs full 2D trilateration only on the clicked target). */
    val byKey: Map<String, MapItem> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        items.associateBy { MapAgg.key(it.layer, it.id) }
    }

    /** Pre-extracted fast pins sorted strongest-first (avoids running 40,000 trilaterations on load). */
    val pins: List<FastPin> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val out = ArrayList<FastPin>(items.size)
        for (m in items) {
            val (la, lo) = fastCoords(m)
            if (la == 0.0 && lo == 0.0) continue
            val cat = m.category
            out += FastPin(
                key = MapAgg.key(m.layer, m.id),
                layer = m.layer,
                id = m.id,
                label = m.label,
                vendor = m.vendor,
                bestRssi = m.bestRssi,
                n = m.n,
                lat = la,
                lon = lo,
                firstT = m.firstT,
                lastT = m.lastT,
                catId = cat.name,
                catShort = cat.short,
                threat = cat.threat,
            )
        }
        out.sortWith(compareByDescending<FastPin> { it.threat }.thenByDescending { it.bestRssi }.thenByDescending { it.n }.thenBy { it.id })
        out
    }

    val threatPins: List<FastPin> by lazy(LazyThreadSafetyMode.PUBLICATION) { pins.filter { it.threat } }

    /** Pre-computed counts across all 40+ Hunt categories (instant Devices sidebar render). */
    val categoryCounts: Map<String, Int> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val counts = LinkedHashMap<String, Int>()
        for (m in items) {
            val cid = m.category.name
            counts[cid] = (counts[cid] ?: 0) + 1
        }
        counts
    }

    val bounds: GeoBounds? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        var minLa = 90.0; var maxLa = -90.0; var minLo = 180.0; var maxLo = -180.0
        var any = false
        for (p in pins) {
            any = true
            if (p.lat < minLa) minLa = p.lat; if (p.lat > maxLa) maxLa = p.lat
            if (p.lon < minLo) minLo = p.lon; if (p.lon > maxLo) maxLo = p.lon
        }
        for (a in aircraft) {
            val la = a.lat ?: continue; val lo = a.lon ?: continue
            any = true
            if (la < minLa) minLa = la; if (la > maxLa) maxLa = la
            if (lo < minLo) minLo = lo; if (lo > maxLo) maxLo = lo
        }
        if (any) GeoBounds(minLa, maxLa, minLo, maxLo) else null
    }

    /** Cached Earth-locked clusters per (zoomTier, threatsOnly) — computed once, O(1) on every pan/revisit! */
    private val clusterCache = ConcurrentHashMap<Int, FastTierResult>()

    fun clustersAt(
        zoomTier: Int,
        threatsOnly: Boolean,
        sinceEpochS: Double = 0.0,
        untilEpochS: Double = 0.0,
        excludeIds: Set<String> = emptySet(),
    ): FastTierResult {
        val z = zoomTier.coerceIn(2, 20)
        if (sinceEpochS > 0.0 || untilEpochS > 0.0 || excludeIds.isNotEmpty()) {
            val base = if (threatsOnly) threatPins else pins
            val filtered = base.filter { p ->
                (sinceEpochS <= 0.0 || p.lastT >= sinceEpochS) &&
                    (untilEpochS <= 0.0 || p.firstT <= untilEpochS) &&
                    (excludeIds.isEmpty() || p.id !in excludeIds)
            }
            return clusterFastPins(filtered, z)
        }
        val cacheKey = (z shl 1) or (if (threatsOnly) 1 else 0)
        return clusterCache.computeIfAbsent(cacheKey) {
            clusterFastPins(if (threatsOnly) threatPins else pins, z)
        }
    }

    /** Overall capture time span across all items, events, and aircraft (powers the Map Playback Time-Scrubber). */
    val timeBounds: Pair<Double, Double> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        var minT = Double.MAX_VALUE
        var maxT = 0.0
        for (p in pins) {
            if (p.firstT > 0.0 && p.firstT < minT) minT = p.firstT
            if (p.lastT > maxT) maxT = p.lastT
        }
        for (e in events) {
            if (e.t > 0.0 && e.t < minT) minT = e.t
            if (e.t > maxT) maxT = e.t
        }
        for (a in aircraft) {
            if (a.firstSeen > 0.0 && a.firstSeen < minT) minT = a.firstSeen
            if (a.lastSeen > maxT) maxT = a.lastSeen
        }
        if (minT == Double.MAX_VALUE) (report.startedT to report.endedT) else (minT to maxOf(minT, maxT))
    }

    companion object {
        /** Fast coordinate lookup for bulk rendering: uses exact GPS or weighted cell centroid without running 40k LM fits. */
        fun fastCoords(m: MapItem): Pair<Double, Double> = when {
            m.exactLat != 0.0 || m.exactLon != 0.0 -> m.exactLat to m.exactLon
            m.layer == Layer.CELL && m.wSum > 0.0 -> (m.wLat / m.wSum) to (m.wLon / m.wSum)
            else -> m.lat to m.lon
        }

        /**
         * Earth-locked deterministic Supercluster-style spatial clustering over [FastPin]s.
         * Uses identical fixed Earth-space radius as [MapCluster.radiusDegLatForTier] -> 0.0 m jitter on pan
         * and runs in ~10 ms for 40,000+ pins!
         */
        fun clusterFastPins(pins: List<FastPin>, zoomTier: Int): FastTierResult {
            if (pins.isEmpty()) return FastTierResult(emptyList(), emptyList())
            val rLat = MapCluster.radiusDegLatForTier(zoomTier)
            if (rLat <= 0.0) return FastTierResult(pins, emptyList())

            val n = pins.size
            val lats = DoubleArray(n) { pins[it].lat }
            val lons = DoubleArray(n) { pins[it].lon }
            val cosRef = cos(Math.toRadians(lats[0])).coerceAtLeast(0.2)
            val cellLon = rLat / cosRef

            val grid = HashMap<Long, ArrayList<Int>>(n / 2 + 16)
            val gxArr = LongArray(n)
            val gyArr = LongArray(n)
            for (i in 0 until n) {
                val gx = floor(lons[i] / cellLon).toLong()
                val gy = floor(lats[i] / rLat).toLong()
                gxArr[i] = gx; gyArr[i] = gy
                val k = (gy shl 32) xor (gx and 0xFFFFFFFFL)
                grid.getOrPut(k) { ArrayList(4) }.add(i)
            }

            val used = BooleanArray(n)
            val singles = ArrayList<FastPin>(n / 4 + 16)
            val clusters = ArrayList<FastCluster>(n / 8 + 16)
            val rLatSq = rLat * rLat

            for (i in 0 until n) {
                if (used[i]) continue
                used[i] = true
                val seed = pins[i]
                val seedLat = lats[i]
                val seedLon = lons[i]
                val seedCos = cos(Math.toRadians(seedLat)).coerceAtLeast(0.2)
                val gx = gxArr[i]
                val gy = gyArr[i]

                var count = 1
                var threats = if (seed.threat) 1 else 0
                var sumLat = seedLat
                var sumLon = seedLon
                var minFirstT = seed.firstT
                var maxLastT = seed.lastT
                var members: ArrayList<FastPin>? = null

                for (dy in -1L..1L) {
                    for (dx in -1L..1L) {
                        val bucket = grid[((gy + dy) shl 32) xor ((gx + dx) and 0xFFFFFFFFL)] ?: continue
                        for (j in bucket) {
                            if (used[j]) continue
                            val dLat = lats[j] - seedLat
                            val dLon = (lons[j] - seedLon) * seedCos
                            if (dLat * dLat + dLon * dLon <= rLatSq) {
                                used[j] = true
                                val mp = pins[j]
                                if (members == null) {
                                    members = ArrayList<FastPin>(12).apply { add(seed) }
                                }
                                if (members.size < 16) members.add(mp)
                                count++
                                if (mp.threat) threats++
                                sumLat += lats[j]
                                sumLon += lons[j]
                                if (mp.firstT > 0.0 && (minFirstT == 0.0 || mp.firstT < minFirstT)) minFirstT = mp.firstT
                                if (mp.lastT > maxLastT) maxLastT = mp.lastT
                            }
                        }
                    }
                }
                if (count == 1) {
                    singles += seed
                } else {
                    clusters += FastCluster(
                        lat = sumLat / count,
                        lon = sumLon / count,
                        count = count,
                        threats = threats,
                        topLabel = seed.label,
                        topCat = seed.catId,
                        firstT = minFirstT,
                        lastT = maxLastT,
                        members = members ?: listOf(seed),
                    )
                }
            }
            return FastTierResult(singles, clusters)
        }
    }
}

/**
 * Companion review store: reads Android Hunt walk folders, Android `map.db` SQLite databases,
 * `.zip` walk exports, Desktop overnight sessions, and `.rec`/`.rec.gz`/PortaPack `.SRF` RF recordings.
 * Also supports incremental read-only one-click pull from a plugged-in Android phone over `adb`.
 */
class CaptureReviewStore(val dataDir: File) {
    private val lock = Any()
    private val adbPullInProgress = AtomicBoolean(false)
    @Volatile var current: ReviewDataset? = null; private set

    private val sessionsDir = File(dataDir, "sessions").apply { mkdirs() }
    private val importsDir = File(dataDir, "imports").apply { mkdirs() }

    /** Discover all local Desktop overnight sessions and imported Android captures. */
    fun listSessions(): List<SessionSummary> {
        val out = ArrayList<SessionSummary>()
        fun scanDir(root: File, kind: String) {
            val dirs = root.listFiles()?.filter { it.isDirectory } ?: return
            for (d in dirs) {
                val hasDb = File(d, "map.db").isFile
                val hasSweeps = File(d, "sweeps.rec.gz").isFile || File(d, "sweeps.rec").isFile
                val hasBriefing = File(d, "morning-briefing.md").isFile
                val evFile = File(d, "events.jsonl")
                val evCount = if (evFile.isFile) runCatching { evFile.useLines { it.count { l -> l.isNotBlank() } } }.getOrDefault(0) else 0
                val meta = File(d, "session.json").takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
                val profileTitle = meta?.let { JsonUtil.getString(it, "profile_title") }.orEmpty()
                out += SessionSummary(
                    id = "${kind}:${d.name}",
                    name = d.name,
                    kind = kind,
                    path = d.absolutePath,
                    modifiedMs = d.lastModified(),
                    hasSweeps = hasSweeps,
                    hasDb = hasDb,
                    hasBriefing = hasBriefing,
                    eventsCount = evCount,
                    profileTitle = profileTitle,
                    startedT = meta?.let { JsonUtil.getDouble(it, "started_t") },
                    endedT = meta?.let { JsonUtil.getDouble(it, "ended_t") },
                    sweepsTotal = meta?.let { JsonUtil.getLong(it, "sweeps_total") } ?: 0L,
                    blePackets = meta?.let { JsonUtil.getLong(it, "ble_packets") } ?: 0L,
                    adsbFrames = meta?.let { JsonUtil.getLong(it, "adsb_frames") } ?: 0L,
                    radiosRecorded = meta?.let { JsonUtil.getLong(it, "radios_recorded") } ?: 0L,
                    aircraftRecorded = meta?.let { JsonUtil.getLong(it, "aircraft_recorded") } ?: 0L,
                )
            }
        }
        scanDir(sessionsDir, "desktop")
        scanDir(importsDir, "android-import")
        return out.sortedByDescending { it.modifiedMs }
    }

    /** Auto-load any path: directory (session or root containing map.db/sessions), map.db, .zip, .rec, .rec.gz, or .srf. */
    fun loadPath(pathStr: String): ReviewDataset {
        val trimmed = pathStr.trim().removeSurrounding("\"").removeSurrounding("'")
        val expanded = if (trimmed.startsWith("~/")) {
            File(System.getProperty("user.home", ""), trimmed.substring(2))
        } else {
            File(trimmed)
        }
        require(expanded.exists()) { "Path not found: ${expanded.absolutePath}" }

        val dataset = when {
            expanded.isDirectory -> loadDirectory(expanded)
            expanded.name.endsWith(".db", ignoreCase = true) || expanded.name.endsWith(".sqlite", ignoreCase = true) ->
                loadSqliteMapDb(expanded)
            expanded.name.endsWith(".zip", ignoreCase = true) -> loadZipArchive(expanded)
            expanded.name.endsWith(".srf", ignoreCase = true) ||
                expanded.name.endsWith(".rec", ignoreCase = true) ||
                expanded.name.endsWith(".rec.gz", ignoreCase = true) -> replayRfFile(expanded)
            else -> throw IllegalArgumentException("Unsupported capture file: ${expanded.name} (expected folder, map.db, .zip, .rec.gz, or .srf)")
        }
        synchronized(lock) { current = dataset }
        return dataset
    }

    /** Load an Android or Desktop session folder (or an import folder containing map.db + sessions/). */
    fun loadDirectory(dir: File): ReviewDataset {
        val mapDb = File(dir, "map.db")
        val items = LinkedHashMap<String, MapItem>()
        val events = ArrayList<MapEvent>()
        val tracks = ArrayList<List<Location>>()
        val aircraftByIcao = LinkedHashMap<String, Aircraft>()
        var startedT: Double? = null
        var endedT: Double? = null
        var sweepsTotal = 0L
        var loadedFromDb = false
        val sessionActivityTs = ArrayList<Double>(1024)

        // 1. If a map.db sits in this folder, load all items + events first (safe fallback if corrupt/in-flight!)
        if (mapDb.isFile) {
            runCatching { readSqliteMapDb(mapDb) }.onSuccess { dbData ->
                for (m in dbData.first) items[MapAgg.key(m.layer, m.id)] = m
                events += dbData.second
                loadedFromDb = dbData.first.isNotEmpty()
            }
        }

        // 2. Load session files directly in `dir` and/or nested `sessions/*`
        val sessionDirs = ArrayList<File>()
        if (File(dir, "track.csv").isFile || File(dir, "radios.csv").isFile || File(dir, "events.jsonl").isFile || File(dir, "aircraft.jsonl").isFile) {
            sessionDirs += dir
        }
        val nested = File(dir, "sessions").takeIf { it.isDirectory }
            ?.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
        sessionDirs += nested

        // When map.db already loaded all devices + events, skip redundantly re-parsing 150 historical radios.csv files!
        // Still load decimated GPS walk tracks (most recent 60 walks, ~18 m spacing) for buttery 60 FPS map lines.
        val trackDirs = if (sessionDirs.size > 60) sessionDirs.takeLast(60) else sessionDirs
        val trackDirSet = trackDirs.mapTo(HashSet()) { it.absolutePath }

        for (sd in sessionDirs) {
            File(sd, "session.json").takeIf { it.isFile }?.let { mf ->
                val txt = runCatching { mf.readText() }.getOrNull()
                if (txt != null) {
                    val st = JsonUtil.getDouble(txt, "started_t")
                    val en = JsonUtil.getDouble(txt, "ended_t")
                    if (st != null && (startedT == null || st < startedT!!)) startedT = st
                    if (en != null && (endedT == null || en > endedT!!)) endedT = en
                    sweepsTotal += JsonUtil.getLong(txt, "sweeps_total") ?: 0L
                }
            }
            val needTrack = sd.absolutePath in trackDirSet || !loadedFromDb
            val trackFixes = if (needTrack) {
                File(sd, "track.csv").takeIf { it.isFile }?.useLines { MapAgg.parseTrack(it) }.orEmpty()
            } else emptyList()

            if (sd.absolutePath in trackDirSet && trackFixes.size >= 2) {
                val decimated = decimateTrack(trackFixes, minSpacingM = 18.0, maxPoints = 140)
                if (decimated.size >= 2) tracks += decimated
            }

            if (!loadedFromDb) {
                val radios = File(sd, "radios.csv").takeIf { it.isFile }?.useLines { MapAgg.parseRadios(it) }.orEmpty()
                if (radios.isNotEmpty()) {
                    if (sessionDirs.size == 1) {
                        for (r in radios) if (r.t > 0.0) sessionActivityTs += r.t
                    }
                    if (trackFixes.isNotEmpty()) {
                        val tmp = HashMap<String, MapItem>()
                        MapAgg.importSession(tmp, trackFixes, radios)
                        mergeMapItems(items, tmp.values)
                    } else {
                        for (r in radios) {
                            val layer = when (r.source) {
                                "ble" -> Layer.BLE
                                "wifi" -> Layer.WIFI
                                "cell" -> Layer.CELL
                                else -> continue
                            }
                            val k = MapAgg.key(layer, r.id)
                            items[k] = MapAgg.merge(items[k], layer, r.id, r.label, r.kind, null, "", r.rssi, 0.0, 0.0, r.t, goodFix = false)
                        }
                    }
                }
                val evs = File(sd, "events.jsonl").takeIf { it.isFile }?.useLines { lines ->
                    lines.mapNotNull { parseEventPermissive(it) }.toList()
                }.orEmpty()
                if (evs.isNotEmpty()) {
                    events += MapAgg.dedupeEvents(events, evs)
                }
            }

            File(sd, "aircraft.jsonl").takeIf { it.isFile }?.useLines { lines ->
                lines.forEach { l -> parseAircraftLine(l, aircraftByIcao) }
            }
        }

        // Promote any Layer.AIRCRAFT items from map.db into aircraft list
        for (m in items.values) {
            if (m.layer == Layer.AIRCRAFT && m.id !in aircraftByIcao) {
                val (la, lo) = ReviewDataset.fastCoords(m)
                aircraftByIcao[m.id] = Aircraft(
                    icao = m.id,
                    callsign = m.label.substringBefore(" (").removePrefix("Aircraft "),
                    country = m.vendor ?: "",
                    role = when (m.kind) {
                        "aircraft_police" -> AircraftRole.POLICE
                        "aircraft_mil" -> AircraftRole.MILITARY
                        "aircraft_heli" -> AircraftRole.ROTORCRAFT
                        else -> AircraftRole.GENERAL
                    },
                    lat = la.takeIf { it != 0.0 },
                    lon = lo.takeIf { it != 0.0 },
                    levelDbfs = m.bestRssi.toDouble(),
                    messages = m.n,
                    firstSeen = m.firstT,
                    lastSeen = m.lastT,
                    circling = m.flag?.contains("Circling", true) == true,
                )
            }
        }
        // Conversely, ensure every aircraft parsed from aircraft.jsonl also appears in Devices & Aircraft + Map items!
        for (ac in aircraftByIcao.values) {
            val k = MapAgg.key(Layer.AIRCRAFT, ac.icao)
            if (k !in items) {
                val kind = when {
                    ac.role == AircraftRole.POLICE -> "aircraft_police"
                    ac.circling || ac.emergency != EmergencyStatus.NONE -> "aircraft_orbit"
                    ac.role == AircraftRole.MILITARY -> "aircraft_mil"
                    ac.role == AircraftRole.ROTORCRAFT -> "aircraft_heli"
                    else -> "aircraft"
                }
                val label = if (ac.callsign.isNotEmpty()) "${ac.callsign} (${ac.icao})" else "Aircraft ${ac.icao}"
                val detail = listOfNotNull(
                    ac.role.label,
                    ac.country.ifEmpty { null },
                    ac.telemetryLine().ifEmpty { null },
                ).joinToString(" · ")
                val flag = when {
                    ac.emergency != EmergencyStatus.NONE -> "Emergency: ${ac.emergency.label}"
                    ac.circling -> "Circling overhead"
                    else -> null
                }
                val la = ac.lat ?: 0.0
                val lo = ac.lon ?: 0.0
                items[k] = MapItem(
                    layer = Layer.AIRCRAFT,
                    id = ac.icao,
                    label = label,
                    kind = kind,
                    vendor = ac.country.ifEmpty { null },
                    detail = detail,
                    bestRssi = ac.levelDbfs.toInt().coerceIn(-120, 0),
                    lat = la,
                    lon = lo,
                    firstT = ac.firstSeen,
                    lastT = ac.lastSeen,
                    n = ac.messages.coerceAtLeast(1),
                    flag = flag,
                    group = ac.role.label,
                    exactLat = la,
                    exactLon = lo,
                )
            }
        }

        // Detect overnight sleep/blackout gaps (> 8 min between sightings in a single desktop session > 30 min)
        var sleepGaps = 0
        var sleepMissedSec = 0.0
        if (!loadedFromDb && sessionDirs.size == 1) {
            for (e in events) if (e.t > 0.0) sessionActivityTs += e.t
            if (sessionActivityTs.size >= 8) {
                sessionActivityTs.sort()
                val span = sessionActivityTs.last() - sessionActivityTs.first()
                if (span >= 1800.0) {
                    for (i in 1 until sessionActivityTs.size) {
                        val dt = sessionActivityTs[i] - sessionActivityTs[i - 1]
                        if (dt >= 480.0) {
                            sleepGaps++
                            sleepMissedSec += dt
                        }
                    }
                }
            }
        }

        events.sortBy { it.t }
        val itemList = items.values.toList()
        val acList = aircraftByIcao.values.toList()
        val report = OvernightReport.build(
            sessionName = dir.name,
            events = events,
            items = itemList,
            aircraft = acList,
            startedT = startedT,
            endedT = endedT,
            sweepsTotal = sweepsTotal,
            sleepGaps = sleepGaps,
            sleepMissedSec = sleepMissedSec,
        )
        return ReviewDataset(
            name = dir.name,
            sourcePath = dir.absolutePath,
            sourceKind = if (loadedFromDb) "android-db-and-sessions" else "session-folder",
            items = itemList,
            events = events,
            tracks = tracks,
            aircraft = acList,
            report = report,
        )
    }

    /** Load an Android Hunt `map.db` SQLite database directly (read-only via safe temp copy). */
    fun loadSqliteMapDb(dbFile: File): ReviewDataset {
        val (itemList, events) = readSqliteMapDb(dbFile)
        val acList = itemList.filter { it.layer == Layer.AIRCRAFT }.map { m ->
            val (la, lo) = ReviewDataset.fastCoords(m)
            Aircraft(
                icao = m.id,
                callsign = m.label.substringBefore(" (").removePrefix("Aircraft "),
                country = m.vendor ?: "",
                role = when (m.kind) {
                    "aircraft_police" -> AircraftRole.POLICE
                    "aircraft_mil" -> AircraftRole.MILITARY
                    "aircraft_heli" -> AircraftRole.ROTORCRAFT
                    else -> AircraftRole.GENERAL
                },
                lat = la.takeIf { it != 0.0 },
                lon = lo.takeIf { it != 0.0 },
                levelDbfs = m.bestRssi.toDouble(),
                messages = m.n,
                firstSeen = m.firstT,
                lastSeen = m.lastT,
                circling = m.flag?.contains("Circling", true) == true,
            )
        }
        val report = OvernightReport.build(dbFile.name, events, itemList, acList)
        return ReviewDataset(
            name = dbFile.name,
            sourcePath = dbFile.absolutePath,
            sourceKind = "sqlite-map-db",
            items = itemList,
            events = events,
            tracks = emptyList(),
            aircraft = acList,
            report = report,
        )
    }

    /**
     * Safely reads Android's `map.db` (v1/v2/v3 schema) on a temp copy so WAL/original files are never touched.
     * Validates WAL magic bytes before attaching `-wal` and automatically retries without sidecars on error.
     */
    private fun readSqliteMapDb(dbFile: File): Pair<List<MapItem>, List<MapEvent>> {
        val walFile = File(dbFile.parentFile, dbFile.name + "-wal")
        val hasValidWal = walFile.isFile && isValidSqliteWalFile(walFile)
        return if (hasValidWal) {
            runCatching { readSqliteInternal(dbFile, includeWal = true) }
                .getOrElse { readSqliteInternal(dbFile, includeWal = false) }
        } else {
            readSqliteInternal(dbFile, includeWal = false)
        }
    }

    private fun readSqliteInternal(dbFile: File, includeWal: Boolean): Pair<List<MapItem>, List<MapEvent>> {
        val tmpDir = Files.createTempDirectory("hunt-db-read-").toFile()
        try {
            val copy = File(tmpDir, "map.db")
            Files.copy(dbFile.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING)
            if (includeWal) {
                for (suffix in listOf("-wal", "-shm")) {
                    val side = File(dbFile.parentFile, dbFile.name + suffix)
                    if (side.isFile && (suffix != "-wal" || isValidSqliteWalFile(side))) {
                        Files.copy(side.toPath(), File(tmpDir, "map.db$suffix").toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
            val items = ArrayList<MapItem>()
            val events = ArrayList<MapEvent>()
            Class.forName("org.sqlite.JDBC")
            DriverManager.getConnection("jdbc:sqlite:${copy.absolutePath}").use { conn ->
                val cols = HashSet<String>()
                conn.createStatement().use { st ->
                    st.executeQuery("PRAGMA table_info(item)").use { rs ->
                        while (rs.next()) cols += rs.getString("name").lowercase(Locale.US)
                    }
                }
                if (cols.isNotEmpty()) {
                    val hasGrp = "grp" in cols
                    val hasFixes = "fixes" in cols
                    val sql = if (hasFixes) {
                        "SELECT layer, id, label, kind, vendor, detail, best, lat, lon, first_t, last_t, n, w_lat, w_lon, w_sum, flag, grp, adv, ex_lat, ex_lon, min_lat, max_lat, min_lon, max_lon, weak, fixes FROM item"
                    } else if (hasGrp) {
                        "SELECT layer, id, label, kind, vendor, detail, best, lat, lon, first_t, last_t, n, w_lat, w_lon, w_sum, flag, grp, adv FROM item"
                    } else {
                        "SELECT layer, id, label, kind, vendor, detail, best, lat, lon, first_t, last_t, n, w_lat, w_lon, w_sum, flag FROM item"
                    }
                    conn.createStatement().use { st ->
                        st.executeQuery(sql).use { rs ->
                            while (rs.next()) {
                                val layer = runCatching { Layer.valueOf(rs.getString(1)) }.getOrNull() ?: continue
                                items += MapItem(
                                    layer = layer,
                                    id = rs.getString(2) ?: "",
                                    label = MapAgg.cleanLabel(rs.getString(3) ?: ""),
                                    kind = rs.getString(4) ?: "",
                                    vendor = rs.getString(5),
                                    detail = rs.getString(6) ?: "",
                                    bestRssi = rs.getInt(7),
                                    lat = rs.getDouble(8),
                                    lon = rs.getDouble(9),
                                    firstT = rs.getDouble(10),
                                    lastT = rs.getDouble(11),
                                    n = rs.getInt(12),
                                    wLat = rs.getDouble(13),
                                    wLon = rs.getDouble(14),
                                    wSum = rs.getDouble(15),
                                    flag = rs.getString(16),
                                    group = if (hasGrp) (rs.getString(17) ?: "") else "",
                                    adv = if (hasGrp) (rs.getString(18) ?: "") else "",
                                    exactLat = if (hasFixes) rs.getDouble(19) else 0.0,
                                    exactLon = if (hasFixes) rs.getDouble(20) else 0.0,
                                    minLat = if (hasFixes) rs.getDouble(21) else 0.0,
                                    maxLat = if (hasFixes) rs.getDouble(22) else 0.0,
                                    minLon = if (hasFixes) rs.getDouble(23) else 0.0,
                                    maxLon = if (hasFixes) rs.getDouble(24) else 0.0,
                                    weakRssi = if (hasFixes) rs.getInt(25) else 0,
                                    readings = if (hasFixes) MapAgg.readingsFromText(rs.getString(26)) else emptyList(),
                                )
                            }
                        }
                    }
                }
                val hasEventTable = conn.createStatement().use { st ->
                    st.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='event'").use { it.next() }
                }
                if (hasEventTable) {
                    conn.createStatement().use { st ->
                        st.executeQuery("SELECT t, kind, tier, title, freq, strength, lat, lon, detail, most_likely, likelihood, device FROM event ORDER BY t").use { rs ->
                            while (rs.next()) {
                                events += MapEvent(
                                    t = rs.getDouble(1),
                                    kind = rs.getString(2) ?: "",
                                    tier = rs.getString(3) ?: "NOTE",
                                    title = rs.getString(4) ?: "",
                                    freqMHz = rs.getDouble(5),
                                    strengthDb = rs.getDouble(6),
                                    lat = rs.getDouble(7),
                                    lon = rs.getDouble(8),
                                    detail = rs.getString(9) ?: "",
                                    mostLikely = rs.getString(10) ?: "",
                                    likelihood = rs.getString(11) ?: "",
                                    device = rs.getString(12) ?: "",
                                )
                            }
                        }
                    }
                }
            }
            return items to events
        } finally {
            tmpDir.listFiles()?.forEach { runCatching { it.delete() } }
            runCatching { tmpDir.delete() }
        }
    }

    /** Safely unpack a `.zip` walk archive into a temp dir (guarding against zip-slip) and load it. */
    fun loadZipArchive(zipFile: File): ReviewDataset {
        val tmpDir = Files.createTempDirectory("hunt-zip-").toFile()
        try {
            val canonicalRoot = tmpDir.canonicalPath + File.separator
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val dest = File(tmpDir, entry.name)
                    if (!dest.canonicalPath.startsWith(canonicalRoot)) {
                        throw SecurityException("Refusing unsafe zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        dest.mkdirs()
                    } else {
                        dest.parentFile?.mkdirs()
                        dest.outputStream().use { out -> zis.copyTo(out) }
                    }
                    zis.closeEntry()
                }
            }
            val kids = tmpDir.listFiles()?.filter { !it.name.startsWith("__MACOSX") }.orEmpty()
            val target = if (kids.size == 1 && kids.first().isDirectory) kids.first() else tmpDir
            val ds = loadDirectory(target)
            return ds.copy(name = zipFile.name, sourcePath = zipFile.absolutePath, sourceKind = "zip-archive")
        } finally {
            tmpDir.walkBottomUp().forEach { runCatching { it.delete() } }
        }
    }

    /** Replay a recorded `.rec`, `.rec.gz`, or PortaPack `.SRF` RF sweep file through a fresh `:core` [HuntEngine]. */
    fun replayRfFile(file: File): ReviewDataset {
        val eng = HuntEngine(learnSeconds = 20.0)
        val events = ArrayList<MapEvent>()
        eng.onLog = { e ->
            val f = e.finding
            events += MapEvent(
                t = e.t, kind = f.kind, tier = f.tier.name, title = f.title,
                freqMHz = f.freqMHz, strengthDb = f.strengthDb,
                lat = e.lat ?: 0.0, lon = e.lon ?: 0.0, detail = f.detail,
                mostLikely = f.assessment?.mostLikely ?: "",
                likelihood = f.assessment?.likelihood ?: "",
                device = f.deviceId,
            )
        }
        val sweeps = ArrayList<Sweep>()
        if (file.name.endsWith(".srf", ignoreCase = true)) {
            file.inputStream().use { ins ->
                val slices = RecFile.srfSlices(ins)
                val asm = SweepAssembler()
                for (sl in slices) asm.feed(sl)?.let { sweeps += it }
                asm.flush()?.let { sweeps += it }
            }
        } else {
            val ins: InputStream = if (file.name.endsWith(".gz", ignoreCase = true)) {
                GZIPInputStream(file.inputStream().buffered())
            } else {
                file.inputStream().buffered()
            }
            ins.use { stream -> RecFile.sweeps(stream).forEach { sweeps += it } }
        }

        val waterfall = ArrayList<Pair<Double, List<Double>>>()
        var refFreqs: List<Double> = emptyList()
        val stride = maxOf(1, sweeps.size / 120)
        sweeps.forEachIndexed { idx, sw ->
            eng.onSweep(sw)
            if (idx % stride == 0 && sw.freqs.isNotEmpty()) {
                val binStep = maxOf(1, sw.freqs.size / 240)
                val row = ArrayList<Double>(240)
                val fList = if (refFreqs.isEmpty()) ArrayList<Double>(240) else null
                var k = 0
                while (k < sw.freqs.size) {
                    var pk = sw.power[k]
                    val end = minOf(sw.freqs.size, k + binStep)
                    for (j in k + 1 until end) if (sw.power[j] > pk) pk = sw.power[j]
                    row += Math.rint(pk * 10.0) / 10.0
                    fList?.add(Math.rint(sw.freqs[k] / 1e4) / 100.0)
                    k = end
                }
                if (fList != null) refFreqs = fList
                waterfall += sw.t to row
            }
        }

        val report = OvernightReport.build(
            sessionName = file.name,
            events = events,
            items = emptyList(),
            aircraft = emptyList(),
            startedT = sweeps.firstOrNull()?.t,
            endedT = sweeps.lastOrNull()?.t,
            sweepsTotal = sweeps.size.toLong(),
        )
        return ReviewDataset(
            name = file.name,
            sourcePath = file.absolutePath,
            sourceKind = "rf-replay",
            items = emptyList(),
            events = events,
            tracks = emptyList(),
            aircraft = emptyList(),
            report = report,
            replaySpectrum = waterfall,
            replayFreqsMHz = refFreqs,
        )
    }

    /** Discover `adb` across ANDROID_HOME, user toolchain, and PATH. */
    fun findAdb(): File? {
        val os = System.getProperty("os.name", "").lowercase(Locale.US)
        val exe = if ("win" in os) "adb.exe" else "adb"
        val home = System.getProperty("user.home", "")
        val dirs = LinkedHashSet<File>()
        System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { dirs += File(it, "platform-tools") }
        System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { dirs += File(it, "platform-tools") }
        if (home.isNotBlank()) {
            dirs += Paths.get(home, "Library", "Android", "sdk", "platform-tools").toFile()
            dirs += Paths.get(home, "Android", "Sdk", "platform-tools").toFile()
        }
        System.getenv("PATH")?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.forEach { dirs += File(it) }
        for (d in dirs) {
            val f = File(d, exe)
            if (f.isFile && ("win" in os || f.canExecute())) return f
        }
        return null
    }

    /** Check whether an Android phone is currently attached via `adb devices`. */
    fun probeAdbDevice(): Pair<Boolean, String> {
        val adb = findAdb() ?: return false to "adb not found"
        return runCatching {
            val proc = ProcessBuilder(adb.absolutePath, "devices").redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor(4, TimeUnit.SECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            val devs = out.lines().drop(1)
                .map { it.trim() }
                .filter { it.isNotEmpty() && "\tdevice" in it }
                .map { it.substringBefore('\t') }
            if (devs.isNotEmpty()) true to "Android connected (${devs.first()})" else false to "No Android device plugged in"
        }.getOrElse { false to "adb probe failed: ${it.message}" }
    }

    /**
     * Incremental read-only sync of Hunt's Android `map.db` and `sessions/` into `imports/android-phone/`.
     * - Prevents concurrent pulls if clicked twice.
     * - Validates SQLite header AND WAL magic bytes before overwriting existing healthy `map.db` (never writes `"cat: No such file"` as `map.db-wal`!).
     * - Pulls only NEW session folders not already synced locally so repeat syncs finish in ~2 seconds!
     */
    fun pullFromAndroid(): Pair<ReviewDataset, String> {
        if (!adbPullInProgress.compareAndSet(false, true)) {
            throw IllegalStateException("Android capture sync is already running — wait a moment…")
        }
        try {
            val adb = findAdb() ?: throw IllegalStateException("adb not found on PATH or ANDROID_HOME")
            val (connected, msg) = probeAdbDevice()
            if (!connected) throw IllegalStateException(msg)

            val destDir = File(importsDir, "android-phone").apply { mkdirs() }
            val notes = ArrayList<String>()

            // 1. Pull map.db cleanly into a temp file, validate SQLite opens cleanly, then atomically replace!
            val dbTarget = File(destDir, "map.db")
            var dbPulled = false
            for (attempt in 1..2) {
                val tmpDb = File(destDir, "map.db.pulling")
                val tmpWal = File(destDir, "map.db.pulling-wal")
                runCatching { tmpDb.delete(); tmpWal.delete() }
                val ok = runCatching {
                    val p = ProcessBuilder(adb.absolutePath, "exec-out", "run-as", "com.hunt.app", "cat", "databases/map.db").start()
                    val bytes = p.inputStream.readBytes()
                    p.waitFor(20, TimeUnit.SECONDS)
                    if (bytes.size > 100 && isValidSqliteDbBytes(bytes)) {
                        tmpDb.writeBytes(bytes)
                        // Only attach WAL if the bytes start with real SQLite WAL magic (never stderr text!)
                        runCatching {
                            val pw = ProcessBuilder(adb.absolutePath, "exec-out", "run-as", "com.hunt.app", "cat", "databases/map.db-wal").start()
                            val wb = pw.inputStream.readBytes()
                            pw.waitFor(8, TimeUnit.SECONDS)
                            if (isValidSqliteWalBytes(wb)) tmpWal.writeBytes(wb)
                        }
                        // Verify the pulled SQLite copy actually opens without corruption
                        val check = readSqliteMapDb(tmpDb)
                        Files.move(tmpDb.toPath(), dbTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        val walTarget = File(destDir, "map.db-wal")
                        if (tmpWal.isFile) {
                            Files.move(tmpWal.toPath(), walTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        } else {
                            runCatching { walTarget.delete() }
                        }
                        notes += "Synced map.db (${check.first.size} devices, ${check.second.size} events)"
                        true
                    } else false
                }.getOrDefault(false)
                runCatching { tmpDb.delete(); tmpWal.delete() }
                if (ok) { dbPulled = true; break }
                Thread.sleep(450)
            }
            if (!dbPulled && !dbTarget.isFile) notes += "map.db unavailable (using walk sessions)"

            // 2. Incrementally pull only NEW walk folders from Android external sessions dir
            val sessTarget = File(destDir, "sessions").apply { mkdirs() }
            runCatching {
                val lp = ProcessBuilder(
                    adb.absolutePath, "shell", "ls", "-1", "/sdcard/Android/data/com.hunt.app/files/sessions"
                ).redirectErrorStream(true).start()
                val remoteNames = lp.inputStream.bufferedReader().readLines()
                    .map { it.trim() }
                    .filter { it.matches(Regex("\\d{8}-\\d{6}")) }
                lp.waitFor(8, TimeUnit.SECONDS)
                val existing = sessTarget.listFiles()?.filter { it.isDirectory }?.mapTo(HashSet()) { it.name }.orEmpty()
                // Always refresh the newest remote folder (may still be recording) + any missing folders
                val latestRemote = remoteNames.maxOrNull()
                val toPull = remoteNames.filter { it !in existing || it == latestRemote }
                var pulledCount = 0
                for (name in toPull) {
                    val p = ProcessBuilder(
                        adb.absolutePath, "pull",
                        "/sdcard/Android/data/com.hunt.app/files/sessions/$name",
                        sessTarget.absolutePath,
                    ).redirectErrorStream(true).start()
                    p.inputStream.readBytes()
                    p.waitFor(20, TimeUnit.SECONDS)
                    if (p.exitValue() == 0) pulledCount++
                }
                notes += if (pulledCount > 0) "Synced $pulledCount walk(s) (${remoteNames.size} total)" else "${remoteNames.size} walks already up to date"
            }

            val ds = loadDirectory(destDir)
            synchronized(lock) { current = ds }
            return ds to notes.joinToString(" · ").ifEmpty { "Synced Android captures" }
        } finally {
            adbPullInProgress.set(false)
        }
    }

    /** Compare two datasets (or split the loaded dataset at `splitEpochS`) using `:core` [WalkDiff]. */
    fun diffPaths(baselinePath: String?, currentPath: String?, splitEpochS: Double?): WalkDiff.Result {
        if (splitEpochS != null && baselinePath.isNullOrBlank()) {
            val ds = current ?: throw IllegalStateException("Load a capture first to run a time-split diff.")
            return WalkDiff.since(ds.items, splitEpochS)
        }
        require(!baselinePath.isNullOrBlank() && !currentPath.isNullOrBlank()) {
            "Provide baseline and current paths (or a split timestamp)."
        }
        val base = loadDirectoryOrFile(baselinePath)
        val curr = loadDirectoryOrFile(currentPath)
        return WalkDiff.compare(base.items, curr.items)
    }

    private fun loadDirectoryOrFile(pathStr: String): ReviewDataset {
        val f = File(pathStr)
        return when {
            f.isDirectory -> loadDirectory(f)
            f.name.endsWith(".db", true) -> loadSqliteMapDb(f)
            f.name.endsWith(".zip", true) -> loadZipArchive(f)
            else -> loadDirectory(f)
        }
    }

    /** Export either the loaded review dataset or live overnight data as WiGLE CSV, GeoJSON, KML, or Markdown Report. */
    fun export(
        format: String,
        items: List<MapItem>,
        events: List<MapEvent>,
        tracks: List<List<Location>>,
        report: OvernightReport,
    ): Pair<String, String> = when (format.lowercase(Locale.US)) {
        "wigle", "csv" -> "text/csv; charset=utf-8" to MapExports.toWigleCsv(items, deviceModel = "Hunt-Desktop")
        "geojson", "json" -> "application/geo+json; charset=utf-8" to MapExports.toGeoJson(items, events, tracks)
        "kml" -> "application/vnd.google-earth.kml+xml; charset=utf-8" to MapExports.toKml(items, events, tracks, docName = "Hunt — ${report.sessionName}")
        "report", "md", "markdown" -> "text/markdown; charset=utf-8" to report.toMarkdown()
        else -> throw IllegalArgumentException("Unknown export format: $format")
    }

    /**
     * Lightweight summary JSON for the UI (< 200 KB even on 40,000+ device imports!).
     * Map pins & Devices rows are served via fast viewport-culled / paginated endpoints so UI never lags.
     */
    fun datasetSummaryJson(ds: ReviewDataset): String = JsonUtil.obj(
        "name" to ds.name,
        "source_path" to ds.sourcePath,
        "source_kind" to ds.sourceKind,
        "item_count" to ds.items.size,
        "geo_count" to ds.pins.size,
        "threat_count" to ds.threatPins.size,
        "event_count" to ds.events.size,
        "geo_event_count" to ds.events.count { it.lat != 0.0 || it.lon != 0.0 },
        "track_count" to ds.tracks.size,
        "time_min" to ds.timeBounds.first,
        "time_max" to ds.timeBounds.second,
        "has_sweeps" to (File(ds.sourcePath, "sweeps.rec.gz").isFile || File(ds.sourcePath, "sweeps.rec").isFile),
        "bounds" to ds.bounds?.let { b ->
            JsonUtil.Raw(JsonUtil.obj("min_lat" to b.minLat, "max_lat" to b.maxLat, "min_lon" to b.minLon, "max_lon" to b.maxLon))
        },
        "category_counts" to ds.categoryCounts,
        "tracks" to ds.tracks.map { seg ->
            JsonUtil.Raw(JsonUtil.arr(seg.map { p -> JsonUtil.Raw(JsonUtil.arr(listOf(p.lat, p.lon))) }))
        },
        "aircraft" to ds.aircraft.map { a ->
            JsonUtil.Raw(
                JsonUtil.obj(
                    "icao" to a.icao,
                    "callsign" to a.callsign,
                    "country" to a.country,
                    "role" to a.role.name,
                    "role_label" to a.role.label,
                    "lat" to a.lat,
                    "lon" to a.lon,
                    "alt_ft" to a.altitudeFt,
                    "speed_kt" to a.speedKt,
                    "heading_deg" to a.headingDeg,
                    "circling" to a.circling,
                    "emergency" to a.emergency.name,
                    "messages" to a.messages,
                    "first_seen" to a.firstSeen,
                    "last_seen" to a.lastSeen,
                    "telemetry" to a.telemetryLine(),
                    "trail" to a.trail.map { tp -> JsonUtil.Raw(JsonUtil.arr(listOf(tp.lat, tp.lon))) },
                )
            )
        },
        "report" to JsonUtil.Raw(ds.report.toJson()),
        "replay_freqs_mhz" to ds.replayFreqsMHz,
        "replay_waterfall" to ds.replaySpectrum.map { (t, row) ->
            JsonUtil.Raw(JsonUtil.obj("t" to t, "db" to row))
        },
    )

    companion object {
        fun isValidSqliteDbBytes(bytes: ByteArray): Boolean =
            bytes.size >= 16 && String(bytes, 0, 15) == "SQLite format 3"

        /** SQLite WAL files always start with 0x377F0682 or 0x377F0683 and are at least 32 bytes. */
        fun isValidSqliteWalBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 32) return false
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            return b0 == 0x37 && b1 == 0x7F && b2 == 0x06 && (b3 == 0x82 || b3 == 0x83)
        }

        fun isValidSqliteWalFile(f: File): Boolean = runCatching {
            if (f.length() < 32L) return false
            val hdr = ByteArray(32)
            f.inputStream().use { if (it.read(hdr) < 32) return false }
            isValidSqliteWalBytes(hdr)
        }.getOrDefault(false)

        /** Distance-based polyline decimation so 150 walks draw at locked 60 FPS with crisp fidelity. */
        fun decimateTrack(fixes: List<MapAgg.Fix>, minSpacingM: Double = 18.0, maxPoints: Int = 140): List<Location> {
            if (fixes.size <= 2) return fixes.map { Location(it.lat, it.lon, it.accM) }
            val out = ArrayList<Location>(minOf(fixes.size, maxPoints))
            var last = fixes.first()
            out += Location(last.lat, last.lon, last.accM)
            for (i in 1 until fixes.size - 1) {
                val cur = fixes[i]
                val dNorth = (cur.lat - last.lat) * 111_320.0
                val dEast = (cur.lon - last.lon) * 111_320.0 * cos(Math.toRadians(cur.lat)).coerceAtLeast(0.2)
                if (hypot(dNorth, dEast) >= minSpacingM) {
                    out += Location(cur.lat, cur.lon, cur.accM)
                    last = cur
                }
            }
            val end = fixes.last()
            out += Location(end.lat, end.lon, end.accM)
            if (out.size <= maxPoints) return out
            val stride = (out.size.toDouble() / maxPoints).coerceAtLeast(1.0)
            val reduced = ArrayList<Location>(maxPoints + 1)
            var idx = 0.0
            while (idx.toInt() < out.size - 1) {
                reduced += out[idx.toInt()]
                idx += stride
            }
            reduced += out.last()
            return reduced
        }

        /** Serialize one [MapItem] with FULL v2 2D trilateration [Place] & walk guidance (used on click/inspect). */
        fun mapItemToJson(m: MapItem): String {
            val pl = m.place
            val cat = m.category
            return JsonUtil.obj(
                "key" to MapAgg.key(m.layer, m.id),
                "layer" to m.layer.name,
                "id" to m.id,
                "label" to m.label,
                "kind" to m.kind,
                "vendor" to m.vendor,
                "detail" to m.detail,
                "best_rssi" to m.bestRssi,
                "lat" to m.drawLat,
                "lon" to m.drawLon,
                "raw_lat" to m.lat,
                "raw_lon" to m.lon,
                "first_t" to m.firstT,
                "last_t" to m.lastT,
                "n" to m.n,
                "flag" to m.flag,
                "group" to m.group,
                "adv" to m.adv,
                "cat_id" to cat.name,
                "cat_title" to cat.title,
                "cat_short" to cat.short,
                "threat" to cat.threat,
                "place_kind" to pl.kind.name,
                "place_method" to pl.method.name,
                "place_badge" to pl.method.badge,
                "radius_m" to Math.rint(pl.radiusM * 10.0) / 10.0,
                "spread_m" to Math.rint(pl.spreadM * 10.0) / 10.0,
                "fit_error_db" to Math.rint(pl.fitErrorDb * 10.0) / 10.0,
                "spot_count" to pl.spotCount,
                "path_loss_n" to Math.rint(pl.pathLossN * 100.0) / 100.0,
                "guidance" to pl.guidance,
                "readings" to m.readings.sortedByDescending { it.rssi }.take(10).map { r ->
                    JsonUtil.Raw(JsonUtil.obj("lat" to r.lat, "lon" to r.lon, "rssi" to r.rssi, "acc_m" to r.accM))
                },
            )
        }

        /** Compact row JSON for paginated Devices table (includes first_t / last_t capture times!). */
        fun deviceRowJson(m: MapItem): String {
            val cat = m.category
            val (la, lo) = ReviewDataset.fastCoords(m)
            val badge = when {
                m.exactLat != 0.0 || m.exactLon != 0.0 -> "EXACT GPS"
                m.readings.size >= 4 -> "TRILATERATED"
                m.readings.size >= 2 -> "ALONG WALK"
                la != 0.0 || lo != 0.0 -> "NEAR AREA"
                else -> "STATIONARY"
            }
            return JsonUtil.obj(
                "key" to MapAgg.key(m.layer, m.id),
                "layer" to m.layer.name,
                "id" to m.id,
                "label" to m.label,
                "vendor" to m.vendor,
                "best_rssi" to m.bestRssi,
                "lat" to la,
                "lon" to lo,
                "first_t" to m.firstT,
                "last_t" to m.lastT,
                "n" to m.n,
                "cat_id" to cat.name,
                "cat_short" to cat.short,
                "cat_title" to cat.title,
                "threat" to cat.threat,
                "place_badge" to badge,
            )
        }

        private fun mergeMapItems(target: MutableMap<String, MapItem>, incoming: Collection<MapItem>) {
            for (v in incoming) {
                val k = MapAgg.key(v.layer, v.id)
                val old = target[k]
                target[k] = if (old == null) v else old.copy(
                    label = if (old.kind == "other" || old.kind == "ap") v.label else old.label,
                    kind = if (old.kind == "other" || old.kind == "ap") v.kind else old.kind,
                    bestRssi = maxOf(old.bestRssi, v.bestRssi),
                    lat = if (v.bestRssi > old.bestRssi) v.lat else old.lat,
                    lon = if (v.bestRssi > old.bestRssi) v.lon else old.lon,
                    firstT = minOf(old.firstT, v.firstT),
                    lastT = maxOf(old.lastT, v.lastT),
                    n = old.n + v.n,
                    wLat = old.wLat + v.wLat,
                    wLon = old.wLon + v.wLon,
                    wSum = old.wSum + v.wSum,
                    flag = old.flag ?: v.flag,
                    group = old.group.ifEmpty { v.group },
                    adv = old.adv.ifEmpty { v.adv },
                    readings = MapAgg.mergeReadings(old.readings, v.readings),
                )
            }
        }

        private fun parseEventPermissive(line: String): MapEvent? {
            if (line.isBlank()) return null
            val t = JsonUtil.getDouble(line, "t") ?: return null
            val kind = JsonUtil.getString(line, "kind") ?: return null
            return MapEvent(
                t = t,
                kind = kind,
                tier = JsonUtil.getString(line, "tier") ?: "NOTE",
                title = JsonUtil.getString(line, "title") ?: kind,
                freqMHz = JsonUtil.getDouble(line, "freq_mhz") ?: 0.0,
                strengthDb = JsonUtil.getDouble(line, "strength_db") ?: 0.0,
                lat = JsonUtil.getDouble(line, "lat") ?: 0.0,
                lon = JsonUtil.getDouble(line, "lon") ?: 0.0,
                detail = JsonUtil.getString(line, "detail") ?: "",
                mostLikely = JsonUtil.getString(line, "most_likely") ?: "",
                likelihood = JsonUtil.getString(line, "likelihood") ?: "",
                device = JsonUtil.getString(line, "device") ?: "",
            )
        }

        private fun parseAircraftLine(line: String, byIcao: MutableMap<String, Aircraft>) {
            if (line.isBlank()) return
            val icao = JsonUtil.getString(line, "icao") ?: return
            val t = JsonUtil.getDouble(line, "t") ?: return
            val lat = JsonUtil.getDouble(line, "lat")
            val lon = JsonUtil.getDouble(line, "lon")
            val alt = JsonUtil.getInt(line, "alt_ft")
            val spd = JsonUtil.getInt(line, "speed_kt")
            val hdg = JsonUtil.getDouble(line, "heading_deg")
            val vr = JsonUtil.getInt(line, "vrate_fpm")
            val cs = JsonUtil.getString(line, "callsign") ?: ""
            val country = JsonUtil.getString(line, "country") ?: ""
            val role = runCatching { AircraftRole.valueOf(JsonUtil.getString(line, "role") ?: "GENERAL") }.getOrDefault(AircraftRole.GENERAL)
            val emerg = runCatching { EmergencyStatus.valueOf(JsonUtil.getString(line, "emergency") ?: "NONE") }.getOrDefault(EmergencyStatus.NONE)
            val circling = JsonUtil.getBool(line, "circling") ?: false
            val dbfs = JsonUtil.getDouble(line, "level_dbfs") ?: -40.0
            val msgs = JsonUtil.getInt(line, "messages") ?: 1

            val prev = byIcao[icao]
            val trail = prev?.trail?.toMutableList() ?: ArrayList()
            if (lat != null && lon != null) {
                if (trail.isEmpty() || trail.last().lat != lat || trail.last().lon != lon) {
                    trail += TrailPoint(t, lat, lon, alt)
                    if (trail.size > 120) trail.removeAt(0)
                }
            }
            byIcao[icao] = Aircraft(
                icao = icao,
                callsign = cs.ifEmpty { prev?.callsign ?: "" },
                country = country.ifEmpty { prev?.country ?: "" },
                role = if (role != AircraftRole.GENERAL) role else (prev?.role ?: role),
                lat = lat ?: prev?.lat,
                lon = lon ?: prev?.lon,
                altitudeFt = alt ?: prev?.altitudeFt,
                speedKt = spd ?: prev?.speedKt,
                headingDeg = hdg ?: prev?.headingDeg,
                verticalRateFpm = vr ?: prev?.verticalRateFpm,
                emergency = if (emerg != EmergencyStatus.NONE) emerg else (prev?.emergency ?: EmergencyStatus.NONE),
                levelDbfs = maxOf(dbfs, prev?.levelDbfs ?: dbfs),
                messages = maxOf(msgs, (prev?.messages ?: 0) + 1),
                firstSeen = minOf(t, prev?.firstSeen ?: t),
                lastSeen = maxOf(t, prev?.lastSeen ?: t),
                circling = circling || (prev?.circling == true),
                trail = trail,
            )
        }
    }
}
