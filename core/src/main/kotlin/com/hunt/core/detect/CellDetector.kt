package com.hunt.core.detect

import com.hunt.core.hackrf.Sweep
import kotlin.math.abs
import kotlin.math.max

data class CellTower(
    val band: String, val freqMHz: Double, val widthMHz: Double, val peakDb: Double, val baselineDb: Double,
    val deltaDb: Double, val channel: String, val kind: String, val status: String, val anomalyScore: Int,
)

private fun f0(x: Double) = String.format("%.0f", x)

/**
 * Cellular downlink carriers: isolated narrow (GSM-like) carriers, carriers new to this spot, and
 * overpowering carriers. Port of sentinel/detect.py CellDetector (the reference).
 */
class CellDetector {
    companion object {
        const val NARROW_MAX_HZ = 400e3
        const val ISOLATION_HZ = 1.0e6
        const val ABOVE_FLOOR_DB = 12.0
        const val ABOVE_LOCAL_DB = 12.0
        const val NEW_DB = 8.0
        const val GRID_GUARD_HZ = 300e3
        const val CENTRE_GUARD_HZ = 0.0
        const val OVERLOAD_KNOWN_DB = 22.0
        const val CARRIER_GAP_HZ = 1.5e6
        const val OVERLOAD_OVER_BAND_DB = 6.0
        const val WINDOW = 20
        const val MIN_SWEEPS = 12
        const val MIN_PRESENCE = 0.8

        fun onSliceGrid(hz: Double, guard: Double, centreGuard: Double = 0.0, originHz: Double = 0.0): Boolean {
            val r = (((hz - originHz) % 5e6) + 5e6) % 5e6
            return r <= guard || r >= 5e6 - guard || abs(r - 2.5e6) <= centreGuard
        }
    }

    private val win = ArrayDeque<Pair<LinkedHashMap<Long, Double>, LinkedHashMap<Long, Double>>>()
    private val overloadWin = ArrayDeque<LinkedHashMap<Long, Double>>()
    var lastTowers: List<CellTower> = emptyList(); private set
    val floorShift = HashMap<String, Double>()

    fun reset() {
        win.clear()
        overloadWin.clear()
        lastTowers = emptyList()
        floorShift.clear()
    }

