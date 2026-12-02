package com.hunt.core.detect

import com.hunt.core.hackrf.Sweep

enum class Tier { LOUD, NOTIFY, QUIET }

/** Deterministic pseudo-random index source (same sequence as Sentinel's Python and Swift engines). */
fun lcg(n: Long): Long = (n * 1103515245L + 12345L) and 0x7FFFFFFFL

/**
 * Per-bin noise/occupancy learned at one spot: median and 95th percentile power. Reservoir sample over
 * the whole learning period; [adapt] tracks slow changes while nothing is alarming. Port of Sentinel's.
 */
class Baseline(val mode: String, private val maxSamples: Int = 400) {
    private val samples = HashMap<Long, MutableList<Double>>()
    val p50 = HashMap<Long, Double>()
    val p95 = HashMap<Long, Double>()
    var sweeps = 0L; private set
    var adapted = 0L; private set
    private val floors = HashMap<Pair<Long, Long>, Double>()
    private var sortedKeys: LongArray? = null

    fun add(s: Sweep) {
        sweeps++
        val j = lcg(sweeps) % sweeps
        for (i in s.freqs.indices) {
            val lst = samples.getOrPut(s.freqs[i].toLong()) { ArrayList() }
            if (lst.size < maxSamples) lst.add(s.power[i]) else if (j < maxSamples) lst[j.toInt()] = s.power[i]
        }
    }

    fun finish() {
        for ((f, lst) in samples) {
            val v = lst.sorted()
            p50[f] = v[v.size / 2]
            p95[f] = v[minOf(v.size - 1, (v.size * 0.95).toInt())]
        }
        samples.clear()
        floors.clear()
        sortedKeys = null
        p50FloorCache = null
    }

    fun adapt(s: Sweep, skip: List<Pair<Double, Double>> = emptyList()) {
        val step = ADAPT_STEP_DB
        for (i in s.freqs.indices) {
            val f = s.freqs[i]
            if (skip.any { f >= it.first && f <= it.second }) continue
            val k = f.toLong()
            val q95 = p95[k] ?: continue
            val p = s.power[i]
            p95[k] = q95 + step * (if (p > q95) 0.95 else -0.05)
            val q50 = p50[k] ?: q95
            p50[k] = q50 + step * (if (p > q50) 0.5 else -0.5)
        }
        adapted++
        if (adapted % 200 == 0L) { floors.clear(); p50FloorCache = null }
    }

    val ready: Boolean get() = p95.isNotEmpty()

    /** Seed bins in [loHz, hiHz] from another completed baseline (e.g., drone 400-440 MHz -> Police Scope). */
    fun seedFrom(other: Baseline, loHz: Double, hiHz: Double): Int {
        var n = 0
        for ((k, v95) in other.p95) {
            if (k >= loHz && k <= hiHz) {
                p95[k] = v95
                other.p50[k]?.let { p50[k] = it }
                n++
            }
        }
        if (n > 0) {
            floors.clear()
            sortedKeys = null
            p50FloorCache = null
        }
        return n
    }

    /** True when any baseline bin falls within [loHz, hiHz]. */
    fun hasBinIn(loHz: Double, hiHz: Double): Boolean {
        val ks = keys()
        val i = java.util.Arrays.binarySearch(ks, loHz.toLong()).let { if (it < 0) -it - 1 else it }
        return i < ks.size && ks[i] <= hiHz
    }

    private fun keys(): LongArray = sortedKeys ?: p95.keys.sorted().toLongArray().also { sortedKeys = it }

    fun ref(f: Double, fallback: Double): Double {
        val key = f.toLong()
        p95[key]?.let { return it }
        val ks = keys()
        var i = java.util.Arrays.binarySearch(ks, key - 150_000).let { if (it < 0) -it - 1 else it }
        var best = Double.NEGATIVE_INFINITY
        while (i < ks.size && ks[i] <= key + 150_000) { best = maxOf(best, p95[ks[i]]!!); i++ }
        return if (best == Double.NEGATIVE_INFINITY) fallback else best
    }

    /** Max p95 within [lo, hi] (Hz), or null. */
    fun maxP95(lo: Double, hi: Double): Double? {
        val ks = keys()
        var i = java.util.Arrays.binarySearch(ks, lo.toLong()).let { if (it < 0) -it - 1 else it }
        var best: Double? = null
        while (i < ks.size && ks[i] <= hi) { val v = p95[ks[i]]!!; best = if (best == null) v else maxOf(best, v); i++ }
        return best
    }

    /** Max p50 within [lo, hi] (Hz), or null (O(log N) via sorted keys). */
    fun maxP50(lo: Double, hi: Double): Double? {
        val ks = keys()
        var i = java.util.Arrays.binarySearch(ks, lo.toLong()).let { if (it < 0) -it - 1 else it }
        var best: Double? = null
        while (i < ks.size && ks[i] <= hi) {
            val v = p50[ks[i]]
            if (v != null) best = if (best == null) v else maxOf(best, v)
            i++
        }
        return best
    }

