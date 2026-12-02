package com.hunt.core.map

import com.hunt.core.engine.Location
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Industry-standard offline geospatial exports for Hunt capture maps (pure Kotlin, JVM-tested):
 *  - **WiGLE CSV v1.4** (imports into WiGLE, Kismet, QGIS)
 *  - **GeoJSON (RFC 7946)** FeatureCollection (QGIS, Mapbox, Felt, geojson.io)
 *  - **KML 2.2** with category folders + walk track (Google Earth, ATAK)
 */
object MapExports {

    private fun utcFmt(pattern: String): SimpleDateFormat =
        SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    private fun fmtTime(epochS: Double): String = utcFmt("yyyy-MM-dd HH:mm:ss").format(Date((epochS * 1000.0).toLong()))
    private fun fmtIso(epochS: Double): String = utcFmt("yyyy-MM-dd'T'HH:mm:ss'Z'").format(Date((epochS * 1000.0).toLong()))

    /**
     * WiGLE v1.4 CSV format. Exports Wi-Fi, BLE, and Cellular captures with valid coordinates.
     * Coordinates use Hunt's best estimated/exact device position ([MapItem.drawLat], [MapItem.drawLon]).
     */
    fun toWigleCsv(items: List<MapItem>, deviceModel: String = "Hunt", appVersion: String = "0.2.0"): String {
        val sb = StringBuilder(items.size * 96 + 256)
        sb.append("WigleWifi-1.4,appRelease=").append(csvCell(appVersion))
            .append(",model=").append(csvCell(deviceModel))
            .append(",release=Android,device=Hunt,display=Hunt,board=Hunt,brand=Hunt\n")
        sb.append("MAC,SSID,AuthMode,FirstSeen,Channel,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,Type\n")
        for (m in items.sortedBy { it.firstT }) {
            if (m.drawLat == 0.0 && m.drawLon == 0.0) continue
            val type = when (m.layer) {
                Layer.WIFI -> "WIFI"
                Layer.BLE -> "BLE"
                Layer.CELL -> if (m.kind.startsWith("2G")) "GSM" else if (m.kind.startsWith("3G")) "WCDMA" else if (m.kind.startsWith("5G")) "NR" else "LTE"
                Layer.AIRCRAFT -> "ADSB"
            }
            val auth = when (m.layer) {
                Layer.WIFI -> "[${m.kind.ifEmpty { "ESS" }}]"
                Layer.BLE -> "[BLE:${m.category.short}]"
                Layer.CELL -> "[${m.kind}]"
                Layer.AIRCRAFT -> "[ADSB:${m.kind}]"
            }
            val ch = extractChannel(m.detail)
            sb.append(csvCell(m.id)).append(',')
                .append(csvCell(m.label)).append(',')
                .append(csvCell(auth)).append(',')
                .append(fmtTime(m.firstT)).append(',')
                .append(ch).append(',')
                .append(m.bestRssi).append(',')
                .append(String.format(Locale.US, "%.6f", m.drawLat)).append(',')
                .append(String.format(Locale.US, "%.6f", m.drawLon)).append(',')
                .append("0,")
                .append(String.format(Locale.US, "%.1f", m.place.radiusM)).append(',')
                .append(type).append('\n')
        }
        return sb.toString()
    }

    /** RFC 7946 GeoJSON FeatureCollection with captures, events, and walk tracks. */
    fun toGeoJson(
        items: List<MapItem>,
        events: List<MapEvent> = emptyList(),
        tracks: List<List<Location>> = emptyList(),
    ): String {
        val features = ArrayList<String>(items.size + events.size + tracks.size)
        for (m in items) {
            if (m.drawLat == 0.0 && m.drawLon == 0.0) continue
            val props = buildString {
                append('{')
                append("\"feature_type\":\"capture\"")
                append(",\"layer\":").append(jq(m.layer.name))
                append(",\"id\":").append(jq(m.id))
                append(",\"label\":").append(jq(m.label))
                append(",\"category\":").append(jq(m.category.title))
                append(",\"threat\":").append(m.category.threat)
                append(",\"kind\":").append(jq(m.kind))
                append(",\"vendor\":").append(jq(m.vendor.orEmpty()))
                append(",\"best_rssi\":").append(m.bestRssi)
                append(",\"sightings\":").append(m.n)
                append(",\"place_kind\":").append(jq(m.place.kind.name))
                append(",\"radius_m\":").append(String.format(Locale.US, "%.1f", m.place.radiusM))
                append(",\"first_seen\":").append(jq(fmtIso(m.firstT)))
                append(",\"last_seen\":").append(jq(fmtIso(m.lastT)))
                append(",\"detail\":").append(jq(m.detail))
                append('}')
            }
            features += "{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[" +
                String.format(Locale.US, "%.6f,%.6f", m.drawLon, m.drawLat) +
                "]},\"properties\":$props}"
        }
        for (e in events) {
            if (e.lat == 0.0 && e.lon == 0.0) continue
            val props = buildString {
                append('{')
                append("\"feature_type\":\"event\"")
                append(",\"tier\":").append(jq(e.tier))
                append(",\"kind\":").append(jq(e.kind))
                append(",\"title\":").append(jq(e.title))
                append(",\"freq_mhz\":").append(String.format(Locale.US, "%.3f", e.freqMHz))
                append(",\"strength_db\":").append(String.format(Locale.US, "%.1f", e.strengthDb))
                append(",\"time\":").append(jq(fmtIso(e.t)))
                append(",\"device\":").append(jq(e.device))
                append(",\"detail\":").append(jq(e.detail))
                append('}')
            }
            features += "{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[" +
                String.format(Locale.US, "%.6f,%.6f", e.lon, e.lat) +
                "]},\"properties\":$props}"
        }
        tracks.forEachIndexed { idx, seg ->
            if (seg.size < 2) return@forEachIndexed
            val coords = seg.joinToString(",") { String.format(Locale.US, "[%.6f,%.6f]", it.lon, it.lat) }
            features += "{\"type\":\"Feature\",\"geometry\":{\"type\":\"LineString\",\"coordinates\":[$coords]}," +
                "\"properties\":{\"feature_type\":\"track\",\"segment\":${idx + 1},\"points\":${seg.size}}}"
        }
        return "{\"type\":\"FeatureCollection\",\"features\":[\n" + features.joinToString(",\n") + "\n]}\n"
    }

