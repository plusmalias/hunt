package com.hunt.desktop

import com.hunt.core.adsb.Aircraft
import com.hunt.core.engine.Location
import com.hunt.core.engine.LogEntry
import com.hunt.core.hackrf.Sweep
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * Overnight & live desktop session recorder writing Android-Hunt-compatible session folders:
 * - `sweeps.rec.gz`   Sync-flushed gzipped Sentinel/Android format (disk-capped & rate-limited for 12h runs)
 * - `track.csv`       t,lat,lon,acc_m
 * - `events.jsonl`    Every logged finding (identical schema to Android Recorder)
 * - `radios.csv`      Decoded BLE / radio sightings (identical schema to Android Recorder)
 * - `aircraft.jsonl`  Snapshot log of 1090 MHz ADS-B aircraft seen during the session
 * - `session.json`    Metadata (profile, start/end, gains, counts, station location)
 * - `morning-briefing.md` Human-readable overnight summary updated periodically & on close
 */
class OvernightRecorder(
    val dir: File,
    private val config: ScanConfig,
    val startedAtSec: Double = System.currentTimeMillis() / 1000.0,
) {
    companion object {
        const val LOW_SPACE_BYTES = 500L * 1024 * 1024 // pause sweeps below 500 MB free
        const val SWEEP_MIN_INTERVAL_S = 2.0           // ~0.5 Hz sweep archive keeps 10h runs ~40 MB
        const val FLUSH_S = 5.0
        const val RADIO_THROTTLE_S = 30.0
        const val AIRCRAFT_THROTTLE_S = 15.0

        fun newSessionDir(baseDir: File, nowMs: Long = System.currentTimeMillis()): File {
            val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
            return File(File(baseDir, "sessions"), name).apply { mkdirs() }
        }
    }

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var sweepWriter: Writer? = null
    private val track: BufferedWriter = File(dir, "track.csv").bufferedWriter()
    private val events: BufferedWriter = File(dir, "events.jsonl").bufferedWriter()
    private val radios: BufferedWriter = File(dir, "radios.csv").bufferedWriter()
    private val aircraftLog: BufferedWriter = File(dir, "aircraft.jsonl").bufferedWriter()
    private val lastSweepT = HashMap<String, Double>()
    private val lastRadioT = HashMap<String, Double>()
    private val lastAircraftT = HashMap<String, Double>()

    @Volatile var enabled: Boolean = true
    @Volatile var sweepRecordingEnabled: Boolean = config.recordSweeps
    @Volatile var lowSpace: Boolean = false; private set
    @Volatile var failure: String? = null; private set
    @Volatile var sweepBytes: Long = 0L; private set
    @Volatile var sweepsRecorded: Long = 0L; private set
    @Volatile var eventsRecorded: Long = 0L; private set
    @Volatile var radiosRecorded: Long = 0L; private set
    @Volatile var aircraftRecorded: Long = 0L; private set
    private var lastFlushT = 0.0
    private var lastSpaceCheckT = -1e9
    private var radioWrites = 0

    init {
        dir.mkdirs()
        track.write("t,lat,lon,acc_m\n")
        radios.write("t,source,id,kind,rssi,label\n")
        if (config.homeLat != null && config.homeLon != null) {
            location(startedAtSec, Location(config.homeLat, config.homeLon, 10.0))
        }
        writeMetadata(endedAtSec = null, sweepsTotal = 0L, adsbFrames = 0L, blePackets = 0L)
    }

    private inline fun guard(block: () -> Unit) {
        if (failure != null) return
        try {
            block()
        } catch (e: Exception) {
            failure = e.message ?: e.javaClass.simpleName
        }
    }

    @Synchronized
    fun location(t: Double, loc: Location) = guard {
        if (!enabled) return@guard
        track.write(String.format(Locale.US, "%.1f,%.6f,%.6f,%.0f\n", t, loc.lat, loc.lon, loc.accM))
        track.flush()
    }

    @Synchronized
    fun sweep(s: Sweep) = guard {
        if (!enabled || !sweepRecordingEnabled || s.freqs.isEmpty()) return@guard
        if (s.t - (lastSweepT[s.mode] ?: -1e9) < SWEEP_MIN_INTERVAL_S) return@guard
        lastSweepT[s.mode] = s.t
        if (s.t - lastSpaceCheckT >= 30.0) {
            lastSpaceCheckT = s.t
            lowSpace = dir.usableSpace < LOW_SPACE_BYTES
        }
        if (lowSpace) return@guard
        val w = sweepWriter ?: OutputStreamWriter(
            GZIPOutputStream(File(dir, "sweeps.rec.gz").outputStream(), 1 shl 16, true)
        ).also {
            sweepWriter = it
            lastFlushT = s.t
        }
        val d = Date((s.t * 1000.0).toLong())
        val frac = String.format(Locale.US, "%.3f", s.t - Math.floor(s.t)).substring(1)
        val stamp = "${dateFmt.format(d)}, ${timeFmt.format(d)}$frac"
        var a = 0
        val sb = StringBuilder(512)
        while (a < s.freqs.size) {
            var b = a
            while (b + 1 < s.freqs.size && s.freqs[b + 1] - s.freqs[b] < s.binHz * 1.5) b++
            val lo = s.freqs[a] - s.binHz / 2.0
            val hi = s.freqs[b] + s.binHz / 2.0
            sb.setLength(0)
            sb.append('#').append(s.mode).append(' ').append(stamp).append(", ")
                .append(lo.toLong()).append(", ").append(hi.toLong()).append(", ")
                .append(s.binHz).append(", ").append(b - a + 1)
            for (k in a..b) sb.append(", ").append(String.format(Locale.US, "%.1f", s.power[k]))
            sb.append('\n')
            w.write(sb.toString())
            sweepBytes += sb.length
            a = b + 1
        }
        sweepsRecorded++
        if (s.t - lastFlushT >= FLUSH_S) {
            lastFlushT = s.t
            w.flush()
        }
    }

    @Synchronized
    fun event(e: LogEntry) = guard {
        if (!enabled) return@guard
        val f = e.finding
        val a = f.assessment
        val line = JsonUtil.obj(
            "t" to e.t,
            "kind" to f.kind,
            "tier" to f.tier.name,
            "title" to f.title,
            "freq_mhz" to f.freqMHz,
            "strength_db" to f.strengthDb,
            "lat" to e.lat,
            "lon" to e.lon,
            "device" to f.deviceId,
            "fingerprint" to f.fingerprintId,
            "protocol" to f.protocol,
            "threat_score" to f.threatScore,
            "most_likely" to (a?.mostLikely ?: ""),
            "likelihood" to (a?.likelihood ?: ""),
            "detail" to f.detail,
        )
        events.write(line)
        events.write("\n")
        events.flush()
        eventsRecorded++
    }

    @Synchronized
    fun radio(t: Double, source: String, id: String, kind: String, rssi: Int, label: String) = guard {
        if (!enabled) return@guard
        if (t - (lastRadioT[id] ?: -1e9) < RADIO_THROTTLE_S) return@guard
        if (lastRadioT.size > 10_000) lastRadioT.values.removeAll { t - it > 120.0 }
        lastRadioT[id] = t
        val clean = label.replace("\"", "'").replace('\n', ' ').replace('\r', ' ')
        radios.write(String.format(Locale.US, "%.1f,%s,%s,%s,%d,\"%s\"\n", t, source, id, kind, rssi, clean))
        radiosRecorded++
        if (++radioWrites % 10 == 0) radios.flush()
    }

    @Synchronized
    fun aircraft(t: Double, ac: Aircraft) = guard {
        if (!enabled) return@guard
        if (t - (lastAircraftT[ac.icao] ?: -1e9) < AIRCRAFT_THROTTLE_S) return@guard
        lastAircraftT[ac.icao] = t
        val line = JsonUtil.obj(
            "t" to t,
            "icao" to ac.icao,
            "callsign" to ac.callsign,
            "country" to ac.country,
            "role" to ac.role.name,
            "role_label" to ac.role.label,
            "lat" to ac.lat,
            "lon" to ac.lon,
            "alt_ft" to ac.altitudeFt,
            "speed_kt" to ac.speedKt,
            "heading_deg" to ac.headingDeg,
            "vrate_fpm" to ac.verticalRateFpm,
            "squawk" to ac.squawk,
            "emergency" to ac.emergency.name,
            "circling" to ac.circling,
            "level_dbfs" to ac.levelDbfs,
            "messages" to ac.messages,
        )
        aircraftLog.write(line)
        aircraftLog.write("\n")
        aircraftLog.flush()
        aircraftRecorded++
    }

    @Synchronized
    fun writeMetadata(endedAtSec: Double?, sweepsTotal: Long, adsbFrames: Long, blePackets: Long) = guard {
        val json = JsonUtil.obj(
            "session" to dir.name,
            "source" to if (config.demoMode) "desktop-demo" else "desktop-hackrf",
            "profile" to config.profile.id,
            "profile_title" to config.profile.title,
            "started_t" to startedAtSec,
            "ended_t" to endedAtSec,
            "lna_db" to config.lnaDb,
            "vga_db" to config.vgaDb,
            "amp" to config.amp,
            "home_lat" to config.homeLat,
            "home_lon" to config.homeLon,
            "sweeps_total" to sweepsTotal,
            "sweeps_recorded" to sweepsRecorded,
            "adsb_frames" to adsbFrames,
            "ble_packets" to blePackets,
            "events_recorded" to eventsRecorded,
            "radios_recorded" to radiosRecorded,
            "aircraft_recorded" to aircraftRecorded,
        )
        File(dir, "session.json").writeText(json + "\n")
    }

    @Synchronized
    fun writeMorningBriefing(markdown: String) = guard {
        File(dir, "morning-briefing.md").writeText(markdown)
    }

    @Synchronized
    fun close(endedAtSec: Double = System.currentTimeMillis() / 1000.0, sweepsTotal: Long = sweepsRecorded, adsbFrames: Long = 0L, blePackets: Long = 0L) {
        val hLat = config.homeLat
        val hLon = config.homeLon
        if (hLat != null && hLon != null) {
            runCatching { location(endedAtSec, Location(hLat, hLon, 10.0)) }
        }
        runCatching { writeMetadata(endedAtSec, sweepsTotal, adsbFrames, blePackets) }
        runCatching { sweepWriter?.flush(); sweepWriter?.close() }
        runCatching { track.flush(); track.close() }
        runCatching { events.flush(); events.close() }
        runCatching { radios.flush(); radios.close() }
        runCatching { aircraftLog.flush(); aircraftLog.close() }
    }
}
