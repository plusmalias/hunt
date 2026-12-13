package com.hunt.core.engine

import com.hunt.core.detect.Baseline
import com.hunt.core.detect.CameraDetector
import com.hunt.core.detect.CellDetector
import com.hunt.core.detect.CellTower
import com.hunt.core.detect.Describe
import com.hunt.core.detect.DirectedEnergyDetector
import com.hunt.core.detect.DroneDetector
import com.hunt.core.detect.Finding
import com.hunt.core.detect.FollowerTracker
import com.hunt.core.detect.GovRadioDetector
import com.hunt.core.detect.SurveillanceKitCorrelator
import com.hunt.core.detect.SweepPlans
import com.hunt.core.detect.Tier
import com.hunt.core.hackrf.Sweep
import kotlin.math.cos
import kotlin.math.hypot

enum class Mode(val label: String) {
    ALL("All"), DRONE("Drone"), CELL("Cell"), ROOM("Room"),
    /** Scope: only the 400 MHz government land-mobile band (police / ambulance / fire / SES radio). */
    GOV("Government radio"),
    /** Scope: government band + UHF CB (road works, traffic control). */
    WORKS("Works & government"),
    /** Scope: L/S/C-band pulsed HPM, acquisition/tracking radar sweeps & high-power RF overload shocks. */
    DEW("Directed energy & radar"),
}

/** A sweep plan the radio should run: name tags the resulting sweeps ("drone", "cell", "room"). */
data class Plan(val name: String, val rangesMHz: List<Pair<Int, Int>>)

data class Location(val lat: Double, val lon: Double, val accM: Double)

/** One direction-finding sample: compass heading (deg) and signal level (dB) of the locked target. */
data class DfSample(val t: Double, val headingDeg: Double, val levelDb: Double)

/**
 * What Track is locked on. HackRF targets ([radioId] null) get a dedicated narrow sweep around [freqMHz];
 * phone-radio targets ([radioId] = BLE address / Wi-Fi BSSID) are tracked by the phone's own RSSI.
 * [currentDb] is smoothed and gain-compensated ([gainCutDb] = how far Hunt turned the gain down for close range).
 */
data class LockedTarget(val key: String, val label: String, val freqMHz: Double, val widthMHz: Double,
                        val currentDb: Double? = null, val peakDb: Double? = null, val trend: String = "steady",
                        val radioId: String? = null, val gainCutDb: Int = 0, val snrDb: Double? = null)

/** Something the phone's own radios saw (Bluetooth / Wi-Fi), already identified by the app. */
data class RadioSighting(val id: String, val source: String, val label: String, val kind: String, val rssi: Int, val detail: String = "")

data class LogEntry(val t: Double, val finding: Finding, val lat: Double?, val lon: Double?)

data class HuntState(
    val mode: Mode,
    val status: String,
    val learning: Map<String, Double>,         // plan -> fraction learned
    val active: List<Finding>,                 // newest assessment, sorted loud > notify > quiet
    val log: List<LogEntry>,
    val towers: List<CellTower>,
    val lock: LockedTarget?,
    val strength: List<Pair<Double, Double>>,  // (t, dB) last 2 minutes
    val df: List<DfSample>,                    // last 2 minutes while locked
    val bestHeadingDeg: Double?,
    val spectrum: Sweep?,                      // latest sweep (for the waterfall)
    val sweeps: Map<String, Long>,
    val radioLive: Boolean = false,              // a sweep arrived in the last 5 s (else levels/spectrum are stale)
)

/**
 * Everything between "a sweep arrived" and "what the screen shows". Pure Kotlin so it is unit-tested on
 * the JVM; the Android service feeds it sweeps, location, heading, visible Wi-Fi and phone state.
 * Behaviour mirrors Sentinel's engine (baselines per plan with fallback while moving, adapt while quiet,
 * Co-Travel, mutes, assessments), plus Room Sweep and direction finding.
 */
class HuntEngine(private val learnSeconds: Double = 45.0) {
    companion object {
        const val ACTIVE_S = 45.0
        const val TRACK_HOT_DBFS = -22.0   // full-scale tone ~ -6 dBFS (Hann); above this the front end is near clipping
        const val REPEAT_EVENT_S = 300.0
        const val ADAPT_QUIET_S = 60.0
        const val DRONE_SLOT_S = 20.0
        const val CELL_SLOT_S = 8.0
        const val SPOT_SWITCH_M = 250.0
        const val CORROBORATE_S = 90.0
        /** Shown on screen but never notify/vibrate/flash: evidence too weak on its own (no false-positive alerts). */
        val NO_ALERT_KINDS = setOf("camera_wifi", "cell_uplink", "hopping", "cell_new", "rx_artefact", "user_label", "uhf_cb", "vhf_radio")
        private fun mergeRanges(ranges: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
            val sorted = ranges.sortedBy { it.first }
            val out = ArrayList<Pair<Int, Int>>(sorted.size)
            for (r in sorted) {
                val last = out.lastOrNull()
                if (last != null && r.first <= last.second) out[out.size - 1] = last.first to maxOf(last.second, r.second)
                else out += r
            }
            return out
        }

        val DRONE_RANGES = (SweepPlans.drone + SweepPlans.gov).sortedBy { it.first }
        val PLANS = mapOf(
            "drone" to Plan("drone", DRONE_RANGES),
            "cell" to Plan("cell", SweepPlans.cell),
            "room" to Plan("room", SweepPlans.room),
            // Scopes: only what the scope needs, so each band is swept many times a second (better detection).
            "gov" to Plan("gov", listOf(SweepPlans.vhf, SweepPlans.gov)),
            "works" to Plan("works", listOf(SweepPlans.vhf, SweepPlans.gov, 470 to 490)),
            "dew" to Plan("dew", SweepPlans.dew),
            "all" to Plan("all", mergeRanges(DRONE_RANGES + SweepPlans.cell)),
        )
    }

