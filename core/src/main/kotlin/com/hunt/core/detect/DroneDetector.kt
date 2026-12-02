package com.hunt.core.detect

import com.hunt.core.hackrf.Sweep
import kotlin.math.max

private class Seen(val t: Double, val blocks: List<Block>, val on: BooleanArray, val excess: DoubleArray, val power: DoubleArray, val artefact: Boolean)

private fun f0(x: Double) = String.format("%.0f", x)
private fun f1(x: Double) = String.format("%.1f", x)

/**
 * 2.4/5.8 GHz drone video links, analog FPV video carriers, 900 MHz / 2.4 GHz control, ISM trackers,
 * broadband jamming and sweep artefacts. Port of sentinel/detect.py DroneDetector (the reference).
 */
class DroneDetector {
    companion object {
        const val WINDOW_S = 8.0
        const val WIDE_MIN_HZ = 5e6
        const val LINK_MIN_HZ = 8e6
        const val LINK_OCC = 0.6
        const val LINK_EXCESS_DB = 10.0
        const val LINK_LASTING_S = 10.0
        const val NARROW_MAX_HZ = 1.0e6
        const val ON_DB = 7.0
        const val GAP_RESET_S = 5.0
        const val MIN_SPAN_S = 4.0
        const val FPV_LASTING_S = 10.0
        const val JAMMER_LASTING_S = 3.0
        const val ARTEFACT_MIN_PRESENCE = 0.2
    }

    private val hist = HashMap<String, ArrayDeque<Seen>>().apply { Bands.subbands.forEach { put(it.first, ArrayDeque()) } }
    private val freqsLen = HashMap<String, Int>()
    private val hopSince = HashMap<String, Double?>()
    private val linkSince = LinkedHashMap<String, Double>()
    private val fpvSince = LinkedHashMap<String, Double>()
    private val jammerSince = HashMap<String, Double?>()
    private val lastT = HashMap<String, Double>()
    /** Wi-Fi channels the phone can see right now: (centre MHz, width MHz). */
    var knownWifi: List<Pair<Double, Double>> = emptyList()

    fun reset() {
        for (name in hist.keys) resetBand(name)
        freqsLen.clear()
        lastT.clear()
    }

    private fun resetBand(name: String) {
        hist[name]!!.clear()
        hopSince[name] = null
        jammerSince[name] = null
        linkSince.keys.removeAll { it.startsWith("link-$name-") }
        if (name == "5g8") fpvSince.keys.removeAll { it.startsWith("fpv-") }
    }

