package com.hunt.app

import android.content.Context
import com.hunt.core.engine.Location
import com.hunt.core.engine.LogEntry
import com.hunt.core.hackrf.Sweep
import java.io.File
import java.io.OutputStreamWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * One recording session per service start, in Android/data/com.hunt.app/files/sessions/<yyyyMMdd-HHmmss>/:
 *  - sweeps.rec.gz  Sentinel / hackrf_sweep text format (2 sweeps per second per plan) — replays in Sentinel's tools
 *  - track.csv      t,lat,lon,acc_m
 *  - events.jsonl   every logged event
 *  - radios.csv     phone-radio sightings (t, source, id, kind, rssi, label), every 30 s per device
 * Pull with: adb pull /sdcard/Android/data/com.hunt.app/files/sessions
 */
class Recorder(ctx: Context) {
    companion object {
        const val LOW_SPACE_BYTES = 100L * 1024 * 1024
        const val FLUSH_S = 5.0
    }
    val dir: File = File(ctx.getExternalFilesDir(null), "sessions/" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())).apply { mkdirs() }
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var rec: Writer? = null
    private val track = File(dir, "track.csv").bufferedWriter()
    private val events = File(dir, "events.jsonl").bufferedWriter()
    private val radios = File(dir, "radios.csv").bufferedWriter()
    private val lastSweepT = HashMap<String, Double>()
    private val lastRadioT = HashMap<String, Double>()
    @Volatile var enabled = true
    @Volatile var bytes = 0L; private set
    var sweepsWritten = 0L; private set
    /** Set when storage fails (full, removed): recording stops cleanly instead of crashing the app or dropping
     *  the HackRF (these calls run on the USB reader thread and the GPS callback). Shown in Settings. */
    @Volatile var failure: String? = null; private set
    /** Under 100 MB free: sweep recording pauses (events, track and radios are tiny and keep going). */
    @Volatile var lowSpace = false; private set
    private var radioWrites = 0
    private var lastFlushT = 0.0
    private var lastSpaceT = -1e9

    private inline fun guard(block: () -> Unit) {
        if (failure != null) return
        try { block() } catch (e: Exception) { failure = e.message ?: e.javaClass.simpleName }
    }

    init {
        track.write("t,lat,lon,acc_m\n")
        radios.write("t,source,id,kind,rssi,label\n")
    }

    @Synchronized fun wantsSweep(mode: String, t: Double): Boolean =
        enabled && !lowSpace && failure == null && (t - (lastSweepT[mode] ?: 0.0) >= 0.5)

    @Synchronized fun sweep(s: Sweep) = guard {
        if (!enabled || s.freqs.isEmpty()) return@guard
        if (s.t - (lastSweepT[s.mode] ?: 0.0) < 0.5) return@guard
        lastSweepT[s.mode] = s.t
        if (s.t - lastSpaceT >= 30) { lastSpaceT = s.t; lowSpace = dir.usableSpace < LOW_SPACE_BYTES }
        if (lowSpace) return@guard
        // syncFlush = true: flush() really writes a complete deflate block, so a killed app leaves a file that
        // gunzips up to the last flush (it used to be cut off mid-block: "truncated gzip" recordings).
        val w = rec ?: OutputStreamWriter(GZIPOutputStream(File(dir, "sweeps.rec.gz").outputStream(), 1 shl 16, true)).also { rec = it; lastFlushT = s.t }
        val d = Date((s.t * 1000).toLong())
        val frac = "%.3f".format(Locale.US, s.t - Math.floor(s.t)).substring(1)
        val stamp = "${dateFmt.format(d)}, ${timeFmt.format(d)}$frac"
        // One line per contiguous run of bins (a gap bigger than one bin starts a new line).
        var a = 0
        val sb = StringBuilder()
        while (a < s.freqs.size) {
            var b = a
            while (b + 1 < s.freqs.size && s.freqs[b + 1] - s.freqs[b] < s.binHz * 1.5) b++
            val lo = s.freqs[a] - s.binHz / 2
            val hi = s.freqs[b] + s.binHz / 2
            sb.setLength(0)
            sb.append('#').append(s.mode).append(' ').append(stamp).append(", ")
                .append(lo.toLong()).append(", ").append(hi.toLong()).append(", ").append(s.binHz).append(", ").append(b - a + 1)
            for (k in a..b) sb.append(", ").append("%.1f".format(Locale.US, s.power[k]))
            sb.append('\n')
            w.write(sb.toString()); bytes += sb.length
            a = b + 1
        }
        sweepsWritten++
        if (s.t - lastFlushT >= FLUSH_S) { lastFlushT = s.t; w.flush() }
    }

    @Synchronized fun location(t: Double, l: Location) = guard {
        if (!enabled) return@guard
        track.write("%.1f,%.6f,%.6f,%.0f\n".format(Locale.US, t, l.lat, l.lon, l.accM)); track.flush()
    }

    @Synchronized fun event(e: LogEntry) = guard {
        val f = e.finding
        fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""
        val a = f.assessment
        events.write("{\"t\":${e.t},\"kind\":${q(f.kind)},\"tier\":${q(f.tier.name)},\"title\":${q(f.title)},\"freq_mhz\":${f.freqMHz}," +
            "\"strength_db\":${f.strengthDb},\"lat\":${e.lat},\"lon\":${e.lon},\"device\":${q(f.deviceId)}," +
            "\"most_likely\":${q(a?.mostLikely ?: "")},\"likelihood\":${q(a?.likelihood ?: "")},\"detail\":${q(f.detail)}}\n")
        events.flush()
    }

    @Synchronized fun radio(t: Double, source: String, id: String, kind: String, rssi: Int, label: String) = guard {
        if (!enabled) return@guard
        if (t - (lastRadioT[id] ?: 0.0) < 30) return@guard
        // Rotating BLE addresses make this map grow all walk long: forget ids not seen for a minute.
        if (lastRadioT.size > 5000) lastRadioT.values.removeAll { t - it > 60 }
        lastRadioT[id] = t
        radios.write("%.1f,%s,%s,%s,%d,\"%s\"\n".format(Locale.US, t, source, id, kind, rssi, label.replace("\"", "'")))
        if (++radioWrites % 20 == 0) radios.flush()   // was only flushed on close: a crash/force-stop lost it all
    }

    @Synchronized fun close() {
        runCatching { rec?.close() }; runCatching { track.close() }; runCatching { events.close() }; runCatching { radios.close() }
    }
}

