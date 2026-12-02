package com.hunt.core.adsb

import com.hunt.core.detect.Describe
import com.hunt.core.detect.Finding
import com.hunt.core.detect.Tier
import com.hunt.core.engine.Location
import com.hunt.core.map.MapAgg
import kotlin.math.abs

/** Operational role inferred from ICAO military block, callsign patterns, and ADS-B emitter category. */
enum class AircraftRole(val label: String, val watchWorthy: Boolean = false) {
    POLICE("Police / Law Enforcement", watchWorthy = true),
    MILITARY("Military / Defence", watchWorthy = true),
    EMERGENCY("Rescue / Medevac / Fire"),
    ROTORCRAFT("Helicopter"),
    UAV("Unmanned Aircraft"),
    COMMERCIAL("Commercial"),
    GENERAL("General Aviation"),
}

/** One historical GPS point on an aircraft's live flight trail. */
data class TrailPoint(val t: Double, val lat: Double, val lon: Double, val altFt: Int? = null)

/** Immutable UI/Map snapshot of one live aircraft tracked over 1090 MHz ADS-B. */
data class Aircraft(
    val icao: String,
    val callsign: String = "",
    val country: String = "",
    val role: AircraftRole = AircraftRole.GENERAL,
    val category: EmitterCategory = EmitterCategory.UNKNOWN,
    val lat: Double? = null,
    val lon: Double? = null,
    val altitudeFt: Int? = null,
    val speedKt: Int? = null,
    val headingDeg: Double? = null,
    val verticalRateFpm: Int? = null,
    val onGround: Boolean = false,
    val squawk: String? = null,
    val emergency: EmergencyStatus = EmergencyStatus.NONE,
    val levelDbfs: Double = -40.0,
    val messages: Int = 0,
    val firstSeen: Double = 0.0,
    val lastSeen: Double = 0.0,
    val circling: Boolean = false,
    val trail: List<TrailPoint> = emptyList(),
) {
    val displayName: String get() = callsign.ifEmpty { icao }
    val hasPosition: Boolean get() = lat != null && lon != null

    /** Concise single-line telemetry summary for Map labels, Live rows & MapStore detail. */
    fun telemetryLine(): String = buildList {
        altitudeFt?.let { add("${it.toString().reversed().chunked(3).joinToString(",").reversed()} ft") }
            ?: if (onGround) add("GND") else Unit
        verticalRateFpm?.takeIf { abs(it) >= 250 }?.let { add(if (it > 0) "↑+${it} fpm" else "↓${it} fpm") }
        speedKt?.let { add("$it kt") }
        headingDeg?.let { add("${it.toInt()}°") }
        if (circling) add("CIRCLING")
        if (emergency != EmergencyStatus.NONE) add("⚠ ${emergency.label}")
        squawk?.let { add("SQ $it") }
    }.joinToString(" · ")
}

/**
 * Stateful live 1090 MHz ADS-B aircraft tracker (pure Kotlin, thread-safe):
 * - Combines Global Even+Odd CPR and receiver-assisted Local CPR (with anti-teleport sanity checks)
 * - Classifies Police / Military / Emergency / Rotorcraft / Commercial / GA aircraft
 * - Detects low-altitude orbiting / circling surveillance aircraft around the user
 * - Emits Hunt [Finding] alerts ONLY for genuinely noteworthy aviation events (police overhead,
 *   orbiting surveillance aircraft, or emergency squawks 7700/7600/7500) — never spams on normal airliners.
 */
