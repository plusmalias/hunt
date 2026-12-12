package com.hunt.core.engine

import com.hunt.core.detect.Category
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Passive "radar": where each Bluetooth / Wi-Fi device is around you, from the phone's own radio and compass.
 * Distance comes from signal strength (calibrated TX power when available, else rough -59 dBm @ 1 m).
 * Direction comes from body shadowing: at 2.4 GHz your body blocks 10-20 dB, so while you turn slowly the
 * device is strongest when you face it. A direction is only given once you have turned far enough round
 * (no big gaps in the headings seen) and the level clearly changed with heading.
 */
class RadarTracker(
    private val windowMs: Long = 120_000,
    private val bearingHoldMs: Long = 30_000,
) {
    private class S(val t: Long, val heading: Double, val rssi: Int)
    private val samples = HashMap<String, ArrayDeque<S>>()
    private val headingBinLastMs = LongArray(12) { Long.MIN_VALUE }
    private val lastObservedMs = HashMap<String, Long>()
    private val bearingLocks = HashMap<String, Bearing>()

    data class Bearing(val deg: Double, val spreadDb: Int, val samples: Int)

    @Synchronized fun observeHeading(headingDeg: Double, tMs: Long) {
        val h = ((headingDeg % 360.0) + 360.0) % 360.0
        val bin = (h / 30.0).toInt().coerceIn(0, 11)
        if (tMs > headingBinLastMs[bin]) headingBinLastMs[bin] = tMs
    }

    /** 12-bit mask of 30° compass bins swept within [windowMs] (bit i = [i*30°, (i+1)*30°)). */
    @Synchronized fun turnCoverageMask(nowMs: Long): Int {
        var mask = 0
        for (bin in 0 until 12) {
            val t = headingBinLastMs[bin]
            if (t != Long.MIN_VALUE && nowMs - t <= windowMs) mask = mask or (1 shl bin)
        }
        return mask
    }

    @Synchronized fun observe(id: String, rssi: Int, headingDeg: Double, tMs: Long) {
        val normH = ((headingDeg % 360) + 360) % 360
        observeHeading(normH, tMs)
        lastObservedMs[id] = maxOf(lastObservedMs[id] ?: Long.MIN_VALUE, tMs)
        val q = samples.getOrPut(id) { ArrayDeque() }
        if (q.isNotEmpty() && tMs - q.last().t < 250) return       // one sample per ~4 Hz is plenty
        q.addLast(S(tMs, normH, rssi))
        while (q.isNotEmpty() && tMs - q.first().t > windowMs) q.removeFirst()
    }

    @Synchronized fun prune(nowMs: Long) {
        samples.entries.removeIf { (id, q) -> q.isEmpty() || nowMs - (lastObservedMs[id] ?: q.last().t) > windowMs }
        lastObservedMs.entries.removeIf { nowMs - it.value > bearingHoldMs }
        bearingLocks.keys.removeAll { id -> id !in lastObservedMs }
    }

    /**
     * Robust smoothed RSSI (dBm) for distance, or null if [id] has not been heard recently.
     * Instantaneous BLE RSSI swings several dB as the radio hops channels 37/38/39 and reflects off
     * surroundings, which makes a raw-RSSI distance jump around. We take the upper-median over the last
     * few seconds: the median rejects single-packet spikes, and the slight upward bias leans toward the
     * stronger samples because multipath fades only ever pull RSSI *down* from the true line-of-sight level.
     */
    @Synchronized fun level(id: String, nowMs: Long): Int? {
        val q = samples[id] ?: return null
        val recent = q.filter { nowMs - it.t <= LEVEL_WINDOW_MS }.map { it.rssi }
        val use = recent.ifEmpty { q.lastOrNull()?.let { listOf(it.rssi) } ?: return null }
        val sorted = use.sorted()
        return sorted[((sorted.size - 1) * LEVEL_PERCENTILE).toInt().coerceIn(0, sorted.size - 1)]
    }

    /**
     * Direction of [id], or null until RSSI changes clearly across enough headings.
     * A validated direction is held while the target remains active, so users do not need to
     * repeat a complete sweep just to keep an already located device on screen.
     */
    @Synchronized fun bearing(id: String, nowMs: Long): Bearing? {
        val lastSeen = lastObservedMs[id] ?: return null
        if (nowMs - lastSeen > bearingHoldMs) {
            bearingLocks.remove(id)
            return null
        }
        val q = samples[id]?.filter { nowMs - it.t <= windowMs } ?: return null
        val previous = bearingLocks[id]
        if (q.size < MIN_SAMPLES) return previous
        val hs = q.map { it.heading }.sorted()
        var maxGap = 360 - hs.last() + hs.first()
        for (i in 1 until hs.size) maxGap = maxOf(maxGap, hs[i] - hs[i - 1])
        if (maxGap > MAX_GAP_DEG) return previous                  // more varied headings are still needed
        // Body shadow: the device is at the heading where the signal PEAKS (facing it = unobstructed line of
        // sight). The peak is the real signal here, so weight toward the strongest samples — do NOT median it
        // away: averaging biases the result toward whichever heading you dwelt on and can flip it ~180°.
        val top = q.maxOf { it.rssi }
        val spread = top - q.minOf { it.rssi }
        if (spread < MIN_SPREAD_DB) return previous                // no body shadow: can't tell direction
        var x = 0.0; var y = 0.0; var wSum = 0.0
        for (s in q) if (s.rssi >= top - NEAR_TOP_DB) {
            val w = 10.0.pow((s.rssi - top) / 10.0)
            wSum += w
            x += w * cos(Math.toRadians(s.heading)); y += w * sin(Math.toRadians(s.heading))
        }
        // Reject ambiguous / bimodal peaks (e.g. multipath reflections 180 deg apart) instead of returning bogus North.
        if (wSum <= 0.0 || hypot(x, y) / wSum < 0.35) return previous
        val deg = (Math.toDegrees(atan2(y, x)) + 360) % 360
        val estimate = Bearing(deg, spread, q.size)
        val stable = previous?.let { smoothBearing(it, estimate) } ?: estimate
        bearingLocks[id] = stable
        return stable
    }

    private fun smoothBearing(previous: Bearing, estimate: Bearing): Bearing {
        val delta = ((estimate.deg - previous.deg + 540.0) % 360.0) - 180.0
        val smoothed = (previous.deg + delta * BEARING_SMOOTHING + 360.0) % 360.0
        return estimate.copy(deg = smoothed)
    }

    companion object {
        const val MIN_SAMPLES = 8
        const val MAX_GAP_DEG = 150.0
        const val MIN_SPREAD_DB = 5
        const val NEAR_TOP_DB = 4
        /** Window for the smoothed distance level: recent enough to track movement, long enough to average fades. */
        const val LEVEL_WINDOW_MS = 4_000L
        /** Upper-median percentile for the smoothed level (0.5 = median; >0.5 leans to the stronger samples). */
        const val LEVEL_PERCENTILE = 0.6
        private const val BEARING_SMOOTHING = 0.25

        /** 8 dedicated 45° threat sectors (used in Threats filter mode on no-compass Sector Scope). */
        val THREAT_SECTORS: List<Pair<Double, String>> = listOf(
            0.0 to "POLICE",
            45.0 to "FIRE",
            90.0 to "AMBO",
            135.0 to "MIL / HUB",
            180.0 to "DRONES",
            225.0 to "TRACKERS",
            270.0 to "CAMERAS",
            315.0 to "HACKING",
        )

        /** 8 balanced 45° sectors matching the updated database (with dedicated WI-FI / NETS separate from PHONES / PC). */
        val ALL_SECTORS: List<Pair<Double, String>> = listOf(
            0.0 to "EMERGENCY",
            45.0 to "MIL / DRONE",
            90.0 to "TRACK / CAM",
            135.0 to "WI-FI / NETS",
            180.0 to "PHONES / PC",
            225.0 to "AUDIO / WEAR",
            270.0 to "HOME / SHOP",
            315.0 to "VEH / FIELD",
        )

        /** Maps any updated-database [Category] cleanly to its 45° sector center angle. */
        fun sectorCenterDeg(cat: Category, threatsOnly: Boolean): Double = if (threatsOnly) {
            when (cat) {
                Category.POLICE, Category.EMERGENCY, Category.VHF, Category.UHF_CB -> 0.0
                Category.FIRE_RESCUE -> 45.0
                Category.AMBULANCE -> 90.0
                Category.MILITARY, Category.SURVEILLANCE_HUB, Category.DIRECTED_ENERGY,
                Category.FAKE_CELLS, Category.NEW_CELLS, Category.JAMMING, Category.UPLINKS -> 135.0
                Category.DRONES, Category.DRONE_LINKS, Category.AIRCRAFT_WATCH, Category.AIRCRAFT -> 180.0
                Category.TRACKERS, Category.FLEET, Category.FOLLOWERS -> 225.0
                Category.CAMERAS, Category.GLASSES, Category.PLATE_READERS -> 270.0
                else -> 315.0 // HACKING & any other category
            }
        } else {
            when (cat) {
                Category.POLICE, Category.FIRE_RESCUE, Category.AMBULANCE,
                Category.EMERGENCY, Category.SURVEILLANCE_HUB, Category.VHF, Category.UHF_CB -> 0.0
                Category.MILITARY, Category.DRONES, Category.DRONE_LINKS, Category.AIRCRAFT_WATCH,
                Category.AIRCRAFT, Category.DIRECTED_ENERGY -> 45.0
                Category.TRACKERS, Category.FLEET, Category.FOLLOWERS,
                Category.CAMERAS, Category.GLASSES, Category.PLATE_READERS,
                Category.HACKING, Category.FAKE_CELLS, Category.NEW_CELLS,
                Category.JAMMING, Category.UPLINKS -> 90.0
                Category.ROUTERS, Category.HOTSPOTS, Category.HIDDEN_NETS -> 135.0
                Category.PHONES, Category.COMPUTERS, Category.INPUT -> 180.0
                Category.AUDIO, Category.WEARABLES, Category.MEDICAL -> 225.0
                Category.SMART_HOME, Category.LOCKS, Category.TV, Category.ENERGY,
                Category.RETAIL, Category.TOOLS, Category.BEACONS,
                Category.NAMED, Category.UNNAMED, Category.OTHER -> 270.0
                Category.VEHICLES, Category.MARINE, Category.AGRICULTURE,
                Category.ENVIRONMENT, Category.INFRASTRUCTURE, Category.TOWERS -> 315.0
            }
        }

        /**
         * Deterministically spreads [ids] across [sectorCenterDeg] ± [maxHalfSpreadDeg] so blips
         * in the same sector never overlap on the exact same angle.
         */
        fun spreadSectorAngles(
            sectorCenterDeg: Double,
            ids: List<String>,
            maxHalfSpreadDeg: Double = 17.0,
        ): Map<String, Double> {
            if (ids.isEmpty()) return emptyMap()
            val ordered = ids.distinct().sortedBy { it.hashCode() }
            if (ordered.size == 1) return mapOf(ordered[0] to sectorCenterDeg)
            val span = minOf(maxHalfSpreadDeg * 2.0, (ordered.size - 1) * 7.5)
            val start = sectorCenterDeg - span * 0.5
            val step = span / (ordered.size - 1)
            val out = LinkedHashMap<String, Double>(ordered.size)
            ordered.forEachIndexed { i, id -> out[id] = start + i * step }
            return out
        }

        /**
         * Groups radar targets by updated-database [Category] in canonical priority order
         * (threats first in [Category.entries] order, then everyday categories, omitting empty groups),
         * sorting items within each category closest-first (tie-broken by strongest RSSI).
         */
        fun <T> groupByCategory(
            items: List<T>,
            categoryOf: (T) -> Category,
            distanceOf: (T) -> Double,
            rssiOf: (T) -> Int = { -100 },
        ): List<Pair<Category, List<T>>> {
            if (items.isEmpty()) return emptyList()
            val grouped = items.groupBy(categoryOf)
            return Category.entries.mapNotNull { cat ->
                val list = grouped[cat] ?: return@mapNotNull null
                cat to list.sortedWith(compareBy<T>(distanceOf).thenByDescending(rssiOf))
            }
        }

        /** Rough or calibrated distance (m) from RSSI: log-distance path loss, [ref1m] dBm at 1 m, n = 2.2. */
        fun distanceM(rssi: Int, ref1m: Int = -59): Double = 10.0.pow((ref1m - rssi) / 22.0).coerceIn(0.3, 250.0)

        /** Smallest unsigned angle between two headings (degrees). */
        fun angleDiff(a: Double, b: Double): Double { val d = abs(((a - b) % 360 + 540) % 360 - 180); return d }

        /** Signed shortest turn from [headingDeg] to [bearingDeg] in (-180, +180] (+ = turn right, - = turn left). */
        fun relativeTurnDeg(bearingDeg: Double, headingDeg: Double): Double {
            var d = ((bearingDeg - headingDeg) % 360.0 + 540.0) % 360.0 - 180.0
            if (d <= -180.0) d += 360.0
            return d
        }

        /** Human-readable steering cue from current heading toward a target bearing. */
        fun turnCue(bearingDeg: Double, headingDeg: Double): String {
            val d = relativeTurnDeg(bearingDeg, headingDeg)
            val a = abs(d).roundToInt()
            return when {
                a <= 12 -> "Ahead"
                a >= 165 -> "Behind"
                d > 0 -> "${a}° right"
                else -> "${a}° left"
            }
        }
    }
}