    fun update(s: Sweep, base: Baseline): List<Finding> {
        val out = ArrayList<Finding>()
        for ((name, lo, hi) in Bands.subbands) {
            val (f, p) = s.band(lo, hi)
            if (f.isEmpty()) continue
            val expectedLen = freqsLen[name]
            // Skip partial/truncated sweeps (e.g. USB glitch) instead of wiping rolling history.
            if (expectedLen != null && f.size < (expectedLen * 0.8).toInt()) continue
            if (s.t - (lastT[name] ?: s.t) > GAP_RESET_S) resetBand(name)
            lastT[name] = s.t
            val floor = percentile(p, 0.2)
            val ref = DoubleArray(f.size) { base.ref(f[it], floor + 3.0) }
            val exc = DoubleArray(f.size) { p[it] - ref[it] }
            val on = BooleanArray(f.size) { exc[it] >= ON_DB }
            val comb = combArtefactSlices(f, p, floor, lo)
            var masked = comb.isNotEmpty()
            if (comb.isNotEmpty()) {
                val cs = comb.toHashSet()
                for (i in f.indices) if (Math.floorDiv(Math.floor(f[i] - lo).toLong(), 5_000_000L).toInt() in cs) { on[i] = false; exc[i] = 0.0 }
            }
            // Measure jammer saturation BEFORE knownWifi masking (otherwise a barrage jammer over Wi-Fi channels gets masked out).
            val rawHotRatio = exc.count { it >= 10.0 }.toDouble() / f.size
            if (knownWifi.isNotEmpty()) {
                val spans = knownWifi.map { (c, w) -> (c - w / 2 - 1.0) * 1e6 to (c + w / 2 + 1.0) * 1e6 }
                for (i in f.indices) if (on[i] && spans.any { f[i] >= it.first && f[i] <= it.second }) { on[i] = false; exc[i] = 0.0; masked = true }
            }
            val maskedRef = if (masked) DoubleArray(f.size) { if (on[it] || exc[it] != 0.0) ref[it] else p[it] + 99.0 } else ref
            val blks = blocks(f, p, maskedRef, s.binHz, ON_DB).filter { insideKnownWifi(it.centre / 1e6, it.width / 1e6, knownWifi) == null }
            val h = hist[name]!!
            if (expectedLen != null && expectedLen != f.size) h.clear()
            freqsLen[name] = f.size
            h.addLast(Seen(s.t, blks, on, exc, p, comb.isNotEmpty()))
            while (h.isNotEmpty() && s.t - h.first().t > WINDOW_S) h.removeFirst()
            out += artefact(name, lo, hi, h, s.t)
            if (base.ready && f.size >= 20) {
                val ref20 = percentile(ref, 0.2)
                if (floor - ref20 >= 12.0 && rawHotRatio >= 0.7) {
                    if (jammerSince[name] == null) jammerSince[name] = s.t
                } else jammerSince[name] = null
                val js = jammerSince[name]
                if (js != null && s.t - js >= JAMMER_LASTING_S) {
                    val label = bandLabel(name)
                    val (sc, lvl) = combineThreatScore(listOf(0.75, 0.52))
                    out += Finding("jammer-$name", "rf_jammer", "Broadband RF noise floor surge ($label)",
                        "Subband noise floor jumped +${f0(floor - ref20)} dB above baseline across ${f0(rawHotRatio * 100)}% of bins. " +
                            "Indicates broadband RF jamming, barrage interference, or receiver frontend overload.",
                        Tier.LOUD, 0.88, pyRound((lo + hi) / 2e6, 1), pyRound(floor, 1), s.t,
                        fingerprintId = rfFingerprint("rf_jammer", name, (lo + hi) / 2e6, (hi - lo) / 1e6, 20.0, 20.0),
                        protocol = "Broadband RF Jammer", manufacturer = "Broadband Barrage", deviceId = "Barrage Jammer ($label)",
                        threatScore = sc, threatLevel = lvl,
                        threatFactors = mutableListOf("+Noise floor surge +${f0(floor - ref20)} dB", "+${f0(rawHotRatio * 100)}% subband saturation"))
                }
            }
            if (name == "2g4" || name == "5g8") {
                out += link(name, h, f, s.binHz, s.t)
                out += hopper(name, h, s.t)
            }
            if (name == "2g4") out += rc2g4(h, s.t)
            if (name == "5g8") out += fpv(h, s.t)
            if (name == "900") {
                out += rc900(h, s.t)
                out += tracker900(h, s.t)
            }
        }
        val hasCtrl = out.any { it.kind == "rc_900" || it.kind == "rc_2g4" }
        val hasVid = out.any { (it.kind == "drone_link" || it.kind == "fpv_video") && it.tier == Tier.LOUD }
        if (hasCtrl && hasVid) {
            for (fd in out) {
                if ((fd.kind == "drone_link" || fd.kind == "fpv_video") && fd.tier == Tier.LOUD) {
                    fd.confidence = pyRound(minOf(0.98, fd.confidence + 0.06), 2)
                    fd.detail += " Correlated with simultaneous control/hopping activity."
                    if ("+Correlated RC + Video link" !in fd.threatFactors) fd.threatFactors += "+Correlated RC + Video link"
                    fd.threatScore = max(fd.threatScore, minOf(98, fd.threatScore + 8))
                    fd.threatLevel = threatLevelFromScore(fd.threatScore)
                } else if (fd.kind == "rc_900" || fd.kind == "rc_2g4") {
                    if (fd.tier == Tier.QUIET) fd.tier = Tier.NOTIFY
                    fd.confidence = max(fd.confidence, 0.72)
                    if ("+Correlated RC + Video link" !in fd.threatFactors) fd.threatFactors += "+Correlated RC + Video link"
                    fd.threatScore = max(fd.threatScore, 74)
                    fd.threatLevel = threatLevelFromScore(fd.threatScore)
                }
            }
        }
        return out
    }