class AdsbTracker {
    companion object {
        const val LIVE_TIMEOUT_S = 180.0
        const val CPR_PAIR_MAX_AGE_S = 10.0
        const val MAX_LOCAL_RANGE_M = 350_000.0
        const val MAX_SPEED_MPS = 950.0          // ~Mach 2.8 sanity cap against corrupted CPR jumps
        const val MAX_TRAIL_POINTS = 60
        private const val ALERT_COOLDOWN_S = 180.0

        private val POLICE_PREFIXES = listOf(
            "POLAIR", "AIRWING", "WPOL", "QPOL", "NPOL", "VPOL", "SPOL", "TPOL",
            "AFP", "ABFA", "BORDER", "COASTWATCH", "CWTCH", "CUST", "POLICE",
        )
        // QLD Police Service (QPS) PolAir Bell 429 & fleet civil registrations (Queensland / Australia)
        private val POLICE_REGISTRATIONS = setOf(
            "VHXP7", "VHXP8", "VHXP9",
            "VH4QP", "VH5QP", "VH6QP",
            "VHPQX", "VHPVQ", "VHPVA",
        )
        private val POLICE_REGEX = Regex("^POL\\d+[A-Z]?$")
        private val MILITARY_PREFIXES = listOf(
            "RAAF", "ASY", "AUSSIE", "ADF", "AUST", "RCH", "REACH", "CNV", "EVAC", "NAVY", "ARMY",
            // ADF / RAAF / Australian Army Aviation (Australian Defence Force / RAAF / Army Aviation)
            "STALLION", "THUNDER", "TROJAN", "ARCHER", "WALLABY", "BLACKCAT", "WEDGETAIL", "OBAK",
            "DRAGON", "CLASSIC", "ENVOY", "VALKYRIE", "TAIPAN", "ALBATROSS", "BASSET", "BLACKHAWK",
            "CHINOOK", "TIGER", "APACHE", "REDBACK", "BUSHRANGER", "COUGAR", "PELICAN", "TRIDENT",
            "VULCAN", "WYVERN",
            "ASCOT", "KIWI", "MAGIC", "SENTRY", "FORTE", "SPAR", "SAM", "PAT", "QID", "LAGR",
        )
        private val EMERGENCY_PREFIXES = listOf(
            "RESCUE", "RSCU", "QGAIR", "CQRESC", "RSQ", "LIFEFLIGHT", "LFLT", "CAREFLIGHT", "MEDEVAC", "AMBO",
            "RFDS", "FD", "HEMS", "CHOPPER", "FIRE", "BOMBER", "BIRDDG", "ANGEL", "RACQ", "WESTPAC",
        )
        // QGAir AW139 rescue helicopters serving Queensland rescue operations
        private val EMERGENCY_REGISTRATIONS = setOf(
            "VHEZJ", "VHESH", "VHEGF", "VHEGK", "VHESZ",
        )
        private val COMMERCIAL_REGEX = Regex("^[A-Z]{3}\\d{1,4}[A-Z]?$")

        fun classifyRole(callsign: String, cat: EmitterCategory, milHex: Boolean): AircraftRole {
            val cs = callsign.trim().uppercase()
            val csCompact = cs.replace("-", "")
            if (cs.isNotEmpty()) {
                if (csCompact in POLICE_REGISTRATIONS || POLICE_PREFIXES.any { cs.startsWith(it) } || POLICE_REGEX.matches(cs)) return AircraftRole.POLICE
                if (MILITARY_PREFIXES.any { cs.startsWith(it) }) return AircraftRole.MILITARY
                if (csCompact in EMERGENCY_REGISTRATIONS || EMERGENCY_PREFIXES.any { cs.startsWith(it) }) return AircraftRole.EMERGENCY
            }
            if (milHex || cat == EmitterCategory.HIGH_PERF) return AircraftRole.MILITARY
            if (cat == EmitterCategory.ROTORCRAFT) return AircraftRole.ROTORCRAFT
            if (cat == EmitterCategory.UAV) return AircraftRole.UAV
            if (cat == EmitterCategory.HEAVY || cat == EmitterCategory.LARGE || cat == EmitterCategory.HIGH_VORTEX) {
                return AircraftRole.COMMERCIAL
            }
            if (cs.isNotEmpty() && COMMERCIAL_REGEX.matches(cs) && !cs.startsWith("VH")) return AircraftRole.COMMERCIAL
            return AircraftRole.GENERAL
        }
    }

    private class CprSample(val t: Double, val cprLat: Int, val cprLon: Int, val surface: Boolean)

    private class Track(val icao: String, val country: String, val milHex: Boolean, val firstSeen: Double) {
        var callsign: String = ""
        var category: EmitterCategory = EmitterCategory.UNKNOWN
        var lat: Double? = null
        var lon: Double? = null
        var lastPosT: Double = 0.0
        var altitudeFt: Int? = null
        var speedKt: Int? = null
        var headingDeg: Double? = null
        var verticalRateFpm: Int? = null
        var onGround: Boolean = false
        var squawk: String? = null
        var emergency: EmergencyStatus = EmergencyStatus.NONE
        var levelDbfs: Double = -40.0
        var messages: Int = 0
        var lastSeen: Double = firstSeen
        var evenCpr: CprSample? = null
        var oddCpr: CprSample? = null
        val trail = ArrayDeque<TrailPoint>()
        val headingSamples = ArrayDeque<Pair<Double, Double>>()   // (t, headingDeg)
        var circling: Boolean = false
        var lastAlertT: Double = -9999.0
        var lastAlertLevel: Int = 0   // 0=none, 1=police nearby, 2=orbit/emergency