    private val lock = Any()
    var mode: Mode = Mode.ALL; private set
    private var slotStart = 0.0
    private var slotPlan = "drone"

    private val drone = DroneDetector()
    private val cell = CellDetector()
    private val camera = CameraDetector()
    private val gov = GovRadioDetector()
    private val uhf = GovRadioDetector.uhfCb()
    private val vhf = GovRadioDetector.vhf()
    private val dew = DirectedEnergyDetector()
    private val followers = FollowerTracker()
    private val kitCorrelator = SurveillanceKitCorrelator()
    /** Device ids (MAC / BSSID) the user marked as theirs: never alerted, never "following". */
    val mine: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    private class Learn(val b: Baseline, val until: Double, val at: Location?)
    private val base = HashMap<String, Pair<Baseline, Location?>>()
    private val fallback = HashMap<String, Baseline>()
    private val learning = HashMap<String, Learn>()
    private val lastAlarm = HashMap<String, Double>()

    private val active = LinkedHashMap<String, Finding>()
    private val firstSeen = HashMap<String, Double>()
    private val log = ArrayList<LogEntry>()
    private val cotravel = HashMap<String, MutableList<Triple<Double, Double, Double>>>()  // (t, lat, lon)
    private val suppressions = ArrayList<Triple<String, String, Location?>>()   // fingerprint, kind, where
    private val strength = ArrayList<Pair<Double, Double>>()
    private val df = ArrayList<DfSample>()
    private var locked: LockedTarget? = null
    private var lastSweep: Sweep? = null
    private val sweeps = HashMap<String, Long>()

    @Volatile var location: Location? = null
    @Volatile var headingDeg: Double? = null
    @Volatile var onAlert: ((Finding) -> Unit)? = null
    @Volatile var onLog: ((LogEntry) -> Unit)? = null
    private val lastNotify = HashMap<String, Double>()
    private val lastLoudNotify = HashMap<String, Double>()

    private fun isMine(id: String): Boolean {
        if (id.isEmpty()) return false
        return id in mine || id.lowercase() in mine || id.uppercase() in mine
    }

    /** Marks [id] as the user's own device and immediately purges any active/correlated alerts for it. */
    fun markMine(id: String) = synchronized(lock) {
        val norm = id.lowercase()
        mine.add(norm)
        active.values.removeAll { it.deviceId.equals(id, ignoreCase = true) }
        recentPhone.values.removeAll { it.id.equals(id, ignoreCase = true) }
        kitCorrelator.purgeDevice(id)
        followers.remove(id)
    }

    fun unmarkMine(id: String) = synchronized(lock) {
        mine.remove(id); mine.remove(id.lowercase()); mine.remove(id.uppercase())
    }

    /** Call whenever HackRF LNA/VGA/AMP settings change so baselines relearn cleanly without false overload alerts. */
    fun onGainChanged() = synchronized(lock) {
        base.clear()
        fallback.clear()
        learning.clear()
        usingFallback.clear()
        resetDetectorsLocked()
    }

    /** Call when the HackRF closes or watchdog reopens it so partial learning & rolling windows reset cleanly. */
    fun onRadioReset() = synchronized(lock) {
        learning.clear()
        resetDetectorsLocked()
    }

    private fun resetDetectorsLocked() {
        drone.reset()
        cell.reset()
        camera.reset()
        gov.reset()
        uhf.reset()
        vhf.reset()
        dew.reset()
    }

    private fun seedGovFromDroneLocked(plan: String) {
        if (plan != "gov" && plan != "works") return
        if (plan in base || plan in fallback) return
        val droneBase = base["drone"]?.first ?: return
        val seeded = Baseline(plan)
        if (seeded.seedFrom(droneBase, 400e6, 440e6) > 0) {
            fallback[plan] = seeded
            usingFallback += plan
        }
    }

    fun setMode(m: Mode, now: Double) = synchronized(lock) {
        mode = m; slotStart = now
        slotPlan = when (m) { Mode.CELL -> "cell"; Mode.ROOM -> "room"; Mode.GOV -> "gov"; Mode.WORKS -> "works"; Mode.DEW -> "dew"; else -> "drone" }
        if (m == Mode.GOV || m == Mode.WORKS) seedGovFromDroneLocked(slotPlan)
    }

    fun setKnownWifi(list: List<Pair<Double, Double>>) = synchronized(lock) { drone.knownWifi = list; camera.knownWifi = list; dew.knownWifi = list }

    /** Phone-radio context for Room Sweep: names the network / phones behind a finding (explains, never raises). */
    fun setRoomContext(aps: List<com.hunt.core.detect.ApSeen>, phones: List<com.hunt.core.detect.NearPhone>) = synchronized(lock) {
        camera.aps = aps; camera.nearbyPhones = phones
    }
    fun setPhoneTransmitting(tx: Boolean) = synchronized(lock) { camera.ownPhoneTransmitting = tx }

