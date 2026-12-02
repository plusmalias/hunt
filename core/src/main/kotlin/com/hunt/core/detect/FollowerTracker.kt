package com.hunt.core.detect

import kotlin.math.cos
import kotlin.math.hypot

/**
 * "Is something following me?" — a Bluetooth device seen at several distinct places, spread over time,
 * while you move. Places must be [minSepM] apart (so standing still never counts) and the sightings must
 * span at least [minSpanS] (so a bus passing you for a minute doesn't count).
 *
 * Limits (stated in the UI): phones/earbuds rotate their Bluetooth address every ~15 min, so this is
 * strongest for item trackers (an AirTag away from its owner keeps its address for a day) and devices
 * with a fixed address.
 */
class FollowerTracker(
    private val minPlaces: Int = 3,
    private val minSepM: Double = 300.0,
    private val minSpanS: Double = 600.0,
    private val forgetS: Double = 3 * 3600.0,
) {
    data class Place(val t: Double, val lat: Double, val lon: Double, val rssi: Int)
    private class Track(val key: String, val displayId: String, var label: String, var kind: String,
                        val places: ArrayList<Place> = ArrayList(), var firstT: Double, var lastT: Double)

    private val tracks = LinkedHashMap<String, Track>(64, 0.75f, true)

    private fun dist(aLat: Double, aLon: Double, bLat: Double, bLon: Double) =
        hypot((aLat - bLat) * 111320.0, (aLon - bLon) * 111320.0 * maxOf(0.2, cos(Math.toRadians(aLat))))

    fun observe(id: String, label: String, kind: String, t: Double, lat: Double?, lon: Double?, rssi: Int, accM: Double = 0.0) {
        val key = id.lowercase()
        val tr = tracks.getOrPut(key) { Track(key, id, label, kind, firstT = t, lastT = t) }
        tr.label = label; tr.kind = kind; tr.lastT = t
        if (lat != null && lon != null && accM <= 65.0) {
            tr.places.removeAll { t - it.t > forgetS }
            if (tr.places.none { dist(it.lat, it.lon, lat, lon) < minSepM }) {
                tr.places += Place(t, lat, lon, rssi)
                if (tr.places.size > 40) tr.places.removeAt(0)
            }
        }
        if (tracks.size > 4000) {
            prune(t)
            while (tracks.size > 4000) tracks.remove(tracks.keys.first())
        }
    }

    fun prune(now: Double) { tracks.values.removeAll { now - it.lastT > forgetS } }

    fun remove(id: String) { tracks.remove(id.lowercase()) }

    fun places(id: String): List<Place> = tracks[id.lowercase()]?.places?.toList().orEmpty()

    /** Devices that currently look like they are following, seen in the last [recentS]. */
    fun followers(now: Double, mine: Set<String>, recentS: Double = 120.0): List<Finding> {
        val mineLower = if (mine.isEmpty()) emptySet() else mine.mapTo(HashSet(mine.size)) { it.lowercase() }
        val out = ArrayList<Finding>()
        for (tr in tracks.values) {
            if (tr.key in mineLower || now - tr.lastT > recentS) continue
            if (tr.kind == "apple") continue          // Apple gear near its owner: the owner is with you
            tr.places.removeAll { now - it.t > forgetS }
            if (tr.places.size < minPlaces) continue
            val span = tr.places.last().t - tr.places.first().t
            if (span < minSpanS) continue
            val tracker = tr.kind == "tracker"
            val tier = if (tracker || tr.places.size >= minPlaces + 2) Tier.LOUD else Tier.NOTIFY
            val km = tr.places.zipWithNext { a, b -> dist(a.lat, a.lon, b.lat, b.lon) }.sum() / 1000.0
            out += Finding(
                key = "follower-${tr.displayId}", kind = "follower",
                title = (if (tracker) "Tracker following you: " else "Device following you: ") + tr.label,
                detail = "Seen with you at ${tr.places.size} places over ${(span / 60).toInt()} min (≈${"%.1f".format(km)} km). " +
                    "[CO-TRAVEL: seen in ${tr.places.size} locations]",
                tier = tier, confidence = if (tracker) 0.85 else 0.6, freqMHz = 2440.0, strengthDb = tr.places.last().rssi.toDouble(),
                t = now, fingerprintId = "ble:${tr.displayId}", protocol = "Bluetooth LE", deviceId = tr.displayId,
                threatFactors = mutableListOf("+Seen at ${tr.places.size} separate places", "+Over ${(span / 60).toInt()} minutes")
                    .apply { if (tracker) add("+Item tracker (AirTag / Tile / SmartTag type)") },
            )
        }
        return out
    }
}
