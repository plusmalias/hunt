package com.hunt.core.map

import com.hunt.core.engine.Location
import kotlin.math.cos
import kotlin.math.hypot

/**
 * The "where you walked" line. It used to take every fix from both GPS and the network position (20-80 m off) and
 * join them all, forever, so the line zig-zagged and criss-crossed the whole map. Now:
 *  - only accurate GPS fixes ([maxAccM]) draw the line;
 *  - a gap longer than [gapMs] or an impossible jump (> [maxSpeedMs] m/s) starts a new piece instead of a straight
 *    line across the map;
 *  - only the last [maxAgeMs] is kept.
 */
class TrackBuilder(
    private val maxAccM: Double = 15.0,
    private val gapMs: Long = 120_000,
    private val maxSpeedMs: Double = 42.0,
    private val minStepM: Double = 8.0,
    private val maxAgeMs: Long = 3 * 3600_000L,
) {
    private class Pt(val loc: Location, val tMs: Long)
    private val segs = ArrayList<ArrayList<Pt>>()

    /** Adds a fix; returns true when the line changed. */
    fun add(loc: Location, tMs: Long, gps: Boolean): Boolean {
        if (!gps || loc.accM > maxAccM) return false
        val cur = segs.lastOrNull()
        val last = cur?.lastOrNull()
        if (cur == null || last == null || tMs - last.tMs > gapMs) {
            segs += arrayListOf(Pt(loc, tMs))
        } else {
            val d = dist(last.loc, loc)
            val dt = (tMs - last.tMs) / 1000.0
            if (dt <= 0 || d / dt > maxSpeedMs) return false                  // GPS glitch
            if (d < maxOf(minStepM, loc.accM * 1.35)) return false           // standing still / inside error circle
            // Prune single-point out-and-back bushland spike (A -> B -> C where B leaped out >25 m and C returned within 15 m of A).
            if (cur.size >= 2) {
                val prev = cur[cur.size - 2]
                val dAb = dist(prev.loc, last.loc)
                val dAc = dist(prev.loc, loc)
                if (dAb > 25.0 && d > 25.0 && dAc < 15.0 && (tMs - prev.tMs) <= 30_000L) {
                    cur.removeAt(cur.lastIndex)
                    if (dAc >= maxOf(minStepM, loc.accM * 1.35)) cur += Pt(loc, tMs)
                    prune(tMs)
                    return true
                }
            }
            cur += Pt(loc, tMs)
        }
        prune(tMs)
        return true
    }

    /** Pieces of the line with at least two points (a lone point draws nothing). */
    fun segments(): List<List<Location>> = segs.filter { it.size >= 2 }.map { s -> s.map { it.loc } }

    private fun prune(nowMs: Long) {
        val cutoff = nowMs - maxAgeMs
        while (segs.isNotEmpty()) {
            val s = segs[0]
            while (s.isNotEmpty() && s[0].tMs < cutoff) s.removeAt(0)
            if (s.isEmpty()) segs.removeAt(0) else break
        }
    }

    private fun dist(a: Location, b: Location) =
        hypot((a.lat - b.lat) * 111320.0, (a.lon - b.lon) * 111320.0 * cos(Math.toRadians(a.lat)))
}