    /** Fraction of p95 bins in [lo, hi] (Hz) that are >= [threshDb], or null if no bins exist in the span. */
    fun p95OccupancyAbove(lo: Double, hi: Double, threshDb: Double): Double? {
        val ks = keys()
        var i = java.util.Arrays.binarySearch(ks, lo.toLong()).let { if (it < 0) -it - 1 else it }
        var total = 0; var above = 0
        while (i < ks.size && ks[i] <= hi) {
            total++
            if (p95[ks[i]]!! >= threshDb) above++
            i++
        }
        return if (total == 0) null else above.toDouble() / total
    }

    /** This spot's learned noise floor over a band (20th percentile of the per-bin medians). */
    fun floor(loHz: Double, hiHz: Double): Double? {
        val key = loHz.toLong() to hiHz.toLong()
        floors[key]?.let { return it }
        val v = p50.filter { it.key >= loHz && it.key <= hiHz }.values.sorted()
        if (v.isEmpty()) return null
        return v[v.size / 5].also { floors[key] = it }
    }

    private var p50FloorCache: Double? = null
    val p50Floor: Double
        get() = p50FloorCache ?: p50.values.sorted().let { if (it.isEmpty()) -200.0 else it[it.size / 5] }.also { p50FloorCache = it }

    companion object { const val ADAPT_STEP_DB = 0.02 }
}

class Block(val lo: Double, val hi: Double, val peakDb: Double, val peakHz: Double, val excessDb: Double, val meanDb: Double = peakDb) {
    val width get() = hi - lo
    val centre get() = (lo + hi) / 2
    val crestDb get() = peakDb - meanDb
}

/** Zero-boxing O(n) average Quickselect percentile on a primitive DoubleArray (0.0 <= frac <= 1.0). */
fun percentile(values: DoubleArray, frac: Double): Double {
    if (values.isEmpty()) return 0.0
    if (values.size == 1) return values[0]
    val a = values.copyOf()
    val target = (a.size * frac).toInt().coerceIn(0, a.size - 1)
    var lo = 0
    var hi = a.size - 1
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        // Median-of-three pivot avoids worst-case O(n^2) on already-sorted sweeps
        if (a[mid] < a[lo]) { val t = a[lo]; a[lo] = a[mid]; a[mid] = t }
        if (a[hi] < a[lo]) { val t = a[lo]; a[lo] = a[hi]; a[hi] = t }
        if (a[mid] < a[hi]) { val t = a[mid]; a[mid] = a[hi]; a[hi] = t }
        val pivot = a[hi]
        var i = lo
        for (j in lo until hi) {
            if (a[j] <= pivot) {
                val t = a[i]; a[i] = a[j]; a[j] = t
                i++
            }
        }
        val t = a[i]; a[i] = a[hi]; a[hi] = t
        when {
            i == target -> return a[i]
            i < target -> lo = i + 1
            else -> hi = i - 1
        }
    }
    return a[lo]
}

/** Contiguous runs of bins at least [onDb] above [ref] (gaps of <= gapBins tolerated; frequency gaps break runs). */
fun blocks(f: DoubleArray, p: DoubleArray, ref: DoubleArray, binHz: Double, onDb: Double, gapBins: Int = 1): List<Block> {
    val out = ArrayList<Block>()
    var start = -1
    var lastOn = -1
    val maxGapHz = (gapBins + 1.5) * binHz
    val accF = ArrayList<Double>(); val accP = ArrayList<Double>(); val accE = ArrayList<Double>()
    fun mk() {
        var pk = 0
        for (k in accP.indices) if (accP[k] > accP[pk]) pk = k
        out.add(Block(accF.first() - binHz / 2, accF.last() + binHz / 2, accP[pk], accF[pk], accE.average(), accP.average()))
        accF.clear(); accP.clear(); accE.clear()
    }
    for (i in f.indices) {
        val on = p[i] - ref[i] >= onDb
        if (on) {
            val freqGap = lastOn != -1 && (f[i] - f[lastOn] > maxGapHz)
            if (start == -1 || (lastOn != -1 && (i - lastOn > gapBins + 1 || freqGap))) {
                if (accF.isNotEmpty()) mk()
                start = i
            }
            accF.add(f[i]); accP.add(p[i]); accE.add(p[i] - ref[i])
            lastOn = i
        } else if (start != -1 && lastOn != -1 && (i - lastOn > gapBins || f[i] - f[lastOn] > maxGapHz)) {
            mk(); start = -1; lastOn = -1
        }
    }
    if (accF.isNotEmpty()) mk()
    return out
}

/**
 * 5 MHz slice indices (from [originHz]) lit by a sweep receiver artefact: the same partial pattern repeated in
 * 3+ consecutive 20 MHz tuning steps (a strong nearby signal imaged into the same slices of every step).
 */
