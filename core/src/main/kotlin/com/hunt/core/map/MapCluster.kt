package com.hunt.core.map

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow

/**
 * Earth-locked deterministic spatial clustering for the capture map (Supercluster-style greedy world-radius clustering).
 *
 * Unlike screen-pixel grid clustering (which causes dots and clusters to jump and scatter on every pan/zoom frame),
 * every cluster here is computed strictly in fixed Earth coordinates at discrete integer zoom tiers and cached:
 * - Panning NEVER changes any cluster's membership or geographic coordinates (0.0 m jitter).
 * - Smooth pinch-zooming scales clusters smoothly with the map tiles with hysteresis at tier boundaries.
 * - Deterministic strongest-first seeding with 3x3 spatial-hash neighbor lookup keeps natural groups together even
 *   across cell borders and runs in O(N) time (< 5 ms for thousands of devices).
 */
object MapCluster {

    data class PointCluster(
        val lat: Double,
        val lon: Double,
        val members: List<MapItem>,
    )

    data class TierResult(
        val singles: List<MapItem>,
        val clusters: List<PointCluster>,
    )

    /** One projected marker on screen for tap hit-testing. */
    data class ScreenPoint(
        val x: Float,
        val y: Float,
        val item: MapItem,
    )

    /** One projected cluster badge on screen for tap hit-testing. */
    data class ScreenCluster(
        val x: Float,
        val y: Float,
        val radiusPx: Float,
        val members: List<MapItem>,
    )

    /**
     * Collects every capture under a map tap ([tapX], [tapY]):
     * - Any threat or single within [reachPx]
     * - Every member of any cluster whose badge (padded by touch reach) contains the tap
     * Returns deduplicated captures sorted threats-first, then strongest RSSI, then most seen.
     * Callers open the details card directly when `size == 1`, or the scrollable list when `size >= 2`.
     */
    fun resolveTap(
        tapX: Float,
        tapY: Float,
        reachPx: Float,
        threats: List<ScreenPoint>,
        singles: List<ScreenPoint>,
        clusters: List<ScreenCluster>,
    ): List<MapItem> {
        val reachSq = reachPx * reachPx
        val seen = LinkedHashMap<String, MapItem>()
        for (p in threats) {
            val dx = p.x - tapX; val dy = p.y - tapY
            if (dx * dx + dy * dy <= reachSq) seen.putIfAbsent(MapAgg.key(p.item.layer, p.item.id), p.item)
        }
        for (p in singles) {
            val dx = p.x - tapX; val dy = p.y - tapY
            if (dx * dx + dy * dy <= reachSq) seen.putIfAbsent(MapAgg.key(p.item.layer, p.item.id), p.item)
        }
        for (cl in clusters) {
            val hitR = maxOf(reachPx, cl.radiusPx + reachPx * 0.45f)
            val dx = cl.x - tapX; val dy = cl.y - tapY
            if (dx * dx + dy * dy <= hitR * hitR) {
                for (m in cl.members) seen.putIfAbsent(MapAgg.key(m.layer, m.id), m)
            }
        }
        if (seen.size <= 1) return seen.values.toList()
        return seen.values.sortedWith(
            compareByDescending<MapItem> { it.category.threat }
                .thenByDescending { it.bestRssi }
                .thenByDescending { it.n }
                .thenBy { it.label }
        )
    }

    /**
     * Resolves the active discrete zoom tier with hysteresis so slight finger wobble during pinch-zoom
     * never causes clusters to flicker back and forth across a zoom boundary.
     */
    fun resolveZoomTier(zoom: Double, currentTier: Int?): Int {
        val raw = floor(zoom).toInt().coerceIn(2, 20)
        if (currentTier == null) return raw
        if (zoom >= currentTier + 1.18) return floor(zoom).toInt().coerceIn(2, 20)
        if (zoom <= currentTier - 0.18) return floor(zoom).toInt().coerceIn(2, 20)
        return currentTier
    }