        fun role(): AircraftRole = classifyRole(callsign, category, milHex)

        fun snapshot() = Aircraft(
            icao = icao, callsign = callsign, country = country, role = role(), category = category,
            lat = lat, lon = lon, altitudeFt = altitudeFt, speedKt = speedKt, headingDeg = headingDeg,
            verticalRateFpm = verticalRateFpm, onGround = onGround, squawk = squawk, emergency = emergency,
            levelDbfs = levelDbfs, messages = messages, firstSeen = firstSeen, lastSeen = lastSeen,
            circling = circling, trail = trail.toList(),
        )
    }

    private val lock = Any()
    private val tracks = LinkedHashMap<String, Track>()
    var totalMessages: Long = 0L; private set
    var totalAircraftSeen: Int = 0; private set

    /**
     * Ingests one CRC-verified [AdsbMessage] at epoch [nowS] with optional receiver [refLoc].
     * Returns `(updatedAircraft, optionalSurveillanceFinding)`.
     */
    fun observe(msg: AdsbMessage, nowS: Double, refLoc: Location?): Pair<Aircraft, Finding?> = synchronized(lock) {
        totalMessages++
        val tr = tracks.getOrPut(msg.icao) {
            totalAircraftSeen++
            val (country, mil) = AdsbDecoder.icaoInfo(msg.icao)
            Track(msg.icao, country, mil, nowS)
        }
        tr.messages++
        tr.lastSeen = nowS
        tr.levelDbfs = if (tr.messages == 1) msg.levelDbfs else tr.levelDbfs * 0.7 + msg.levelDbfs * 0.3

        when (msg) {
            is AdsbMessage.Identification -> {
                if (msg.callsign.isNotEmpty()) tr.callsign = msg.callsign
                if (msg.category != EmitterCategory.UNKNOWN) tr.category = msg.category
            }
            is AdsbMessage.AirbornePosition -> {
                tr.onGround = false
                if (msg.altitudeFt != null) tr.altitudeFt = msg.altitudeFt
                updatePosition(tr, nowS, msg.cprOdd, msg.cprLat, msg.cprLon, surface = false, refLoc = refLoc)
            }
            is AdsbMessage.SurfacePosition -> {
                tr.onGround = true
                if (msg.speedKt != null) tr.speedKt = msg.speedKt
                if (msg.trackDeg != null) recordHeading(tr, nowS, msg.trackDeg)
                updatePosition(tr, nowS, msg.cprOdd, msg.cprLat, msg.cprLon, surface = true, refLoc = refLoc)
            }
            is AdsbMessage.AirborneVelocity -> {
                if (msg.speedKt != null) tr.speedKt = msg.speedKt
                if (msg.headingDeg != null) recordHeading(tr, nowS, msg.headingDeg)
                if (msg.verticalRateFpm != null) tr.verticalRateFpm = msg.verticalRateFpm
            }
            is AdsbMessage.AircraftStatus -> {
                tr.emergency = msg.emergency
                if (msg.squawk != null) tr.squawk = msg.squawk
            }
            is AdsbMessage.Other -> Unit
        }

        val finding = evaluateAlert(tr, nowS, refLoc)
        tr.snapshot() to finding
    }