    /** Which plan the radio should be sweeping now ("All" alternates 20 s drone / 8 s cell, like Sentinel). */
    fun desiredPlan(now: Double): Plan = synchronized(lock) {
        locked?.let { lt ->
            if (lt.radioId == null && lt.freqMHz > 1.0) {
                // Dedicated narrow sweep: the target is measured tens of times a second instead of ~once.
                val lo = (lt.freqMHz - 20).toInt().coerceIn(1, 5960)
                return@synchronized Plan("track", listOf(lo to lo + 40))
            }
        }
        when (mode) {
            Mode.DRONE -> PLANS["drone"]!!
            Mode.CELL -> PLANS["cell"]!!
            Mode.ROOM -> PLANS["room"]!!
            Mode.GOV -> PLANS["gov"]!!
            Mode.WORKS -> PLANS["works"]!!
            Mode.DEW -> PLANS["dew"]!!
            // One continuous sweep over every band (10 ranges = the HackRF's maximum), split in software:
            // no stop/start of the radio every few seconds (each restart was a chance to drop the USB link),
            // and drone + gov + cell bands are all watched all the time.
            Mode.ALL -> PLANS["all"]!!
        }
    }

    fun lockTarget(t: LockedTarget?) = synchronized(lock) {
        locked = t; df.clear(); strength.clear()          // history from before the lock would mis-scale the meter
        trkEma = null; trkHist.clear(); trkHotSince = null; trackGainCutDb = 0
    }
    fun lockedNow(): LockedTarget? = synchronized(lock) { locked }

    /** Clears accumulated polar direction-finding samples and resets peak-hold while keeping the target locked. */
    fun clearDirectionSamples() = synchronized(lock) {
        df.clear()
        locked = locked?.let { it.copy(peakDb = it.currentDb) }
    }

    // ---- Track: smoothing, windowed trend, close-range gain compensation
    private var trkEma: Double? = null
    private var trkLastT = 0.0
    private val trkHist = ArrayList<Pair<Double, Double>>()   // (t, smoothed) last ~4.5 s
    private var trkHotSince: Double? = null
    private var trackGainCutDb = 0

    /** The service turned the gain down by [totalDb] in all (for close range); readings stay continuous. */
    fun setTrackGainCut(totalDb: Int) = synchronized(lock) { trackGainCutDb = totalDb; trkHotSince = null }

    /** True when the HackRF target has been near full scale for 1 s: getting closer can't raise the reading. */
    fun trackNeedsLessGain(now: Double): Boolean = synchronized(lock) { trkHotSince?.let { now - it >= 1.0 } ?: false }

    private fun trackMeasure(now: Double, raw: Double, floor: Double?, tauS: Double, trendDb: Double) {
        val lt = locked ?: return
        val v = raw + trackGainCutDb
        val prev = trkEma
        val e = if (prev == null) v else prev + (1 - kotlin.math.exp(-(now - trkLastT).coerceAtLeast(0.0) / tauS)) * (v - prev)
        trkEma = e; trkLastT = now
        trkHist += now to e
        trkHist.removeAll { now - it.first > 4.5 }
        val recent = trkHist.filter { now - it.first <= 2.0 }.map { it.second }
        val older = trkHist.filter { now - it.first > 2.0 }.map { it.second }
        var trend = lt.trend
        if (recent.size >= 2 && older.size >= 2) {
            val d = recent.average() - older.average()
            trend = when { d >= trendDb -> "closing"; d <= -trendDb -> "receding"; kotlin.math.abs(d) < trendDb / 2 -> "steady"; else -> trend }
        }
        locked = lt.copy(currentDb = e, peakDb = maxOf(lt.peakDb ?: e, e), trend = trend, snrDb = floor?.let { raw - it })
        if (strength.isEmpty() || now - strength.last().first >= 0.2) {
            strength += now to e
            headingDeg?.let { df += DfSample(now, it, e) }
            strength.removeAll { now - it.first > 120.0 }
            df.removeAll { now - it.t > 120.0 }
        }
        if (floor != null) { if (raw > TRACK_HOT_DBFS) { if (trkHotSince == null) trkHotSince = now } else trkHotSince = null }
    }

    fun suppress(fingerprint: String, kind: String) = synchronized(lock) {
        suppressions += Triple(fingerprint, kind, location)
        for (f in active.values) {
            if (f.fingerprintId == fingerprint && f.kind == kind) {
                f.tier = Tier.QUIET
                if ("[Marked as yours here]" !in f.detail) f.detail += " [Marked as yours here]"
                Describe.apply(f)
            }
        }
        kitCorrelator.purgeDevice(fingerprint)
    }
    fun unsuppress(fingerprint: String) = synchronized(lock) { suppressions.removeAll { it.first == fingerprint } }

    fun reportDroneHeard(now: Double, note: String = "") {
        val e = synchronized(lock) {
            val f = Finding("user-drone-heard-${now.toLong()}", "user_label", "You reported hearing a drone",
                "Marked by you" + (if (note.isNotEmpty()) ": $note" else "") + ".", Tier.NOTIFY, 1.0, 0.0, 0.0, now,
                protocol = "User report", deviceId = "Heard by you", threatFactors = mutableListOf("+Reported by you (ground truth)"))
            Describe.apply(f)
            LogEntry(now, f, location?.lat, location?.lon).also {
                log += it
                if (log.size > 1000) log.subList(0, log.size - 1000).clear()
            }
        }
        onLog?.invoke(e)
    }