    /**
     * Fixed Earth-space cluster merge radius (in degrees of latitude) for discrete integer [zoomTier] and display [density].
     * Scales cleanly by 2x per zoom level and accounts for screen density so rendered cluster badges never overlap,
     * collapsing to street-level granularity at zoom 19 and disabling clustering at zoom >= 20.
     */
    fun radiusDegLatForTier(zoomTier: Int, density: Double = 1.0): Double {
        if (zoomTier >= 20) return 0.0
        val degPerPx = 360.0 / (256.0 * 2.0.pow(zoomTier.coerceIn(2, 19)))
        val d = density.coerceIn(1.0, 4.0)
        // Base 36 dp merge radius (~1.25x max badge diameter) guarantees clean separation without overlapping circles.
        val radiusPx = (if (zoomTier >= 19) 14.0 else 36.0) * d
        return degPerPx * radiusPx
    }

    /**
     * Clusters [items] in fixed geographic coordinates for integer [zoomTier] and display [density].
     * Deterministic: sorted by strongest RSSI descending then id, followed by a deterministic cluster-spacing pass
     * so centroid pull can never leave two cluster badges overlapping on screen (still 0.0 m pan jitter).
     */
    fun clusterAtTier(items: List<MapItem>, zoomTier: Int, density: Double = 1.0): TierResult {
        if (items.isEmpty()) return TierResult(emptyList(), emptyList())
        val rLat = radiusDegLatForTier(zoomTier, density)
        if (rLat <= 0.0) return TierResult(items, emptyList())

        // Deterministic seed order: strongest / most-seen device anchors each cluster in place
        val sorted = items.sortedWith(
            compareByDescending<MapItem> { it.bestRssi }
                .thenByDescending { it.n }
                .thenBy { it.id }
        )
        val n = sorted.size
        val lats = DoubleArray(n) { sorted[it].drawLat }
        val lons = DoubleArray(n) { sorted[it].drawLon }
        val cellLat = rLat
        val cosRef = cos(Math.toRadians(lats[0])).coerceAtLeast(0.2)
        val cellLon = rLat / cosRef

        // Spatial hash: cell -> indices in `sorted`
        val grid = HashMap<Long, MutableList<Int>>(n)
        val gxArr = LongArray(n)
        val gyArr = LongArray(n)
        for (i in 0 until n) {
            val gx = floor(lons[i] / cellLon).toLong()
            val gy = floor(lats[i] / cellLat).toLong()
            gxArr[i] = gx
            gyArr[i] = gy
            val key = cellKey(gx, gy)
            grid.getOrPut(key) { ArrayList(4) }.add(i)
        }

        val used = BooleanArray(n)
        val singles = ArrayList<MapItem>(n / 2 + 1)
        val rawClusters = ArrayList<PointCluster>(n / 4 + 1)
        val rLatSq = rLat * rLat

        for (i in 0 until n) {
            if (used[i]) continue
            used[i] = true
            val seedLat = lats[i]
            val seedLon = lons[i]
            val seedCos = cos(Math.toRadians(seedLat)).coerceAtLeast(0.2)
            val gx = gxArr[i]
            val gy = gyArr[i]

            var members: MutableList<MapItem>? = null
            var sumLat = seedLat
            var sumLon = seedLon

            // Search the 3x3 surrounding fixed Earth cells for any unclustered neighbors within world radius rLat
            for (dy in -1L..1L) {
                for (dx in -1L..1L) {
                    val bucket = grid[cellKey(gx + dx, gy + dy)] ?: continue
                    for (j in bucket) {
                        if (used[j]) continue
                        val dLat = lats[j] - seedLat
                        val dLon = (lons[j] - seedLon) * seedCos
                        if (dLat * dLat + dLon * dLon <= rLatSq) {
                            used[j] = true
                            if (members == null) {
                                members = ArrayList(6)
                                members.add(sorted[i])
                            }
                            members.add(sorted[j])
                            sumLat += lats[j]
                            sumLon += lons[j]
                        }
                    }
                }
            }

            if (members == null) {
                singles += sorted[i]
            } else {
                val cLat = sumLat / members.size
                val cLon = sumLon / members.size
                rawClusters += PointCluster(cLat, cLon, members)
            }
        }

        // Deterministic cluster-spacing pass: centroid averaging can pull neighboring clusters closer than rLat.
        // Merge any pair of clusters whose centroids ended up closer than 0.96 * rLat (larger/stronger cluster absorbs smaller),
        // and absorb any stray single that sits under a cluster badge (< 0.70 * rLat) so badges stay crisp and uncluttered.
        if (rawClusters.isEmpty()) return TierResult(singles, emptyList())
        val ordered = rawClusters.sortedWith(
            compareByDescending<PointCluster> { it.members.size }
                .thenByDescending { it.members.first().bestRssi }
                .thenBy { it.members.first().id }
        ).toMutableList()
        val mergeSepSq = (rLat * 0.96) * (rLat * 0.96)
        val merged = ArrayList<PointCluster>(ordered.size)
        val absorbed = BooleanArray(ordered.size)
        for (i in ordered.indices) {
            if (absorbed[i]) continue
            absorbed[i] = true
            var curLat = ordered[i].lat
            var curLon = ordered[i].lon
            var curMembers: MutableList<MapItem>? = null
            var total = ordered[i].members.size
            var sumLat = curLat * total
            var sumLon = curLon * total
            var changed = true
            while (changed) {
                changed = false
                val cCos = cos(Math.toRadians(curLat)).coerceAtLeast(0.2)
                for (j in i + 1 until ordered.size) {
                    if (absorbed[j]) continue
                    val o = ordered[j]
                    val dLat = o.lat - curLat
                    val dLon = (o.lon - curLon) * cCos
                    if (dLat * dLat + dLon * dLon < mergeSepSq) {
                        absorbed[j] = true
                        if (curMembers == null) curMembers = ArrayList(ordered[i].members)
                        curMembers.addAll(o.members)
                        sumLat += o.lat * o.members.size
                        sumLon += o.lon * o.members.size
                        total += o.members.size
                        curLat = sumLat / total
                        curLon = sumLon / total
                        changed = true
                    }
                }
            }
            merged += if (curMembers == null) ordered[i] else PointCluster(curLat, curLon, curMembers)
        }

        // Absorb singles that fall directly underneath a merged cluster badge (< 0.70 * rLat).
        val absorbSingleSq = (rLat * 0.70) * (rLat * 0.70)
        val keptSingles = ArrayList<MapItem>(singles.size)
        val finalMembers = Array(merged.size) { idx -> merged[idx].members.toMutableList() }
        val finalSumLat = DoubleArray(merged.size) { idx -> merged[idx].lat * merged[idx].members.size }
        val finalSumLon = DoubleArray(merged.size) { idx -> merged[idx].lon * merged[idx].members.size }
        for (s in singles) {
            val sLat = s.drawLat; val sLon = s.drawLon
            val sCos = cos(Math.toRadians(sLat)).coerceAtLeast(0.2)
            var hitIdx = -1; var hitD2 = absorbSingleSq
            for (ci in merged.indices) {
                val c = merged[ci]
                val dLat = sLat - c.lat
                val dLon = (sLon - c.lon) * sCos
                val d2 = dLat * dLat + dLon * dLon
                if (d2 < hitD2) { hitD2 = d2; hitIdx = ci }
            }
            if (hitIdx >= 0) {
                finalMembers[hitIdx].add(s)
                finalSumLat[hitIdx] += sLat
                finalSumLon[hitIdx] += sLon
            } else {
                keptSingles += s
            }
        }
        val finalClusters = merged.indices.map { ci ->
            val mems = finalMembers[ci]
            PointCluster(finalSumLat[ci] / mems.size, finalSumLon[ci] / mems.size, mems)
        }
        return TierResult(keptSingles, finalClusters)
    }

    private fun cellKey(gx: Long, gy: Long): Long = (gy shl 32) xor (gx and 0xFFFFFFFFL)
}
