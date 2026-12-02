package com.hunt.core.map

import com.hunt.core.engine.Location
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Multi-sensor location sanity filter that eliminates indoor GNSS multipath drift and cold-start teleports
 * (e.g. sitting at home while raw GNSS jumps 40-150 m down the road or into bushland) without degrading real
 * walking or driving tracks.
 *
 * Combines four independent physical constraints:
 * 1. Hardware zero-velocity lock ([deviceStill] from accelerometer) when Doppler speed is not moving.
 * 2. Stationary Wi-Fi neighbourhood anchor (3+ stable strong APs -> physically still at that building).
 * 3. Carrier Doppler speed vs. position displacement contradiction (Doppler ~0 m/s while position leaps).
 * 4. Kinematic acceleration / post-gap reacquisition confirmation (requires consecutive heading-consistent
 *    fixes before breaking out of a stationary anchor on an abrupt leap).
 */
class LocationFilter {

    data class Output(
        val loc: Location,
        /** True when the phone is physically stationary and we are holding/refining the established anchor. */
        val stationaryHeld: Boolean,
    )

    private data class FixState(val tS: Double, val lat: Double, val lon: Double, val accM: Double)

    companion object {
        private const val M_PER_DEG = 111320.0
    }

    private var anchor: FixState? = null
    private var anchorHighAcc: Boolean = false
    private var anchorWifi: Map<String, Int> = emptyMap()
    private var estSpeedMps: Double = 0.0
    private var stationary: Boolean = true
    private val pending = ArrayList<FixState>(4)

    fun reset() {
        anchor = null
        anchorHighAcc = false
        anchorWifi = emptyMap()
        estSpeedMps = 0.0
        stationary = true
        pending.clear()
    }