    /** KML 2.2 document grouped into folders by category + events + walk path (Google Earth / ATAK). */
    fun toKml(
        items: List<MapItem>,
        events: List<MapEvent> = emptyList(),
        tracks: List<List<Location>> = emptyList(),
        docName: String = "Hunt Capture Export",
    ): String {
        val sb = StringBuilder(items.size * 180 + 512)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n")
        sb.append("  <name>").append(xmlEsc(docName)).append("</name>\n")
        val byCat = items.filter { it.drawLat != 0.0 || it.drawLon != 0.0 }.groupBy { it.category.title }
        for ((cat, list) in byCat.toSortedMap()) {
            sb.append("  <Folder><name>").append(xmlEsc(cat)).append("</name>\n")
            for (m in list) {
                val desc = buildString {
                    append("${m.layer.name} · ${m.id}")
                    if (!m.vendor.isNullOrBlank()) append(" · ${m.vendor}")
                    append("\nBest RSSI: ${m.bestRssi} dBm · Sightings: ${m.n} · Position: ${m.place.kind.name} (±${m.place.radiusM.toInt()} m)")
                    append("\nFirst: ${fmtTime(m.firstT)} UTC · Last: ${fmtTime(m.lastT)} UTC")
                    if (m.detail.isNotBlank()) append("\n${m.detail}")
                }
                sb.append("    <Placemark><name>").append(xmlEsc(m.label)).append("</name>")
                    .append("<description>").append(xmlEsc(desc)).append("</description>")
                    .append("<Point><coordinates>")
                    .append(String.format(Locale.US, "%.6f,%.6f,0", m.drawLon, m.drawLat))
                    .append("</coordinates></Point></Placemark>\n")
            }
            sb.append("  </Folder>\n")
        }
        if (events.isNotEmpty()) {
            sb.append("  <Folder><name>Alerts &amp; Events</name>\n")
            for (e in events) {
                if (e.lat == 0.0 && e.lon == 0.0) continue
                sb.append("    <Placemark><name>").append(xmlEsc("[${e.tier}] ${e.title}")).append("</name>")
                    .append("<description>").append(xmlEsc("${fmtTime(e.t)} UTC · ${e.detail}")).append("</description>")
                    .append("<Point><coordinates>")
                    .append(String.format(Locale.US, "%.6f,%.6f,0", e.lon, e.lat))
                    .append("</coordinates></Point></Placemark>\n")
            }
            sb.append("  </Folder>\n")
        }
        val validTracks = tracks.filter { it.size >= 2 }
        if (validTracks.isNotEmpty()) {
            sb.append("  <Folder><name>Walk Track</name>\n")
            validTracks.forEachIndexed { idx, seg ->
                sb.append("    <Placemark><name>Track ${idx + 1}</name><LineString><tessellate>1</tessellate><coordinates>")
                sb.append(seg.joinToString(" ") { String.format(Locale.US, "%.6f,%.6f,0", it.lon, it.lat) })
                sb.append("</coordinates></LineString></Placemark>\n")
            }
            sb.append("  </Folder>\n")
        }
        sb.append("</Document>\n</kml>\n")
        return sb.toString()
    }

    private fun extractChannel(detail: String): Int {
        Regex("""\bch(\d+)\b""", RegexOption.IGNORE_CASE).find(detail)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        val mhz = Regex("""(\d{4})\s*MHz""").find(detail)?.groupValues?.get(1)?.toIntOrNull() ?: return 0
        return when {
            mhz in 2412..2472 -> (mhz - 2407) / 5
            mhz == 2484 -> 14
            mhz in 5150..5895 -> (mhz - 5000) / 5
            else -> 0
        }
    }

    private fun csvCell(s: String): String {
        val clean = s.replace('\r', ' ').replace('\n', ' ')
        return if (clean.any { it == ',' || it == '"' }) "\"${clean.replace("\"", "\"\"")}\"" else clean
    }

    private fun jq(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
        return sb.append('"').toString()
    }

    private fun xmlEsc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
