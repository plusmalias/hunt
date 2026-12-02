package com.hunt.app

import android.content.Context
import com.hunt.core.marauder.ApRecord
import com.hunt.core.marauder.CredRecord
import com.hunt.core.marauder.EspExport
import com.hunt.core.marauder.EspLog
import com.hunt.core.marauder.EspLogEntry
import com.hunt.core.marauder.EspLogKind
import com.hunt.core.marauder.MarauderEvent
import com.hunt.core.marauder.StaRecord
import com.hunt.core.marauder.ThreatRecord
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Session evidence for the ESP tab: an activity log (commands, captures, threats, notes) plus export of the whole
 * session to the phone's Downloads as a zip (AP/station/login CSVs + a readable report). Everything stays on the
 * phone — nothing is uploaded. Records are built on demand from the live TARGETS / PHISH / DEFEND state.
 */
object EspEvidence {
    private val log = EspLog()
    val entries = MutableStateFlow<List<EspLogEntry>>(emptyList())
    @Volatile var startedMs = 0L; private set
    private val now get() = System.currentTimeMillis()

    fun sessionStart() { if (startedMs == 0L) startedMs = now; add(EspLogKind.NOTE, "Session started") }

    fun logCommand(line: String) = add(EspLogKind.COMMAND, line)
    fun note(text: String) = add(EspLogKind.NOTE, text)

    fun onEvent(e: MarauderEvent) {
        when (e) {
            is MarauderEvent.Credential -> add(EspLogKind.CAPTURE, "login  u:${e.user}  p:${e.pass}")
            is MarauderEvent.PineAp -> add(EspLogKind.THREAT, "Pineapple ${e.mac} ${e.ssid}")
            is MarauderEvent.Pwnagotchi -> add(EspLogKind.THREAT, "Pwnagotchi ${e.name}")
            else -> {}
        }
    }

    @Synchronized private fun add(kind: EspLogKind, text: String) {
        if (startedMs == 0L) startedMs = now
        log.add(now, kind, text); entries.value = log.all()
    }

    fun clear() { log.clear(); startedMs = 0L; entries.value = emptyList() }
    fun count(kind: EspLogKind) = log.count(kind)

    /** Build the current session's export files and zip them into Downloads. Returns the file name, or throws. */
    fun exportZip(ctx: Context): String {
        val aps = EspTargets.aps.value.map { ApRecord(it.bssid, it.ssid, it.channel, it.rssi, it.vendor, it.encrypted, it.wps, it.clients) }
        val stations = EspTargets.stations.value.map { StaRecord(it.mac, it.apName) }
        val creds = EspPhish.captures.value.map { CredRecord(it.user, it.pass, it.portal, it.timeMs) }
        val threats = EspDefense.threats.value.map { ThreatRecord(it.kind, it.title, it.detail, it.count, it.lastMs) }
        val started = if (startedMs == 0L) now else startedMs
        val report = EspExport.report(started, now, Esp.status.value.firmware, aps, stations, creds, threats, log.all())
        val files = linkedMapOf(
            "report.md" to report,
            "access_points.csv" to EspExport.apsCsv(aps),
            "stations.csv" to EspExport.stationsCsv(stations),
            "captured_logins.csv" to EspExport.credsCsv(creds),
            "console.txt" to Esp.console.value.joinToString("\n"),
        )
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date(started))
        val name = "Hunt-ESP-$ts.zip"
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads not available")
        try {
            cr.openOutputStream(uri)!!.use { out ->
                java.util.zip.ZipOutputStream(out.buffered(1 shl 16)).use { zip ->
                    for ((fn, content) in files) {
                        zip.putNextEntry(java.util.zip.ZipEntry("Hunt-ESP-$ts/$fn"))
                        zip.write(content.toByteArray(Charsets.UTF_8)); zip.closeEntry()
                    }
                }
            }
            cr.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { runCatching { cr.delete(uri, null, null) }; throw e }
        note("Exported session to Downloads/$name")
        return name
    }
}