    /** Phone-side identities (every ~5 s): police / public-safety gear, cameras, Remote ID, drones, followers. */
    // ---------------------------------------------------------------- cross-sensor corroboration
    // Two independent sensors (HackRF spectrum vs the phone's own Bluetooth / Wi-Fi decoders) agreeing on the same
    // kind of emitter is much stronger evidence than either alone: it raises the tier one step and is explained.
    private class PhoneSeen(val t: Double, val id: String, val label: String, val rssi: Int)
    private val recentPhone = HashMap<String, PhoneSeen>()

    private fun phoneGroup(kind: String) = when (kind) {
        "remote_id", "drone_wifi", "drone_ble" -> "drone"
        "police", "public_safety", "emergency_vehicle", "fire_rescue", "ambulance", "military" -> "emergency"
        "camera", "surveillance_hub" -> "camera"
        else -> null
    }

    /** (group, fromHackRf) for a finding, or null when it takes no part in corroboration. */
    private fun findingGroup(f: Finding): Pair<String, Boolean>? = when (f.kind) {
        "drone_link" -> "drone" to !f.protocol.contains("Remote ID")
        "fpv_video", "rc_2g4" -> "drone" to true
        "gov_radio", "vhf_radio", "hpm_pulse", "radar_sweep", "rf_frontend_shock" -> "emergency" to true
        "camera_analog", "camera_wifi" -> "camera" to true
        "drone_wifi" -> "drone" to false
        "police_ble", "safety_ble", "emergency_vehicle", "fire_ble", "ambulance_ble", "military_ble" -> "emergency" to false
        "camera_wifi_ap", "surveillance_hub" -> "camera" to false
        else -> null
    }

    private fun corroborate(f: Finding, now: Double) {
        // Never promote a finding that fieldGuards downgraded (5.64 GHz IF comb artefact or moving fallback baseline).
        if (f.threatFactors.any { it.startsWith("-Inside the HackRF") || it.startsWith("-Compared with another spot") }) return
        val (group, fromHackRf) = findingGroup(f) ?: return
        val other: String = if (fromHackRf) {
            val p = recentPhone[group]?.takeIf { now - it.t <= CORROBORATE_S && !isMine(it.id) } ?: return
            "phone radio saw ${p.label} (${p.rssi} dBm)"
        } else {
            val h = active.values.firstOrNull { a ->
                a.tier != Tier.QUIET && now - a.t <= CORROBORATE_S && findingGroup(a)?.let { it.first == group && it.second } == true
            } ?: return
            "HackRF saw ${h.title} at ${"%.1f".format(h.freqMHz)} MHz"
        }
        if (f.threatFactors.none { it.startsWith("+Corroborated") }) {
            f.threatFactors += "+Corroborated by a second sensor: $other"
            f.detail += " [CORROBORATED: $other]"
            f.tier = when (f.tier) { Tier.QUIET -> Tier.NOTIFY; else -> Tier.LOUD }
        }
    }

