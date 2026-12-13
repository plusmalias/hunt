package com.hunt.core.map

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** What a map point is. */
enum class Layer { WIFI, BLE, CELL, AIRCRAFT }

/**
 * One thing seen on a walk, kept forever on the capture map. Wi-Fi / Bluetooth are placed where they were strongest;
 * a cell is placed at the signal-weighted centre of everywhere it was heard (an approximate tower position).
 */
data class MapItem(
    val layer: Layer, val id: String, val label: String, val kind: String, val vendor: String?, val detail: String,
    val bestRssi: Int, val lat: Double, val lon: Double, val firstT: Double, val lastT: Double, val n: Int,
    val wLat: Double = 0.0, val wLon: Double = 0.0, val wSum: Double = 0.0, val flag: String? = null,
    /** Bluetooth: the Devices-tab group when it was heard live ("" = older capture, worked out from kind + label). */
    val group: String = "",
    /** Bluetooth: maker and service ids from the advert ("c:004C s:FE9F"), so it can be re-identified later. */
    val adv: String = "",
    /** Coordinates the device itself broadcast (drone Remote ID). 0,0 = none: ordinary Bluetooth / Wi-Fi never send any. */
    val exactLat: Double = 0.0, val exactLon: Double = 0.0,
    /** Area the phone heard it from (usable GPS fixes only) and the weakest level heard there. */
    val minLat: Double = 0.0, val maxLat: Double = 0.0, val minLon: Double = 0.0, val maxLon: Double = 0.0,
    val weakRssi: Int = 0,
    /** The strongest GPS-tagged hearings (at most [MapAgg.MAX_READINGS]): what the position is worked out from. */
    val readings: List<Reading> = emptyList(),
) {
    /** Where this thing most likely is (see [Place]). */
    val place: Place by lazy(LazyThreadSafetyMode.PUBLICATION) { MapAgg.placeOf(this) }

    /** The app-wide strict category of this capture. */
    val category: com.hunt.core.detect.Category by lazy(LazyThreadSafetyMode.PUBLICATION) {
        when (layer) {
            Layer.BLE -> {
                val resolved = if (com.hunt.core.detect.Category.isGroup(group)) {
                    val existingCat = com.hunt.core.detect.Category.ofGroup(group)
                    when {
                        !existingCat.threat && label.contains("no payload", ignoreCase = true) -> "Unnamed"
                        // Re-bucket historical captures from older broad categories into specific categories or Unnamed when label matches.
                        group in REFINABLE_GROUPS -> {
                            val refined = MapAgg.bleGroupFor(kind, label)
                            if (refined in NEW_SPECIFIC_GROUPS || refined == "Unnamed" ||
                                (group == "Other named devices" && refined != "Other named devices")) refined else group
                        }
                        else -> group
                    }
                } else MapAgg.bleGroupFor(kind, label)
                com.hunt.core.detect.Category.ofGroup(resolved)
            }
            Layer.WIFI -> MapAgg.wifiCategory(kind, label, detail)
            Layer.CELL -> if (flag != null) com.hunt.core.detect.Category.FAKE_CELLS else com.hunt.core.detect.Category.TOWERS
            Layer.AIRCRAFT -> if (kind == "aircraft_police") com.hunt.core.detect.Category.POLICE
                else if (kind == "aircraft_orbit" || kind == "aircraft_mil" || flag != null) com.hunt.core.detect.Category.AIRCRAFT_WATCH
                else com.hunt.core.detect.Category.AIRCRAFT
        }
    }

    /** Where to draw it: the estimated position of the device, not where the phone was. */
    val drawLat get() = place.lat
    val drawLon get() = place.lon
}

private val REFINABLE_GROUPS = setOf("Smart home", "Watches & fitness", "Other named devices", "Keyboards & controllers", "Unnamed")
private val NEW_SPECIFIC_GROUPS = setOf("Health & medical", "Locks & access", "Retail & POS", "Tools & trade", "Solar & energy")

/** One GPS-tagged hearing: where the phone was when it heard the device, how strongly, and how good the fix was. */
data class Reading(val lat: Double, val lon: Double, val rssi: Int, val accM: Double)

/** How a position was obtained. */
enum class PlaceKind {
    /** The device broadcast its own coordinates (drone Remote ID). */
    EXACT,
    /** Estimated from how its signal changed while the phone moved around it. */
    LIKELY,
    /** Only heard from about one area: it is near here, the direction is unknown. */
    NEAR,
}

/** How a position estimate was computed (for UI accuracy badges & guidance). */
enum class PlaceMethod(val badge: String) {
    EXACT_GPS("EXACT GPS"),
    TRILATERATED("TRILATERATED"),
    ALONG_WALK("ALONG WALK"),
    SINGLE_AREA("NEAR AREA"),
}

/** An estimated position with its uncertainty radius in metres, listening spread, method, fitted path-loss & walk guidance. */
data class Place(
    val lat: Double,
    val lon: Double,
    val radiusM: Double,
    val spreadM: Double,
    val kind: PlaceKind,
    val method: PlaceMethod = when (kind) {
        PlaceKind.EXACT -> PlaceMethod.EXACT_GPS
        PlaceKind.LIKELY -> PlaceMethod.ALONG_WALK
        PlaceKind.NEAR -> PlaceMethod.SINGLE_AREA
    },
    val fitErrorDb: Double = 0.0,
    val spotCount: Int = 0,
    val pathLossN: Double = 0.0,
    val guidance: String = "",
)

/** A logged engine event (an alert or note) with its position. */
data class MapEvent(
    val t: Double, val kind: String, val tier: String, val title: String, val freqMHz: Double, val strengthDb: Double,
    val lat: Double, val lon: Double, val detail: String, val mostLikely: String, val likelihood: String, val device: String,
)

object MapAgg {
    /** Cell weight from signal: 10^(dBm/20) relative to -140 dBm, so a cell heard 20 dB stronger counts 10x. */
    fun cellWeight(dbm: Int): Double = 10.0.pow((dbm.coerceIn(-140, -30) + 140) / 20.0)

    /** Merge one sighting into the stored item. Position moves only on good GPS fixes when signal beats the best so far. */
    fun merge(old: MapItem?, layer: Layer, id: String, label: String, kind: String, vendor: String?, detail: String,
              rssi: Int, lat: Double, lon: Double, t: Double, flag: String? = null, group: String = "", adv: String = "",
              goodFix: Boolean = true, exactLat: Double = 0.0, exactLon: Double = 0.0, accM: Double = 15.0): MapItem {
        // A poor GPS fix still records the sighting but must not pull the position estimate around.
        val validFix = goodFix && accM <= MAX_FIX_M
        val w = if (validFix && layer == Layer.CELL) cellWeight(rssi) else 0.0
        val cleanLbl = cleanLabel(label)
        val here = if (validFix) Reading(lat, lon, rssi, accM) else null
        if (old == null) return MapItem(layer, id, cleanLbl, kind, vendor, detail, rssi, lat, lon, t, t, 1,
            lat * w, lon * w, w, flag, group, adv, exactLat, exactLon,
            if (validFix) lat else 0.0, if (validFix) lat else 0.0, if (validFix) lon else 0.0, if (validFix) lon else 0.0, rssi, listOfNotNull(here))
        val hasBox = old.minLat != 0.0 || old.maxLat != 0.0 || old.minLon != 0.0 || old.maxLon != 0.0
        val hasGoodOld = old.readings.isNotEmpty() || hasBox
        // Only promote legacy (pre-readings) lat/lon when it actually had a valid position box; never promote an unusable first fix.
        val had = if (old.readings.isNotEmpty()) old.readings
            else if (hasBox && (old.lat != 0.0 || old.lon != 0.0)) listOf(Reading(old.lat, old.lon, old.bestRssi, 20.0))
            else emptyList()
        val bucket = if (layer == Layer.CELL) CELL_BUCKET_M else BUCKET_M
        val kept = if (here != null) mergeReadings(had, listOf(here), bucket) else had
        val movePos = validFix && (rssi > old.bestRssi || !hasGoodOld)
        val nextMinLat = if (validFix) (if (hasBox) minOf(old.minLat, lat) else lat) else old.minLat
        val nextMaxLat = if (validFix) (if (hasBox) maxOf(old.maxLat, lat) else lat) else old.maxLat
        val nextMinLon = if (validFix) (if (hasBox) minOf(old.minLon, lon) else lon) else old.minLon
        val nextMaxLon = if (validFix) (if (hasBox) maxOf(old.maxLon, lon) else lon) else old.maxLon
        // An identified label / kind beats a generic one learnt earlier (adverts differ); never downgrade.
        val keepKind = kind == "other" || kind == "ap"
        return old.copy(
            label = if (keepKind && old.kind != "other" && old.kind != "ap") old.label else cleanLbl,
            kind = if (keepKind && old.kind != "other" && old.kind != "ap") old.kind else kind,
            vendor = vendor ?: old.vendor,
            detail = detail.ifEmpty { old.detail },
            bestRssi = if (movePos) rssi else if (!hasGoodOld && rssi > old.bestRssi) rssi else old.bestRssi,
            lat = if (movePos) lat else old.lat, lon = if (movePos) lon else old.lon,
            firstT = minOf(old.firstT, t), lastT = maxOf(old.lastT, t), n = old.n + 1,
            wLat = old.wLat + lat * w, wLon = old.wLon + lon * w, wSum = old.wSum + w,
            minLat = nextMinLat, maxLat = nextMaxLat,
            minLon = nextMinLon, maxLon = nextMaxLon,
            weakRssi = if (!validFix && hasGoodOld) old.weakRssi
                else if (old.weakRssi == 0) minOf(old.bestRssi, rssi) else minOf(old.weakRssi, rssi),
            readings = kept,
            exactLat = if (exactLat != 0.0 || exactLon != 0.0) exactLat else old.exactLat,
            exactLon = if (exactLat != 0.0 || exactLon != 0.0) exactLon else old.exactLon,
            flag = old.flag ?: flag,
            // A specific group learnt from one advert is never lost to a later advert that says less.
            group = if (group.isEmpty() || (group == "Unnamed" && old.group.isNotEmpty())) old.group else group,
            adv = adv.ifEmpty { old.adv },
        )
    }

    /** Distance estimate from signal strength (n = 2.4, -59 dBm at 1 m unless calibrated [txPower1m] is known). */
    fun rssiRangeM(rssi: Int, txPower1m: Int? = null, pathLossN: Double = 2.4): Double {
        val p0 = (txPower1m?.coerceIn(-95, -25) ?: -59).toDouble()
        return 10.0.pow((p0 - rssi.coerceIn(-115, -20)) / (10.0 * pathLossN)).coerceIn(0.5, 100.0)
    }

    private val TX_TAG_REGEX = Regex("""(?:^|\s)tx:(-?\d{2,3})(?:\s|$)""")

