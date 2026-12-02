package com.hunt.core.detect

import com.hunt.core.hackrf.Sweep
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

private fun f0(x: Double) = String.format("%.0f", x)
private fun f1(x: Double) = String.format("%.1f", x)

/**
 * Physics-grounded detector for High-Power Microwave (HPM) pulsed RF bursts, target-acquisition /
 * tracking radar sweeps, and sudden high-power RF frontend overload transients in the L / S / C
 * radar & HPM bands (1.215–1.4, 2.7–3.5, and 5.25–5.65 GHz — cleanly outside 2.45 GHz ISM / kitchen
 * microwaves and consumer cellular downlinks, and masked against visible 5 GHz DFS Wi-Fi).
 *
 * Honest physical scope:
 *  - Detects sub-6 GHz pulsed RF / HPM bursts, periodic acquisition/tracking radars (used to cue both
 *    HPM and High-Energy Laser systems), and sudden transient broadband overload shocks.
 *  - Cannot directly receive optical laser beams (~1 µm HEL), 95 GHz mmWave (ADS), or X/Ku-band
 *    (>6 GHz) HPM main beams on a 1–6 GHz HackRF; for those platforms Hunt watches their sub-6 GHz
 *    cueing radar, C2 links, and defense-subsystem fingerprints.
 */
class DirectedEnergyDetector {
    companion object {
        val BANDS: List<Triple<String, Double, Double>> = listOf(
            Triple("l_band", 1215e6, 1400e6),   // L-band radar & pulsed HPM (above 1090/1150 MHz ADS-B/DME)
            Triple("s_band", 2700e6, 3500e6),   // S-band AESA/C-UAS tracking radar & HPM (above 2.45 ISM & B7 LTE)
            Triple("c_band", 5250e6, 5650e6),   // C-band tactical radar & HPM (masked against visible DFS Wi-Fi)
        )

        const val HPM_WINDOW_S = 15.0
        const val HPM_MIN_EXCESS_DB = 20.0
        const val HPM_LOUD_EXCESS_DB = 30.0
        const val HPM_MAX_WIDTH_HZ = 40e6
        const val HPM_MIN_HITS = 3
        const val HPM_LOUD_HITS = 5
        const val HPM_MIN_SPAN_S = 3.0

        const val RADAR_WINDOW_S = 25.0
        const val RADAR_MIN_EXCESS_DB = 14.0
        const val RADAR_MAX_WIDTH_HZ = 12e6
        const val RADAR_MIN_ONSETS = 4
        const val RADAR_MIN_GAP_S = 0.6
        const val RADAR_MIN_PERIOD_S = 0.8
        const val RADAR_MAX_PERIOD_S = 12.0
        const val RADAR_MAX_CV = 0.35

        const val SHOCK_WINDOW_S = 20.0
        const val SHOCK_FLOOR_DB = 18.0
        const val SHOCK_LOUD_DB = 26.0
        const val SHOCK_HOT_RATIO = 0.60
        const val SHOCK_RECOVER_DB = 8.0
        const val GAP_RESET_S = 4.0

        private fun bandLabel(key: String) = when (key) {
            "l_band" -> "L-band 1.2–1.4 GHz"
            "s_band" -> "S-band 2.7–3.5 GHz"
            "c_band" -> "C-band 5.25–5.65 GHz"
            else -> key
        }
    }

    private class BurstSample(val t: Double, val on: Boolean, val excessDb: Double, val peakDb: Double, val widthHz: Double, val crestDb: Double, val centreHz: Double)
    private class ShockEvent(val t: Double, val jumpDb: Double, val hotRatio: Double)

    private val clusters = HashMap<String, ArrayDeque<BurstSample>>()
    private val radarOnsets = HashMap<String, ArrayDeque<Double>>()
    private val radarWasOn = HashMap<String, Boolean>()
    private val shockEvents = HashMap<String, ArrayDeque<ShockEvent>>()
    private val bandWasShocked = HashMap<String, Boolean>()
    private val lastT = HashMap<String, Double>()