    fun update(s: Sweep, base: Baseline): List<Finding> {
        val narrow = LinkedHashMap<Long, Double>()
        val wide = LinkedHashMap<Long, Double>()
        val overload = LinkedHashMap<Long, Double>()
        val towers = ArrayList<CellTower>()
        for ((loM, hiM) in Bands.cellRangesMHz) {
            val (f, p) = s.band(loM * 1e6, hiM * 1e6)
            if (f.size < 10) continue
            val floor = percentile(p, 0.05)
            val bfloor = if (base.ready) base.floor(loM * 1e6, hiM * 1e6) else null
            val shift = if (bfloor != null) max(0.0, floor - bfloor) else 0.0
            floorShift[Bands.cellBandName(loM * 1e6)] = pyRound(shift, 1)
            val blks = blocks(f, p, DoubleArray(f.size) { floor }, s.binHz, ABOVE_FLOOR_DB, gapBins = 2)
            val wides = mergeCarriers(blks.filter { it.width >= 1.2e6 }, CARRIER_GAP_HZ)
            val bandMax95 = if (base.ready) base.maxP95(loM * 1e6, hiM * 1e6) else null
            val originHz = loM * 1e6
            for (b in blks.filter { it.width <= NARROW_MAX_HZ } + wides) {
                if (b.width <= NARROW_MAX_HZ) {
                    if (onSliceGrid(b.centre, GRID_GUARD_HZ, CENTRE_GUARD_HZ, originHz)) continue
                    if (!wides.all { b.centre < it.lo - ISOLATION_HZ || b.centre > it.hi + ISOLATION_HZ }) continue
                    val local = f.indices.filter { abs(f[it] - b.centre) <= 1e6 && abs(f[it] - b.centre) > NARROW_MAX_HZ }.map { p[it] }.sorted()
                    if (local.isNotEmpty() && b.peakDb - local[local.size / 2] < ABOVE_LOCAL_DB) continue
                    val k = pyRound(b.centre / 1e5)
                    narrow[k] = max(narrow[k] ?: -999.0, b.peakDb - shift)
                    val refDb = if (base.ready) base.ref(b.centre, floor) + shift else floor
                    val delta = b.peakDb - refDb
                    val isNew = !base.ready || delta >= NEW_DB
                    towers += CellTower(Bands.cellBandName(b.centre), pyRound(b.centre / 1e6, 1), pyRound(max(0.1, b.width / 1e6), 1),
                        pyRound(b.peakDb, 1), pyRound(refDb, 1), pyRound(delta, 1), Bands.gsmArfcn(b.centre) ?: "2G Narrow", "gsm_2g",
                        if (isNew) "rogue_2g" else "baseline", if (isNew) minOf(100, 60 + max(0, pyRound(delta).toInt())) else 10)
                } else {
                    val km = pyRound(b.centre / 1e6)
                    val known = !base.ready || carrierInBaseline(base, b.centre, b.peakDb - shift, loHz = b.lo, hiHz = b.hi)
                    wide[km] = max(wide[km] ?: -999.0, b.peakDb - shift)
                    val refDb = if (base.ready) base.ref(b.centre, floor) + shift else floor
                    val delta = b.peakDb - refDb
                    val span95 = if (base.ready) base.maxP95(b.lo, b.hi) else null
                    val isOv = if (known) span95 != null && b.peakDb - shift >= span95 + OVERLOAD_KNOWN_DB
                    else base.ready && b.peakDb - floor >= 18.0 && delta >= 22.0 && bandMax95 != null && b.peakDb - shift >= bandMax95 + OVERLOAD_OVER_BAND_DB
                    if (isOv) overload[km] = max(overload[km] ?: -999.0, b.peakDb - shift)
                    val isNew = base.ready && !known
                    val (status, score) = when {
                        isOv -> "overload" to minOf(100, 55 + max(0, pyRound(delta - 22.0).toInt()))
                        isNew -> "new" to 35
                        else -> "baseline" to pyRound(max(0.0, delta)).toInt().coerceIn(0, 20)
                    }
                    towers += CellTower(Bands.cellBandName(b.centre), pyRound(b.centre / 1e6, 1), pyRound(b.width / 1e6, 1), pyRound(b.peakDb, 1),
                        pyRound(refDb, 1), pyRound(delta, 1), Bands.lteEarfcn(b.centre) ?: "LTE/5G", "lte_5g", status, score)
                }
            }
        }
        lastTowers = towers.sortedWith(compareBy({ -it.anomalyScore }, { -it.peakDb })).take(24)
        win.addLast(narrow to wide); if (win.size > WINDOW) win.removeFirst()
        overloadWin.addLast(overload); if (overloadWin.size > WINDOW) overloadWin.removeFirst()
        val out = ArrayList<Finding>()
        val n = win.size
        if (n < MIN_SWEEPS) return out
        val counts = LinkedHashMap<Long, MutableList<Double>>()
        for ((nar, _) in win) {
            val sweepBest = LinkedHashMap<Long, Double>()
            for ((k, v) in nar) {
                val key = counts.keys.firstOrNull { abs(it - k) <= 1 }
                    ?: sweepBest.keys.firstOrNull { abs(it - k) <= 1 } ?: k
                sweepBest[key] = max(sweepBest[key] ?: -999.0, v)
            }
            for ((key, v) in sweepBest) counts.getOrPut(key) { ArrayList() } += v
        }
        for ((k, peaks) in counts) {
            val presence = peaks.size.toDouble() / n
            if (presence < MIN_PRESENCE) continue
            val hz = k * 1e5
            val peak = peaks.sorted()[peaks.size / 2]
            val ref = if (base.ready) base.maxP95(hz - 150e3, hz + 150e3) else null
            if (ref != null && peak - ref < NEW_DB) continue
            val bname = Bands.cellBandName(hz)
            val arfcn = Bands.gsmArfcn(hz)
            val factors = mutableListOf("+Isolated 200 kHz 2G carrier ($bname)")
            if (arfcn != null) factors += "+Decoded $arfcn"
            if (ref != null) factors += "+${f0(peak - ref)} dB above baseline"
            val (sc, lvl) = combineThreatScore(listOf(0.65, if (arfcn != null) 0.2 else 0.0))
            out += Finding("cell-narrow-${String.format("%.1f", hz / 1e6)}", "cell_narrow", "GSM-like narrow carrier ${String.format("%.1f", hz / 1e6)} MHz ($bname)",
                "Isolated ~200 kHz carrier${arfcn?.let { " [$it]" } ?: ""}, ${f0(peak)} dB, present in ${f0(presence * 100)}% of the last $n cell sweeps" +
                    (ref?.let { ", ${f0(peak - it)} dB above this spot's baseline" } ?: "") + ". " +
                    "2G is switched off in Australia, so a new stand-alone GSM-style carrier is unusual. " +
                    "Could also be a stand-alone IoT carrier, a repeater or a nearby transmitter's spur.",
                Tier.NOTIFY, 0.65, pyRound(hz / 1e6, 2), pyRound(peak, 1), s.t,
                fingerprintId = rfFingerprint("cell_narrow", bname, hz / 1e6, 0.2, 0.2, 0.1),
                protocol = arfcn?.let { "GSM-2G ($it)" } ?: "GSM-2G Cell Simulator", manufacturer = "2G/GSM BTS",
                deviceId = "GSM-2G Carrier [${arfcn ?: "Narrow"}]", threatScore = sc, threatLevel = lvl, threatFactors = factors)
        }
        if (base.ready) {
            val wpeaks = LinkedHashMap<Long, MutableList<Double>>()
            for ((_, wd) in win) {
                val sweepBest = LinkedHashMap<Long, Double>()
                for ((k, v) in wd) {
                    val key = wpeaks.keys.firstOrNull { abs(it - k) <= 2 }
                        ?: sweepBest.keys.firstOrNull { abs(it - k) <= 2 } ?: k
                    sweepBest[key] = max(sweepBest[key] ?: -999.0, v)
                }
                for ((key, v) in sweepBest) wpeaks.getOrPut(key) { ArrayList() } += v
            }
            for ((k, peaks) in wpeaks) {
                if (peaks.size.toDouble() / n < 0.6) continue
                val peak = peaks.sorted()[peaks.size / 2]
                if (carrierInBaseline(base, k * 1e6, peak)) continue
                val bname = Bands.cellBandName(k * 1e6)
                val earfcn = Bands.lteEarfcn(k * 1e6) ?: "$k MHz"
                val (sc, lvl) = combineThreatScore(listOf(0.3))
                out += Finding("cell-new-$k", "cell_new", "New cell carrier $k MHz ($bname)",
                    "Wideband (LTE/5G) carrier present now that was not in this spot's baseline. Usually a network change or " +
                        "your position; a fake base station would also look like this. Low confidence on its own.",
                    Tier.QUIET, 0.3, k.toDouble(), pyRound(peak, 1), s.t,
                    fingerprintId = rfFingerprint("cell_new", bname, k.toDouble(), 10.0, 2.0, 5.0), protocol = "New LTE/5G Carrier",
                    manufacturer = "LTE/5G eNodeB", deviceId = "LTE/5G Downlink [$earfcn]", threatScore = sc, threatLevel = lvl,
                    threatFactors = mutableListOf("+New wideband carrier in $bname"))
            }
            val ocounts = LinkedHashMap<Long, MutableList<Double>>()
            for (ov in overloadWin) {
                val sweepBest = LinkedHashMap<Long, Double>()
                for ((k, v) in ov) {
                    val key = ocounts.keys.firstOrNull { abs(it - k) <= 1 }
                        ?: sweepBest.keys.firstOrNull { abs(it - k) <= 1 } ?: k
                    sweepBest[key] = max(sweepBest[key] ?: -999.0, v)
                }
                for ((key, v) in sweepBest) ocounts.getOrPut(key) { ArrayList() } += v
            }
            for ((k, peaks) in ocounts) {
                if (peaks.size.toDouble() / n < 0.5) continue
                val peak = peaks.sorted()[peaks.size / 2]
                val ref = base.maxP95((k - 1) * 1e6, (k + 1) * 1e6) ?: base.ref(k * 1e6, -70.0)
                val bname = Bands.cellBandName(k * 1e6)
                val earfcn = Bands.lteEarfcn(k * 1e6) ?: "$k MHz"
                val (sc, lvl) = combineThreatScore(listOf(0.78))
                out += Finding("cell-overload-$k", "cell_overload", "Cell downlink overload $k MHz ($bname)",
                    "Wideband cellular carrier at $k MHz is ${f0(peak - ref)} dB above this spot's baseline (${f0(peak)} dB). " +
                        "An uncalibrated close-range cell-site simulator overpowers normal towers like this to force phones to camp on it.",
                    Tier.NOTIFY, 0.78, k.toDouble(), pyRound(peak, 1), s.t,
                    fingerprintId = rfFingerprint("cell_overload", bname, k.toDouble(), 10.0, 1.0, 5.0), protocol = "Overpowered Cell Downlink",
                    manufacturer = "Uncalibrated Cell BTS", deviceId = "LTE/5G Downlink [$earfcn]", threatScore = sc, threatLevel = lvl,
                    threatFactors = mutableListOf("+Downlink overload +${f0(peak - ref)} dB above baseline ($bname)"))
            }
        }
        if (out.any { it.kind == "cell_narrow" } && out.any { it.kind == "cell_overload" }) {
            for (fd in out) if (fd.kind == "cell_narrow" || fd.kind == "cell_overload") {
                fd.tier = Tier.LOUD
                fd.confidence = max(fd.confidence, 0.85)
                if ("+Multi-anomaly (2G + Wideband)" !in fd.threatFactors) fd.threatFactors += "+Multi-anomaly (2G + Wideband)"
                fd.threatScore = max(fd.threatScore, 88)
                fd.threatLevel = threatLevelFromScore(fd.threatScore)
            }
        }
        return out
    }
}

