package com.hunt.desktop

import com.hunt.core.detect.Category
import com.hunt.core.map.Layer
import com.hunt.core.map.MapAgg
import java.io.File
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot

/** One device / aircraft appearing across multiple separate overnight sessions or walks. */
data class RepeatVisitor(
    val key: String,
    val layer: String,
    val id: String,
    val label: String,
    val catShort: String,
    val threat: Boolean,
    val sessionsCount: Int,
    val sessions: List<String>,
    val totalHits: Int,
    val bestRssi: Int,
    val firstT: Double,
    val lastT: Double,
    val maxSpreadM: Double,
    val coTravelFlag: Boolean,
    val lat: Double,
    val lon: Double,
)

/** Result of scanning all saved desktop overnight sessions & imported Android walks for recurring visitors. */
data class ForensicsReport(
    val sessionsScanned: Int,
    val sessionNames: List<String>,
    val totalUniqueDevices: Int,
    val repeatCount: Int,
    val coTravelCount: Int,
    val visitors: List<RepeatVisitor>,
) {
    fun toJson(): String = JsonUtil.obj(
        "sessions_scanned" to sessionsScanned,
        "session_names" to sessionNames,
        "total_unique_devices" to totalUniqueDevices,
        "repeat_count" to repeatCount,
        "co_travel_count" to coTravelCount,
        "visitors" to visitors.map { v ->
            JsonUtil.Raw(
                JsonUtil.obj(
                    "key" to v.key,
                    "layer" to v.layer,
                    "id" to v.id,
                    "label" to v.label,
                    "cat_short" to v.catShort,
                    "threat" to v.threat,
                    "sessions_count" to v.sessionsCount,
                    "sessions" to v.sessions,
                    "total_hits" to v.totalHits,
                    "best_rssi" to v.bestRssi,
                    "first_t" to v.firstT,
                    "last_t" to v.lastT,
                    "max_spread_m" to Math.rint(v.maxSpreadM),
                    "co_travel" to v.coTravelFlag,
                    "lat" to v.lat,
                    "lon" to v.lon,
                )
            )
        },
    )
}

/**
 * Desktop-exclusive previous-capture forensics engine:
 * - **Cross-Session Repeat Visitor & Cross-Walk Co-Travel Detector:** scans saved overnight sessions and
 *   Android walk folders (`radios.csv` + `track.csv` + `aircraft.jsonl`) to find devices that keep showing
 *   up across separate nights or follow you across multiple distinct GPS locations (> 200 m apart).
 * - **Evidence Case Report Builder:** combines loaded captures, Morning Briefing, repeat visitors, and
 *   analyst notes/tags into a clean Markdown evidence report.
 */
object CaptureForensics {

    private class Acc(
        val key: String,
        val layer: Layer,
        val id: String,
        var label: String,
        var kind: String,
        var bestRssi: Int,
        var firstT: Double,
        var lastT: Double,
    ) {
        val sessions = LinkedHashSet<String>()
        var hits = 0
        /** Representative GPS fix per session so a chatty session never crowds out other walks' coordinates. */
        val sessionCoords = LinkedHashMap<String, Pair<Double, Double>>()
        val sessionBestRssi = HashMap<String, Int>()
        var bestLat = 0.0
        var bestLon = 0.0
    }

    /**
     * Scan up to [maxSessions] most recent session folders (Desktop overnight sessions + Android walk folders
     * inside `imports/<name>/sessions/` or `sessions/`) and find devices appearing in >= [minSessions] distinct sessions.
     */
    fun analyzeCrossSessionRepeats(
        dataDir: File,
        mine: Set<String> = emptySet(),
        minSessions: Int = 2,
        maxSessions: Int = 45,
    ): ForensicsReport {
        val sessionDirs = ArrayList<Pair<String, File>>()
        // 1. Desktop overnight sessions
        File(dataDir, "sessions").listFiles()?.filter { it.isDirectory }?.forEach { d ->
            if (File(d, "radios.csv").isFile || File(d, "aircraft.jsonl").isFile) {
                sessionDirs += "Night:${d.name}" to d
            }
        }
        // 2. Imported Android walk sessions (dedupe by walk folder name so repeated pulls don't double-count!)
        val seenWalkNames = HashSet<String>()
        val importRoots = File(dataDir, "imports").listFiles()?.filter { it.isDirectory }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
        for (imp in importRoots) {
            val nested = File(imp, "sessions").takeIf { it.isDirectory }
                ?.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }.orEmpty()
            for (w in nested) {
                if (seenWalkNames.add(w.name) && (File(w, "radios.csv").isFile || File(w, "aircraft.jsonl").isFile)) {
                    sessionDirs += "Walk:${w.name}" to w
                }
            }
            if (nested.isEmpty() && File(imp, "radios.csv").isFile && seenWalkNames.add(imp.name)) {
                sessionDirs += "Import:${imp.name}" to imp
            }
        }