    fun onPhoneRadios(now: Double, seen: List<RadioSighting>) {
        val toLog = ArrayList<LogEntry>()
        val toAlert = ArrayList<Finding>()
        synchronized(lock) {
            val here = location
            locked?.radioId?.let { id ->
                seen.firstOrNull { it.id.equals(id, ignoreCase = true) }?.let {
                    trackMeasure(now, it.rssi.toDouble(), null, tauS = 1.5, trendDb = 3.0)
                }
            }
            for (r in seen) phoneGroup(r.kind)?.let { g ->
                if (!isMine(r.id) && r.rssi >= -85) recentPhone[g] = PhoneSeen(now, r.id, r.label, r.rssi)
            }
            for (r in seen) {
                if (isMine(r.id)) continue
                if (r.source == "ble") followers.observe(r.id, r.label, r.kind, now, here?.lat, here?.lon, r.rssi, here?.accM ?: 0.0)
                val f: Finding = when (r.kind) {
                    "police" -> Finding("ble-police-${r.id}", "police_ble", "Police equipment nearby",
                        "${r.label} · ${r.rssi} dBm. ${r.detail}".trim(), if (r.rssi >= -85) Tier.LOUD else Tier.NOTIFY, 0.85, 2440.0, r.rssi.toDouble(), now,
                        fingerprintId = "${r.source}:${r.id}", protocol = if (r.source == "wifi") "Wi-Fi" else "Bluetooth LE",
                        manufacturer = if (r.label.contains("axon", true) || r.label.contains("taser", true)) "Axon" else "",
                        deviceId = r.id,
                        threatFactors = mutableListOf("+Police equipment identifier (${r.label})"))
                    "public_safety" -> Finding("ble-safety-${r.id}", "safety_ble", "Public-safety radio or body camera nearby",
                        "${r.label} · ${r.rssi} dBm. ${r.detail}".trim(), if (r.rssi >= -62) Tier.LOUD else Tier.NOTIFY, 0.7, 2440.0, r.rssi.toDouble(), now,
                        fingerprintId = "${r.source}:${r.id}", protocol = if (r.source == "wifi") "Wi-Fi" else "Bluetooth LE",
                        manufacturer = when {
                            r.label.contains("motorola", true) -> "Motorola Solutions"
                            r.label.contains("tait", true) -> "Tait"
                            r.label.contains("simoco", true) -> "Simoco"
                            else -> ""
                        },
                        deviceId = r.id,
                        threatFactors = mutableListOf("+Public-safety identifier (${r.label})"))
                    "remote_id" -> Finding("rid-${r.id}", "drone_link", "Drone broadcasting Remote ID", "${r.label}. ${r.detail}".trim(),
                        Tier.LOUD, 0.95, 2440.0, r.rssi.toDouble(), now, fingerprintId = "rid:${r.id}", protocol = "ASTM F3411 Remote ID (${r.source})",
                        deviceId = r.id, threatFactors = mutableListOf("+Drone identifies itself (Remote ID)"))
                    "drone_wifi" -> Finding("dw-${r.id}", "drone_wifi", "Drone Wi-Fi: ${r.label}", "${r.detail} · ${r.rssi} dBm".trim(),
                        if (r.rssi >= -80) Tier.NOTIFY else Tier.QUIET, 0.7, 2440.0, r.rssi.toDouble(), now, fingerprintId = "wifi:${r.id}",
                        protocol = "Wi-Fi", deviceId = r.id, threatFactors = mutableListOf("+Drone maker network name / address"))
                    "emergency_vehicle" -> Finding("ble-ev-${r.id}", "emergency_vehicle", "Emergency vehicle nearby",
                        "${r.label} · ${r.rssi} dBm. ${r.detail}".trim(), if (r.rssi >= -85) Tier.LOUD else Tier.NOTIFY, 0.8, 2440.0, r.rssi.toDouble(), now,
                        fingerprintId = "${r.source}:${r.id}", protocol = if (r.source == "wifi") "Wi-Fi" else "Bluetooth LE", deviceId = r.id,
                        threatFactors = mutableListOf("+Lightbar / siren controller identified"))
                    "fire_rescue" -> Finding("ble-fire-${r.id}", "fire_ble", "Fire truck / rescue gear nearby",
                        "${r.label} · ${r.rssi} dBm. ${r.detail}".trim(), if (r.rssi >= -85) Tier.LOUD else Tier.NOTIFY, 0.85, 2440.0, r.rssi.toDouble(), now,
                        fingerprintId = "${r.source}:${r.id}", protocol = if (r.source == "wifi") "Wi-Fi" else "Bluetooth LE",
                        manufacturer = when {
                            r.label.contains("msa", true) -> "MSA Safety"
                            r.label.contains("dräger", true) || r.label.contains("draeger", true) -> "Dräger"
                            r.label.contains("rosenbauer", true) -> "Rosenbauer"
                            r.label.contains("scott", true) -> "3M Scott"
                            else -> ""
                        },
                        deviceId = r.id,
                        threatFactors = mutableListOf("+Fire & rescue apparatus / SCBA identifier (${r.label})"))
                    "ambulance" -> Finding("ble-ambo-${r.id}", "ambulance_ble", "Ambulance / EMS gear nearby",
                        "${r.label} · ${r.rssi} dBm. ${r.detail}".trim(), if (r.rssi >= -85) Tier.LOUD else Tier.NOTIFY, 0.85, 2440.0, r.rssi.toDouble(), now,
                        fingerprintId = "${r.source}:${r.id}", protocol = if (r.source == "wifi") "Wi-Fi" else "Bluetooth LE",
                        manufacturer = when {
                            r.label.contains("zoll", true) -> "ZOLL"
                            r.label.contains("stryker", true) || r.label.contains("physio", true) || r.label.contains("lifepak", true) -> "Stryker"
                            r.label.contains("corpuls", true) -> "Corpuls"
                            r.label.contains("laerdal", true) -> "Laerdal"
                            else -> ""
                        },
                        deviceId = r.id,
                        threatFactors = mutableListOf("+Ambulance / paramedic equipment identifier (${r.label})"))
                    "military" -> Finding("ble-mil-${r.id}", "military_ble", "Military / defence gear nearby",
                        "${r.label} · ${r.rssi} dBm. ${r.detail}".trim(), if (r.rssi >= -85) Tier.LOUD else Tier.NOTIFY, 0.85, 2440.0, r.rssi.toDouble(), now,
                        fingerprintId = "${r.source}:${r.id}", protocol = if (r.source == "wifi") "Wi-Fi" else "Bluetooth LE",
                        deviceId = r.id,
                        threatFactors = mutableListOf("+Military / defence hardware identifier (${r.label})"))
                    "surveillance_hub" -> Finding("hub-${r.id}", "surveillance_hub", "Surveillance hub / station gear nearby",
                        "${r.label} · ${r.rssi} dBm. ${r.detail}".trim(), if (r.rssi >= -68) Tier.LOUD else Tier.NOTIFY, 0.85, 2440.0, r.rssi.toDouble(), now,
                        fingerprintId = "${r.source}:${r.id}", protocol = if (r.source == "wifi") "Wi-Fi" else "Bluetooth LE",
                        deviceId = r.id,
                        threatFactors = mutableListOf("+Surveillance hub / police station infrastructure (${r.label})"))
                    "camera_glasses" -> {
                        if (r.rssi < -80) continue                       // only when close enough to be filming you
                        Finding("ble-glasses-${r.id}", "camera_glasses", "Camera glasses nearby", "${r.label} · ${r.rssi} dBm. ${r.detail}".trim(),
                            if (r.rssi >= -65) Tier.LOUD else Tier.NOTIFY, 0.85, 2440.0, r.rssi.toDouble(), now, fingerprintId = "ble:${r.id}",
                            protocol = "Bluetooth LE", deviceId = r.id, threatFactors = mutableListOf("+Smart-glasses maker identified"))
                    }
                    "drone_ble" -> Finding("dble-${r.id}", "drone_wifi", "Drone device: ${r.label}", "${r.detail} · ${r.rssi} dBm".trim(),
                        if (r.rssi >= -80) Tier.NOTIFY else Tier.QUIET, 0.7, 2440.0, r.rssi.toDouble(), now, fingerprintId = "ble:${r.id}",
                        protocol = "Bluetooth LE", deviceId = r.id, threatFactors = mutableListOf("+Drone maker Bluetooth identity"))
                    "alpr" -> Finding("alpr-${r.id}", "alpr_camera", "Licence-plate camera nearby: ${r.label}", "${r.detail} · ${r.rssi} dBm".trim(),
                        Tier.NOTIFY, 0.85, 2440.0, r.rssi.toDouble(), now, fingerprintId = "${r.source}:${r.id}", protocol = if (r.source == "wifi") "Wi-Fi" else "Bluetooth LE",
                        deviceId = r.id, threatFactors = mutableListOf("+ALPR camera identity"))
                    "gunshot" -> Finding("gun-${r.id}", "gunshot_sensor", "Acoustic surveillance sensor nearby", "${r.label}. ${r.detail}".trim(),
                        Tier.NOTIFY, 0.8, 2440.0, r.rssi.toDouble(), now, fingerprintId = "ble:${r.id}", protocol = "Bluetooth LE", deviceId = r.id,
                        threatFactors = mutableListOf("+Gunshot / audio sensor identity"))
                    "camera" -> {
                        // Only certain identities reach here (camera-only makers / camera setup networks). Alert only when close.
                        if (r.rssi < -75) continue
                        Finding("cam-${r.id}", "camera_wifi_ap", "Wi-Fi camera nearby: ${r.label}", "${r.detail} · ${r.rssi} dBm".trim(),
                            if (r.rssi >= -55) Tier.LOUD else Tier.NOTIFY, 0.85, 2440.0, r.rssi.toDouble(), now, fingerprintId = "wifi:${r.id}",
                            protocol = "Wi-Fi", deviceId = r.id, threatFactors = mutableListOf("+Camera maker / camera setup network",
                                if (r.rssi >= -55) "+Very strong signal (same room)" else "+Strong signal (close)"))
                    }
                    else -> continue
                }
                acceptLocked(f, now, toLog, toAlert)
            }
            for (f in followers.followers(now, mine)) acceptLocked(f, now, toLog, toAlert)
            if (seen.isNotEmpty()) followers.prune(now)
        }
        deliverCallbacks(toLog, toAlert)
    }