    /**
     * Filters one incoming location fix.
     * Returns `null` when the fix is rejected as a multipath jump or unconfirmed teleport.
     */
    fun accept(
        tS: Double,
        lat: Double,
        lon: Double,
        accM: Double,
        highAccuracy: Boolean = true,
        speedMps: Double? = null,
        deviceStill: Boolean = false,
        wifiBssids: Map<String, Int> = emptyMap(),
        gnssUsedSats: Int? = null,
        gnssMeanCn0DbHz: Double? = null,
    ): Output? {
        val cur = anchor
        val poorSkyView = (gnssUsedSats != null && gnssUsedSats < 5) ||
            (gnssMeanCn0DbHz != null && gnssMeanCn0DbHz < 22.0)
        if (cur == null) {
            val first = FixState(tS, lat, lon, accM)
            anchor = first
            anchorHighAcc = highAccuracy
            if (accM <= 15.0 && wifiBssids.size >= 3) anchorWifi = wifiBssids
            return Output(Location(lat, lon, accM), stationaryHeld = false)
        }

        // Ignore poor or degraded coarse fixes once we already have a usable anchor.
        if (accM > 80.0) return null
        if (!highAccuracy && anchorHighAcc && accM > 35.0) return null

        val dt = tS - cur.tS
        if (dt <= 0.0) return null
        if (cur.accM <= 35.0 && accM > 25.0 && (dt < 120.0 || accM > 50.0)) return null
        val d = MapAgg.distanceBearing(cur.lat, cur.lon, lat, lon).first
        val impliedSpd = d / dt

        // 0. Coarse-anchor snap: if our initial anchor was coarse (>12 m) and a crisp fix arrives inside its
        //    uncertainty circle at a realistic speed, snap onto the true position instead of staying offset.
        if (cur.accM > 12.0 && highAccuracy && accM <= 10.0 && accM <= cur.accM * 0.6 && d <= cur.accM && impliedSpd <= 8.0) {
            anchor = FixState(tS, lat, lon, accM)
            anchorHighAcc = true
            if (wifiBssids.size >= 3) anchorWifi = wifiBssids
            pending.clear()
            return Output(Location(lat, lon, accM), stationaryHeld = false)
        }

        // 1. Hardware ZUPT (phone physically motionless on table/nightstand) unless GNSS Doppler shows driving.
        if (deviceStill && (speedMps == null || speedMps < 2.0)) {
            if (d <= 12.0 && highAccuracy && accM < cur.accM) {
                anchor = FixState(tS, lat, lon, accM)
                anchorHighAcc = true
            }
            if (anchorWifi.size < 3 && wifiBssids.size >= 3 && (anchor?.accM ?: 99.0) <= 15.0) {
                anchorWifi = wifiBssids
            }
            pending.clear()
            estSpeedMps = 0.0
            stationary = true
            val a = anchor!!
            return Output(Location(a.lat, a.lon, a.accM), stationaryHeld = true)
        }

        // 2. Stationary Wi-Fi neighbourhood anchor: 3+ distinct strong APs staying steady at matching RSSI means
        //    the phone is physically still in the same building (not 50-150 m away in bushland).
        val wifiLocked = isWifiAnchored(wifiBssids, speedMps)
        if (wifiLocked) {
            if (d > 20.0) {
                pending.clear()
                estSpeedMps = 0.0
                stationary = true
                return Output(Location(cur.lat, cur.lon, cur.accM), stationaryHeld = true)
            }
            if (highAccuracy && d <= 12.0 && accM <= minOf(cur.accM + 2.0, 10.0)) {
                val alpha = if (accM < cur.accM * 0.8) 0.6 else 0.25
                val nextLat = cur.lat + alpha * (lat - cur.lat)
                val nextLon = cur.lon + alpha * (lon - cur.lon)
                val nextAcc = minOf(cur.accM, accM)
                anchor = FixState(tS, nextLat, nextLon, nextAcc)
                anchorHighAcc = true
            }
            pending.clear()
            estSpeedMps = 0.0
            stationary = true
            val a = anchor!!
            return Output(Location(a.lat, a.lon, a.accM), stationaryHeld = true)
        }

        // 3. Carrier Doppler vs. displacement contradiction (indoor multipath throws pseudorange while Doppler ~0).
        if (speedMps != null && speedMps < 0.8 && d > maxOf(18.0, accM * 1.5) && impliedSpd > 3.5) {
            pending.clear()
            return null
        }

        // 4. Degraded accuracy indoor drift while we already hold a tight stationary anchor.
        if (stationary && accM > 12.0 && cur.accM <= 10.0 && d > maxOf(15.0, accM)) {
            pending.clear()
            return null
        }

        // 4b. GNSS satellite quality multipath gate: indoors or under heavy canopy, chipsets often report
        //     optimistic accM (~8 m) while tracking < 5 used satellites or weak C/N0 (< 22 dB-Hz).
        if (poorSkyView && stationary && cur.accM <= 12.0 && (speedMps == null || speedMps < 1.8) && d > maxOf(14.0, accM)) {
            pending.clear()
            return null
        }

        // 5. Kinematic jump / cold-reacquisition guard.
        val suspicious = when {
            d > 45.0 && impliedSpd > 42.0 -> true                                          // >151 km/h teleport
            stationary && d > 18.0 && impliedSpd > 6.5 -> true                             // abrupt >23 km/h leap from standstill
            stationary && d > 25.0 && pending.isNotEmpty() -> true                         // bounce after an unconfirmed spike cannot bypass confirmation
            stationary && dt <= 30.0 && d > 40.0 -> true                                   // abrupt >40 m leap within 30 s from standstill
            stationary && dt > 12.0 && d > 25.0 && impliedSpd > 5.0 -> true                // post-gap bushland spike
            !stationary && dt <= 15.0 && d > 40.0 -> {
                val accel = abs(impliedSpd - estSpeedMps) / maxOf(dt, 1.0)
                accel > 6.5 && impliedSpd > 15.0
            }
            else -> false
        }

        if (suspicious) {
            val prev = pending.lastOrNull()
            if (prev != null) {
                val pdt = tS - prev.tS
                if (pdt in 0.2..15.0) {
                    val pd = MapAgg.distanceBearing(prev.lat, prev.lon, lat, lon).first
                    val pspd = pd / pdt
                    val prevAnchorD = MapAgg.distanceBearing(cur.lat, cur.lon, prev.lat, prev.lon).first
                    val movingAway = d >= prevAnchorD * 0.85
                    val headingOk = if (pending.size >= 2) {
                        val p0 = pending[pending.size - 2]
                        val cosLat = kotlin.math.cos(Math.toRadians(prev.lat))
                        val v1x = (prev.lon - p0.lon) * M_PER_DEG * cosLat
                        val v1y = (prev.lat - p0.lat) * M_PER_DEG
                        val v2x = (lon - prev.lon) * M_PER_DEG * cosLat
                        val v2y = (lat - prev.lat) * M_PER_DEG
                        val n1 = hypot(v1x, v1y); val n2 = hypot(v2x, v2y)
                        n1 <= 5.0 || n2 <= 5.0 || ((v1x * v2x + v1y * v2y) / (n1 * n2)) >= 0.25
                    } else true
                    val need = when {
                        stationary && poorSkyView -> 4
                        stationary -> 3
                        else -> 2
                    }
                    if (movingAway && headingOk && pspd <= 42.0 && (!stationary || pd <= maxOf(35.0, pspd * pdt + 10.0))) {
                        pending += FixState(tS, lat, lon, accM)
                        if (pending.size >= need) {
                            anchor = FixState(tS, lat, lon, accM)
                            anchorHighAcc = highAccuracy
                            anchorWifi = if (accM <= 15.0 && wifiBssids.size >= 3) wifiBssids else emptyMap()
                            estSpeedMps = minOf(pspd, 35.0)
                            stationary = estSpeedMps < 1.5
                            pending.clear()
                            return Output(Location(lat, lon, accM), stationaryHeld = false)
                        }
                        return null
                    }
                }
            }
            pending.clear()
            pending += FixState(tS, lat, lon, accM)
            return null
        }

        // Normal accepted fix.
        pending.clear()
        estSpeedMps = if (dt <= 15.0) {
            val inst = if (d >= maxOf(4.0, accM * 0.6)) impliedSpd else 0.0
            0.5 * estSpeedMps + 0.5 * minOf(inst, 40.0)
        } else 0.0
        stationary = estSpeedMps < 1.5 && d < maxOf(15.0, accM)
        anchor = FixState(tS, lat, lon, accM)
        anchorHighAcc = highAccuracy
        if (accM <= 15.0 && wifiBssids.size >= 3 && (anchorWifi.isEmpty() || !stationary || d > 15.0)) {
            anchorWifi = wifiBssids
        }
        return Output(Location(lat, lon, accM), stationaryHeld = false)
    }

    private fun isWifiAnchored(wifiBssids: Map<String, Int>, speedMps: Double?): Boolean {
        if (speedMps != null && speedMps >= 2.5) return false
        if (anchorWifi.size < 3 || wifiBssids.isEmpty()) return false
        var matched = 0
        var strongMatched = 0
        for ((bssid, aRssi) in anchorWifi) {
            val cur = wifiBssids[bssid] ?: continue
            if (abs(cur - aRssi) <= 14) matched++
            if (aRssi >= -74 && cur >= -78) strongMatched++
        }
        val overlap = matched.toDouble() / anchorWifi.size
        return (matched >= 3 && overlap >= 0.45) || (strongMatched >= 2 && overlap >= 0.50)
    }
}
