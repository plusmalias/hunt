package com.hunt.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/** A known fixed camera location imported from an external dataset (OSM, a DeFlock-style export, a CSV). */
data class CameraPoi(val lat: Double, val lon: Double, val kind: String, val label: String)

/**
 * Imports known fixed-camera locations so they can be overlaid on the map — see a speed / ANPR / CCTV
 * camera on your route even without a live detection. Offline-first: the user imports a file (no network,
 * no phoning a remote service). Accepts OSM Overpass JSON, a GeoJSON FeatureCollection, or simple CSV
 * (`lat,lon[,label[,kind]]`). Not tied to any one vendor or country (Flock doesn't operate in AU).
 */
object CameraPoiImport {
    fun parse(text: String): List<CameraPoi> {
        val t = text.trim()
        return if (t.startsWith("{")) runCatching { parseJson(t) }.getOrDefault(emptyList()) else parseCsv(t)
    }

    private fun parseJson(t: String): List<CameraPoi> {
        val root = JSONObject(JSONTokener(t))
        val out = ArrayList<CameraPoi>()
        root.optJSONArray("elements")?.let { els ->   // OSM Overpass
            for (i in 0 until els.length()) {
                val e = els.optJSONObject(i) ?: continue
                val center = e.optJSONObject("center")
                val lat = if (e.has("lat")) e.optDouble("lat") else center?.optDouble("lat") ?: continue
                val lon = if (e.has("lon")) e.optDouble("lon") else center?.optDouble("lon") ?: continue
                if (lat.isNaN() || lon.isNaN()) continue
                out += poiFromTags(lat, lon, e.optJSONObject("tags"))
            }
            return out
        }
        root.optJSONArray("features")?.let { fs ->   // GeoJSON FeatureCollection
            for (i in 0 until fs.length()) {
                val f = fs.optJSONObject(i) ?: continue
                val g = f.optJSONObject("geometry") ?: continue
                if (g.optString("type") != "Point") continue
                val c = g.optJSONArray("coordinates") ?: continue
                if (c.length() < 2) continue
                val lon = c.optDouble(0); val lat = c.optDouble(1)
                if (lat.isNaN() || lon.isNaN()) continue
                out += poiFromTags(lat, lon, f.optJSONObject("properties"))
            }
        }
        return out
    }

    private fun poiFromTags(lat: Double, lon: Double, tags: JSONObject?): CameraPoi {
        val sub = tags?.optString("surveillance:type").orEmpty()
        val camType = tags?.optString("camera:type").orEmpty()
        val highway = tags?.optString("highway").orEmpty()
        val manMade = tags?.optString("man_made").orEmpty()
        val kind = when {
            highway == "speed_camera" -> "speed_camera"
            sub.equals("ALPR", true) || camType.equals("anpr", true) -> "alpr"
            manMade == "surveillance" -> "cctv"
            else -> "camera"
        }
        val name = tags?.optString("name").orEmpty().ifBlank { tags?.optString("operator").orEmpty() }
        val label = name.ifBlank { defaultLabel(kind) }
        return CameraPoi(lat, lon, kind, label)
    }

    private fun defaultLabel(kind: String) = when (kind) {
        "speed_camera" -> "Speed camera"; "alpr" -> "ANPR camera"; "cctv" -> "CCTV camera"; else -> "Camera"
    }

    private fun parseCsv(t: String): List<CameraPoi> {
        val out = ArrayList<CameraPoi>()
        for (line in t.lineSequence()) {
            if (line.isBlank()) continue
            val p = line.split(',').map { it.trim().trim('"') }
            val lat = p.getOrNull(0)?.toDoubleOrNull() ?: continue   // header or junk row is skipped
            val lon = p.getOrNull(1)?.toDoubleOrNull() ?: continue
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
            val kind = p.getOrNull(3)?.lowercase()?.ifBlank { null } ?: "camera"
            val label = p.getOrNull(2)?.ifBlank { null } ?: defaultLabel(kind)
            out += CameraPoi(lat, lon, kind, label)
        }
        return out
    }
}

/** Persistent store of imported known-camera POIs, overlaid on the map behind a toggle. */
object CameraPoiStore {
    val pois = MutableStateFlow<List<CameraPoi>>(emptyList())
    private fun file(ctx: Context) = File(ctx.filesDir, "camera_pois.tsv")

    fun load(ctx: Context) {
        val f = file(ctx)
        pois.value = if (!f.exists()) emptyList() else runCatching {
            f.readLines().mapNotNull { ln ->
                val p = ln.split('\t'); if (p.size < 4) return@mapNotNull null
                val lat = p[0].toDoubleOrNull() ?: return@mapNotNull null
                val lon = p[1].toDoubleOrNull() ?: return@mapNotNull null
                CameraPoi(lat, lon, p[2], p[3])
            }
        }.getOrDefault(emptyList())
    }

    /** Import a dataset, merge with what's loaded (dedupe by rounded position), persist. Returns (added, total). */
    fun import(ctx: Context, text: String): Pair<Int, Int> {
        val parsed = CameraPoiImport.parse(text)
        if (parsed.isEmpty()) throw IllegalArgumentException("No camera points found (expected OSM/GeoJSON JSON or lat,lon CSV)")
        val merged = LinkedHashMap<String, CameraPoi>()
        fun key(p: CameraPoi) = "%.5f,%.5f".format(p.lat, p.lon)
        for (p in pois.value) merged[key(p)] = p
        var added = 0
        for (p in parsed) if (merged.put(key(p), p) == null) added++
        val all = merged.values.toList()
        val clean = { s: String -> s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ') }
        file(ctx).writeText(all.joinToString("\n") { "${it.lat}\t${it.lon}\t${clean(it.kind)}\t${clean(it.label)}" } + "\n")
        pois.value = all
        return added to all.size
    }

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
        pois.value = emptyList()
    }
}