    /** Ingest a finding directly from a phone-side analyzer (e.g. BLE pairing flood, Axon burst, cell downgrade). */
    fun ingestFinding(f: Finding, now: Double) {
        val toLog = ArrayList<LogEntry>(2)
        val toAlert = ArrayList<Finding>(2)
        synchronized(lock) { acceptLocked(f, now, toLog, toAlert) }
        deliverCallbacks(toLog, toAlert)
    }

    private fun deliverCallbacks(toLog: List<LogEntry>, toAlert: List<Finding>) {
        if (toLog.isNotEmpty()) { val cb = onLog; if (cb != null) for (e in toLog) cb(e) }
        if (toAlert.isNotEmpty()) { val cb = onAlert; if (cb != null) for (f in toAlert) cb(f) }
    }

    fun followerPlaces(id: String) = synchronized(lock) { followers.places(id) }

    private fun dist(a: Location, b: Location) =
        hypot((a.lat - b.lat) * 111320.0, (a.lon - b.lon) * 111320.0 * maxOf(0.2, cos(Math.toRadians(a.lat))))

    private fun baselineFor(plan: String, s: Sweep): Baseline? {
        val here = location
        base[plan]?.let { (b, at) ->
            if (here != null && at == null) {
                base[plan] = b to here
                return b
            }
            if (here != null && at != null && dist(here, at) > SPOT_SWITCH_M) {
                fallback[plan] = b
                base.remove(plan)
            } else return b
        }
        seedGovFromDroneLocked(plan)
        val L = learning.getOrPut(plan) { Learn(Baseline(plan), s.t + learnSeconds, here) }
        L.b.add(s)
        if (s.t >= L.until && L.b.sweeps >= 10) {
            L.b.finish(); base[plan] = L.b to (here ?: L.at); learning.remove(plan); fallback.remove(plan)
            usingFallback.remove(plan)
            return L.b
        }
        if (fallback[plan] != null) usingFallback += plan
        return fallback[plan]
    }

    /** Plans currently judged against another spot's baseline (you moved > SPOT_SWITCH_M and it is relearning). */
    private val usingFallback = HashSet<String>()

    /**
     * Field-test guards (2026-11-08 walk: 2 false "jammer" LOUDs, 5 false FPV LOUDs at 5644 MHz):
     *  - floor / load comparisons are meaningless against another spot's baseline -> quiet while moving;
     *  - 5.64-5.65 GHz is the HackRF IF-leakage comb seen in Sentinel -> quiet there.
     */
    private fun fieldGuards(out: List<Finding>, plan: String): List<Finding> {
        for (f in out) {
            if (plan in usingFallback && f.kind in setOf("rf_jammer", "rf_frontend_shock", "cell_overload", "cell_new", "hopping")) {
                f.tier = Tier.QUIET
                f.threatFactors += "-Compared with another spot's baseline (you are moving; relearning here)"
            }
            if (f.kind in setOf("fpv_video", "drone_link", "camera_analog") && f.freqMHz in 5638.0..5652.0) {
                f.tier = Tier.QUIET
                f.threatFactors += "-Inside the HackRF's 5.64-5.65 GHz internal artefact zone"
            }
        }
        return out
    }