    private fun updatePosition(
        tr: Track,
        nowS: Double,
        odd: Boolean,
        cprLat: Int,
        cprLon: Int,
        surface: Boolean,
        refLoc: Location?,
    ) {
        val sample = CprSample(nowS, cprLat, cprLon, surface)
        if (odd) tr.oddCpr = sample else tr.evenCpr = sample

        var decoded: Pair<Double, Double>? = null
        // 1. Try Global CPR first for airborne frames when both Even + Odd exist within 10 s
        if (!surface) {
            val e = tr.evenCpr
            val o = tr.oddCpr
            if (e != null && o != null && !e.surface && !o.surface && abs(e.t - o.t) <= CPR_PAIR_MAX_AGE_S) {
                decoded = AdsbDecoder.decodeCprGlobalAirborne(e.cprLat, e.cprLon, o.cprLat, o.cprLon, oddNewer = odd)
            }
        }
        // 2. Fall back to (or use for surface / single-frame) Local CPR relative to prior aircraft fix or phone GPS
        if (decoded == null) {
            val refLat = tr.lat ?: refLoc?.lat
            val refLon = tr.lon ?: refLoc?.lon
            if (refLat != null && refLon != null) {
                val cand = AdsbDecoder.decodeCprLocal(cprLat, cprLon, odd, refLat, refLon, surface)
                if (cand != null) {
                    val maxRange = if (surface) 85_000.0 else MAX_LOCAL_RANGE_M
                    val d = MapAgg.distanceBearing(refLat, refLon, cand.first, cand.second).first
                    if (d <= maxRange) decoded = cand
                }
            }
        }
        val (lat, lon) = decoded ?: return

        // Anti-teleport sanity check if we already have a recent fix (rejects single-bit CPR corruption)
        val prevLat = tr.lat
        val prevLon = tr.lon
        if (prevLat != null && prevLon != null) {
            val dt = (nowS - tr.lastPosT).coerceAtLeast(0.5)
            val jumpM = MapAgg.distanceBearing(prevLat, prevLon, lat, lon).first
            if (jumpM / dt > MAX_SPEED_MPS && jumpM > 2000.0) return
            // Derive course heading from ground movement when TC 19 velocity hasn't arrived yet
            if (tr.headingDeg == null && jumpM >= 80.0) {
                val (_, brg) = MapAgg.distanceBearing(prevLat, prevLon, lat, lon)
                recordHeading(tr, nowS, brg)
            }
        }

        tr.lat = lat
        tr.lon = lon
        tr.lastPosT = nowS
        val lastPt = tr.trail.lastOrNull()
        val movedEnough = lastPt == null || (nowS - lastPt.t) >= 3.0 ||
            MapAgg.distanceBearing(lastPt.lat, lastPt.lon, lat, lon).first >= 150.0
        if (movedEnough) {
            tr.trail.addLast(TrailPoint(nowS, lat, lon, tr.altitudeFt))
            while (tr.trail.size > MAX_TRAIL_POINTS) tr.trail.removeFirst()
        }
    }

    private fun recordHeading(tr: Track, nowS: Double, headingDeg: Double) {
        tr.headingDeg = headingDeg
        val last = tr.headingSamples.lastOrNull()
        if (last == null || nowS - last.first >= 2.0) {
            tr.headingSamples.addLast(nowS to headingDeg)
            while (tr.headingSamples.isNotEmpty() && nowS - tr.headingSamples.first().first > 240.0) {
                tr.headingSamples.removeFirst()
            }
        }
        // Compute cumulative signed turn over the last 4 minutes: orbiting aircraft turn >= 270 deg in one direction
        if (tr.headingSamples.size >= 6) {
            var cumTurn = 0.0
            var prev = tr.headingSamples.first().second
            for (i in 1 until tr.headingSamples.size) {
                val cur = tr.headingSamples[i].second
                var d = cur - prev
                while (d > 180.0) d -= 360.0
                while (d < -180.0) d += 360.0
                if (abs(d) < 90.0) cumTurn += d
                prev = cur
            }
            tr.circling = abs(cumTurn) >= 270.0
        }
    }