    private fun bandLabel(name: String) = when (name) { "900" -> "900 MHz"; "2g4" -> "2.4 GHz"; "5g8" -> "5.8 GHz"; else -> name }

    private fun artefact(name: String, lo: Double, hi: Double, h: ArrayDeque<Seen>, now: Double): List<Finding> {
        if (h.isEmpty()) return emptyList()
        val presence = h.count { it.artefact }.toDouble() / h.size
        if (presence < ARTEFACT_MIN_PRESENCE) return emptyList()
        val band = bandLabel(name)
        return listOf(Finding("artefact-$name", "rx_artefact", "Receiver ghost signals ($band) — ignored",
            "Identical blocks repeat every 20 MHz across the $band sweep in ${f0(presence * 100)}% of recent sweeps. " +
                "That is the HackRF imaging a strong nearby signal (usually Wi-Fi right next to the antenna), not transmitters. " +
                "These bins are ignored for drone detection. Move the antenna away from the phone/router, or lower the LNA gain.",
            Tier.QUIET, 0.9, pyRound((lo + hi) / 2e6, 1), 0.0, now,
            fingerprintId = rfFingerprint("rx_artefact", name, 0.0, 20.0), protocol = "Receiver artefact",
            manufacturer = "HackRF (self)", deviceId = "Sweep image comb ($band)", threatScore = 0, threatLevel = "LOW",
            threatFactors = mutableListOf("-Repeats every 20 MHz tuning step (sweep artefact)", "-Not a transmitter")))
    }

    private fun hopper(name: String, h: ArrayDeque<Seen>, now: Double): List<Finding> {
        val wide = ArrayList<Pair<Double, Block>>()
        for (seen in h) for (b in seen.blocks) {
            if (b.width >= WIDE_MIN_HZ && !(name == "2g4" && b.width >= 14e6 && Bands.onWifiChannel(b.centre / 1e6, b.width / 1e6))) wide += seen.t to b
        }
        if (h.size < 5 || wide.isEmpty()) { hopSince[name] = null; return emptyList() }
        val centres = wide.map { pyRound(it.second.centre / 6e6) }.toSet()
        val span = (wide.maxOf { it.second.centre } - wide.minOf { it.second.centre }) / 1e6
        val offWifi = wide.filter { !Bands.near(it.second.centre / 1e6, Bands.wifiCentresMHz, 2.5) }
        val presence = wide.map { it.first }.toSet().size.toDouble() / h.size
        if (centres.size < 3 || span < 20.0 || offWifi.size < 0.5 * wide.size) { hopSince[name] = null; return emptyList() }
        val conf = minOf(0.95, 0.35 + 0.08 * centres.size + 0.3 * minOf(1.0, offWifi.size.toDouble() / max(1, wide.size)) - (if (presence > 0.95) 0.2 else 0.0))
        if (hopSince[name] == null) hopSince[name] = now
        val lasting = now - (hopSince[name] ?: now)
        val peakB = wide.maxByOrNull { it.second.peakDb }!!.second
        if (lasting < 5) return emptyList()
        val band = if (name == "2g4") "2.4 GHz" else "5.8 GHz"
        val maxW = wide.maxOf { it.second.width } / 1e6
        val finalConf = pyRound(minOf(conf, 0.5), 2)
        val (sc, lvl) = combineThreatScore(listOf(finalConf * 0.85))
        return listOf(Finding("drone-hop-$name", "hopping", "Hopping wideband bursts ($band)",
            "Bursts at ${centres.size} different centres in ${f0(WINDOW_S)} s, ${offWifi.size}/${wide.size} off the Wi-Fi channel grid, " +
                "widest ${f0(maxW)} MHz, lasting ${f0(lasting)} s. Busy Wi-Fi caught by the sweep looks like this too; on its own it is weak.",
            Tier.QUIET, finalConf, pyRound(peakB.centre / 1e6, 1), pyRound(peakB.peakDb, 1), now,
            fingerprintId = rfFingerprint("hopping", name, 0.0, maxW, 50.0, 8.0), protocol = "2.4G/5.8G FHSS Video",
            manufacturer = "FHSS Video/RC", deviceId = "FHSS Wideband Hopper ($band · ${centres.size} ch)",
            threatScore = sc, threatLevel = lvl, threatFactors = mutableListOf("+${centres.size} FHSS hop centres ($band)")))
    }