    fun onSweep(s: Sweep) {
        val toLog = ArrayList<LogEntry>()
        val toAlert = ArrayList<Finding>()
        synchronized(lock) { onSweepLocked(s, toLog, toAlert) }
        deliverCallbacks(toLog, toAlert)
    }

    private fun onSweepLocked(s: Sweep, toLog: MutableList<LogEntry>, toAlert: MutableList<Finding>) {
        if (s.mode == "all") {                       // combined sweep: feed each band group to its own detectors
            onSweepLocked(s.subset(DRONE_RANGES, "drone"), toLog, toAlert)
            onSweepLocked(s.subset(SweepPlans.cell, "cell"), toLog, toAlert)
            lastSweep = s
            return
        }
        lastSweep = s
        sweeps[s.mode] = (sweeps[s.mode] ?: 0) + 1
        val now = s.t
        locked?.let { lt ->
            if (lt.radioId != null) return@let
            val half = maxOf(0.15, lt.widthMHz / 2)
            val (_, p) = s.band((lt.freqMHz - half) * 1e6, (lt.freqMHz + half) * 1e6)
            if (p.isNotEmpty()) {
                // Mean of the 3 strongest bins: steadier than one bin, still follows a narrow carrier.
                val top = p.sortedDescending().take(3).average()
                val floor = if (s.mode == "track") com.hunt.core.detect.percentile(s.power, 0.25) else null
                trackMeasure(now, top, floor, tauS = 0.5, trendDb = 2.0)
            }
        }
        if (s.mode == "track") {                       // track-only sweeps: no detectors, no baseline learning
            strength.removeAll { now - it.first > 120 }
            df.removeAll { now - it.t > 120 }
            return
        }
        val found: List<Finding> = if (s.mode == "room") camera.update(s) else {
            val b = baselineFor(s.mode, s) ?: return
            val out = when (s.mode) {
                "cell" -> cell.update(s, b)
                "gov" -> gov.update(s, b) + vhf.update(s, b)    // scope: radio bands only
                "works" -> gov.update(s, b) + uhf.update(s, b) + vhf.update(s, b)
                "dew" -> dew.update(s, b)
                else -> drone.update(s, b) + gov.update(s, b)
            }
            if (out.any { it.tier != Tier.QUIET }) lastAlarm[s.mode] = now
            else if (now - (lastAlarm[s.mode] ?: -1e9) >= ADAPT_QUIET_S && s.mode !in learning) {
                val skip = active.values.filter { it.tier != Tier.QUIET && it.kind in setOf("drone_link", "fpv_video", "rc_2g4", "cell_narrow", "cell_overload", "gov_radio", "hpm_pulse", "radar_sweep") }
                    .map { (it.freqMHz - 15) * 1e6 to (it.freqMHz + 15) * 1e6 }
                b.adapt(s, skip)
            }
            fieldGuards(out, s.mode)
        }
        for (f in found) acceptLocked(f, now, toLog, toAlert)
        active.keys.removeAll { it != locked?.key && now - active[it]!!.t > ACTIVE_S }
        if (locked == null) {
            val vid = active.values.filter { it.kind in setOf("drone_link", "fpv_video", "camera_analog") }.maxOfOrNull { it.strengthDb }
            if (vid != null) strength += now to vid
        }
        strength.removeAll { now - it.first > 120 }
        df.removeAll { now - it.t > 120 }
    }

    private fun suppressed(f: Finding): Boolean {
        val here = location
        return f.fingerprintId.isNotEmpty() && suppressions.any { (fp, kind, at) ->
            fp == f.fingerprintId && kind == f.kind && (at == null || here == null || dist(here, at) <= 300.0)
        }
    }