        val recent = sessionDirs.sortedByDescending { it.second.name }.take(maxSessions)
        val byKey = HashMap<String, Acc>(4096)

        for ((sessTag, dir) in recent) {
            val track = File(dir, "track.csv").takeIf { it.isFile }?.useLines { MapAgg.parseTrack(it) }.orEmpty()
            val radios = File(dir, "radios.csv").takeIf { it.isFile }?.useLines { MapAgg.parseRadios(it) }.orEmpty()
            for (r in radios) {
                if (r.id in mine) continue
                val layer = when (r.source) {
                    "ble" -> Layer.BLE
                    "wifi" -> Layer.WIFI
                    "cell" -> Layer.CELL
                    else -> continue
                }
                val k = MapAgg.key(layer, r.id)
                val acc = byKey.getOrPut(k) { Acc(k, layer, r.id, r.label, r.kind, r.rssi, r.t, r.t) }
                acc.sessions += sessTag
                acc.hits++
                if (r.rssi > acc.bestRssi) acc.bestRssi = r.rssi
                if (r.t < acc.firstT) acc.firstT = r.t
                if (r.t > acc.lastT) acc.lastT = r.t
                if (acc.kind == "other" || acc.kind == "ap") {
                    if (r.kind != "other" && r.kind != "ap") { acc.kind = r.kind; acc.label = r.label }
                }
                val fix = if (track.isNotEmpty()) MapAgg.nearest(track, r.t, maxDtS = 45.0) else null
                if (fix != null && fix.accM <= 80.0) {
                    if (acc.bestLat == 0.0 || r.rssi >= acc.bestRssi) {
                        acc.bestLat = fix.lat; acc.bestLon = fix.lon
                    }
                    val prevBest = acc.sessionBestRssi[sessTag]
                    if (prevBest == null || r.rssi > prevBest) {
                        acc.sessionBestRssi[sessTag] = r.rssi
                        acc.sessionCoords[sessTag] = fix.lat to fix.lon
                    }
                }
            }
            // Include ADS-B aircraft appearing across nights!
            File(dir, "aircraft.jsonl").takeIf { it.isFile }?.useLines { lines ->
                lines.forEach { line ->
                    val icao = JsonUtil.getString(line, "icao") ?: return@forEach
                    if (icao in mine) return@forEach
                    val t = JsonUtil.getDouble(line, "t") ?: return@forEach
                    val cs = JsonUtil.getString(line, "callsign").orEmpty()
                    val role = JsonUtil.getString(line, "role") ?: "GENERAL"
                    val dbfs = (JsonUtil.getDouble(line, "level_dbfs") ?: -40.0).toInt()
                    val la = JsonUtil.getDouble(line, "lat")
                    val lo = JsonUtil.getDouble(line, "lon")
                    val k = MapAgg.key(Layer.AIRCRAFT, icao)
                    val kind = when (role) { "POLICE" -> "aircraft_police"; "MILITARY" -> "aircraft_mil"; else -> "aircraft" }
                    val lbl = if (cs.isNotEmpty()) "$cs ($icao)" else "Aircraft $icao"
                    val acc = byKey.getOrPut(k) { Acc(k, Layer.AIRCRAFT, icao, lbl, kind, dbfs, t, t) }
                    acc.sessions += sessTag
                    acc.hits++
                    if (cs.isNotEmpty() && acc.label.startsWith("Aircraft ")) acc.label = lbl
                    if (dbfs > acc.bestRssi) acc.bestRssi = dbfs
                    if (t < acc.firstT) acc.firstT = t
                    if (t > acc.lastT) acc.lastT = t
                    if (la != null && lo != null) { acc.bestLat = la; acc.bestLon = lo }
                }
            }
        }