    private fun evaluateAlert(tr: Track, nowS: Double, refLoc: Location?): Finding? {
        val cooldownActive = (nowS - tr.lastAlertT) < ALERT_COOLDOWN_S
        val role = tr.role()
        val distM = if (refLoc != null && tr.lat != null && tr.lon != null) {
            MapAgg.distanceBearing(refLoc.lat, refLoc.lon, tr.lat!!, tr.lon!!).first
        } else null
        val altFt = tr.altitudeFt
        val low = altFt == null || altFt <= 6500
        val near = distM == null || distM <= 8000.0
        val name = tr.callsign.ifEmpty { tr.icao }

        // 1. Emergency transponder squawk (7700 / 7600 / 7500) — level 2
        if (tr.emergency in setOf(EmergencyStatus.GENERAL, EmergencyStatus.NO_COMM, EmergencyStatus.UNLAWFUL, EmergencyStatus.DOWNED)) {
            if (cooldownActive && tr.lastAlertLevel >= 2) return null
            tr.lastAlertT = nowS; tr.lastAlertLevel = 2
            val f = Finding(
                key = "adsb-em-${tr.icao}",
                kind = "aircraft_orbit",
                title = "Aircraft emergency: $name (${tr.emergency.label})",
                detail = "1090 MHz ADS-B ICAO ${tr.icao}. ${tr.snapshot().telemetryLine()}",
                tier = Tier.NOTIFY,
                confidence = 0.95,
                freqMHz = 1090.0,
                strengthDb = tr.levelDbfs,
                t = nowS,
                protocol = "ADS-B 1090 MHz",
                deviceId = tr.icao,
                threatFactors = mutableListOf("+Transponder emergency status (${tr.emergency.label})"),
            )
            Describe.apply(f)
            return f
        }

        // 2. Orbiting / circling low overhead (classic aerial surveillance pattern) — level 2 (escalates over level 1)
        if (tr.circling && low && near && !tr.onGround) {
            if (cooldownActive && tr.lastAlertLevel >= 2) return null
            tr.lastAlertT = nowS; tr.lastAlertLevel = 2
            val distStr = distM?.let { " · ${"%.1f".format(it / 1000.0)} km away" } ?: ""
            val loud = role == AircraftRole.POLICE || role == AircraftRole.MILITARY || role == AircraftRole.ROTORCRAFT
            val f = Finding(
                key = "adsb-orbit-${tr.icao}",
                kind = when (role) {
                    AircraftRole.POLICE -> "aircraft_police"
                    AircraftRole.MILITARY -> "aircraft_military"
                    else -> "aircraft_orbit"
                },
                title = "Circling aircraft overhead: $name",
                detail = "${role.label} (${tr.icao}) orbiting nearby$distStr. ${tr.snapshot().telemetryLine()}",
                tier = if (loud) Tier.LOUD else Tier.NOTIFY,
                confidence = 0.9,
                freqMHz = 1090.0,
                strengthDb = tr.levelDbfs,
                t = nowS,
                protocol = "ADS-B 1090 MHz",
                deviceId = tr.icao,
                threatFactors = mutableListOf("+Sustained >= 270° orbit below 6,500 ft", "+1090 MHz ADS-B transponder (${role.label})"),
            )
            Describe.apply(f)
            return f
        }

        // 3. Close low-altitude Police / Law Enforcement aircraft (requires confirmed proximity when GPS known) — level 1
        if (role == AircraftRole.POLICE && distM != null && distM <= 6000.0 && (altFt == null || altFt <= 5500) && !tr.onGround) {
            if (cooldownActive && tr.lastAlertLevel >= 1) return null
            tr.lastAlertT = nowS; tr.lastAlertLevel = 1
            val distStr = "${"%.1f".format(distM / 1000.0)} km away · "
            val f = Finding(
                key = "adsb-pol-${tr.icao}",
                kind = "aircraft_police",
                title = "Police aircraft nearby: $name",
                detail = "${distStr}ICAO ${tr.icao}. ${tr.snapshot().telemetryLine()}",
                tier = Tier.NOTIFY,
                confidence = 0.9,
                freqMHz = 1090.0,
                strengthDb = tr.levelDbfs,
                t = nowS,
                protocol = "ADS-B 1090 MHz",
                deviceId = tr.icao,
                threatFactors = mutableListOf("+Police aviation callsign ($name) on 1090 MHz ADS-B"),
            )
            Describe.apply(f)
            return f
        }

        // 4. Close low-altitude Military / Defence Force aircraft (ignores high-altitude cruise transits) — level 1
        if (role == AircraftRole.MILITARY && distM != null && distM <= 8000.0 && (altFt == null || altFt <= 6500) && !tr.onGround) {
            if (cooldownActive && tr.lastAlertLevel >= 1) return null
            tr.lastAlertT = nowS; tr.lastAlertLevel = 1
            val distStr = "${"%.1f".format(distM / 1000.0)} km away · "
            val f = Finding(
                key = "adsb-mil-${tr.icao}",
                kind = "aircraft_military",
                title = "Military aircraft nearby: $name",
                detail = "${distStr}ICAO ${tr.icao}. ${tr.snapshot().telemetryLine()}",
                tier = Tier.NOTIFY,
                confidence = 0.9,
                freqMHz = 1090.0,
                strengthDb = tr.levelDbfs,
                t = nowS,
                protocol = "ADS-B 1090 MHz",
                deviceId = tr.icao,
                threatFactors = mutableListOf("+Military ICAO / ADF callsign ($name) flying low nearby on 1090 MHz ADS-B"),
            )
            Describe.apply(f)
            return f
        }
        return null
    }

    /** Returns live aircraft seen within [LIVE_TIMEOUT_S], sorted watch-worthy first, then positioned, then newest. */
    fun snapshot(nowS: Double): List<Aircraft> = synchronized(lock) {
        tracks.entries.removeAll { nowS - it.value.lastSeen > LIVE_TIMEOUT_S }
        tracks.values
            .map { it.snapshot() }
            .sortedWith(
                compareByDescending<Aircraft> { it.circling || it.emergency != EmergencyStatus.NONE }
                    .thenByDescending { it.role.watchWorthy }
                    .thenByDescending { it.hasPosition }
                    .thenByDescending { it.lastSeen }
            )
    }

    fun clear() = synchronized(lock) {
        tracks.clear()
    }
}