    /** Wi-Fi channels the phone can see right now: (centre MHz, width MHz). */
    var knownWifi: List<Pair<Double, Double>> = emptyList()

    fun reset() {
        clusters.clear()
        radarOnsets.clear()
        radarWasOn.clear()
        shockEvents.clear()
        bandWasShocked.clear()
        lastT.clear()
    }

    private fun resetBand(bandKey: String) {
        clusters.keys.removeAll { it.startsWith("$bandKey:") }
        radarOnsets.keys.removeAll { it.startsWith("$bandKey:") }
        radarWasOn.keys.removeAll { it.startsWith("$bandKey:") }
        shockEvents.remove(bandKey)
        bandWasShocked.remove(bandKey)
    }

    fun update(s: Sweep, base: Baseline): List<Finding> {
        val out = ArrayList<Finding>()
        val shockedThisSweep = ArrayList<Triple<String, Double, Double>>() // bandKey, jumpDb, hotRatio

        for ((bandKey, lo, hi) in BANDS) {
            val (f, p) = s.band(lo, hi)
            if (f.size < 10) continue
            if (s.t - (lastT[bandKey] ?: s.t) > GAP_RESET_S) resetBand(bandKey)
            lastT[bandKey] = s.t

            val floor = percentile(p, 0.2)
            val ref = DoubleArray(f.size) { base.ref(f[it], floor + 3.0) }
            val exc = DoubleArray(f.size) { p[it] - ref[it] }

            // 1. Sudden transient broadband RF overload / HPM frontend shock
            if (base.ready) {
                val ref20 = percentile(ref, 0.2)
                val jump = floor - ref20
                val hotRatio = exc.count { it >= 12.0 }.toDouble() / f.size
                val isShock = jump >= SHOCK_FLOOR_DB && hotRatio >= SHOCK_HOT_RATIO
                if (isShock) shockedThisSweep += Triple(bandKey, jump, hotRatio)

                val was = bandWasShocked[bandKey] ?: false
                val evs = shockEvents.getOrPut(bandKey) { ArrayDeque() }
                if (isShock && !was) {
                    evs.addLast(ShockEvent(s.t, jump, hotRatio))
                    bandWasShocked[bandKey] = true
                } else if (!isShock && jump < SHOCK_RECOVER_DB) {
                    bandWasShocked[bandKey] = false
                }
                while (evs.isNotEmpty() && s.t - evs.first().t > SHOCK_WINDOW_S) evs.removeFirst()

                if (evs.size >= 2) {
                    val maxJump = evs.maxOf { it.jumpDb }
                    val maxHot = evs.maxOf { it.hotRatio }
                    val tier = if (maxJump >= SHOCK_LOUD_DB) Tier.LOUD else Tier.NOTIFY
                    val (sc, lvl) = combineThreatScore(listOf(if (tier == Tier.LOUD) 0.78 else 0.58, 0.48))
                    val midMHz = pyRound((lo + hi) / 2e6, 1)
                    out += Finding(
                        key = "dew-shock-$bandKey",
                        kind = "rf_frontend_shock",
                        title = "Repeated high-power RF transient shock (${bandLabel(bandKey)})",
                        detail = "${evs.size} sudden RF floor surges (up to +${f0(maxJump)} dB across ${f0(maxHot * 100)}% of band) " +
                            "with recovery between pulses. Consistent with high-power pulsed microwave (HPM) transients, nearby high-power radar, or frontend overload.",
                        tier = tier,
                        confidence = if (tier == Tier.LOUD) 0.86 else 0.72,
                        freqMHz = midMHz,
                        strengthDb = pyRound(floor, 1),
                        t = s.t,
                        fingerprintId = rfFingerprint("rf_frontend_shock", bandKey, midMHz, (hi - lo) / 1e6, 20.0, 20.0),
                        protocol = "Pulsed High-Power RF Overload",
                        manufacturer = "High-Power RF / HPM Transient",
                        deviceId = "RF Shock (${bandLabel(bandKey)})",
                        threatScore = sc,
                        threatLevel = lvl,
                        threatFactors = mutableListOf(
                            "+${evs.size} transient broadband floor surges in ${SHOCK_WINDOW_S.toInt()}s",
                            "+Peak floor jump +${f0(maxJump)} dB (${f0(maxHot * 100)}% band saturation)",
                            "+Recovered between pulses (pulsed transient, not steady drift)",
                        ),
                    )
                }
            }

            // Mask HackRF comb artefacts, 5.64-5.65 GHz IF artefact zone, and known 5 GHz Wi-Fi channels
            val comb = combArtefactSlices(f, p, floor, lo).toHashSet()
            val wifiSpans = if (bandKey == "c_band" && knownWifi.isNotEmpty()) {
                knownWifi.map { (c, w) -> (c - w / 2 - 1.5) * 1e6 to (c + w / 2 + 1.5) * 1e6 }
            } else emptyList()
            val maskedRef = DoubleArray(f.size) { i ->
                val slice = Math.floorDiv(Math.floor(f[i] - lo).toLong(), 5_000_000L).toInt()
                val inIfZone = f[i] in 5638e6..5652e6
                val inWifi = wifiSpans.any { f[i] >= it.first && f[i] <= it.second }
                if (slice in comb || inIfZone || inWifi) p[i] + 99.0 else ref[i]
            }

            val blks = blocks(f, p, maskedRef, s.binHz, RADAR_MIN_EXCESS_DB)
                .filter { insideKnownWifi(it.centre / 1e6, it.width / 1e6, knownWifi) == null }

            // Group blocks into 5 MHz frequency buckets (max 1 strongest block per bucket per sweep).
            val bestByBucket = LinkedHashMap<String, Block>()
            val seenRadarBuckets = HashSet<String>()
            for (b in blks) {
                if (b.width > HPM_MAX_WIDTH_HZ) continue
                val bucketMHz = pyRound(b.centre / 5e6) * 5L
                val key = "$bandKey:$bucketMHz"
                val prev = bestByBucket[key]
                if (prev == null || b.excessDb > prev.excessDb) bestByBucket[key] = b
                if (b.width <= RADAR_MAX_WIDTH_HZ) seenRadarBuckets += key
            }
            for ((key, b) in bestByBucket) {
                val q = clusters.getOrPut(key) { ArrayDeque() }
                q.addLast(BurstSample(s.t, on = b.excessDb >= HPM_MIN_EXCESS_DB, excessDb = b.excessDb, peakDb = b.peakDb, widthHz = b.width, crestDb = b.crestDb, centreHz = b.centre))

                // Periodic radar onset tracking (narrow-to-moderate bursts >= 14 dB)
                if (key in seenRadarBuckets) {
                    val wasOn = radarWasOn[key] ?: false
                    val onsets = radarOnsets.getOrPut(key) { ArrayDeque() }
                    if (!wasOn && (onsets.isEmpty() || s.t - onsets.last() >= RADAR_MIN_GAP_S)) {
                        onsets.addLast(s.t)
                    }
                    radarWasOn[key] = true
                }
            }

            // Record OFF samples for tracked clusters that went quiet this sweep (needed to prove pulsed duty cycle)
            for ((key, q) in clusters) {
                if (!key.startsWith("$bandKey:")) continue
                if (key !in bestByBucket) {
                    q.addLast(BurstSample(s.t, on = false, excessDb = 0.0, peakDb = floor, widthHz = 0.0, crestDb = 0.0, centreHz = 0.0))
                }
                if (key !in seenRadarBuckets) radarWasOn[key] = false
                while (q.isNotEmpty() && s.t - q.first().t > HPM_WINDOW_S) q.removeFirst()
            }
            for ((key, onsets) in radarOnsets) {
                if (!key.startsWith("$bandKey:")) continue
                if (key !in seenRadarBuckets) radarWasOn[key] = false
                while (onsets.isNotEmpty() && s.t - onsets.first() > RADAR_WINDOW_S) onsets.removeFirst()
            }

            // 2. Evaluate pulsed high-power RF / HPM bursts
            val emittedHpmKeys = HashSet<String>()
            for ((key, q) in clusters) {
                if (!key.startsWith("$bandKey:")) continue
                val hits = q.filter { it.on }
                if (hits.size < HPM_MIN_HITS) continue
                val span = hits.last().t - hits.first().t
                if (span < HPM_MIN_SPAN_S) continue

                val offCount = q.count { !it.on && it.excessDb < 6.0 }
                val duty = hits.size.toDouble() / q.size.coerceAtLeast(1)
                val maxExcess = hits.maxOf { it.excessDb }
                val maxCrest = hits.maxOf { it.crestDb }
                // Require genuinely pulsed / intermittent character (turns off between bursts), OR extreme high-crest peak
                val isPulsed = (offCount >= 1 && duty <= 0.85) || (maxExcess >= 32.0 && maxCrest >= 8.0)
                if (!isPulsed) continue

                val centreMHz = pyRound(hits.map { it.centreHz }.average() / 1e6, 1)
                val widthMHz = pyRound(max(0.5, hits.map { it.widthHz }.average() / 1e6), 1)
                val peakDb = pyRound(hits.maxOf { it.peakDb }, 1)
                val tier = if (maxExcess >= HPM_LOUD_EXCESS_DB && hits.size >= HPM_LOUD_HITS) Tier.LOUD else Tier.NOTIFY
                val (sc, lvl) = combineThreatScore(listOf(if (tier == Tier.LOUD) 0.72 else 0.50, if (maxCrest >= 6.0) 0.42 else 0.25))
                emittedHpmKeys += key
                out += Finding(
                    key = "dew-hpm-$key",
                    kind = "hpm_pulse",
                    title = "Pulsed high-power RF burst (${f1(centreMHz)} MHz · ${bandLabel(bandKey)})",
                    detail = "${hits.size} high-power pulsed bursts over ${f0(span)}s (peak +${f0(maxExcess)} dB above baseline, " +
                        "width ${f1(widthMHz)} MHz, duty ${f0(duty * 100)}%). Seen in pulsed S/C/L-band radar or HPM directed-energy emitters.",
                    tier = tier,
                    confidence = if (tier == Tier.LOUD) 0.84 else 0.68,
                    freqMHz = centreMHz,
                    strengthDb = peakDb,
                    t = s.t,
                    fingerprintId = rfFingerprint("hpm_pulse", bandKey, centreMHz, widthMHz, 5.0, 2.0),
                    protocol = "Pulsed High-Power RF / HPM",
                    manufacturer = "Pulsed RF (${bandLabel(bandKey)})",
                    deviceId = "Pulsed RF ${f1(centreMHz)} MHz",
                    threatScore = sc,
                    threatLevel = lvl,
                    threatFactors = mutableListOf(
                        "+${hits.size} pulsed bursts over ${f0(span)}s (${f0(duty * 100)}% duty)",
                        "+Peak +${f0(maxExcess)} dB above baseline in ${bandLabel(bandKey)}",
                        "+Outside consumer Wi-Fi & 2.45 GHz ISM bands",
                    ),
                )
            }

            // 3. Evaluate periodic acquisition / tracking radar sweeps
            for ((key, onsets) in radarOnsets) {
                if (!key.startsWith("$bandKey:") || onsets.size < RADAR_MIN_ONSETS) continue
                val dts = (1 until onsets.size).map { onsets[it] - onsets[it - 1] }
                val meanDt = dts.average()
                if (meanDt < RADAR_MIN_PERIOD_S || meanDt > RADAR_MAX_PERIOD_S) continue
                val variance = dts.map { (it - meanDt) * (it - meanDt) }.average()
                val cv = sqrt(variance) / meanDt
                if (cv > RADAR_MAX_CV) continue

                val q = clusters[key] ?: continue
                val activeHits = q.filter { it.excessDb >= RADAR_MIN_EXCESS_DB }
                if (activeHits.isEmpty()) continue
                val centreMHz = pyRound(activeHits.map { it.centreHz }.average() / 1e6, 1)
                val widthMHz = pyRound(max(0.5, activeHits.map { it.widthHz }.average() / 1e6), 1)
                val maxExcess = activeHits.maxOf { it.excessDb }
                val peakDb = pyRound(activeHits.maxOf { it.peakDb }, 1)
                val (sc, lvl) = combineThreatScore(listOf(0.54, if (cv <= 0.15) 0.45 else 0.28))
                out += Finding(
                    key = "dew-radar-$key",
                    kind = "radar_sweep",
                    title = "Periodic radar sweep (${f1(centreMHz)} MHz · every ${f1(meanDt)}s)",
                    detail = "${onsets.size} periodic radar illuminations at ${f1(centreMHz)} MHz (${bandLabel(bandKey)}), " +
                        "scan interval ${f1(meanDt)}s (jitter ${f0(cv * 100)}%, +${f0(maxExcess)} dB). " +
                        "Could be airport/weather/marine radar or a C-UAS / directed-energy acquisition radar.",
                    tier = Tier.NOTIFY,
                    confidence = if (cv <= 0.15) 0.80 else 0.66,
                    freqMHz = centreMHz,
                    strengthDb = peakDb,
                    t = s.t,
                    fingerprintId = rfFingerprint("radar_sweep", bandKey, centreMHz, widthMHz, 5.0, 2.0),
                    protocol = "Periodic Acquisition / Tracking Radar",
                    manufacturer = "Radar (${bandLabel(bandKey)})",
                    deviceId = "Radar ${f1(centreMHz)} MHz (${f1(meanDt)}s)",
                    threatScore = sc,
                    threatLevel = lvl,
                    threatFactors = mutableListOf(
                        "+Periodic scan interval ${f1(meanDt)}s across ${onsets.size} sweeps (CV ${f0(cv * 100)}%)",
                        "+Signal +${f0(maxExcess)} dB above baseline in ${bandLabel(bandKey)}",
                        "+Radar cueing is required by both HPM and High-Energy Laser systems",
                    ),
                )
            }
        }

        // Multi-band simultaneous RF shock (strongest indicator of wideband HPM/EMP or massive local RF overload)
        if (shockedThisSweep.size >= 2) {
            val bandsText = shockedThisSweep.joinToString(" + ") { bandLabel(it.first) }
            val maxJump = shockedThisSweep.maxOf { it.second }
            val (sc, lvl) = combineThreatScore(listOf(0.84, 0.62))
            out += Finding(
                key = "dew-shock-multiband",
                kind = "rf_frontend_shock",
                title = "Multi-band high-power RF shock (${shockedThisSweep.size} bands)",
                detail = "Simultaneous RF floor surge up to +${f0(maxJump)} dB across $bandsText. " +
                    "Indicates extreme nearby wideband pulsed RF / HPM energy or severe receiver front-end saturation.",
                tier = Tier.LOUD,
                confidence = 0.90,
                freqMHz = 2700.0,
                strengthDb = pyRound(maxJump, 1),
                t = s.t,
                fingerprintId = "dew:shock:multiband",
                protocol = "Multi-Band High-Power RF Shock",
                manufacturer = "Wideband High-Power RF",
                deviceId = "Multi-Band RF Shock",
                threatScore = sc,
                threatLevel = lvl,
                threatFactors = mutableListOf(
                    "+Simultaneous +${f0(maxJump)} dB overload across ${shockedThisSweep.size} non-adjacent bands",
                    "+Bands hit: $bandsText",
                ),
            )
        }

        // Prune stale clusters with no remaining active hits (prevents unbounded growth from OFF-only queues).
        clusters.entries.removeAll { (_, q) -> q.isEmpty() || q.none { it.excessDb >= RADAR_MIN_EXCESS_DB } }
        radarOnsets.entries.removeAll { it.value.isEmpty() }
        radarWasOn.keys.removeAll { it !in clusters && it !in radarOnsets }
        return out
    }
}