        val visitors = ArrayList<RepeatVisitor>()
        for (a in byKey.values) {
            if (a.sessions.size < minSessions) continue
            val cat = when (a.layer) {
                Layer.BLE -> Category.ofGroup(MapAgg.bleGroupFor(a.kind, a.label))
                Layer.WIFI -> MapAgg.wifiCategory(a.kind, a.label, "")
                Layer.CELL -> Category.TOWERS
                Layer.AIRCRAFT -> when (a.kind) {
                    "aircraft_police" -> Category.POLICE
                    "aircraft_military" -> Category.MILITARY
                    else -> Category.AIRCRAFT
                }
            }
            val spreadM = maxSpreadMeters(a.sessionCoords.values.toList())
            // Cross-walk Co-Travel: mobile radio (BLE / Wi-Fi non-cell) seen across >=2 walks > 220 m apart!
            val isMobile = a.layer == Layer.BLE || (a.layer == Layer.WIFI && cat != Category.ROUTERS)
            val coTravel = isMobile && spreadM >= 220.0
            visitors += RepeatVisitor(
                key = a.key,
                layer = a.layer.name,
                id = a.id,
                label = a.label,
                catShort = cat.short,
                threat = cat.threat || coTravel,
                sessionsCount = a.sessions.size,
                sessions = a.sessions.toList(),
                totalHits = a.hits,
                bestRssi = a.bestRssi,
                firstT = a.firstT,
                lastT = a.lastT,
                maxSpreadM = spreadM,
                coTravelFlag = coTravel,
                lat = a.bestLat,
                lon = a.bestLon,
            )
        }

        visitors.sortWith(
            compareByDescending<RepeatVisitor> { it.coTravelFlag }
                .thenByDescending { it.threat }
                .thenByDescending { it.sessionsCount }
                .thenByDescending { it.totalHits }
        )
        return ForensicsReport(
            sessionsScanned = recent.size,
            sessionNames = recent.map { it.first },
            totalUniqueDevices = byKey.size,
            repeatCount = visitors.size,
            coTravelCount = visitors.count { it.coTravelFlag },
            visitors = visitors.take(250),
        )
    }

    private fun maxSpreadMeters(pts: List<Pair<Double, Double>>): Double {
        if (pts.size < 2) return 0.0
        var maxD = 0.0
        for (i in pts.indices) {
            val (la1, lo1) = pts[i]
            val cosLat = cos(Math.toRadians(la1)).coerceAtLeast(0.2)
            for (j in i + 1 until pts.size) {
                val (la2, lo2) = pts[j]
                val d = hypot((la2 - la1) * 111_320.0, (lo2 - lo1) * 111_320.0 * cosLat)
                if (d > maxD) maxD = d
            }
        }
        return maxD
    }

    /** Export a full Markdown Evidence Case Report merging Morning Briefing + Analyst Notes + Cross-Session Repeat Visitors. */
    fun buildEvidenceCaseMarkdown(
        report: OvernightReport,
        annotations: UserAnnotations,
        forensics: ForensicsReport?,
    ): String {
        val sb = StringBuilder(4096)
        sb.append(report.toMarkdown())
        val notes = annotations.notes().values.sortedByDescending { it.updatedT }
        if (notes.isNotEmpty()) {
            sb.append("## Analyst Investigation Notes & Evidence Tags\n\n")
            sb.append("| Tag | Device / Target ID | Note |\n|---|---|---|\n")
            for (n in notes) {
                sb.append("| `").append(n.tag).append("` | `").append(n.id).append("` | ")
                    .append(n.note.replace("|", "/")).append(" |\n")
            }
            sb.append("\n")
        }
        if (forensics != null && forensics.visitors.isNotEmpty()) {
            sb.append("## Cross-Session Repeat Visitors & Co-Travel Forensics\n\n")
            sb.append("Scanned **").append(forensics.sessionsScanned).append("** sessions · **")
                .append(forensics.repeatCount).append("** recurring devices · **")
                .append(forensics.coTravelCount).append("** cross-walk co-travel candidates\n\n")
            sb.append("| Flag | Layer | Device | ID | Sessions | Max Spread | Best Signal |\n")
            sb.append("|---|---|---|---|---:|---:|---:|\n")
            for (v in forensics.visitors.take(40)) {
                val flag = when { v.coTravelFlag -> "CO-TRAVEL"; v.threat -> "THREAT"; else -> "Repeat" }
                val spread = if (v.maxSpreadM >= 10.0) String.format(Locale.US, "%.0f m", v.maxSpreadM) else "Stationary"
                sb.append("| ").append(flag).append(" | ").append(v.layer)
                    .append(" | ").append(v.label.replace("|", "/"))
                    .append(" | `").append(v.id).append("`")
                    .append(" | ").append(v.sessionsCount)
                    .append(" | ").append(spread)
                    .append(" | ").append(v.bestRssi).append(" dBm |\n")
            }
            sb.append("\n")
        }
        return sb.toString()
    }
}