    private fun acceptLocked(f: Finding, now: Double, toLog: MutableList<LogEntry>, toAlert: MutableList<Finding>) {
        if (f.deviceId.isNotEmpty() && isMine(f.deviceId)) return
        val here = location
        if (here != null) { f.lat = here.lat; f.lon = here.lon }
        if (f.protocol == "Unconfirmed Wideband Burst") return
        // Phone-uplink bursts only mean something in a room you control (Room Sweep); on a street every phone does it.
        if (f.kind == "cell_uplink" && mode != Mode.ROOM) {
            f.tier = Tier.QUIET
            f.threatFactors += "-Only meaningful in Room Sweep (phones everywhere transmit)"
        }
        val muted = suppressed(f)
        if (muted) {
            f.tier = Tier.QUIET
            if ("[Marked as yours here]" !in f.detail) f.detail += " [Marked as yours here]"
            f.threatFactors += "-You marked this as yours / a false alarm here"
        } else if (here != null && here.accM <= 65.0 && f.fingerprintId.isNotEmpty() &&
            f.kind in setOf("drone_link", "fpv_video", "rc_900", "rc_2g4", "tracker_burst", "cell_narrow", "cell_overload", "camera_analog", "cell_uplink")) {
            val pts = cotravel.getOrPut(f.fingerprintId) { ArrayList() }
            pts.removeAll { now - it.first > 7200.0 }
            val minD = maxOf(180.0, here.accM * 3)
            if (pts.all { dist(here, Location(it.second, it.third, 0.0)) >= minD }) {
                pts += Triple(now, here.lat, here.lon)
                if (pts.size > 30) pts.removeAt(0)
            }
            if (cotravel.size > 2000) {
                cotravel.entries.removeAll { (_, l) -> l.isEmpty() || now - l.last().first > 7200.0 }
            }
            // 915 MHz ISM: smart meters / LoRaWAN are on every street, so "heard in 2 places" isn't one device.
            val needSpots = if (f.kind == "tracker_burst" || f.kind == "rc_900") 3 else 2
            if (pts.size >= needSpots) {
                if ("[CO-TRAVEL:" !in f.detail) f.detail += " [CO-TRAVEL: seen in ${pts.size} locations]"
                if (f.tier == Tier.QUIET) f.tier = Tier.NOTIFY
                f.threatFactors.removeAll { it.startsWith("+Co-Travel") }
                f.threatFactors += "+Co-Travel (${pts.size} locations)"
            }
        }
        if (!muted) corroborate(f, now)
        Describe.apply(f)
        var prev = active[f.key]
        if (f.kind == "cell_new") {
            active.entries.filter { it.value.kind == "cell_new" && it.key != f.key && kotlin.math.abs(it.value.freqMHz - f.freqMHz) <= 3.0 }
                .map { it.key }.forEach { k -> if (prev == null) prev = active[k]; active.remove(k) }
        }
        val newEpisode = prev == null && now - (firstSeen[f.key] ?: -1e9) > REPEAT_EVENT_S
        val escalatedToLoud = prev != null && prev!!.tier != Tier.LOUD && f.tier == Tier.LOUD
        val escalatedFromQuiet = prev != null && prev!!.tier == Tier.QUIET && f.tier != Tier.QUIET
        active[f.key] = f
        if (newEpisode || escalatedToLoud || escalatedFromQuiet) {
            firstSeen[f.key] = now
            val e = LogEntry(now, f, here?.lat, here?.lon)
            log += e; toLog += e
            if (log.size > 1000) log.subList(0, log.size - 1000).clear()
        } else firstSeen.putIfAbsent(f.key, now)
        if (f.tier != Tier.QUIET && f.kind !in NO_ALERT_KINDS) {
            val cooldownS = if (f.kind in setOf(
                "gov_radio", "police_ble", "safety_ble", "emergency_vehicle", "fire_ble", "ambulance_ble", "military_ble",
            )) 30.0 else 120.0
            val notifyDue = now - (lastNotify[f.key] ?: -1e9) > cooldownS
            // Allow immediate NOTIFY -> LOUD escalation (or post-expiry LOUD return), while preventing RSSI-jitter 4 s LOUD flash storms.
            val loudEscalationDue = f.tier == Tier.LOUD && now - (lastLoudNotify[f.key] ?: -1e9) > cooldownS
            if (notifyDue || loudEscalationDue) {
                lastNotify[f.key] = now
                if (f.tier == Tier.LOUD) lastLoudNotify[f.key] = now
                toAlert += f
            }
        }
        if (firstSeen.size > 2000) firstSeen.values.removeAll { now - it > 3600.0 }
        if (lastNotify.size > 2000) lastNotify.values.removeAll { now - it > 3600.0 }
        if (lastLoudNotify.size > 2000) lastLoudNotify.values.removeAll { now - it > 3600.0 }
        if (!muted && f.kind != "surveillance_kit") {
            for (kit in kitCorrelator.observe(f, now)) acceptLocked(kit, now, toLog, toAlert)
        }
    }

    /** Heading where the locked target was strongest, from the DF samples (circular, 10-degree bins). */
    private fun bestHeading(): Double? {
        if (df.size < 8) return null
        val bins = DoubleArray(36) { Double.NEGATIVE_INFINITY }
        for (d in df) { val i = ((d.headingDeg % 360 + 360) % 360 / 10).toInt() % 36; bins[i] = maxOf(bins[i], d.levelDb) }
        val i = bins.indices.maxByOrNull { bins[it] }!!
        val spread = bins.filter { it > Double.NEGATIVE_INFINITY }
        if (spread.size < 4 || bins[i] - spread.sorted()[spread.size / 2] < 4.0) return null   // not directional enough yet
        return i * 10.0 + 5.0
    }

    fun snapshot(now: Double): HuntState = synchronized(lock) {
        active.keys.removeAll { it != locked?.key && now - active[it]!!.t > ACTIVE_S }   // expire even without sweeps; keep the tracked one
        val rank = mapOf(Tier.LOUD to 0, Tier.NOTIFY to 1, Tier.QUIET to 2)
        HuntState(
            mode = mode,
            status = when { learning.isNotEmpty() && base.isEmpty() && fallback.isEmpty() -> "learning"; else -> "scanning ${lastSweep?.mode ?: ""}".trim() },
            learning = learning.mapValues { (_, L) -> ((now - (L.until - learnSeconds)) / learnSeconds).coerceIn(0.0, 1.0) },
            active = active.values.sortedWith(compareBy({ rank[it.tier] }, { -it.threatScore })),
            log = log.toList(),
            towers = cell.lastTowers,
            lock = locked?.copy(gainCutDb = trackGainCutDb),
            strength = strength.toList(),
            df = df.toList(),
            bestHeadingDeg = bestHeading(),
            spectrum = lastSweep,
            sweeps = sweeps.toMap(),
            radioLive = lastSweep?.let { now - it.t < 5.0 } ?: false,
        )
    }
}