    private fun link(name: String, h: ArrayDeque<Seen>, f: DoubleArray, binHz: Double, now: Double): List<Finding> {
        val n = h.size
        if (n < 8 || h.last().t - h.first().t < MIN_SPAN_S) return emptyList()
        val occ = DoubleArray(f.size)
        val exsum = DoubleArray(f.size)
        for (seen in h) {
            if (seen.on.size != f.size) continue
            for (i in f.indices) if (seen.on[i]) { occ[i] += 1.0; exsum[i] += seen.excess[i] }
        }
        val regions = ArrayList<Pair<Int, Int>>()
        var start = -1
        var gap = 0
        for (i in 0..f.size) {
            val hot = i < f.size && occ[i] / n >= LINK_OCC
            if (hot) {
                if (start == -1) start = i
                gap = 0
            } else if (start != -1) {
                gap++
                if (gap > 1 || i == f.size) { regions += start to (i - gap); start = -1; gap = 0 }
            }
        }
        val out = ArrayList<Finding>()
        val live = HashSet<String>()
        val band = if (name == "2g4") "2.4 GHz" else "5.8 GHz"
        for ((a, b) in regions) {
            val width = (b - a + 1) * binHz
            if (width < LINK_MIN_HZ) continue
            val idx = (a..b).filter { occ[it] > 0 }
            val occMean = (a..b).sumOf { occ[it] } / (b - a + 1) / n
            val excess = idx.sumOf { exsum[it] / occ[it] } / idx.size
            if (excess < LINK_EXCESS_DB) continue
            val centre = (f[a] + f[b]) / 2
            val key = "link-$name-${pyRound(centre / 5e6)}"
            live += key
            val since = linkSince.getOrPut(key) { now - occMean * (now - h.first().t) }
            val lasting = now - since
            val onGrid = Bands.onWifiChannel(centre / 1e6, width / 1e6)
            val digitalFpv = name == "5g8" && width in 18e6..26e6 && Bands.near(centre / 1e6, Bands.fpvChannelsMHz, 3.0)
            val plausible = digitalFpv || Bands.inDroneVideoBand(centre / 1e6, width / 1e6)
            val tier: Tier; val conf: Double; val title: String; val why: String; val proto: String; val mfr: String; val devId: String
            val factors: MutableList<String>
            if (!onGrid && !plausible && lasting >= 3.0) {
                tier = Tier.QUIET; conf = 0.3
                title = "Wideband signal outside drone bands ($band)"
                why = "${f0(centre / 1e6)} MHz is outside the bands drone video links use here (DJI 2400–2483.5 / 5725–5850 MHz) " +
                    "and doesn't look like digital FPV. In 5650–5725 MHz this is Australian DFS Wi-Fi (ch 132–144) or a video sender."
                proto = "Wideband OFDM (non-drone band)"; mfr = "Wi-Fi / Generic"
                devId = "Wideband signal ${f0(centre / 1e6)} MHz (${f0(width / 1e6)} MHz) — likely Wi-Fi"
                factors = mutableListOf("+Continuous ${f0(width / 1e6)} MHz carrier", "-Outside drone video bands")
            } else if (onGrid) {
                tier = if (lasting >= LINK_LASTING_S * 3) Tier.NOTIFY else Tier.QUIET; conf = 0.45
                title = "Busy Wi-Fi channel or drone link ($band)"
                why = "Sits exactly on a Wi-Fi channel with a Wi-Fi width, so a heavily used Wi-Fi network is just as likely."
                proto = "Wi-Fi / Wideband Video"; mfr = "Wi-Fi / Generic"; devId = "Wideband OFDM (${f0(centre / 1e6)} MHz)"
                factors = mutableListOf("+Continuous ${f0(width / 1e6)} MHz carrier", "-On standard Wi-Fi channel grid")
            } else if (lasting < 3.0) {
                tier = Tier.QUIET; conf = 0.35
                title = "Brief wideband burst ($band)"
                why = "Short wideband burst (< 3 s); waiting to see if it persists like a continuous video downlink."
                proto = "Unconfirmed Wideband Burst"; mfr = "Unconfirmed"; devId = "Transient Burst (${f0(centre / 1e6)} MHz)"
                factors = mutableListOf("+Short ${f0(width / 1e6)} MHz burst (<3 s)")
            } else {
                tier = if (lasting >= LINK_LASTING_S) Tier.LOUD else Tier.QUIET
                conf = pyRound(minOf(0.92, 0.6 + 0.2 * occMean + 0.01 * (excess - LINK_EXCESS_DB)), 2)
                title = "Drone-style video link ($band)"
                why = "Not on the Wi-Fi channel grid. Fits a DJI OcuSync/O3/O4 video downlink (or other continuous wideband video)."
                if (digitalFpv) {
                    proto = "Walksnail/HDZero Digital FPV"; mfr = "Walksnail / HDZero"
                    devId = "Walksnail/HDZero VTX [${Bands.fpvChannelName(centre / 1e6) ?: "${f0(centre / 1e6)} MHz"}]"
                } else {
                    proto = "DJI OcuSync/O3/O4"; mfr = "DJI"
                    devId = "DJI OcuSync OFDM downlink · ${Bands.djiBwMode(width / 1e6)} MHz mode"
                }
                factors = mutableListOf("+Off-Wi-Fi ${f0(width / 1e6)} MHz OFDM video link", "+${f0(occMean * 100)}% duty cycle (${f0(lasting)} s)")
            }
            val recent = h.toList().takeLast(3).filter { it.power.size == f.size }
            val strongest = recent.maxOfOrNull { s -> (a..b).maxOf { s.power[it] } } ?: 0.0
            val (sc, lvl) = combineThreatScore(listOf(conf), if (onGrid) listOf(0.15) else emptyList())
            out += Finding(key, "drone_link", title,
                "${f0(width / 1e6)} MHz-wide signal at ${f0(centre / 1e6)} MHz, above this spot's normal in ${f0(occMean * 100)}% of sweeps, " +
                    "~${f0(excess)} dB stronger than usual, for ${f0(lasting)} s. $why",
                tier, conf, pyRound(centre / 1e6, 1), pyRound(strongest, 1), now,
                fingerprintId = rfFingerprint("drone_link", name, centre / 1e6, width / 1e6, 5.0, 5.0),
                protocol = proto, manufacturer = mfr, deviceId = devId, threatScore = sc, threatLevel = lvl, threatFactors = factors)
        }
        linkSince.keys.removeAll { it.startsWith("link-$name-") && it !in live }
        return out
    }

