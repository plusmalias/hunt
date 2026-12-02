package com.hunt.desktop

import com.hunt.core.adsb.Aircraft
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.adsb.EmergencyStatus
import com.hunt.core.detect.Category
import com.hunt.core.map.MapEvent
import com.hunt.core.map.MapItem
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** One hourly bucket in the Overnight Sleep Timeline Heatmap. */
data class HourlyBucket(
    val hourEpochStart: Long,
    val label: String,         // e.g. "02:00"
    val loudCount: Int,
    val notifyCount: Int,
    val quietCount: Int,
    val deviceCount: Int,
    val aircraftCount: Int,
    val intensity: Int,        // 0..100 visual bar intensity
    val topEventTitle: String = "",
)

/** One grouped emitter or event cluster that occurred one or more times overnight. */
data class OvernightHighlight(
    val key: String,
    val category: String,
    val tier: String,          // LOUD | NOTIFY | QUIET
    val title: String,
    val detail: String,
    val freqMHz: Double,
    val peakStrengthDb: Double,
    val count: Int,
    val firstT: Double,
    val lastT: Double,
    val activeHours: List<String>,
    val device: String = "",
)

/** Structured Morning Briefing summarizing everything detected while you slept. */
data class OvernightReport(
    val sessionName: String,
    val startedT: Double,
    val endedT: Double,
    val durationSec: Double,
    val headline: String,
    val severity: String,      // QUIET | NOTICE | ALERT
    val loudEvents: Int,
    val notifyEvents: Int,
    val quietEvents: Int,
    val totalEvents: Int,
    val uniqueDevices: Int,
    val threatDevices: Int,
    val uniqueAircraft: Int,
    val watchAircraft: Int,
    val sweepsTotal: Long,
    val peakHourLabel: String?,
    val longestQuietWindow: String?,
    val categoryCounts: Map<String, Int>,
    val hourly: List<HourlyBucket>,
    val highlights: List<OvernightHighlight>,
    val watchAircraftList: List<String>,
    val sleepGaps: Int = 0,
    val sleepMissedSec: Double = 0.0,
    val sleepWarning: String? = null,
) {
    fun toJson(): String = JsonUtil.obj(
        "session_name" to sessionName,
        "started_t" to startedT,
        "ended_t" to endedT,
        "duration_sec" to durationSec,
        "headline" to headline,
        "severity" to severity,
        "loud_events" to loudEvents,
        "notify_events" to notifyEvents,
        "quiet_events" to quietEvents,
        "total_events" to totalEvents,
        "unique_devices" to uniqueDevices,
        "threat_devices" to threatDevices,
        "unique_aircraft" to uniqueAircraft,
        "watch_aircraft" to watchAircraft,
        "sweeps_total" to sweepsTotal,
        "peak_hour" to peakHourLabel,
        "longest_quiet" to longestQuietWindow,
        "sleep_gaps" to sleepGaps,
        "sleep_missed_sec" to Math.rint(sleepMissedSec),
        "sleep_warning" to sleepWarning,
        "category_counts" to categoryCounts,
        "watch_aircraft_list" to watchAircraftList,
        "hourly" to hourly.map { h ->
            JsonUtil.Raw(
                JsonUtil.obj(
                    "hour_start" to h.hourEpochStart,
                    "label" to h.label,
                    "loud" to h.loudCount,
                    "notify" to h.notifyCount,
                    "quiet" to h.quietCount,
                    "devices" to h.deviceCount,
                    "aircraft" to h.aircraftCount,
                    "intensity" to h.intensity,
                    "top_event" to h.topEventTitle,
                )
            )
        },
        "highlights" to highlights.map { hi ->
            JsonUtil.Raw(
                JsonUtil.obj(
                    "key" to hi.key,
                    "category" to hi.category,
                    "tier" to hi.tier,
                    "title" to hi.title,
                    "detail" to hi.detail,
                    "freq_mhz" to hi.freqMHz,
                    "peak_db" to hi.peakStrengthDb,
                    "count" to hi.count,
                    "first_t" to hi.firstT,
                    "last_t" to hi.lastT,
                    "active_hours" to hi.activeHours,
                    "device" to hi.device,
                )
            )
        },
    )

    fun toMarkdown(zone: ZoneId = ZoneId.systemDefault()): String {
        val dtFmt = DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a", Locale.US).withZone(zone)
        val hmFmt = DateTimeFormatter.ofPattern("h:mm:ss a", Locale.US).withZone(zone)
        val sb = StringBuilder(2048)
        sb.append("# Hunt Overnight Morning Briefing — ").append(sessionName).append("\n\n")
        sb.append("**Status:** ").append(headline).append(" (`").append(severity).append("`)\n\n")
        sleepWarning?.let { sb.append("> **Capture Gap Warning:** ").append(it).append("\n\n") }
        if (startedT > 0.0) {
            sb.append("- **Window:** ").append(dtFmt.format(Instant.ofEpochSecond(startedT.toLong())))
                .append(" → ").append(dtFmt.format(Instant.ofEpochSecond(endedT.toLong())))
                .append(" (").append(formatDuration(durationSec)).append(")\n")
        }
        sb.append("- **Alerts:** ").append(loudEvents).append(" high-priority (LOUD) · ")
            .append(notifyEvents).append(" notify · ").append(quietEvents).append(" quiet/info\n")
        sb.append("- **Captures:** ").append(uniqueDevices).append(" radio devices (")
            .append(threatDevices).append(" threat-flagged) · ").append(uniqueAircraft)
            .append(" aircraft (").append(watchAircraft).append(" watch-worthy)")
        if (sweepsTotal > 0) sb.append(" · ").append(sweepsTotal).append(" RF sweeps")
        sb.append("\n")
        peakHourLabel?.let { sb.append("- **Peak activity hour:** ").append(it).append("\n") }
        longestQuietWindow?.let { sb.append("- **Longest quiet stretch:** ").append(it).append("\n") }
        sb.append("\n")

        if (highlights.isNotEmpty()) {
            sb.append("## Top Overnight Events & Repeat Emitters\n\n")
            sb.append("| Tier | Category | Event | Hits | Peak | Window |\n")
            sb.append("|---|---|---|---:|---:|---|\n")
            for (h in highlights.take(25)) {
                val freqStr = if (h.freqMHz > 0.0) String.format(Locale.US, " (%.2f MHz)", h.freqMHz) else ""
                val win = "${hmFmt.format(Instant.ofEpochSecond(h.firstT.toLong()))}–${hmFmt.format(Instant.ofEpochSecond(h.lastT.toLong()))}"
                sb.append("| ").append(h.tier)
                    .append(" | ").append(h.category)
                    .append(" | ").append(h.title.replace("|", "/")).append(freqStr)
                    .append(" | ").append(h.count)
                    .append(" | ").append(String.format(Locale.US, "%.0f dB", h.peakStrengthDb))
                    .append(" | ").append(win).append(" |\n")
            }
            sb.append("\n")
        }

        if (watchAircraftList.isNotEmpty()) {
            sb.append("## Notable Overnight Aviation (1090 MHz ADS-B)\n\n")
            for (a in watchAircraftList) sb.append("- ").append(a).append("\n")
            sb.append("\n")
        }

        if (hourly.isNotEmpty()) {
            sb.append("## Hourly Activity Timeline\n\n")
            sb.append("| Hour | LOUD | NOTIFY | Devices | Aircraft | Top Event |\n")
            sb.append("|---|---:|---:|---:|---:|---|\n")
            for (b in hourly) {
                sb.append("| ").append(b.label)
                    .append(" | ").append(b.loudCount)
                    .append(" | ").append(b.notifyCount)
                    .append(" | ").append(b.deviceCount)
                    .append(" | ").append(b.aircraftCount)
                    .append(" | ").append(b.topEventTitle.ifEmpty { "Quiet" }.replace("|", "/")).append(" |\n")
            }
            sb.append("\n")
        }
        return sb.toString()
    }

    companion object {
        fun formatDuration(sec: Double): String {
            val s = sec.toLong().coerceAtLeast(0L)
            val h = s / 3600
            val m = (s % 3600) / 60
            return when {
                h > 0 -> "${h}h ${m}m"
                m > 0 -> "${m}m ${s % 60}s"
                else -> "${s}s"
            }
        }

        /**
         * Build an [OvernightReport] from any session's events, map items, and ADS-B aircraft tracks.
         * Pure function — runs identically for live overnight sessions and loaded historical captures.
         */
        fun build(
            sessionName: String,
            events: List<MapEvent>,
            items: List<MapItem>,
            aircraft: List<Aircraft>,
            startedT: Double? = null,
            endedT: Double? = null,
            sweepsTotal: Long = 0L,
            zone: ZoneId = ZoneId.systemDefault(),
            sleepGaps: Int = 0,
            sleepMissedSec: Double = 0.0,
        ): OvernightReport {
            val allTimes = ArrayList<Double>(events.size + items.size * 2 + aircraft.size * 2)
            startedT?.takeIf { it > 0.0 }?.let { allTimes += it }
            endedT?.takeIf { it > 0.0 }?.let { allTimes += it }
            for (e in events) if (e.t > 0.0) allTimes += e.t
            for (m in items) {
                if (m.firstT > 0.0) allTimes += m.firstT
                if (m.lastT > 0.0) allTimes += m.lastT
            }
            for (a in aircraft) {
                if (a.firstSeen > 0.0) allTimes += a.firstSeen
                if (a.lastSeen > 0.0) allTimes += a.lastSeen
            }
            val start = startedT?.takeIf { it > 0.0 } ?: allTimes.minOrNull() ?: (System.currentTimeMillis() / 1000.0)
            val end = maxOf(start, endedT?.takeIf { it > 0.0 } ?: allTimes.maxOrNull() ?: start)
            val dur = (end - start).coerceAtLeast(0.0)

            var loud = 0; var notify = 0; var quiet = 0
            val catCounts = LinkedHashMap<String, Int>()
            for (e in events) {
                when (e.tier.uppercase(Locale.US)) {
                    "LOUD" -> loud++
                    "NOTIFY" -> notify++
                    else -> quiet++
                }
                val cat = Category.of(e.kind).title
                catCounts[cat] = (catCounts[cat] ?: 0) + 1
            }

            // Group repeat emitters / recurring overnight incidents (bucket jittered 20 MHz LTE cell_new carriers by 15 MHz)
            val hmFmt = DateTimeFormatter.ofPattern("h a", Locale.US).withZone(zone)
            val grouped = LinkedHashMap<String, MutableList<MapEvent>>()
            for (e in events) {
                val gKey = if (e.kind == "cell_new" && e.freqMHz > 0.0) {
                    "cell_new|band_${Math.round(e.freqMHz / 15.0)}"
                } else {
                    val freqBucket = if (e.freqMHz > 0.0) ((e.freqMHz * 2.0).roundToInt() / 2.0).toString() else ""
                    "${e.kind}|${e.device.ifEmpty { freqBucket.ifEmpty { e.title } }}"
                }
                grouped.getOrPut(gKey) { ArrayList() }.add(e)
            }
            val tierRank = mapOf("LOUD" to 0, "NOTIFY" to 1, "QUIET" to 2)
            val highlights = grouped.entries.map { (k, list) ->
                val sorted = list.sortedBy { it.t }
                val worst = list.minBy { tierRank[it.tier.uppercase(Locale.US)] ?: 2 }
                val peak = list.maxBy { it.strengthDb }
                val hrs = sorted.map { hmFmt.format(Instant.ofEpochSecond(it.t.toLong())) }.distinct()
                OvernightHighlight(
                    key = k,
                    category = Category.of(worst.kind).title,
                    tier = worst.tier.uppercase(Locale.US),
                    title = worst.title,
                    detail = worst.detail,
                    freqMHz = peak.freqMHz,
                    peakStrengthDb = peak.strengthDb,
                    count = list.size,
                    firstT = sorted.first().t,
                    lastT = sorted.last().t,
                    activeHours = hrs,
                    device = worst.device,
                )
            }.sortedWith(
                compareBy<OvernightHighlight> { tierRank[it.tier] ?: 2 }
                    .thenByDescending { it.count }
                    .thenByDescending { it.peakStrengthDb }
            )

            // Build hourly buckets across the session window (capped at 48 hours for readability)
            val hourStart0 = (start.toLong() / 3600L) * 3600L
            val hourEnd0 = (end.toLong() / 3600L) * 3600L
            val numHours = (((hourEnd0 - hourStart0) / 3600L).toInt() + 1).coerceIn(1, 48)
            val effectiveStart = if ((hourEnd0 - hourStart0) / 3600L >= 48L) hourEnd0 - 47L * 3600L else hourStart0

            val rawBuckets = (0 until numHours).map { idx ->
                val hs = effectiveStart + idx * 3600L
                val he = hs + 3600L
                val label = hmFmt.format(Instant.ofEpochSecond(hs))
                val evs = events.filter { it.t >= hs && it.t < he }
                val l = evs.count { it.tier.equals("LOUD", true) }
                val n = evs.count { it.tier.equals("NOTIFY", true) }
                val q = evs.size - l - n
                val devs = items.count { it.lastT >= hs && it.firstT < he }
                val acs = aircraft.count { it.lastSeen >= hs && it.firstSeen < he }
                val topTitle = evs.minByOrNull { tierRank[it.tier.uppercase(Locale.US)] ?: 2 }?.title.orEmpty()
                val score = l * 35 + n * 14 + q * 4 + minOf(20, devs) + minOf(15, acs * 3)
                Triple(HourlyBucket(hs, label, l, n, q, devs, acs, 0, topTitle), score, l + n)
            }
            val maxScore = rawBuckets.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1
            val hourly = rawBuckets.map { (b, sc, _) ->
                b.copy(intensity = if (sc == 0) 0 else ((sc * 100.0) / maxScore).roundToInt().coerceIn(8, 100))
            }

            val peakBucket = rawBuckets.filter { it.second > 0 }.maxByOrNull { it.second }?.first
            val peakHourLabel = peakBucket?.let {
                val nextLabel = hmFmt.format(Instant.ofEpochSecond(it.hourEpochStart + 3600L))
                "${it.label}–$nextLabel (${it.loudCount} loud, ${it.notifyCount} notify)"
            }

            // Longest stretch of consecutive quiet hours (zero LOUD/NOTIFY)
            var bestQuietLen = 0; var bestQuietStart = -1
            var curLen = 0; var curStart = -1
            hourly.forEachIndexed { idx, b ->
                if (b.loudCount == 0 && b.notifyCount == 0) {
                    if (curLen == 0) curStart = idx
                    curLen++
                    if (curLen > bestQuietLen) { bestQuietLen = curLen; bestQuietStart = curStart }
                } else {
                    curLen = 0
                }
            }
            val longestQuiet = if (bestQuietLen >= 1 && bestQuietStart >= 0) {
                val sLbl = hourly[bestQuietStart].label
                val eLbl = hmFmt.format(Instant.ofEpochSecond(hourly[bestQuietStart + bestQuietLen - 1].hourEpochStart + 3600L))
                "$sLbl–$eLbl (${bestQuietLen}h)"
            } else null

            val watchAc = aircraft.filter {
                it.role.watchWorthy || it.circling || it.emergency != EmergencyStatus.NONE || it.role == AircraftRole.ROTORCRAFT
            }.sortedWith(
                compareByDescending<Aircraft> { it.emergency != EmergencyStatus.NONE }
                    .thenByDescending { it.circling }
                    .thenByDescending { it.role == AircraftRole.POLICE }
                    .thenByDescending { it.messages }
            )
            val watchAcSummaries = watchAc.take(15).map { ac ->
                val tags = buildList {
                    add(ac.role.label)
                    if (ac.circling) add("CIRCLING")
                    if (ac.emergency != EmergencyStatus.NONE) add("EMERGENCY ${ac.emergency.label}")
                    ac.altitudeFt?.let { add("$it ft") }
                    if (ac.country.isNotEmpty()) add(ac.country)
                }.joinToString(" · ")
                "${ac.displayName} (${ac.icao}) — $tags"
            }

            val threatDevices = items.count { it.category.threat }
            val sleepWarning = if (sleepGaps > 0 && sleepMissedSec >= 300.0) {
                "Computer slept ${sleepGaps}× (~${formatDuration(sleepMissedSec)} missed) — keep MacBook lid open on AC power so macOS doesn't enter Clamshell Sleep"
            } else null
            val severity = when {
                loud > 0 || watchAc.any { it.circling || it.emergency != EmergencyStatus.NONE } -> "ALERT"
                notify > 0 || threatDevices > 0 || sleepWarning != null || watchAc.any { it.role == AircraftRole.POLICE } -> "NOTICE"
                else -> "QUIET"
            }
            val headline = when {
                loud > 0 -> "$loud high-priority alert${if (loud == 1) "" else "s"} detected" +
                    (peakBucket?.let { " (peak around ${it.label})" } ?: "")
                notify > 0 -> "No high-priority alarms · $notify notable event${if (notify == 1) "" else "s"} logged" +
                    (if (threatDevices > 0) " · $threatDevices threat device${if (threatDevices == 1) "" else "s"}" else "")
                threatDevices > 0 -> "$threatDevices threat-flagged device${if (threatDevices == 1) "" else "s"} detected across ${formatDuration(dur)}"
                events.isEmpty() && items.isEmpty() && aircraft.isEmpty() -> "No captures recorded yet"
                else -> "Quiet night — 0 high-priority alerts across ${formatDuration(dur)}"
            }

            return OvernightReport(
                sessionName = sessionName,
                startedT = start,
                endedT = end,
                durationSec = dur,
                headline = headline,
                severity = severity,
                loudEvents = loud,
                notifyEvents = notify,
                quietEvents = quiet,
                totalEvents = events.size,
                uniqueDevices = items.size,
                threatDevices = threatDevices,
                uniqueAircraft = aircraft.size,
                watchAircraft = watchAc.size,
                sweepsTotal = sweepsTotal,
                peakHourLabel = peakHourLabel,
                longestQuietWindow = longestQuiet,
                categoryCounts = catCounts.entries.sortedByDescending { it.value }.associate { it.key to it.value },
                hourly = hourly,
                highlights = highlights,
                watchAircraftList = watchAcSummaries,
                sleepGaps = sleepGaps,
                sleepMissedSec = sleepMissedSec,
                sleepWarning = sleepWarning,
            )
        }
    }
}