/** Small persistent settings: devices marked as mine, alert preferences. */
class Store(ctx: Context) {
    private val sp = ctx.getSharedPreferences("hunt", Context.MODE_PRIVATE)
    fun mine(): Set<String> = sp.getStringSet("mine", emptySet())!!.toSet()
    fun setMine(s: Set<String>) = sp.edit().putStringSet("mine", s).apply()
    var flash: Boolean
        get() = sp.getBoolean("flash", true)
        set(v) { sp.edit().putBoolean("flash", v).apply() }
    /** Listen bookmarks: frequencies in MHz ("477.4000"), newest kept, at most 24. */
    fun bookmarks(): List<String> = sp.getString("bookmarks", "")!!.split(';').filter { it.isNotEmpty() }
    fun toggleBookmark(mhz: String) {
        val cur = bookmarks().toMutableList()
        if (!cur.remove(mhz)) cur.add(0, mhz)
        sp.edit().putString("bookmarks", cur.take(24).joinToString(";")).apply()
    }
    /** Offline: the map draws only tiles already saved on the phone (no network request while on a job). */
    var offlineMap: Boolean
        get() = sp.getBoolean("offline_map", false)
        set(v) { sp.edit().putBoolean("offline_map", v).apply() }
    /** Map: categories hidden on the map (unnamed Bluetooth by default) and the time period being viewed. */
    var mapHidden: Set<String>
        get() {
            val saved = sp.getStringSet("map_hidden", setOf("UNNAMED"))!!.toSet()
            // Migrate legacy pre-category-split default ("OTHER") to hide UNNAMED instead.
            return if (saved == setOf("OTHER")) {
                val migrated = setOf("UNNAMED")
                sp.edit().putStringSet("map_hidden", migrated).apply()
                migrated
            } else saved
        }
        set(v) { sp.edit().putStringSet("map_hidden", v).apply() }
    /** Collapse rotating-MAC generic everyday BLE devices into one summary pin per local area on the map. */
    var mapCollapseGenericBle: Boolean
        get() = sp.getBoolean("map_collapse_ble", true)
        set(v) { sp.edit().putBoolean("map_collapse_ble", v).apply() }
    var mapPeriod: String
        get() = sp.getString("map_period", "TODAY")!!
        set(v) { sp.edit().putString("map_period", v).apply() }
    /** Opt-in Bluetooth Classic (BR/EDR) inquiry scan — catches SPP gear (breathalysers, printers) BLE can't see. Off by default: inquiry starves BLE ~12 s/cycle. */
    var btClassicScan: Boolean
        get() = sp.getBoolean("bt_classic_scan", false)
        set(v) { sp.edit().putBoolean("bt_classic_scan", v).apply() }
    var record: Boolean
        get() = sp.getBoolean("record", true)
        set(v) { sp.edit().putBoolean("record", v).apply() }
    /** PortaPack companion: leave the PortaPack in Mayhem and feed it the phone's time + GPS (Hunt Drive etc.). */
    var companion: Boolean
        get() = sp.getBoolean("companion", false)
        set(v) { sp.edit().putBoolean("companion", v).apply() }
    /** Preferred USB-OTG radio: AUTO, HACKRF, or ESP32 (strictly one active at a time). */
    var usbRadio: String
        get() = sp.getString("usb_radio", "AUTO")!!
        set(v) { sp.edit().putString("usb_radio", v).apply() }
    /** Passive capture mode when ESP32 is the active USB radio: WIFI, BEACONS, BLE, or OFF. */
    var espCaptureMode: String
        get() = sp.getString("esp_capture_mode", "WIFI")!!
        set(v) { sp.edit().putString("esp_capture_mode", v).apply() }
    /** In All capture mode, periodically slice 2.5 s of 1090 MHz ADS-B aircraft reception between sweeps. */
    var adsbInAll: Boolean
        get() = sp.getBoolean("adsb_in_all", true)
        set(v) { sp.edit().putBoolean("adsb_in_all", v).apply() }
}