    private fun fpv(h: ArrayDeque<Seen>, now: Double): List<Finding> {
        if (h.size < 5 || h.last().t - h.first().t < MIN_SPAN_S) return emptyList()
        val counts = LinkedHashMap<Long, MutableList<Block>>()
        val sweepsWith = HashMap<Long, MutableSet<Int>>()
        h.forEachIndexed { idx, seen ->
            for (b in seen.blocks) {
                if (b.width in 8e6..35e6 && b.excessDb >= 10 && Bands.near(b.centre / 1e6, Bands.fpvChannelsMHz, 4.0)) {
                    val k = pyRound(b.centre / 4e6)
                    counts.getOrPut(k) { ArrayList() } += b
                    sweepsWith.getOrPut(k) { HashSet() } += idx
                }
            }
        }
        val out = ArrayList<Finding>()
        val live = HashSet<String>()
        for ((key, bl) in counts) {
            val presence = sweepsWith[key]!!.size.toDouble() / h.size
            val mhz = bl.sumOf { it.centre } / bl.size / 1e6
            val onWifi = Bands.near(mhz, Bands.wifiCentresMHz, 2.0)
            if (presence < (if (onWifi) 0.95 else 0.8)) continue
            val fkey = "fpv-${key * 4}"
            live += fkey
            val lasting = now - fpvSince.getOrPut(fkey) { now - presence * (now - h.first().t) }
            val conf = if (onWifi) 0.6 else if (lasting >= FPV_LASTING_S) 0.85 else 0.5
            val w = bl.sumOf { it.width } / bl.size / 1e6
            val ex = bl.sumOf { it.excessDb } / bl.size
            val (sc, lvl) = combineThreatScore(listOf(conf), if (onWifi) listOf(0.1) else emptyList())
            val ch = Bands.fpvChannelName(mhz) ?: "${f0(mhz)} MHz"
            out += Finding(fkey, "fpv_video", "Analog FPV video carrier ${f0(mhz)} MHz",
                "Continuous ~${f0(w)} MHz carrier on an FPV channel in ${f0(presence * 100)}% of sweeps, ${f0(ex)} dB above this spot's baseline" +
                    (if (onWifi) " (also a Wi-Fi channel — could be a busy Wi-Fi link)" else ""),
                if (conf >= 0.8) Tier.LOUD else Tier.QUIET, conf, pyRound(mhz, 1), pyRound(bl.maxOf { it.peakDb }, 1), now,
                fingerprintId = rfFingerprint("fpv_video", "5g8", mhz, w, 2.0, 4.0), protocol = "5.8G Analog FPV",
                manufacturer = "Analog FPV VTX", deviceId = "Analog FPV VTX [$ch · ${f0(mhz)} MHz]", threatScore = sc, threatLevel = lvl,
                threatFactors = mutableListOf("+FPV channel $ch", "+5.8 GHz FPV channel ${f0(mhz)} MHz (${f0(presence * 100)}% duty, ${f0(lasting)} s)"))
        }
        fpvSince.keys.removeAll { it !in live }
        return out
    }