/** Join wide blocks separated by less than gapHz: one LTE/NR carrier is often split by dips/slices. */
fun mergeCarriers(wides: List<Block>, gapHz: Double): List<Block> {
    val out = ArrayList<Block>()
    for (b in wides.sortedBy { it.lo }) {
        val a = out.lastOrNull()
        if (a != null && b.lo - a.hi <= gapHz) {
            val na = max(1.0, a.width); val nb = max(1.0, b.width)
            out[out.size - 1] = Block(a.lo, max(a.hi, b.hi), max(a.peakDb, b.peakDb), if (a.peakDb >= b.peakDb) a.peakHz else b.peakHz,
                (a.excessDb * na + b.excessDb * nb) / (na + nb), (a.meanDb * na + b.meanDb * nb) / (na + nb))
        } else out += b
    }
    return out
}

/** Was there already energy at [hz]? With loHz/hiHz (a whole carrier): known if a third of its bins had energy here. */
fun carrierInBaseline(base: Baseline, hz: Double, peakDb: Double? = null, halfHz: Double = 1.0e6, aboveDb: Double = 10.0,
                      loHz: Double? = null, hiHz: Double? = null): Boolean {
    val pfloor = base.p50Floor
    if (loHz != null && hiHz != null) {
        val occ = base.p95OccupancyAbove(loHz, hiHz, pfloor + 8.0)
        if (occ != null && occ >= 0.33) return true
    }
    val near50 = base.maxP50(hz - halfHz, hz + halfHz) ?: return true
    if (near50 >= pfloor + aboveDb) return true
    val near95 = base.maxP95(hz - halfHz, hz + halfHz)
    if (near95 != null && near95 >= pfloor + aboveDb + 4.0) {
        return if (peakDb != null) peakDb - near95 < NEW_DB_FOR_BASELINE else true
    }
    return false
}

private const val NEW_DB_FOR_BASELINE = CellDetector.NEW_DB
