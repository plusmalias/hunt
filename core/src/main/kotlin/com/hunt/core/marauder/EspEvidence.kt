package com.hunt.core.marauder

/**
 * Evidence layer for the ESP tab: a plain-data session log and the export formatters that turn a session into files
 * an analyst can keep (CSV of APs / stations / captured logins, and a readable run report). Pure Kotlin so it is
 * JVM-tested; the app maps its live state into these records and writes the output to the phone.
 *
 * For authorised lab engagements — the point is a record you can review and learn from afterwards.
 */

/** A single line in the ESP session log. */
data class EspLogEntry(val timeMs: Long, val kind: EspLogKind, val text: String)
enum class EspLogKind { COMMAND, SCAN_START, SCAN_STOP, FINDING, CAPTURE, THREAT, ATTACK, NOTE }

/** Flat records the exporters consume (the app maps EspAp/EspSta/captures into these). */
data class ApRecord(val bssid: String, val ssid: String, val channel: Int, val rssi: Int,
                    val vendor: String?, val encrypted: Boolean, val wps: Boolean, val clients: Int)
data class StaRecord(val mac: String, val apName: String)
data class CredRecord(val user: String, val pass: String, val portal: String, val timeMs: Long)
data class ThreatRecord(val kind: String, val title: String, val detail: String, val count: Int, val lastMs: Long)

/**
 * Append-only session log with a cap. Thread-safety is the caller's job (the app guards it); kept pure for testing.
 */
class EspLog(private val max: Int = 2000) {
    private val entries = ArrayList<EspLogEntry>()
    fun add(timeMs: Long, kind: EspLogKind, text: String) {
        entries.add(EspLogEntry(timeMs, kind, text))
        if (entries.size > max) entries.subList(0, entries.size - max).clear()
    }
    fun all(): List<EspLogEntry> = entries.toList()
    fun count(kind: EspLogKind): Int = entries.count { it.kind == kind }
    fun clear() = entries.clear()
    fun isEmpty() = entries.isEmpty()
}

object EspExport {
    private fun csvCell(s: String): String =
        if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

    fun apsCsv(aps: List<ApRecord>): String {
        val sb = StringBuilder("bssid,ssid,channel,rssi,vendor,encrypted,wps,clients\n")
        for (a in aps) sb.append(listOf(a.bssid, a.ssid, a.channel.toString(), a.rssi.toString(),
            a.vendor ?: "", if (a.encrypted) "yes" else "no", if (a.wps) "yes" else "no", a.clients.toString())
            .joinToString(",") { csvCell(it) }).append('\n')
        return sb.toString()
    }

    fun stationsCsv(stations: List<StaRecord>): String {
        val sb = StringBuilder("station_mac,ap\n")
        for (s in stations) sb.append(csvCell(s.mac)).append(',').append(csvCell(s.apName)).append('\n')
        return sb.toString()
    }

    fun credsCsv(creds: List<CredRecord>): String {
        val sb = StringBuilder("time,portal,user,pass\n")
        for (c in creds) sb.append(listOf(iso(c.timeMs), c.portal, c.user, c.pass).joinToString(",") { csvCell(it) }).append('\n')
        return sb.toString()
    }

    /** A human-readable engagement report. [startedMs]..[endedMs] frame the session. */
    fun report(
        startedMs: Long, endedMs: Long, board: String?,
        aps: List<ApRecord>, stations: List<StaRecord>, creds: List<CredRecord>,
        threats: List<ThreatRecord>, log: List<EspLogEntry>,
    ): String {
        val sb = StringBuilder()
        sb.append("# Hunt — ESP32 Marauder session report\n\n")
        sb.append("Board: ").append(board ?: "ESP32 Marauder").append('\n')
        sb.append("Started: ").append(iso(startedMs)).append('\n')
        sb.append("Ended:   ").append(iso(endedMs)).append('\n')
        sb.append("Duration: ").append((endedMs - startedMs).coerceAtLeast(0) / 1000).append(" s\n\n")
        sb.append("## Summary\n")
        sb.append("- Access points seen: ").append(aps.size).append('\n')
        sb.append("- Client stations seen: ").append(stations.size).append('\n')
        sb.append("- Threats detected: ").append(threats.size).append('\n')
        sb.append("- Credentials captured: ").append(creds.size).append("\n\n")
        if (aps.isNotEmpty()) {
            sb.append("## Access points\n")
            for (a in aps.sortedByDescending { it.rssi })
                sb.append("- ").append(a.ssid.ifBlank { "(hidden)" }).append("  ").append(a.bssid)
                    .append("  ch").append(a.channel).append("  ").append(a.rssi).append(" dBm")
                    .append(if (a.encrypted) "  🔒" else "  open").append(if (a.wps) "  WPS" else "")
                    .append(a.vendor?.let { "  · $it" } ?: "").append('\n')
            sb.append('\n')
        }
        if (threats.isNotEmpty()) {
            sb.append("## Threats\n")
            for (t in threats) sb.append("- [").append(t.kind).append("] ").append(t.title)
                .append(" — ").append(t.detail).append(if (t.count > 1) "  (×${t.count})" else "").append('\n')
            sb.append('\n')
        }
        if (creds.isNotEmpty()) {
            sb.append("## Captured logins\n")
            for (c in creds) sb.append("- ").append(iso(c.timeMs)).append("  ").append(c.portal)
                .append("  user=").append(c.user).append("  pass=").append(c.pass).append('\n')
            sb.append('\n')
        }
        if (log.isNotEmpty()) {
            sb.append("## Activity log\n")
            for (e in log) sb.append(iso(e.timeMs)).append("  ").append(e.kind.name.padEnd(10)).append(e.text).append('\n')
        }
        return sb.toString()
    }

    private fun iso(ms: Long): String {
        val d = java.util.Date(ms)
        return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(d)
    }
}