    private fun rc900(h: ArrayDeque<Seen>, now: Double): List<Finding> {
        val hits = h.flatMap { s -> s.blocks.filter { it.width <= NARROW_MAX_HZ && it.centre in 915e6..928e6 && it.excessDb >= 10.0 } }
        val chans = hits.map { pyRound(it.centre / 0.5e6) }.toSet()
        if (h.size < 5 || chans.size < 8) return emptyList()
        val conf = pyRound(minOf(0.7, 0.3 + 0.03 * chans.size), 2)
        val (sc, lvl) = combineThreatScore(listOf(conf))
        val top = hits.maxByOrNull { it.peakDb }!!
        return listOf(Finding("rc-900", "rc_900", "900 MHz hopping control link",
            "Narrow bursts on ${chans.size} different channels in 915–928 MHz within ${f0(WINDOW_S)} s. Fits ELRS/Crossfire long-range drone control — " +
                "LoRa sensors and smart meters also hop here, so this alone is weak.",
            Tier.QUIET, conf, pyRound(top.centre / 1e6, 2), pyRound(top.peakDb, 1), now,
            fingerprintId = rfFingerprint("rc_900", "900", 921.5, 0.25, 5.0, 1.0), protocol = "ELRS/Crossfire 900M",
            manufacturer = "ExpressLRS / TBS / SiK", deviceId = "900M FHSS control/telemetry — ELRS · Crossfire · SiK (${chans.size} ch)",
            threatScore = sc, threatLevel = lvl, threatFactors = mutableListOf("+${chans.size} FHSS channels in 915–928 MHz")))
    }