fun combArtefactSlices(f: DoubleArray, p: DoubleArray, floor: Double, originHz: Double, litDb: Double = 10.0): List<Int> {
    val slices = java.util.TreeMap<Int, MutableList<Double>>()
    for (i in f.indices) slices.getOrPut(Math.floorDiv(Math.floor(f[i] - originHz).toLong(), 5_000_000L).toInt()) { ArrayList() }.add(p[i])
    val steps = java.util.TreeMap<Int, BooleanArray>()
    for ((j, v) in slices) {
        val med = v.sorted()[v.size / 2]
        steps.getOrPut(Math.floorDiv(j, 4)) { BooleanArray(4) }[Math.floorMod(j, 4)] = med - floor >= litDb
    }
    val counts = LinkedHashMap<List<Boolean>, MutableList<Int>>()
    for ((st, pat) in steps) if (pat.any { it } && !pat.all { it }) counts.getOrPut(pat.toList()) { ArrayList() }.add(st)
    var bestPat: List<Boolean>? = null
    var bestRun: List<Int> = emptyList()
    for ((pat, stList) in counts) {
        if (stList.size < 3) continue
        val sorted = stList.sorted()
        var runStart = 0
        for (i in 1..sorted.size) {
            if (i == sorted.size || sorted[i] != sorted[i - 1] + 1) {
                val len = i - runStart
                if (len >= 3 && len > bestRun.size) {
                    bestRun = sorted.subList(runStart, i)
                    bestPat = pat
                }
                runStart = i
            }
        }
    }
    val pat = bestPat ?: return emptyList()
    val comb = bestRun.toMutableSet()
    var grew = true
    while (grew) {
        grew = false
        for ((st, lit) in steps) {
            if (st !in comb && (st - 1 in comb || st + 1 in comb) && (0 until 4).all { !pat[it] || lit[it] }) { comb.add(st); grew = true }
        }
    }
    return comb.sorted().flatMap { st -> (0 until 4).filter { pat[it] }.map { st * 4 + it } }
}

/** The scanned Wi-Fi channel (centre, width MHz) that fully contains this block, if any. */
fun insideKnownWifi(centreMHz: Double, widthMHz: Double, known: List<Pair<Double, Double>>): Pair<Double, Double>? =
    known.firstOrNull { (c, w) -> centreMHz - widthMHz / 2 >= c - w / 2 - 1.0 && centreMHz + widthMHz / 2 <= c + w / 2 + 1.0 }

fun threatLevelFromScore(score: Int) = when {
    score >= 85 -> "CRITICAL"
    score >= 68 -> "HIGH"
    score >= 45 -> "MODERATE"
    else -> "LOW"
}

fun combineThreatScore(weights: List<Double>, penalties: List<Double> = emptyList()): Pair<Int, String> {
    var rem = 1.0
    for (w in weights) rem *= (1.0 - w.coerceIn(0.0, 0.98))
    val p = (1.0 - rem) - penalties.sum()
    val score = pyRound(p * 100).toInt().coerceIn(0, 100)
    return score to threatLevelFromScore(score)
}

/** Deterministic 16-bit FNV-1a RF fingerprint over quantised spectral traits (same IDs as Sentinel). */
fun rfFingerprint(kind: String, bandKey: String, centreMHz: Double, widthMHz: Double, centreStep: Double = 5.0, widthStep: Double = 5.0): String {
    val qc = pyRound(centreMHz / maxOf(0.05, centreStep))
    val qw = pyRound(widthMHz / maxOf(0.05, widthStep))
    var h = 0x811C9DC5L
    for (b in "$kind|$bandKey|$qc|$qw".toByteArray(Charsets.UTF_8)) {
        h = h xor (b.toLong() and 0xFF)
        h = (h * 0x01000193L) and 0xFFFFFFFFL
    }
    val h16 = ((h ushr 16) xor h) and 0xFFFF
    return "FP:%04X".format(h16)
}

data class Assessment(
    val mostLikely: String,
    val likelihood: String,
    val alsoPossible: List<String>,
    val evidenceFor: List<String>,
    val evidenceAgainst: List<String>,
    val howToConfirm: List<String>,
    val threatScore: Int,
)

class Finding(
    val key: String,
    val kind: String,
    var title: String,
    var detail: String,
    var tier: Tier,
    var confidence: Double,
    val freqMHz: Double,
    val strengthDb: Double,
    val t: Double,
    var lat: Double? = null,
    var lon: Double? = null,
    val fingerprintId: String = "",
    var protocol: String = "",
    val manufacturer: String = "",
    val deviceId: String = "",
    var threatScore: Int = 0,
    var threatLevel: String = "",
    val threatFactors: MutableList<String> = mutableListOf(),
    var assessment: Assessment? = null,
) {
    init {
        if (threatScore == 0 && confidence > 0) threatScore = pyRound(confidence * 100).toInt().coerceIn(0, 100)
        if (threatLevel.isEmpty()) threatLevel = threatLevelFromScore(threatScore)
    }
}