    /** Extracts a calibrated 1 m BLE TX power (`tx:-72`) saved inside [MapItem.adv], if present and sane. */
    fun parseCalibratedTx1m(adv: String): Int? =
        TX_TAG_REGEX.find(adv)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -95..-25 }

    /** Spatially-bucketed hearings kept per device: 6 m cells prevent standing in one spot from crowding out flank angles. */
    const val MAX_READINGS = 32
    const val PEAK_BAND_DB = 8
    /** Spatial bucket size (metres) for deduplicating BLE / Wi-Fi readings at the same listening spot. */
    const val BUCKET_M = 6.0
    /** Spatial bucket size (metres) for wide-area cellular tower readings. */
    const val CELL_BUCKET_M = 100.0
    /** Hearings must span this far, and the level must really change, before a direction means anything. */
    const val MIN_SPREAD_M = 25.0
    const val MIN_VARIATION_DB = 6
    /** Minimum real RSSI variation across coherent local readings required before running 2D trilateration. */
    const val MIN_TRILAT_VARIATION_DB = 7
    /** Minimum perpendicular spread (std-dev in metres) required to trust 2D trilateration over 1D walk-by. */
    const val MIN_2D_SPAN_M = 8.0
    /** Minimum perpendicular spread (std-dev in metres) for macro cellular tower 2D trilateration. */
    const val MIN_CELL_2D_SPAN_M = 120.0
    /** Max physical radius (metres) for coherent local sightings of a stationary emitter (rejects GPS jumps / mobile cars). */
    const val MAX_BLE_CLUSTER_M = 180.0
    const val MAX_WIFI_CLUSTER_M = 250.0
    const val MAX_CELL_CLUSTER_M = 8000.0
    /** GPS fixes worse than this never count towards a position. */
    const val MAX_FIX_M = 65.0
    private const val M_PER_DEG = 111_320.0
    private val FIVE_GHZ_REGEX = Regex("""\b5\d{3}\s*MHz\b""", RegexOption.IGNORE_CASE)

    private fun maxClusterRangeM(layer: Layer): Double = when (layer) {
        Layer.CELL -> MAX_CELL_CLUSTER_M
        Layer.WIFI -> MAX_WIFI_CLUSTER_M
        else -> MAX_BLE_CLUSTER_M
    }

    /**
     * Filters [readings] down to the highest-support coherent local cluster within physical radio range of its anchor.
     * Drops unusable fixes (`accM > MAX_FIX_M`), zero coordinates, GPS teleports, and km-away sightings of mobile
     * devices so a moving car/Starlink/phone is never averaged halfway between two towns.
     */
    fun filterCoherentReadings(readings: List<Reading>, layer: Layer): List<Reading> {
        val valid = readings.filter { it.accM <= MAX_FIX_M }
        if (valid.size <= 1) return valid
        val maxR = maxClusterRangeM(layer)
        val top = valid.maxOf { it.rssi }
        val anchors = valid.filter { it.rssi >= top - PEAK_BAND_DB }.sortedByDescending { it.rssi }.take(12)
            .ifEmpty { listOf(valid.maxBy { it.rssi }) }

        var bestAnchor = anchors.first()
        var bestScore = -1.0
        for (a in anchors) {
            val kx = maxOf(1.0, M_PER_DEG * cos(Math.toRadians(a.lat)))
            var score = 0.0
            for (r in valid) {
                val d = hypot((r.lat - a.lat) * M_PER_DEG, (r.lon - a.lon) * kx)
                if (d <= maxR) {
                    score += 10.0.pow((r.rssi - top) / 15.0) / maxOf(4.0, r.accM)
                }
            }
            if (score > bestScore + 1e-9 || (abs(score - bestScore) <= 1e-9 && (a.rssi > bestAnchor.rssi || (a.rssi == bestAnchor.rssi && a.accM < bestAnchor.accM)))) {
                bestScore = score
                bestAnchor = a
            }
        }
        val kx = maxOf(1.0, M_PER_DEG * cos(Math.toRadians(bestAnchor.lat)))
        return valid.filter { r ->
            hypot((r.lat - bestAnchor.lat) * M_PER_DEG, (r.lon - bestAnchor.lon) * kx) <= maxR
        }.sortedByDescending { it.rssi }
    }

    /**
     * In-place data hygiene for historical [MapItem]s loaded from SQLite: prunes impossible far-away GPS glitch /
     * multi-town readings from [MapItem.readings] and recomputes clean bounding boxes without deleting any item.
     */
    fun pruneOutlierReadings(m: MapItem): MapItem {
        if (m.exactLat != 0.0 || m.exactLon != 0.0 || m.readings.isEmpty()) return m
        val clean = filterCoherentReadings(m.readings, m.layer)
        if (clean.isEmpty()) return m
        val anchor = clean.first()
        val maxR = maxClusterRangeM(m.layer)
        val rawFar = distanceBearing(anchor.lat, anchor.lon, m.lat, m.lon).first > maxR
        if (clean.size == m.readings.size && !rawFar) return m
        return m.copy(
            lat = if (rawFar) anchor.lat else m.lat,
            lon = if (rawFar) anchor.lon else m.lon,
            minLat = clean.minOf { it.lat },
            maxLat = clean.maxOf { it.lat },
            minLon = clean.minOf { it.lon },
            maxLon = clean.maxOf { it.lon },
            readings = clean,
        )
    }

    /**
     * Merge [existing] and [incoming] GPS-tagged hearings while preserving 2D spatial diversity and peak signal strength:
     * - Deduplicates into [bucketM] spatial cells.
     * - Preserves each spatial cell's peak RSSI instead of decaying it down into indoor multipath fades, while damping
     *   abrupt single-shot >10 dB spikes and preferring tighter GPS coordinates at comparable signal strength.
     * - Retains top 16 peak cells + 16 greedy farthest-point flank cells within physical radio range up to [MAX_READINGS].
     */
    fun mergeReadings(existing: List<Reading>, incoming: List<Reading>, bucketM: Double = BUCKET_M): List<Reading> {
        if (incoming.isEmpty() && existing.size <= MAX_READINGS) return existing
        val all = (existing + incoming).filter { it.accM <= MAX_FIX_M }
        if (all.isEmpty()) return emptyList()
        val refLat = all.first().lat
        val kx = maxOf(1.0, M_PER_DEG * cos(Math.toRadians(refLat)))
        val byCell = LinkedHashMap<Long, Reading>(all.size)
        for (r in all) {
            val gy = Math.round(r.lat * M_PER_DEG / bucketM)
            val gx = Math.round(r.lon * kx / bucketM)
            val cellKey = (gy shl 32) xor (gx and 0xFFFFFFFFL)
            val prev = byCell[cellKey]
            if (prev == null) {
                byCell[cellKey] = r
            } else {
                // Peak-preserving cell merge: indoor body-shadow fades never crush a cell's real peak RSSI.
                val diff = r.rssi - prev.rssi
                val mergedRssi = when {
                    diff > 10 -> Math.round(prev.rssi * 0.25 + r.rssi * 0.75).toInt()
                    diff > 0 -> r.rssi
                    else -> prev.rssi
                }
                val useNewPos = when {
                    diff >= 4 && r.accM <= prev.accM + 10.0 -> true
                    r.accM + 2.0 < prev.accM && diff >= -4 -> true
                    abs(r.accM - prev.accM) <= 2.0 && diff > 0 -> true
                    else -> false
                }
                byCell[cellKey] = Reading(
                    lat = if (useNewPos) r.lat else prev.lat,
                    lon = if (useNewPos) r.lon else prev.lon,
                    rssi = mergedRssi,
                    accM = if (useNewPos) r.accM else minOf(prev.accM, r.accM),
                )
            }
        }
        val cells = byCell.values.sortedByDescending { it.rssi }
        if (cells.size <= MAX_READINGS) return cells
        // Keep top 16 strongest-signal cells + 16 greedy farthest-point flank cells within physical radio range.
        val peak = cells.first()
        val maxFlankM = if (bucketM >= 50.0) MAX_CELL_CLUSTER_M else MAX_WIFI_CLUSTER_M
        val peakKeep = 16
        val picked = ArrayList<Reading>(MAX_READINGS).apply { addAll(cells.take(peakKeep)) }
        val pool = cells.drop(peakKeep).filter { c ->
            hypot((c.lat - peak.lat) * M_PER_DEG, (c.lon - peak.lon) * kx) <= maxFlankM
        }.toMutableList()
        while (picked.size < MAX_READINGS && pool.isNotEmpty()) {
            var bestIdx = 0
            var bestScore = -1.0
            for (i in pool.indices) {
                val cand = pool[i]
                var minDist = Double.POSITIVE_INFINITY
                for (p in picked) {
                    val d = hypot((cand.lat - p.lat) * M_PER_DEG, (cand.lon - p.lon) * kx)
                    if (d < minDist) minDist = d
                }
                val score = minDist / maxOf(5.0, cand.accM)
                if (score > bestScore) { bestScore = score; bestIdx = i }
            }
            picked += pool.removeAt(bestIdx)
        }
        return picked.sortedByDescending { it.rssi }
    }

    /** Axis label ("N or S", "NE or SW", "E or W", "NW or SE") for a 2D vector (east, north). */
    private fun axisCompassPair(east: Double, north: Double): String {
        var deg = Math.toDegrees(kotlin.math.atan2(east, north)) % 180.0
        if (deg < 0.0) deg += 180.0
        return when {
            deg < 22.5 || deg >= 157.5 -> "N or S"
            deg < 67.5 -> "NE or SW"
            deg < 112.5 -> "E or W"
            else -> "NW or SE"
        }
    }

    private data class TrilaterationResult(
        val xM: Double,
        val yM: Double,
        val rmsDb: Double,
        val fittedN: Double,
        val crMajorM: Double,
        val crMinorM: Double,
        val majorEast: Double,
        val majorNorth: Double,
        val mirrorAmbiguous: Boolean,
    )

    /**
     * Where a capture most likely is:
     *  - EXACT_GPS: device broadcast its own coordinates (drone Remote ID, 1090 MHz ADS-B).
     *  - TRILATERATED: 2D surround geometry -> 5-seed multi-start damped Levenberg-Marquardt + Huber IRLS
     *    jointly fitting unknown TX power P0 AND adaptive path-loss exponent n (Bayesian-regularized around a
     *    frequency-aware prior: 5 GHz Wi-Fi / 2.4 GHz Wi-Fi / BLE / Macro Cell), plus exact 2x2 Cramér-Rao
     *    uncertainty ellipse, mirror-side ambiguity detection, and compass walk guidance.
     *  - ALONG_WALK: 1D walk-by line -> closest-approach fit along the walk + perpendicular walk guidance.
     *  - SINGLE_AREA: stationary or sparse hearings -> inverse-variance peak centroid + honest uncertainty radius.
     */
    fun placeOf(m: MapItem): Place {
        if (m.exactLat != 0.0 || m.exactLon != 0.0) {
            return Place(m.exactLat, m.exactLon, 5.0, 0.0, PlaceKind.EXACT, PlaceMethod.EXACT_GPS, 0.0, 1)
        }
        val localReadings = filterCoherentReadings(m.readings, m.layer)
        val droppedFar = m.readings.size - localReadings.size
        val kx0 = maxOf(1.0, M_PER_DEG * cos(Math.toRadians(m.lat)))
        val spread = if (localReadings.size >= 2) 0.0
            else hypot((m.maxLat - m.minLat) * M_PER_DEG, (m.maxLon - m.minLon) * kx0)

        // Wide-area 2D trilateration for cellular towers (when driven/walked across 2+ intersecting roads)
        if (m.layer == Layer.CELL) {
            if (localReadings.size >= 5) {
                val top = localReadings.maxOf { it.rssi }
                val minR = localReadings.minOf { it.rssi }
                val rssiSpan = top - minR
                val peak = localReadings.first()
                val kx = maxOf(1.0, M_PER_DEG * cos(Math.toRadians(peak.lat)))
                val xs = DoubleArray(localReadings.size) { (localReadings[it].lon - peak.lon) * kx }
                val ys = DoubleArray(localReadings.size) { (localReadings[it].lat - peak.lat) * M_PER_DEG }
                val (minorSpanM, _, _, u2x, u2y) = spatialPca(xs, ys)
                val rSpread = maxPairDist(xs, ys, 0.0)
                if (minorSpanM >= MIN_CELL_2D_SPAN_M && rssiSpan >= 7) {
                    val cLat = if (m.wSum > 0.0) m.wLat / m.wSum else peak.lat
                    val cLon = if (m.wSum > 0.0) m.wLon / m.wSum else peak.lon
                    val maxCellDistM = rSpread.coerceIn(450.0, 1400.0)
                    val solved = solveTrilateration2D(
                        xs = xs, ys = ys,
                        rssis = IntArray(localReadings.size) { localReadings[it].rssi },
                        accs = DoubleArray(localReadings.size) { maxOf(15.0, localReadings[it].accM) },
                        seedX = (cLon - peak.lon) * kx,
                        seedY = (cLat - peak.lat) * M_PER_DEG,
                        u2x = u2x, u2y = u2y,
                        nPrior = 3.2, nMin = 2.0, nMax = 4.6,
                        p0Prior = -10.0, p0Min = -35.0, p0Max = 20.0, p0RegWeight = 0.004,
                        zM = 25.0,
                        probeOffsetM = (rSpread * 0.35).coerceIn(150.0, 500.0),
                        maxDistFromSeedM = maxCellDistM,
                        maxCrMajorM = 600.0,
                        isCell = true,
                    )
                    if (solved != null) {
                        val sLat = peak.lat + solved.yM / M_PER_DEG
                        val sLon = peak.lon + solved.xM / kx
                        val rad = maxOf(solved.crMajorM * 1.4, 80.0).coerceIn(80.0, maxOf(600.0, rSpread * 0.6))
                        val guide = if (solved.mirrorAmbiguous || solved.crMajorM > 220.0) {
                            "Drive ~${(rad.toInt().coerceIn(200, 600))} m ${axisCompassPair(solved.majorEast, solved.majorNorth)} to lock mast"
                        } else ""
                        return Place(
                            sLat, sLon, rad, rSpread, PlaceKind.LIKELY, PlaceMethod.TRILATERATED,
                            solved.rmsDb, localReadings.size, solved.fittedN, guide,
                        )
                    }
                }
            }
            if (m.wSum <= 0.0) return Place(m.lat, m.lon, 500.0, spread, PlaceKind.NEAR, PlaceMethod.SINGLE_AREA, 0.0, localReadings.size)
            val located = spread >= 300 || (localReadings.size >= 2 && run {
                val p0 = localReadings.first()
                val kx = maxOf(1.0, M_PER_DEG * cos(Math.toRadians(p0.lat)))
                maxPairDist(
                    DoubleArray(localReadings.size) { (localReadings[it].lon - p0.lon) * kx },
                    DoubleArray(localReadings.size) { (localReadings[it].lat - p0.lat) * M_PER_DEG },
                    0.0,
                ) >= 300.0
            })
            return Place(
                m.wLat / m.wSum, m.wLon / m.wSum, maxOf(300.0, spread / 2), spread,
                if (located) PlaceKind.LIKELY else PlaceKind.NEAR,
                if (located) PlaceMethod.ALONG_WALK else PlaceMethod.SINGLE_AREA,
                0.0, localReadings.size, 0.0,
                if (located) "Cross onto a side road to triangulate tower off-route" else "",
            )
        }

        val calTx1m = if (m.layer == Layer.BLE) parseCalibratedTx1m(m.adv) else null
        val range = rssiRangeM(m.bestRssi, calTx1m)
        if (localReadings.isEmpty()) return Place(m.lat, m.lon, maxOf(range, 15.0), 0.0, PlaceKind.NEAR, PlaceMethod.SINGLE_AREA, 0.0, 0)

        // Spatial peak-band centroid strictly over coherent local readings (prevents multi-town averaging of mobile devices)
        val top = localReadings.maxOf { it.rssi }
        val minRssi = localReadings.minOf { it.rssi }
        val rssiSpan = top - minRssi
        val band = localReadings.filter { it.rssi >= top - PEAK_BAND_DB }
        val cWeight = { r: Reading -> 10.0.pow((r.rssi - top) / 10.0) / maxOf(4.0, r.accM * r.accM) }
        val cSum = band.sumOf(cWeight)
        val cLat = band.sumOf { cWeight(it) * it.lat } / cSum
        val cLon = band.sumOf { cWeight(it) * it.lon } / cSum
        val kx = maxOf(1.0, M_PER_DEG * cos(Math.toRadians(cLat)))
        val scatter = sqrt(band.sumOf { r -> cWeight(r) * (((r.lat - cLat) * M_PER_DEG).pow(2) + ((r.lon - cLon) * kx).pow(2)) } / cSum)
        val gps = band.sumOf { cWeight(it) * it.accM } / cSum

        // Tangent-plane coordinates (metres relative to peak reading) for geometry & trilateration
        val peak = localReadings.first()
        val xs = DoubleArray(localReadings.size) { (localReadings[it].lon - peak.lon) * kx }
        val ys = DoubleArray(localReadings.size) { (localReadings[it].lat - peak.lat) * M_PER_DEG }
        val readingSpread = maxPairDist(xs, ys, 0.0)

        // 2x2 spatial covariance PCA -> minor perpendicular spread + perpendicular walk axis (u2x, u2y)
        val (minorSpanM, _, _, u2x, u2y) = spatialPca(xs, ys)

        // Try 6-seed multi-start adaptive-path-loss 2D trilateration when 2D geometry & RSSI gradient are real
        // and the emitter is stationary (not a mobile car/phone seen >250 m away across multiple far spots).
        if (droppedFar < 2 && localReadings.size >= 4 && minorSpanM >= MIN_2D_SPAN_M && rssiSpan >= MIN_TRILAT_VARIATION_DB) {
            // Frequency-aware RF attenuation prior: 5 GHz Wi-Fi attenuates steeper through walls than 2.4 GHz / BLE
            val nPrior = when {
                m.layer == Layer.WIFI && FIVE_GHZ_REGEX.containsMatchIn(m.detail) -> 3.1
                m.layer == Layer.WIFI -> 2.65
                else -> 2.5
            }
            // Physical distance cap anchored on peak signal strength (uses max(top, bestRssi) so old EMA-damped rows stay tight).
            val effPeakRssi = maxOf(top, m.bestRssi)
            val physMaxDistM = when {
                m.layer == Layer.WIFI -> 10.0.pow((-28.0 - effPeakRssi.coerceIn(-105, -28)) / 24.0).coerceIn(18.0, 65.0)
                calTx1m != null -> 10.0.pow(((calTx1m + 12.0) - effPeakRssi.coerceIn(-110, calTx1m + 12)) / 24.0).coerceIn(14.0, 52.0)
                else -> 10.0.pow((-44.0 - effPeakRssi.coerceIn(-105, -44)) / 24.0).coerceIn(14.0, 48.0)
            }
            val probeHi = maxOf(6.0, minOf(30.0, physMaxDistM * 0.65))
            val probeLo = minOf(10.0, probeHi)
            val p0Prior = when {
                m.layer == Layer.WIFI -> -40.0
                calTx1m != null -> calTx1m.toDouble()
                else -> -56.0
            }
            val p0Min = when {
                m.layer == Layer.WIFI -> -70.0
                calTx1m != null -> (calTx1m - 10).coerceAtLeast(-95).toDouble()
                else -> -80.0
            }
            val p0Max = when {
                m.layer == Layer.WIFI -> -22.0
                calTx1m != null -> (calTx1m + 10).coerceAtMost(-25).toDouble()
                else -> -38.0
            }
            val solved = solveTrilateration2D(
                xs = xs, ys = ys,
                rssis = IntArray(localReadings.size) { localReadings[it].rssi },
                accs = DoubleArray(localReadings.size) { localReadings[it].accM },
                seedX = (cLon - peak.lon) * kx,
                seedY = (cLat - peak.lat) * M_PER_DEG,
                u2x = u2x, u2y = u2y,
                nPrior = nPrior, nMin = 1.8, nMax = 4.5,
                p0Prior = p0Prior,
                p0Min = p0Min,
                p0Max = p0Max,
                p0RegWeight = if (calTx1m != null) 0.08 else 0.012,
                zM = 2.0,
                probeOffsetM = (readingSpread * 0.35).coerceIn(probeLo, probeHi),
                maxDistFromSeedM = physMaxDistM,
                maxCrMajorM = minOf(45.0, physMaxDistM * 0.90),
                isCell = false,
            )
            if (solved != null) {
                val sLat = peak.lat + solved.yM / M_PER_DEG
                val sLon = peak.lon + solved.xM / kx
                val avgAcc = localReadings.map { it.accM }.average()
                // Honest uncertainty: combines exact Cramér-Rao major sigma, mirror check & GPS floor
                val mirrorBoost = if (solved.mirrorAmbiguous) 1.55 else 1.0
                val radius = (solved.crMajorM * 1.15 * mirrorBoost + avgAcc * 0.35)
                    .coerceIn(3.5, maxOf(35.0, range * 0.78))
                val guide = when {
                    solved.mirrorAmbiguous -> "Mirror ambiguity — walk ~20 m ${axisCompassPair(solved.majorEast, solved.majorNorth)} to confirm which side"
                    solved.crMajorM > 14.0 -> "Walk ~${solved.crMajorM.toInt().coerceIn(15, 40)} m ${axisCompassPair(solved.majorEast, solved.majorNorth)} to tighten fix"
                    else -> ""
                }
                return Place(
                    sLat, sLon, radius, readingSpread, PlaceKind.LIKELY, PlaceMethod.TRILATERATED,
                    solved.rmsDb, localReadings.size, solved.fittedN, guide,
                )
            }
        }

        val located = droppedFar < 2 && m.n >= 3 && band.size >= 2 && readingSpread >= MIN_SPREAD_M && rssiSpan >= MIN_VARIATION_DB
        return if (located) {
            val perpAxis = axisCompassPair(u2x, u2y)
            Place(
                cLat, cLon, maxOf(scatter * 1.3 + gps * 0.5, range * 0.5), readingSpread,
                PlaceKind.LIKELY, PlaceMethod.ALONG_WALK, 0.0, localReadings.size, 0.0,
                "Walk ~20 m $perpAxis (side street) to triangulate off-path",
            )
        } else {
            Place(
                cLat, cLon, maxOf(range, gps), readingSpread, PlaceKind.NEAR, PlaceMethod.SINGLE_AREA,
                0.0, localReadings.size, 0.0,
                if (droppedFar >= 2) "Seen in multiple areas (likely mobile)" else "Walk around 2 sides (~25 m apart) to pinpoint",
            )
        }
    }

    private data class Pca2D(val minorSpanM: Double, val u1x: Double, val u1y: Double, val u2x: Double, val u2y: Double)

    private fun spatialPca(xs: DoubleArray, ys: DoubleArray): Pca2D {
        if (xs.isEmpty()) return Pca2D(0.0, 1.0, 0.0, 0.0, 1.0)
        val meanX = xs.average(); val meanY = ys.average()
        var cxx = 0.0; var cyy = 0.0; var cxy = 0.0
        for (i in xs.indices) {
            val dx = xs[i] - meanX; val dy = ys[i] - meanY
            cxx += dx * dx; cyy += dy * dy; cxy += dx * dy
        }
        val invN = 1.0 / xs.size
        cxx *= invN; cyy *= invN; cxy *= invN
        val trace = cxx + cyy
        val disc = sqrt(maxOf(0.0, (cxx - cyy) * (cxx - cyy) + 4.0 * cxy * cxy))
        val eigMajor = 0.5 * (trace + disc)
        val eigMinor = maxOf(0.0, 0.5 * (trace - disc))
        val vx: Double; val vy: Double
        if (abs(cxy) > 1e-9) {
            val len = hypot(eigMajor - cyy, cxy).coerceAtLeast(1e-9)
            vx = (eigMajor - cyy) / len; vy = cxy / len
        } else if (cxx >= cyy) {
            vx = 1.0; vy = 0.0
        } else {
            vx = 0.0; vy = 1.0
        }
        return Pca2D(sqrt(eigMinor), vx, vy, -vy, vx)
    }

    private fun maxPairDist(xs: DoubleArray, ys: DoubleArray, floorM: Double): Double {
        var maxD = floorM
        for (i in xs.indices) for (j in i + 1 until xs.size) {
            val d = hypot(xs[i] - xs[j], ys[i] - ys[j])
            if (d > maxD) maxD = d
        }
        return maxD
    }

    /**
     * 5-seed multi-start damped Levenberg-Marquardt + Huber IRLS solver with joint Bayesian-regularized
     * path-loss exponent (n) + unknown TX power (P0) elimination and exact 2x2 Cramér-Rao uncertainty:
     *   R_hat_i(x, y) = P0*(x, y) - 10 * n*(x, y) * log10(sqrt((x - x_i)^2 + (y - y_i)^2 + z^2))
     * Tests both sides of the walk line (defeating road mirror ambiguity) and adapts n to open LOS vs brick walls.
     */
    private fun solveTrilateration2D(
        xs: DoubleArray,
        ys: DoubleArray,
        rssis: IntArray,
        accs: DoubleArray,
        seedX: Double,
        seedY: Double,
        u2x: Double,
        u2y: Double,
        nPrior: Double,
        nMin: Double,
        nMax: Double,
        p0Prior: Double,
        p0Min: Double,
        p0Max: Double,
        p0RegWeight: Double,
        zM: Double,
        probeOffsetM: Double,
        maxDistFromSeedM: Double,
        maxCrMajorM: Double,
        isCell: Boolean,
    ): TrilaterationResult? {
        val m = xs.size
        val topRssi = rssis.maxOrNull() ?: return null
        val baseW = DoubleArray(m) { i ->
            10.0.pow((rssis[i] - topRssi) / 40.0) / maxOf(16.0, accs[i] * accs[i])
        }
        val baseWSum = baseW.sum().coerceAtLeast(1e-12)
        val z2 = zM * zM
        val cauchyDelta = 4.0
        val cauchyDelta2 = cauchyDelta * cauchyDelta
        // Ridge penalty on (n - nPrior)^2 in dB^2 units: anchors n with sparse/noisy data, adapts cleanly with >= 6 spots
        val alphaN = 26.0
        val tenOverLn10 = 10.0 / ln(10.0)

        /**
         * Redescending Cauchy / Lorentzian M-estimator loss evaluated with FIXED [baseW]:
         *   rho(r) = delta^2 * ln(1 + (r / delta)^2)
         * Quadratic near 0 (exact Gauss-Newton precision) while bounding the influence of +15..20 dB multipath spikes
         * so a single reflection can never drag a multi-start solver into far-field degeneracy.
         */
        fun robustMse(resArr: DoubleArray): Double {
            var s = 0.0
            for (i in 0 until m) {
                val r = resArr[i]
                s += baseW[i] * cauchyDelta2 * ln(1.0 + (r * r) / cauchyDelta2)
            }
            return s / baseWSum
        }

        // Evaluate regularized objective, solving optimal (P0*, n*) analytically within physical RF EIRP bounds
        val logs = DoubleArray(m)
        fun eval(x: Double, y: Double, w: DoubleArray, resOut: DoubleArray): Triple<Double, Double, Double> {
            var wSum = 0.0; var sumL = 0.0; var sumR = 0.0
            for (i in 0 until m) {
                val d = sqrt((x - xs[i]) * (x - xs[i]) + (y - ys[i]) * (y - ys[i]) + z2)
                val l = -10.0 * log10(d)
                logs[i] = l
                val wi = w[i]
                wSum += wi
                sumL += wi * l
                sumR += wi * rssis[i]
            }
            if (wSum <= 1e-12) return Triple(1e9, nPrior, 1e9)
            val meanL = sumL / wSum
            val meanR = sumR / wSum
            var covLR = 0.0; var varL = 0.0
            for (i in 0 until m) {
                val dl = logs[i] - meanL
                val dr = rssis[i] - meanR
                val wi = w[i]
                covLR += wi * dl * dr
                varL += wi * dl * dl
            }
            // Bayesian-regularized closed-form optimal path-loss exponent n* and physically clamped TX power P0*
            val reg = alphaN * wSum
            val nFit = ((covLR + reg * nPrior) / (varL + reg)).coerceIn(nMin, nMax)
            val p0 = (meanR - nFit * meanL).coerceIn(p0Min, p0Max)
            for (i in 0 until m) {
                resOut[i] = (p0 + nFit * logs[i]) - rssis[i]
            }
            val hMse = robustMse(resOut)
            val regPenalty = 0.4 * (nFit - nPrior) * (nFit - nPrior) + p0RegWeight * (p0 - p0Prior) * (p0 - p0Prior)
            return Triple(hMse + regPenalty, nFit, hMse)
        }

        // Compute spatial center & RSSI gradient seed (bounds anchored on strongest-signal seed so far-field runaway is impossible)
        val meanX = xs.average(); val meanY = ys.average(); val meanR = rssis.average()
        var gradX = 0.0; var gradY = 0.0
        for (i in 0 until m) {
            val dr = rssis[i] - meanR
            gradX += dr * (xs[i] - meanX)
            gradY += dr * (ys[i] - meanY)
        }
        val gradLen = hypot(gradX, gradY)
        fun clampToSeed(px: Double, py: Double): Pair<Double, Double> {
            val dx = px - seedX; val dy = py - seedY
            val d = hypot(dx, dy)
            return if (d > maxDistFromSeedM) {
                val s = maxDistFromSeedM / d
                (seedX + dx * s) to (seedY + dy * s)
            } else px to py
        }
        val seeds = ArrayList<Pair<Double, Double>>(6).apply {
            add(seedX to seedY)
            add(clampToSeed(meanX, meanY))
            add(clampToSeed(0.0, 0.0))
            add(clampToSeed(seedX + probeOffsetM * u2x, seedY + probeOffsetM * u2y))
            add(clampToSeed(seedX - probeOffsetM * u2x, seedY - probeOffsetM * u2y))
            if (gradLen > 1e-3) {
                add(clampToSeed(seedX + probeOffsetM * gradX / gradLen, seedY + probeOffsetM * gradY / gradLen))
            }
        }

        val res = DoubleArray(m)
        val tryRes = DoubleArray(m)
        val gx = DoubleArray(m)
        val gy = DoubleArray(m)
        val seedEval = eval(seedX, seedY, baseW, res)
        val seedObj = seedEval.first
        val seedHuberMse = seedEval.third

        data class Cand(val x: Double, val y: Double, val obj: Double, val huberRms: Double, val nFit: Double, val huberW: DoubleArray)
        val converged = ArrayList<Cand>(seeds.size)

        for ((sx0, sy0) in seeds) {
            var x = sx0; var y = sy0
            val w = baseW.copyOf()
            var (curObj, curN, _) = eval(x, y, w, res)
            var lambda = 1e-2

            for (iter in 0 until 20) {
                if (iter >= 2) {
                    for (i in 0 until m) {
                        val r = res[i]
                        w[i] = baseW[i] / (1.0 + (r * r) / cauchyDelta2)
                    }
                    val e = eval(x, y, w, res)
                    curObj = e.first; curN = e.second
                }
                var wSum = 0.0; var meanGx = 0.0; var meanGy = 0.0
                val kGrad = curN * tenOverLn10
                for (i in 0 until m) {
                    val dx = x - xs[i]; val dy = y - ys[i]
                    val d2 = dx * dx + dy * dy + z2
                    gx[i] = -kGrad * dx / d2
                    gy[i] = -kGrad * dy / d2
                    val wi = w[i]
                    wSum += wi
                    meanGx += wi * gx[i]
                    meanGy += wi * gy[i]
                }
                if (wSum <= 0.0) break
                meanGx /= wSum; meanGy /= wSum

                var h00 = 0.0; var h01 = 0.0; var h11 = 0.0
                var b0 = 0.0; var b1 = 0.0
                for (i in 0 until m) {
                    val jx = gx[i] - meanGx
                    val jy = gy[i] - meanGy
                    val wi = w[i]
                    h00 += wi * jx * jx
                    h01 += wi * jx * jy
                    h11 += wi * jy * jy
                    b0 -= wi * jx * res[i]
                    b1 -= wi * jy * res[i]
                }
                val a00 = h00 + lambda * (h00 + 1e-4)
                val a11 = h11 + lambda * (h11 + 1e-4)
                val det = a00 * a11 - h01 * h01
                if (abs(det) < 1e-18) { lambda *= 10.0; continue }
                var stepX = (a11 * b0 - h01 * b1) / det
                var stepY = (a00 * b1 - h01 * b0) / det
                val stepLen = hypot(stepX, stepY)
                val maxStep = maxOf(25.0, probeOffsetM)
                if (stepLen > maxStep) { val s = maxStep / stepLen; stepX *= s; stepY *= s }

                val (nx, ny) = clampToSeed(x + stepX, y + stepY)
                val (nextObj, nextN, _) = eval(nx, ny, w, tryRes)
                if (nextObj < curObj) {
                    x = nx; y = ny; curObj = nextObj; curN = nextN
                    System.arraycopy(tryRes, 0, res, 0, m)
                    lambda = maxOf(1e-5, lambda * 0.4)
                    if (stepLen < 0.08) break
                } else {
                    lambda = minOf(1e4, lambda * 4.0)
                }
            }
            val (finalObj, finalN, finalHMse) = eval(x, y, w, res)
            converged += Cand(x, y, finalObj, sqrt(finalHMse), finalN, w.copyOf())
        }

        val best = converged.minByOrNull { it.obj } ?: return null
        val seedRms = sqrt(seedHuberMse)
        val distFromSeed = hypot(best.x - seedX, best.y - seedY)
        // Reject far-field runaway: hitting the distance clamp, failing to beat the regularized seed, or leaping far without clear fit gain.
        if (distFromSeed >= maxDistFromSeedM - 1.0) return null
        if (best.huberRms > 9.5 || best.obj > seedObj + 0.25 || best.huberRms > seedRms + 0.5) return null
        if (!isCell && distFromSeed > 22.0 && best.huberRms > seedRms - 0.5) return null

        // Check if a distinct opposite/mirror local minimum fits nearly as well (within 0.65 dB)
        val mirrorDistThresh = maxOf(12.0, probeOffsetM * 0.7)
        val mirrorAmbiguous = converged.any { c ->
            hypot(c.x - best.x, c.y - best.y) > mirrorDistThresh &&
                c.huberRms <= best.huberRms + 0.65
        }

        // Exact 2x2 Fisher Information / Cramér-Rao covariance matrix at the converged solution
        val wNorm = best.huberW
        val wMean = wNorm.average().coerceAtLeast(1e-12)
        val kGrad = best.nFit * tenOverLn10
        var sumW = 0.0; var mGx = 0.0; var mGy = 0.0
        for (i in 0 until m) {
            val dx = best.x - xs[i]; val dy = best.y - ys[i]
            val d2 = dx * dx + dy * dy + z2
            gx[i] = -kGrad * dx / d2
            gy[i] = -kGrad * dy / d2
            val wi = wNorm[i] / wMean
            sumW += wi; mGx += wi * gx[i]; mGy += wi * gy[i]
        }
        mGx /= sumW.coerceAtLeast(1e-9); mGy /= sumW.coerceAtLeast(1e-9)
        var f00 = 0.0; var f01 = 0.0; var f11 = 0.0
        for (i in 0 until m) {
            val jx = gx[i] - mGx; val jy = gy[i] - mGy
            val wi = wNorm[i] / wMean
            f00 += wi * jx * jx; f01 += wi * jx * jy; f11 += wi * jy * jy
        }
        // Effective RSSI noise variance floored at 2.5 dB^2 (realistic RF jitter) so 4-point fits never claim ±0.2 m
        val sigma2 = maxOf(6.25, best.huberRms * best.huberRms)
        val regF = 1e-4
        val ff00 = f00 + regF; val ff11 = f11 + regF
        val detF = (ff00 * ff11 - f01 * f01).coerceAtLeast(1e-9)
        // C = sigma2 * F^-1
        val c00 = sigma2 * ff11 / detF
        val c01 = -sigma2 * f01 / detF
        val c11 = sigma2 * ff00 / detF
        val trC = c00 + c11
        val discC = sqrt(maxOf(0.0, (c00 - c11) * (c00 - c11) + 4.0 * c01 * c01))
        val eigMax = maxOf(1.0, 0.5 * (trC + discC))
        val eigMin = maxOf(1.0, 0.5 * (trC - discC))
        val crMajorM = sqrt(eigMax)
        // Reject poorly conditioned fits whose Cramér-Rao uncertainty says geometry does not actually constrain the target.
        if (crMajorM > maxCrMajorM) return null
        // Principal eigenvector of C = exact compass direction of largest remaining position uncertainty
        val majE: Double; val majN: Double
        if (abs(c01) > 1e-9) {
            val len = hypot(eigMax - c11, c01).coerceAtLeast(1e-9)
            majE = (eigMax - c11) / len; majN = c01 / len
        } else if (c00 >= c11) {
            majE = 1.0; majN = 0.0
        } else {
            majE = 0.0; majN = 1.0
        }

        return TrilaterationResult(
            xM = best.x, yM = best.y,
            rmsDb = best.huberRms,
            fittedN = best.nFit,
            crMajorM = crMajorM,
            crMinorM = sqrt(eigMin),
            majorEast = majE,
            majorNorth = majN,
            mirrorAmbiguous = mirrorAmbiguous,
        )
    }

    /** Marks a position too old to trust: the sighting is kept, but it never moves the position estimate. */
    const val UNUSABLE_ACC_M = 9999.0
    /** A standing phone gets no new GPS fixes, so its last fix stays good for this long. */
    const val STILL_S = 300.0

    /**
     * Where the phone was at time [t] (fixes sorted by time). A device is often heard seconds before the app gets to it:
     * stamping it with the phone's current position would misplace it by the distance walked or driven since. Between
     * two close fixes the position is interpolated. Location updates only arrive after movement, so after the last fix
     * (or in a long gap) the phone is taken to still be where that fix was. Past [STILL_S] the sighting is still
     * captured but marked [UNUSABLE_ACC_M]. Null only when there is no fix at all.
     */
    fun positionAt(track: List<Fix>, t: Double, stillS: Double = STILL_S): Fix? {
        if (track.isEmpty()) return null
        var lo = 0; var hi = track.size
        while (lo < hi) { val m = (lo + hi) / 2; if (track[m].t < t) lo = m + 1 else hi = m }
        fun held(f: Fix) = if (abs(t - f.t) <= stillS) f else f.copy(accM = UNUSABLE_ACC_M)
        if (lo == 0) return track[0].let { if (it.t - t <= 8.0) it else it.copy(accM = UNUSABLE_ACC_M) }
        if (lo == track.size) return held(track.last())
        val a = track[lo - 1]; val b = track[lo]
        // A long gap: if the phone stood still (endpoints close), hold the nearer fix; if it moved >50 m across the gap
        // and the sighting is >8 s away from both endpoints, keep the sighting but mark it unusable so it can't misplace pins.
        if (b.t - a.t > 16.0) {
            val nearer = if (t - a.t <= b.t - t) a else b
            val gapDistM = distanceBearing(a.lat, a.lon, b.lat, b.lon).first
            if (gapDistM > 50.0 && minOf(t - a.t, b.t - t) > 8.0) return nearer.copy(accM = UNUSABLE_ACC_M)
            return held(nearer)
        }
        val k = if (b.t > a.t) (t - a.t) / (b.t - a.t) else 0.0
        return Fix(t, a.lat + k * (b.lat - a.lat), a.lon + k * (b.lon - a.lon), maxOf(a.accM, b.accM))
    }

    private val GENERIC_ROTATING_LABELS = setOf(
        "google / android device",
        "apple iphone / ipad / mac",
        "apple device",
        "samsung galaxy device",
        "microsoft windows desktop",
        "microsoft windows laptop",
        "ble device (no payload)",
        "unknown bluetooth device",
        "unnamed device",
    )

    /** True for non-threat rotating-MAC BLE clutter (generic OS/phone/desktop/unnamed beacons that mint a new MAC every ~15 min). */
    fun isGenericRotatingBle(m: MapItem): Boolean {
        if (m.layer != Layer.BLE || m.category.threat) return false
        val l = m.label.lowercase().trim()
        // Generic OS/unnamed beacons use BLE NRPAs (00xxxxxx), RPAs (01xxxxxx), or static randoms (11xxxxxx) — NOT IEEE-802 LAA bit 0x02.
        if (m.category == com.hunt.core.detect.Category.UNNAMED || l in GENERIC_ROTATING_LABELS) return true
        return l.endsWith(" device") && !com.hunt.core.ident.Vendors.maybePublic(m.id)
    }

    /**
     * Collapses rotating-MAC generic everyday BLE clutter (e.g. hundreds of "Google / Android device" or "Apple iPhone"
     * RPAs around one street/house) into one Earth-locked summary pin per `(category, label, cellM)` area.
     * Threats, Wi-Fi, cells, aircraft, public-MAC BLE, and specifically-named BLE devices always stay 1:1 untouched.
     */
    fun collapseMapClutter(items: List<MapItem>, cellM: Double = 75.0): List<MapItem> {
        if (items.size <= 1) return items
        val out = ArrayList<MapItem>(items.size)
        val grouped = LinkedHashMap<String, MutableList<MapItem>>()
        for (m in items) {
            if (!isGenericRotatingBle(m)) {
                out += m
                continue
            }
            val lat = m.drawLat; val lon = m.drawLon
            val kx = maxOf(1.0, M_PER_DEG * cos(Math.toRadians(lat)))
            val gy = kotlin.math.floor(lat * M_PER_DEG / cellM).toLong()
            val gx = kotlin.math.floor(lon * kx / cellM).toLong()
            val k = "${m.category.name}|${m.label.lowercase()}|$gy|$gx"
            grouped.getOrPut(k) { ArrayList(4) }.add(m)
        }
        for (g in grouped.values) {
            if (g.size == 1) {
                out += g[0]
            } else {
                val rep = g.maxWith(compareBy<MapItem> { it.bestRssi }.thenBy { it.n }.thenBy { it.lastT })
                val note = "${g.size} rotating BLE addresses grouped here"
                out += rep.copy(
                    n = g.sumOf { it.n },
                    firstT = g.minOf { it.firstT },
                    lastT = g.maxOf { it.lastT },
                    detail = if (rep.detail.isNotEmpty()) "$note\n${rep.detail}" else note,
                )
            }
        }
        return out
    }

    /**
     * BLE captures not worth a pin on a clean map: a device that advertised no identifying payload
     * ("no payload" / "Unknown Bluetooth device"), or an edge-of-range one-off (heard once below −95 dBm).
     * Threats and trackers are NEVER noise — they always stay. Data is untouched; this only hides from the view.
     */
    fun isHideableNoise(m: MapItem): Boolean {
        if (m.layer != Layer.BLE) return false
        if (m.category.threat) return false
        val lbl = m.label.lowercase()
        val emptyUnknown = "no payload" in lbl || "unknown bluetooth" in lbl
        val weakOneOff = m.n <= 1 && m.bestRssi < -95
        return emptyUnknown || weakOneOff
    }

    /** One row of the saved-items list: a device, or every address of one anonymous kind of device. */
    data class DbRow(
        val rep: MapItem,
        val addresses: Int,
        val firstT: Double,
        val lastT: Double,
        val sightings: Int,
        val keys: List<String> = listOf(key(rep.layer, rep.id)),
    )

    /** Whether a map item is drawn on the map given category toggles plus per-device show/hide overrides. */
    fun isItemVisible(
        itemKey: String,
        cat: com.hunt.core.detect.Category,
        hiddenCats: Set<String>,
        hiddenItems: Set<String>,
        shownItems: Set<String>,
    ): Boolean = when {
        itemKey in shownItems -> true
        itemKey in hiddenItems -> false
        else -> cat.name !in hiddenCats
    }

    enum class DbSort { NEWEST, STRONGEST, MOST_SEEN }

    /** Search over name, address, maker and details. */
    fun matches(m: MapItem, q: String): Boolean = q.isEmpty() || m.label.contains(q, true) || m.id.contains(q, true) ||
        m.vendor?.contains(q, true) == true || m.detail.contains(q, true) || m.category.title.contains(q, true)

    /**
     * Saved captures as rows. Phones change their Bluetooth address every few minutes, so everyday Bluetooth devices
     * with the same name become one row with an address count. Threats, Wi-Fi and cells always keep their own row.
     */
    fun dbRows(items: List<MapItem>, sort: DbSort): List<DbRow> {
        val rows = items.groupBy { m ->
            if (m.layer == Layer.BLE && !m.category.threat) "n|${m.category.name}|${m.label}" else key(m.layer, m.id)
        }.values.map { g ->
            DbRow(
                rep = g.maxBy { it.bestRssi },
                addresses = g.size,
                firstT = g.minOf { it.firstT },
                lastT = g.maxOf { it.lastT },
                sightings = g.sumOf { it.n },
                keys = g.map { key(it.layer, it.id) },
            )
        }
        return when (sort) {
            DbSort.NEWEST -> rows.sortedByDescending { it.lastT }
            DbSort.STRONGEST -> rows.sortedByDescending { it.rep.bestRssi }
            DbSort.MOST_SEEN -> rows.sortedByDescending { it.sightings }
        }
    }

    /** Names can arrive with control characters (one real capture was just a NUL byte). */
    fun cleanLabel(label: String): String = label.filter { it >= ' ' }.trim().ifEmpty { "Unnamed device" }

    private val hackWords = Regex("flipper|pineapple|deauth|marauder|hak5|bash ?bunny|o\\.?mg cable|proxmark|hackrf|portapack|pwnagotchi|chameleon|ghostesp|\\bbruce\\b|cardputer|ubertooth|wardriver")
    private val fleetWords = Regex("vehicle gps|fleet tracker|fleet dashcam|\\bobd\\b|obd-ii|telematics|cargo tracker|rtls|teltonika|samsara|geotab|queclink|ruptela|digital matter|keeptruckin|concox|jimi iot|gpsi group|sfera telematics")
    private val tagWords = Regex("tile|airtag|smarttag|smart tag|chipolo|pebblebee|tracker|find my|\\btag\\b")

    /** Attack and pentest gear, recognised by name whatever else its advert says. */
    fun isHackingTool(label: String): Boolean = hackWords.containsMatchIn(label.lowercase())

    /** "notice" means any noteworthy device: only real personal item tags count as trackers (not fleet/vehicle/OBD/RTLS). */
    fun isItemTag(label: String): Boolean {
        val l = label.lowercase()
        if (fleetWords.containsMatchIn(l)) return false
        return tagWords.containsMatchIn(l)
    }

    private val audioWords = Regex("airpods|beats|buds|headphone|headset|earphone|earbud|speaker|soundbar|\\bjbl\\b|\\bbose\\b|sennheiser|marshall|\\brode\\b|røde|shokz|sonos|soundcore|jabra|skullcandy|shure|yamaha|devialet|klipsch|denon|bowers|anker|auracast|le audio|jlab|polk|dynaudio|\\bkef\\b|plantronics|yoto")
    private val wearWords = Regex("watch|fitbit|garmin|whoop|oura|\\bband\\b|fitness|suunto|amazfit|polar|coros|wahoo|zwift|tacx|casio|citizen|tag heuer|seiko|ringconn|ultrahuman|spacetalk|catapult|shearwater|4iiii")
    private val medicalWords = Regex("resmed|cpap|cochlear|hearing aid|phonak|oticon|resound|signia|starkey|widex|dexcom|libre|glucose|cgm|insulin|omnipod|medtronic|tandem|omron|oximeter|blood pressure|thermometer|medical|beurer|withings|medela|oral-b|sonicare|permobil|wheelchair|prosthetic|tunstall|somnomed|simavita|med-el|onetouch|novopen|stethoscope")
    private val lockWords = Regex("smart lock|padlock|access control|assa abloy|lockwood|schlage|yale|august|salto|gallagher|inner range|dormakaba|paxton|nuki|tedee|igloohome|myq|merlin|garage|deadbolt|centurion|b&d|aliro|\\block\\b|gunnebo|chubbsafe|vaultek|lifepod|securam|prologic|safelogic|lockdown|hornady|safeelert|sentrysafe|ttlock|sentrilock|supra|keysafe|keycafe|southco|abus|danalock|safe lock|gun safe|smart safe|vault lock|lockbox")
    private val retailWords = Regex("square reader|square / block|verifone|ingenico|tyro|zeller|eftpos|card reader|pos terminal|shelf label|vusion|solum|pricer|hanshow|zebra|datalogic|star micronics|bixolon|receipt printer|barcode|smartpay|commbank|westpac|invue|bbpos|stripe|sumup|zettle|paypal|adyen|nayax|tomra|vending|sensormatic|checkpoint|nedap|impinj|skidata|inugo|parking gate|clover|self-checkout|coca-cola|parcel locker")
    private val toolWords = Regex("milwaukee|dewalt|makita|hilti|metabo|festool|ryobi|ozito|hikoki|stihl|husqvarna|kärcher|karcher|fluke|testo|disto|snap-on|minelab|power tool|soldering|industrial tool|measurement device|reekon|shaper|wurth|würth")
    private val agWords = Regex("john deere|starfire|jdlink|case ih|new holland|\\bcnh\\b|\\bagco\\b|fendt|massey ferguson|claas|kubota|trimble|topcon|leica geosystems|ag leader|precision planting|teejet|swarmfarm|datamars|tru-test|allflex|ceres tag|moovement|halter|farmbot|observant|rubicon water|netafim|valley irr|zimmatic|lindsay irr|reinke|nelson irr|livestock|tractor|harvester|cane |irrigation|electric fence|gallagher.*(fence|weigh|scale|livestock)|agri|farming|agronom")
    private val marineWords = Regex("marine|raymarine|simrad|lowrance|navico|furuno|humminbird|minn kota|johnson outdoors|power-pole|powerpole|fusion marine|mercury marine|vesselview|yamaha marine|volvo penta|yanmar|seakeeper|zipwake|lewmar|sleipner|mastervolt|czone|bep marine|maretron|actisense|digital yacht|vesper marine|em-trak|ocean signal|epirb|trolling motor|chartplotter|fishfinder|outboard|ais transponder|gme |standard horizon|koden|jrc |kvh |intellian|torqeedo|epropulsion|lumishore|shadow-caster")
    private val envWords = Regex("campbell sci|xylem|ott hydromet|vaisala|davis instr|weatherlink|vantage pro|onset|hobo |in-situ|solinst|environdata|greenspan|sentek|aquacheck|wildeye|goanna ag|ecowitt|ambient weather|weatherflow|tempest|netatmo|acurite|airthings|aranet|blue maestro|ruuvi|flood gauge|river gauge|water level|weather station|hydrolog|rain gauge|soil moisture|anemometer")
    private val infraWords = Regex("caterpillar|\\bcat\\b.*(machine|plant|telematics)|komatsu|hitachi industrial|liebherr|sandvik|epiroc|hexagon|modular mining|wabtec|alstom|siemens mobility|daktronics|ver-mac|wanco|bartco|aldridge|econolite|swarco|yunex|braums|addinsight|bliptrack|wavetronix|iteris|ergon|energex|variable message|roadside vms|traffic controller|rail crossing|heavy plant|quarry|excavator|haul truck")
    private val energyWords = Regex("redarc|bmpro|setec|victron|renogy|ecoflow|bluetti|jackery|powerpal|clipsal|schneider|fronius|enphase|sungrow|goodwe|solaredge|sma solar|sigenergy|myenergi|zappi|projecta|kickass|century|ev charger|wallbox|easee|ohme|ctek|enerdrive|lithium|bms|inverter|smart meter|solar|growatt|solis|foxess|alphaess|powerwall|evnex|kempower|tritium|evbox|zaptec|smartshunt|smartsolar|mppt")
    private val phoneWords = Regex("iphone|ipad|android|galaxy|pixel|nokia|oneplus|xiaomi|redmi|oppo|vivo|nothing phone|motorola|\\bphone\\b|tablet")
    private val computerWords = Regex("macbook|imac|\\bmac\\b|windows|laptop|desktop|thinkpad|chromebook|surface|\\bpc\\b|printer|nas\\b|western digital|ugreen|konica|kyocera")
    private val tvWords = Regex("\\btv\\b|bravia|roku|chromecast|fire ?stick|\\bshield\\b|foxtel|fetch tv|hubbl|telstra tv|apple tv|webos|hisense|projector|brightsign|signage")
    private val homeWords = Regex("\\bhue\\b|\\bnest\\b|\\becho\\b|alexa|govee|tuya|switchbot|\\bring\\b|thermostat|\\bbulb\\b|\\bplug\\b|sensor|vacuum|printer|breville|daikin|dyson|advantage air|airtouch|miele|electrolux|weber|meater|rinnai|rheem|aqara|shelly|matter|cookware|holman|rachio|homekit|bluetooth mesh|elevator|safeline|belimo|danfoss|grundfos|helvar|silvair|plejd|geberit|air aroma|actronair|astralpool|pentair|rain bird|b-hyve|bambu|prusa")
    private val carWords = Regex("\\bcar\\b|carplay|tesla|toyota|mazda|hyundai|\\bford\\b|\\bobd|isuzu|nissan|holden|\\bbyd\\b|haval|rivian|porsche|bmw|audi|volkswagen|subaru|mercedes|volvo|tpms|scooter|e-bike|knog|dometic|elecbrakes|arb zero|peugeot|renault|skoda|ferrari|triumph|trek|canyon|cowboy|brompton")
    private val inputWords = Regex("keyboard|mouse|controller|gamepad|xbox|dualsense|logitech|keychron|razer|corsair|8bitdo|fido2|u2f|security key|trezor")

    /** Strict device group for a capture saved before groups were this specific: from its kind, then its label. */
    fun bleGroupFor(kind: String, label: String): String {
        val l = label.lowercase()
        if (isHackingTool(l)) return "Hacking tools"
        return when (if (kind == "notice" && !isItemTag(l)) "other" else kind) {
            "tracker", "notice" -> "Trackers"
            "police", "gunshot" -> "Police gear"
            "fire_rescue", "fire_ble" -> "Fire & rescue"
            "ambulance", "ambulance_ble" -> "Ambulance & EMS"
            "military", "military_ble" -> "Military & defence"
            "surveillance_hub" -> "Surveillance & stations"
            "public_safety", "emergency_vehicle" -> "Emergency services"
            "remote_id", "drone_ble", "drone" -> "Drones"
            "camera_glasses" -> "Camera glasses"
            "camera" -> "Cameras"
            "alpr" -> "Licence-plate cameras"
            "fleet" -> "Fleet & GPS trackers"
            "hacking", "attack", "hacking_tool", "skimmer" -> "Hacking tools"
            else -> when {
                agWords.containsMatchIn(l) -> "Agriculture & rural"
                marineWords.containsMatchIn(l) -> "Marine & boating"
                envWords.containsMatchIn(l) -> "Weather & flood"
                infraWords.containsMatchIn(l) -> "Roads & industrial"
                fleetWords.containsMatchIn(l) -> "Fleet & GPS trackers"
                medicalWords.containsMatchIn(l) -> "Health & medical"
                lockWords.containsMatchIn(l) -> "Locks & access"
                retailWords.containsMatchIn(l) -> "Retail & POS"
                toolWords.containsMatchIn(l) -> "Tools & trade"
                energyWords.containsMatchIn(l) -> "Solar & energy"
                audioWords.containsMatchIn(l) -> "Headphones & speakers"
                wearWords.containsMatchIn(l) -> "Watches & fitness"
                phoneWords.containsMatchIn(l) -> "Phones & tablets"
                computerWords.containsMatchIn(l) -> "Computers"
                tvWords.containsMatchIn(l) -> "TVs & streaming"
                inputWords.containsMatchIn(l) -> "Keyboards & controllers"
                carWords.containsMatchIn(l) -> "Vehicles"
                homeWords.containsMatchIn(l) -> "Smart home"
                "beacon" in l || "eddystone" in l -> "Beacons"
                kind == "apple" -> "Phones & tablets"
                l.isEmpty() || l.startsWith("unknown") || l.startsWith("unnamed") || "no payload" in l || l.endsWith(" device") -> "Unnamed"
                else -> "Other named devices"
            }
        }
    }

    /** Strict category of a Wi-Fi capture. */
    fun wifiCategory(kind: String, label: String = "", detail: String = ""): com.hunt.core.detect.Category {
        val d = detail.lowercase()
        val both = "$label $detail".lowercase()
        return when {
            kind == "camera" -> com.hunt.core.detect.Category.CAMERAS
            kind == "camera_glasses" -> com.hunt.core.detect.Category.GLASSES
            kind == "alpr" -> com.hunt.core.detect.Category.PLATE_READERS
            kind == "surveillance_hub" -> com.hunt.core.detect.Category.SURVEILLANCE_HUB
            kind in setOf("drone", "drone_wifi", "drone_ble", "remote_id") -> com.hunt.core.detect.Category.DRONES
            kind in setOf("police", "gunshot") -> com.hunt.core.detect.Category.POLICE
            kind in setOf("fire_rescue", "fire_ble") -> com.hunt.core.detect.Category.FIRE_RESCUE
            kind in setOf("ambulance", "ambulance_ble") -> com.hunt.core.detect.Category.AMBULANCE
            kind in setOf("military", "military_ble") -> com.hunt.core.detect.Category.MILITARY
            kind in setOf("public_safety", "emergency_vehicle") -> com.hunt.core.detect.Category.EMERGENCY
            kind == "fleet" -> com.hunt.core.detect.Category.FLEET
            kind in setOf("hacking", "attack") || isHackingTool(label) -> com.hunt.core.detect.Category.HACKING
            d.contains("hotspot") -> com.hunt.core.detect.Category.HOTSPOTS
            label.startsWith("(hidden") -> com.hunt.core.detect.Category.HIDDEN_NETS
            d.isNotEmpty() && agWords.containsMatchIn(both) -> com.hunt.core.detect.Category.AGRICULTURE
            d.isNotEmpty() && marineWords.containsMatchIn(both) -> com.hunt.core.detect.Category.MARINE
            d.isNotEmpty() && envWords.containsMatchIn(both) -> com.hunt.core.detect.Category.ENVIRONMENT
            d.isNotEmpty() && infraWords.containsMatchIn(both) -> com.hunt.core.detect.Category.INFRASTRUCTURE
            d.isNotEmpty() && lockWords.containsMatchIn(both) -> com.hunt.core.detect.Category.LOCKS
            d.isNotEmpty() && retailWords.containsMatchIn(both) -> com.hunt.core.detect.Category.RETAIL
            d.isNotEmpty() && energyWords.containsMatchIn(both) -> com.hunt.core.detect.Category.ENERGY
            d.isNotEmpty() && carWords.containsMatchIn(both) -> com.hunt.core.detect.Category.VEHICLES
            d.isNotEmpty() && tvWords.containsMatchIn(both) -> com.hunt.core.detect.Category.TV
            d.isNotEmpty() && medicalWords.containsMatchIn(both) -> com.hunt.core.detect.Category.MEDICAL
            d.isNotEmpty() && toolWords.containsMatchIn(both) -> com.hunt.core.detect.Category.TOOLS
            d.isNotEmpty() && (d.contains("smart home") || d.contains("wi-fi direct") || homeWords.containsMatchIn(d)) ->
                com.hunt.core.detect.Category.SMART_HOME
            else -> com.hunt.core.detect.Category.ROUTERS
        }
    }

    /** True when a cell id is a real one (Android reports unknown ids as Int.MAX_VALUE, Long.MAX or "?"). */
    fun validCellId(id: String): Boolean =
        id.isNotEmpty() && id != "?" && id != "0" && id != "2147483647" && id != "9223372036854775807" && id != "268435455"

    /** True if [earfcn] falls inside an ACMA-allocated Australian commercial 4G LTE downlink band. */
    fun isAustralianLteEarfcn(earfcn: Int): Boolean = when (earfcn) {
        in 0..599 -> true          // B1  (2100 MHz)
        in 1200..1949 -> true      // B3  (1800 MHz)
        in 2400..2649 -> true      // B5  (850 MHz)
        in 2750..3449 -> true      // B7  (2600 MHz)
        in 3450..3799 -> true      // B8  (900 MHz)
        in 9210..9659 -> true      // B28 (700 MHz APT)
        in 38650..39649 -> true    // B40 (2300 MHz TDD)
        in 41590..43589 -> true    // B42 (3500 MHz Fixed Wireless)
        else -> false
    }

    /** Human-readable LTE band label from downlink EARFCN (3GPP TS 36.101). */
    fun lteBandLabel(earfcn: Int): String? = when (earfcn) {
        in 0..599 -> "B1 (2100 MHz)"
        in 600..1199 -> "B2 (1900 MHz US)"
        in 1200..1949 -> "B3 (1800 MHz)"
        in 1950..2399 -> "B4 (1700/2100 MHz US)"
        in 2400..2649 -> "B5 (850 MHz)"
        in 2750..3449 -> "B7 (2600 MHz)"
        in 3450..3799 -> "B8 (900 MHz)"
        in 5010..5179 -> "B12 (700 MHz US)"
        in 5180..5279 -> "B13 (700 MHz US)"
        in 5730..5849 -> "B17 (700 MHz US)"
        in 6150..6449 -> "B20 (800 MHz EU)"
        in 9210..9659 -> "B28 (700 MHz)"
        in 38650..39649 -> "B40 (2300 MHz TDD)"
        in 41590..43589 -> "B42 (3500 MHz)"
        in 66436..67335 -> "B66 (AWS US)"
        else -> null
    }

    /** LTE band *number* from a downlink EARFCN (3GPP TS 36.101), for cross-checking against modem-reported bands. */
    fun lteBandNumber(earfcn: Int): Int? = when (earfcn) {
        in 0..599 -> 1
        in 600..1199 -> 2
        in 1200..1949 -> 3
        in 1950..2399 -> 4
        in 2400..2649 -> 5
        in 2750..3449 -> 7
        in 3450..3799 -> 8
        in 5010..5179 -> 12
        in 5180..5279 -> 13
        in 5730..5849 -> 17
        in 6150..6449 -> 20
        in 9210..9659 -> 28
        in 38650..39649 -> 40
        in 41590..43589 -> 42
        in 66436..67335 -> 66
        else -> null
    }

    /**
     * LTE eNodeB id = ECI >> 8 (the top 20 bits of the 28-bit E-UTRAN Cell Identifier; the low 8 bits are the
     * sector). Two Cell IDs that share an eNodeB id are sectors/carriers of the SAME physical site, not distinct
     * towers — essential for telling a real same-site reselection from a genuinely new (possibly rogue) base
     * station. LTE only: NR gNB-id length is operator-variable, so this must not be applied to 5G NCIs.
     */
    fun lteENodeBId(cellId: String): Long? =
        if (validCellId(cellId)) cellId.toLongOrNull()?.takeIf { it in 0..268435455 }?.shr(8) else null

    data class LteCellBreakdown(val eNodeBId: Long, val sectorId: Int)

    /** Decodes a 28-bit LTE ECI into its physical 20-bit eNodeB site ID and 8-bit sector/carrier ID (0..255). */
    fun lteCellBreakdown(cellId: String): LteCellBreakdown? {
        if (!validCellId(cellId)) return null
        val eci = cellId.toLongOrNull()?.takeIf { it in 1..268435454L } ?: return null
        return LteCellBreakdown(eNodeBId = eci shr 8, sectorId = (eci and 0xFFL).toInt())
    }

    /** Exact 3GPP TS 36.101 LTE downlink centre frequency in MHz from EARFCN, or null if outside common bands. */
    fun lteDownlinkMHz(earfcn: Int): Double? = when (earfcn) {
        in 0..599 -> 2110.0 + 0.1 * (earfcn - 0)          // B1
        in 600..1199 -> 1930.0 + 0.1 * (earfcn - 600)     // B2
        in 1200..1949 -> 1805.0 + 0.1 * (earfcn - 1200)   // B3
        in 1950..2399 -> 2110.0 + 0.1 * (earfcn - 1950)   // B4
        in 2400..2649 -> 869.0 + 0.1 * (earfcn - 2400)    // B5
        in 2750..3449 -> 2620.0 + 0.1 * (earfcn - 2750)   // B7
        in 3450..3799 -> 925.0 + 0.1 * (earfcn - 3450)    // B8
        in 5010..5179 -> 729.0 + 0.1 * (earfcn - 5010)    // B12
        in 5180..5279 -> 746.0 + 0.1 * (earfcn - 5180)    // B13
        in 5730..5849 -> 734.0 + 0.1 * (earfcn - 5730)    // B17
        in 6150..6449 -> 791.0 + 0.1 * (earfcn - 6150)    // B20
        in 9210..9659 -> 758.0 + 0.1 * (earfcn - 9210)    // B28 (700 APT)
        in 38650..39649 -> 2300.0 + 0.1 * (earfcn - 38650) // B40 (2300 TDD)
        in 41590..43589 -> 3400.0 + 0.1 * (earfcn - 41590) // B42 (3500 TDD)
        in 66436..67335 -> 2110.0 + 0.1 * (earfcn - 66436) // B66
        else -> null
    }

    /** Total walked distance in metres across multi-segment GPS tracks (never bridging across segment breaks). */
    fun trackDistanceM(segments: List<List<com.hunt.core.engine.Location>>): Double {
        var sum = 0.0
        for (seg in segments) {
            for (i in 1 until seg.size) {
                val a = seg[i - 1]; val b = seg[i]
                sum += distanceBearing(a.lat, a.lon, b.lat, b.lon).first
            }
        }
        return sum
    }

    /**
     * Cell-site-simulator evidence from the phone's own cell list. Only strong signs, no "unusual cell" guesses:
     *  - any 2G GSM cell: Australia switched 2G off (Telstra 2016, Optus / Vodafone 2017-18);
     *  - any 3G WCDMA/UMTS cell on an Australian PLMN (505xx) while not roaming: Australia permanently shut down
     *    all 3G networks in Oct/Nov 2024 (Vodafone Dec 2023, Telstra & Optus Oct 2024);
     *  - the phone is served by a non-Australian network while not roaming;
     *  - an Australian LTE serving cell broadcasting on an EARFCN outside ACMA commercial LTE bands.
     */
    fun cellFlag(rat: String, mccMnc: String, serving: Boolean, roaming: Boolean, earfcn: Int? = null): String? = when {
        rat.startsWith("2G") -> "2G cell (Australia has no 2G): possible cell-site simulator"
        rat.startsWith("3G") && !roaming && mccMnc.startsWith("505") ->
            "3G cell on Australian network $mccMnc (all AU 3G shut down in 2024): possible cell-site simulator"
        serving && !roaming && mccMnc.length >= 5 && !mccMnc.startsWith("505") ->
            "Served by foreign network $mccMnc while not roaming: possible cell-site simulator"
        serving && !roaming && rat.startsWith("4G") && mccMnc.startsWith("505") &&
            earfcn != null && earfcn in 1..65535 && !isAustralianLteEarfcn(earfcn) ->
            "Unallocated LTE frequency (EARFCN $earfcn${lteBandLabel(earfcn)?.let { " · $it" } ?: ""}) on AU network $mccMnc: possible rogue eNodeB"
        else -> null
    }

    /** Australian network names for the map card. */
    fun network(mccMnc: String): String = when (mccMnc) {
        "50501", "50511", "50571", "50572" -> "Telstra"
        "50502", "50590" -> "Optus"
        "50503", "50506", "50507", "50512" -> "Vodafone / TPG"
        "50514" -> "AAPT"
        "50510" -> "Norfolk Telecom"
        "50513" -> "Rail (RailCorp)"
        "50516" -> "Victorian Rail Track"
        "50519", "50524", "50538" -> "MVNO"
        "50550" -> "Pivotel"
        else -> if (mccMnc.isEmpty()) "Unknown network" else "Network $mccMnc"
    }

    fun cellKey(rat: String, mccMnc: String, tacLac: String, cellId: String) = "$rat|$mccMnc|$tacLac|$cellId"

    // ---- import of recorded sessions (track.csv, radios.csv, events.jsonl) ----

    data class Fix(val t: Double, val lat: Double, val lon: Double, val accM: Double)
    data class Radio(val t: Double, val source: String, val id: String, val kind: String, val rssi: Int, val label: String)

    fun parseTrack(lines: Sequence<String>): List<Fix> = lines.drop(1).mapNotNull { l ->
        val p = l.split(',')
        if (p.size < 4) null else runCatching { Fix(p[0].toDouble(), p[1].toDouble(), p[2].toDouble(), p[3].toDouble()) }.getOrNull()
    }.sortedBy { it.t }.toList()

    /** radios.csv: t,source,id,kind,rssi,"label" (the label may contain commas). */
    fun parseRadios(lines: Sequence<String>): List<Radio> = lines.drop(1).mapNotNull { l ->
        val p = l.split(',', limit = 6)
        if (p.size < 6) null else runCatching {
            Radio(p[0].toDouble(), p[1], p[2], p[3], p[4].toInt(), p[5].trim().removePrefix("\"").removeSuffix("\""))
        }.getOrNull()
    }.toList()

    /** The track point nearest in time to [t], if within [maxDtS]. Track must be sorted by time. */
    fun nearest(track: List<Fix>, t: Double, maxDtS: Double = 30.0): Fix? {
        if (track.isEmpty()) return null
        var lo = 0; var hi = track.size - 1
        while (lo < hi) { val m = (lo + hi) / 2; if (track[m].t < t) lo = m + 1 else hi = m }
        val best = listOfNotNull(track.getOrNull(lo - 1), track.getOrNull(lo)).minByOrNull { abs(it.t - t) }!!
        return if (abs(best.t - t) <= maxDtS) best else null
    }

    private fun str(json: String, key: String): String? =
        Regex("\"" + Regex.escape(key) + "\":\"((?:\\\\.|[^\"\\\\])*)\"").find(json)?.groupValues?.get(1)
            ?.replace("\\\"", "\"")?.replace("\\\\", "\\")

    private fun num(json: String, key: String): Double? =
        Regex("\"" + Regex.escape(key) + "\":(-?[0-9.eE+-]+)").find(json)?.groupValues?.get(1)?.toDoubleOrNull()

    /** One events.jsonl line (the Recorder's own format); null without a position. */
    fun parseEvent(line: String): MapEvent? {
        val t = num(line, "t") ?: return null
        val lat = num(line, "lat") ?: return null
        val lon = num(line, "lon") ?: return null
        return MapEvent(t, str(line, "kind") ?: return null, str(line, "tier") ?: "NOTE", str(line, "title") ?: "",
            num(line, "freq_mhz") ?: 0.0, num(line, "strength_db") ?: 0.0, lat, lon, str(line, "detail") ?: "",
            str(line, "most_likely") ?: "", str(line, "likelihood") ?: "", str(line, "device") ?: "")
    }

    /** Filters indoor multipath spikes and impossible jumps out of a recorded track before session import. */
    fun cleanTrack(track: List<Fix>, maxAccM: Double = 100.0): List<Fix> {
        val usable = track.filter { it.accM <= maxAccM }
        if (usable.size < 4) return usable
        val filter = LocationFilter()
        val out = ArrayList<Fix>(usable.size)
        for (f in usable) {
            val res = filter.accept(f.t, f.lat, f.lon, f.accM, highAccuracy = f.accM <= 25.0)
            if (res != null) out += Fix(f.t, res.loc.lat, res.loc.lon, res.loc.accM)
        }
        return out
    }

    /**
     * Merge a recorded session into [items]: each radio sighting is placed at the nearest GPS fix within 30 s
     * (fixes worse than [maxAccM] and indoor multipath spikes are filtered out). Returns the number of sightings placed.
     */
    fun importSession(items: MutableMap<String, MapItem>, track: List<Fix>, radios: List<Radio>, maxAccM: Double = 100.0): Int {
        val good = cleanTrack(track, maxAccM)
        if (good.isEmpty()) return 0
        var placed = 0
        for (r in radios) {
            // More than 30 s from any fix: the sighting is kept, but it can't move the position estimate.
            val fix = positionAt(good, r.t, stillS = 30.0) ?: continue
            if (r.t < good.first().t - 30.0) continue
            val layer = when (r.source) { "ble", "btc" -> Layer.BLE; "wifi" -> Layer.WIFI; "cell" -> Layer.CELL; else -> continue }
            val key = key(layer, r.id)
            // Cell ids are rat|mccmnc|tac|cid; serving state isn't recorded, so only the 2G rule applies here.
            val flag = if (layer == Layer.CELL) cellFlag(r.kind, r.id.split('|').getOrElse(1) { "" }, false, true) else null
            items[key] = merge(items[key], layer, r.id, r.label, r.kind, null, "", r.rssi, fix.lat, fix.lon, r.t, flag, goodFix = fix.accM <= MAX_FIX_M, accM = fix.accM)
            placed++
        }
        return placed
    }

    /** Readings as saved in the database: "lat,lon,rssi,acc;..." */
    fun readingsToText(r: List<Reading>): String = r.joinToString(";") { "%.6f,%.6f,%d,%.0f".format(java.util.Locale.US, it.lat, it.lon, it.rssi, it.accM) }
    fun readingsFromText(s: String?): List<Reading> = s.orEmpty().split(';').mapNotNull { x ->
        val p = x.split(',')
        if (p.size != 4) null else runCatching { Reading(p[0].toDouble(), p[1].toDouble(), p[2].toInt(), p[3].toDouble()) }.getOrNull()
    }

    fun key(layer: Layer, id: String) = "${layer.name}|$id"

    /**
     * Which walk folders still need importing: every folder not yet marked [imported], excluding [currentSession]
     * (the live walk is merged in memory and only marked imported on clean close, so a crash/LMK kill recovers it).
     */
    fun sessionsToImport(dirNames: List<String>, imported: Set<String>, currentSession: String?): List<String> =
        dirNames.filter { it !in imported && it != currentSession }

    /** Incoming events not already present in [existing] (same timestamp, kind and device), for idempotent crash recovery. */
    fun dedupeEvents(existing: List<MapEvent>, incoming: List<MapEvent>): List<MapEvent> {
        if (incoming.isEmpty()) return emptyList()
        val seen = HashSet<String>(existing.size)
        for (e in existing) seen += "${e.t}|${e.kind}|${e.device}"
        val out = ArrayList<MapEvent>(incoming.size)
        for (e in incoming) if (seen.add("${e.t}|${e.kind}|${e.device}")) out += e
        return out
    }

    private val compass8 = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

    /** Flat-earth distance (metres) and true bearing (0..360 deg, 0=North) from one point to another. */
    fun distanceBearing(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Pair<Double, Double> {
        val north = (toLat - fromLat) * M_PER_DEG
        val east = (toLon - fromLon) * M_PER_DEG * cos(Math.toRadians((fromLat + toLat) * 0.5))
        val dist = hypot(east, north)
        val deg = (Math.toDegrees(kotlin.math.atan2(east, north)) + 360.0) % 360.0
        return dist to deg
    }

    /** Human-friendly distance + cardinal bearing for the map inspector card (e.g. "~42 m NE", "~1.6 km W", "<5 m"). */
    fun formatDistanceBearing(distM: Double, bearingDeg: Double): String {
        if (distM < 5.0) return "<5 m"
        val dir = compass8[(((bearingDeg % 360.0) + 360.0) % 360.0 / 45.0 + 0.5).toInt() % 8]
        return if (distM >= 1000.0) "~%.1f km %s".format(java.util.Locale.US, distM / 1000.0, dir)
        else "~${distM.toInt()} m $dir"
    }

    private val nonThreatNames: Set<String> by lazy {
        com.hunt.core.detect.Category.entries.filter { !it.threat }.map { it.name }.toSet()
    }
    private val threatNames: Set<String> by lazy {
        com.hunt.core.detect.Category.threats.map { it.name }.toSet()
    }

    /** Hidden set for one-tap "Threats only" map focus: hides every non-threat category, keeps all threats visible. */
    fun threatsOnlyHidden(): Set<String> = nonThreatNames

    /** True when every non-threat category is hidden and at least one threat category is shown. */
    fun isThreatsOnly(hidden: Set<String>): Boolean =
        nonThreatNames.all { it in hidden } && threatNames.any { it !in hidden }
}