    private fun rc2g4(h: ArrayDeque<Seen>, now: Double): List<Finding> {
        if (h.size < 6 || h.last().t - h.first().t < MIN_SPAN_S) return emptyList()
        val narrow = ArrayList<Block>()
        for (seen in h) {
            val wifiBlocks = seen.blocks.filter { it.width >= 8e6 && Bands.onWifiChannel(it.centre / 1e6, it.width / 1e6) }
            for (b in seen.blocks) {
                if (b.width in 0.5e6..4.0e6 && b.centre in 2402e6..2484e6 && b.excessDb >= 10.0 &&
                    !Bands.near(b.centre / 1e6, Bands.wifiCentresMHz, 3.0) &&
                    !Bands.near(b.centre / 1e6, Bands.bleAdvCentresMHz, 2.5) &&
                    wifiBlocks.none { kotlin.math.abs(it.centre - b.centre) <= 12e6 }) narrow += b
            }
        }
        if (narrow.isEmpty()) return emptyList()
        val centres = narrow.map { pyRound(it.centre / 1e6) }.toSet()
        val span = (narrow.maxOf { it.centre } - narrow.minOf { it.centre }) / 1e6
        if (centres.size < 6 || span < 15.0) return emptyList()
        val peak = narrow.maxByOrNull { it.peakDb }!!
        val (sc, lvl) = combineThreatScore(listOf(0.58))
        val medW = narrow.map { it.width }.sorted()[narrow.size / 2] / 1e6
        val (mfr, devId) = if (medW <= 1.25) "ExpressLRS / ImmersionRC / Spektrum" to "Narrow 2.4G FHSS controller — ELRS 2.4 · Ghost · DSMX class (${centres.size} ch)"
        else "DJI / FrSky" to "Wider 2.4G FHSS controller — DJI RC · FrSky class (${centres.size} ch)"
        return listOf(Finding("rc-2g4", "rc_2g4", "2.4 GHz RC controller hopping",
            "Narrow (~0.5–4 MHz) bursts across ${centres.size} channels in 2400–2484 MHz, peak ${f0(peak.peakDb)} dB. " +
                "Fits a ground RC controller uplink (ELRS 2.4G / FrSky / DJI RC).",
            Tier.QUIET, 0.58, pyRound(peak.centre / 1e6, 1), pyRound(peak.peakDb, 1), now,
            fingerprintId = rfFingerprint("rc_2g4", "2g4", 2442.0, 2.0, 20.0, 2.0), protocol = "2.4G FHSS RC Control",
            manufacturer = mfr, deviceId = devId, threatScore = sc, threatLevel = lvl,
            threatFactors = mutableListOf("+${centres.size} narrow FHSS RC channels (BLE excluded)")))
    }

    private fun tracker900(h: ArrayDeque<Seen>, now: Double): List<Finding> {
        if (h.size < 6) return emptyList()
        val hits = h.flatMap { s -> s.blocks.filter { it.width <= 1.0e6 && it.centre in 915e6..928e6 && it.excessDb >= 14.0 }.map { s.t to it } }
        if (hits.isEmpty()) return emptyList()
        val centres = hits.map { pyRound(it.second.centre / 0.5e6) }.toSet()
        val sweepsWith = hits.map { it.first }.toSet().size
        if (centres.size !in 1..4 || sweepsWith < 3) return emptyList()
        val peak = hits.maxByOrNull { it.second.peakDb }!!.second
        val multi = centres.size > 1
        val (sc, lvl) = combineThreatScore(listOf(0.62))
        val devId = if (!multi) "LoRa / Meshtastic 915M Node (${f1(peak.centre / 1e6)} MHz)" else "915M ISM GPS Tracker (${centres.size} ch · ${f1(peak.centre / 1e6)} MHz)"
        return listOf(Finding(if (multi) "tracker-900-ism" else "tracker-900-${pyRound(peak.centre / 1e6)}", "tracker_burst",
            "915 MHz ISM tracker / telemetry beacon (${f1(peak.centre / 1e6)} MHz)",
            "Repeated narrowband bursts on ${centres.size} channel(s) in 915–928 MHz, ${f0(peak.peakDb)} dB (+${f0(peak.excessDb)} dB above baseline). " +
                "Fits a LoRa/ISM GPS tracker or telemetry tag — and equally a smart meter, LoRaWAN sensor or Meshtastic node that lives here. " +
                "It only matters if it follows you (Co-Travel), so on its own it is logged quietly.",
            Tier.QUIET, 0.62, pyRound(peak.centre / 1e6, 2), pyRound(peak.peakDb, 1), now,
            fingerprintId = rfFingerprint("tracker_burst", "900", if (multi) 921.5 else peak.centre / 1e6, 0.5, if (multi) 5.0 else 0.5, 0.5),
            protocol = "915M LoRa/ISM Tracker", manufacturer = "LoRa / ISM Tag", deviceId = devId, threatScore = sc, threatLevel = lvl,
            threatFactors = mutableListOf("+Periodic 915 MHz beacon (+${f0(peak.excessDb)} dB excess)")))
    }
}
