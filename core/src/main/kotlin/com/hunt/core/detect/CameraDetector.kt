package com.hunt.core.detect

import com.hunt.core.hackrf.Sweep

private fun f0(x: Double) = String.format("%.0f", x)

/** A Wi-Fi network the phone itself can see (for naming what the HackRF hears on that channel). */
data class ApSeen(val centreMHz: Double, val widthMHz: Double, val ssid: String, val vendor: String?, val rssi: Int,
                  val camera: Boolean = false)

/** A phone / tablet / computer the phone heard on Bluetooth (a likely source of uplink bursts). */
data class NearPhone(val label: String, val rssi: Int)

/** What the HackRF sweeps in each Hunt mode (MHz ranges; the firmware steps 20 MHz). */
object SweepPlans {
    val drone = Bands.droneRangesMHz
    val cell = Bands.cellRangesMHz
    /** Phone-to-tower (uplink) bands in Australia: where a 4G/SIM camera or tracker transmits (890-915 avoids B5 downlink 870-890). */
    val cellUplink = listOf(703 to 748, 825 to 845, 890 to 915, 1710 to 1785, 1920 to 1980, 2500 to 2570)
    /** Room sweep: analog video bands (1.2–1.3 / 2.4 / 5.8 GHz) + uplink bands. */
    val room = listOf(1080 to 1380, 2400 to 2500, 5640 to 5940) + cellUplink
    /** Harmonised government land-mobile band (swept 400–440; the detector uses 403–430, skipping 433 MHz LIPD). */
    val gov = 400 to 440
    /** VHF land mobile (Australia): rural fire, SES, councils, farms, rail, plus pagers and marine VHF at the top end. */
    val vhf = 148 to 174
    /** Directed energy / HPM & acquisition radar bands (L-band 1215–1400, S-band 2700–3500, C-band 5250–5650 MHz). */
    val dew = listOf(1215 to 1400, 2700 to 3500, 5250 to 5650)
}

/**
 * Wireless cameras and other close, always-on transmitters, for Room Sweep. Unlike the drone/cell
 * detectors this does NOT compare with a learned baseline — a hidden camera is already on when you start —
 * it judges each signal by its signature and by how far it stands above this sweep's noise floor
 * (proximity). Record-only cameras (no radio) cannot be found this way; the UI says so.
 */
class CameraDetector {
    companion object {
        const val WINDOW_S = 10.0
        const val MIN_SPAN_S = 5.0
        const val ON_DB = 12.0
        const val UL_DB = 25.0
        /** Uplink bursts only become a candidate when they look same-room (excess) and keep coming (share of sweeps). */
        const val UL_NEAR_DB = 32.0
        const val UL_NEAR_RATE = 0.3
        val AV_2G4_MHZ = doubleArrayOf(2414.0, 2432.0, 2450.0, 2468.0)       // classic 2.4 GHz AV-sender / spy-cam channels
        val AV_1G2_MHZ = doubleArrayOf(1080.0, 1120.0, 1160.0, 1200.0, 1240.0, 1258.0, 1280.0, 1320.0, 1360.0)
        val AV_BANDS = listOf(1080e6 to 1380e6, 2400e6 to 2500e6, 5640e6 to 5940e6)

        /** Rough proximity from how far a carrier stands above the noise floor (omni antenna, typical cam power). */
        fun proximity(excessDb: Double) = when {
            excessDb >= 45 -> "within a few metres"
            excessDb >= 32 -> "same room / next room"
            excessDb >= 22 -> "nearby (same building)"
            else -> "further away"
        }
    }

    /** Per uplink band (keyed by its lower edge, MHz): strongest real carrier this sweep (excess dB, centre MHz). */
    private class Obs(val t: Double, val blocks: List<Pair<Block, Double>>, val ulHot: Map<Int, Pair<Double, Double>>)
    private val hist = ArrayDeque<Obs>()
    private val since = HashMap<String, Double>()
    /** Set by the app: the phone itself is transmitting on mobile data (not in airplane mode). */
    var ownPhoneTransmitting = true
    var knownWifi: List<Pair<Double, Double>> = emptyList()
    /** What the phone's own radios see right now: used only to explain / name findings, never to raise them. */
    var aps: List<ApSeen> = emptyList()
    var nearbyPhones: List<NearPhone> = emptyList()

    fun reset() {
        hist.clear()
        since.clear()
    }

    fun update(s: Sweep): List<Finding> {
        val blks = ArrayList<Pair<Block, Double>>()            // block + band floor
        for ((lo, hi) in AV_BANDS) {
            val (f, p) = s.band(lo, hi)
            if (f.size < 20) continue
            val floor = percentile(p, 0.2)
            val comb = combArtefactSlices(f, p, floor, lo).toHashSet()
            val ref = if (comb.isEmpty()) DoubleArray(f.size) { floor } else DoubleArray(f.size) { i ->
                val slice = Math.floorDiv(Math.floor(f[i] - lo).toLong(), 5_000_000L).toInt()
                if (slice in comb) p[i] + 99.0 else floor
            }
            for (b in blocks(f, p, ref, s.binHz, ON_DB)) if (b.width >= 3e6) blks += b to floor
        }
        val ul = HashMap<Int, Pair<Double, Double>>()
        for ((loM, hiM) in SweepPlans.cellUplink) {
            val (f, p) = s.band(loM * 1e6, hiM * 1e6)
            if (f.size < 10) continue
            val floor = percentile(p, 0.2)
            // A real uplink carrier is at least one resource block (180 kHz) wide: require 2+ adjacent hot bins, so
            // single-bin receiver spurs don't count. One entry per band: one phone used to make 2-4 findings.
            var i = 0
            while (i < f.size) {
                if (p[i] - floor < UL_DB) { i++; continue }
                var j = i
                while (j + 1 < f.size && p[j + 1] - floor >= UL_DB) j++
                if (j > i) {
                    var best = i
                    for (k in i..j) if (p[k] > p[best]) best = k
                    // For wideband carriers (>= 5 bins), use 80th percentile of the run to avoid +4-5 dB single-bin noise max bias.
                    val level = if (j - i >= 4) percentile(p.copyOfRange(i, j + 1), 0.8) else p[best]
                    val ex = level - floor
                    val prev = ul[loM]
                    if (prev == null || ex > prev.first) ul[loM] = ex to f[best] / 1e6
                }
                i = j + 1
            }
        }
        hist.addLast(Obs(s.t, blks, ul))
        while (hist.isNotEmpty() && s.t - hist.first().t > WINDOW_S) hist.removeFirst()
        if (hist.size < 6 || hist.last().t - hist.first().t < MIN_SPAN_S) return emptyList()
        val out = ArrayList<Finding>()
        out += analog(s.t)
        out += wifiStreamers(s.t)
        out += uplink(s.t)
        val live = out.map { it.key }.toSet()
        since.keys.removeAll { it !in live }
        return out
    }

    private fun analog(now: Double): List<Finding> {
        val groups = LinkedHashMap<Long, MutableList<Pair<Block, Double>>>()
        val sweepsWith = HashMap<Long, MutableSet<Int>>()
        hist.forEachIndexed { i, o ->
            for ((b, fl) in o.blocks) {
                val mhz = b.centre / 1e6
                val onCh = Bands.near(mhz, AV_2G4_MHZ, 4.0) || Bands.near(mhz, AV_1G2_MHZ, 6.0) || Bands.near(mhz, Bands.fpvChannelsMHz, 4.0)
                if (!onCh || b.width > 24e6) continue
                val k = pyRound(b.centre / 4e6)
                groups.getOrPut(k) { ArrayList() } += b to fl
                sweepsWith.getOrPut(k) { HashSet() } += i
            }
        }
        val out = ArrayList<Finding>()
        for ((k, bl) in groups) {
            val presence = sweepsWith[k]!!.size.toDouble() / hist.size
            if (presence < 0.8) continue
            val mhz = bl.sumOf { it.first.centre } / bl.size / 1e6
            val width = bl.sumOf { it.first.width } / bl.size / 1e6
            val excess = bl.map { it.first.peakDb - it.second }.sorted()[bl.size / 2]
            val crest = bl.map { it.first.crestDb }.sorted()[bl.size / 2]
            val wifiKnown = insideKnownWifi(mhz, width, knownWifi) != null
            val ap = apOn(mhz)
            val onWifiGrid = Bands.onWifiChannel(mhz, width)
            val band = when { mhz < 1500 -> "1.2 GHz"; mhz < 3000 -> "2.4 GHz"; else -> "5.8 GHz" }
            val key = "camera-analog-${k * 4}"
            val lasting = now - since.getOrPut(key) { now - presence * (now - hist.first().t) }
            val peaky = crest >= 8.0
            val factors = mutableListOf("+Continuous ${f0(width)} MHz carrier on a $band video channel (${f0(presence * 100)}% of sweeps, ${f0(lasting)} s)",
                "+${f0(excess)} dB above the noise floor — ${proximity(excess)}")
            if (peaky) factors += "+Peaky FM-video spectrum (crest ${f0(crest)} dB)"
            if (wifiKnown) factors += "-Inside a Wi-Fi channel your phone can see" + (ap?.let { " (${apName(it)})" } ?: "")
            else if (onWifiGrid && !peaky) factors += "-Flat and on the Wi-Fi channel grid (could be Wi-Fi)"
            val strong = excess >= 25 && lasting >= 10
            val tier = when {
                wifiKnown || (onWifiGrid && !peaky) -> Tier.QUIET
                strong && (peaky || band != "2.4 GHz") -> Tier.LOUD
                else -> Tier.NOTIFY
            }
            val ch = when (band) {
                "5.8 GHz" -> Bands.fpvChannelName(mhz)?.let { " (FPV channel $it)" } ?: ""
                "2.4 GHz" -> AV_2G4_MHZ.indexOfFirst { kotlin.math.abs(it - mhz) <= 4 }.takeIf { it >= 0 }?.let { " (AV channel ${it + 1})" } ?: ""
                else -> ""
            }
            out += Finding(key, "camera_analog", "Analog video transmitter ${f0(mhz)} MHz$ch",
                "A continuous ~${f0(width)} MHz carrier on a channel used by analog wireless cameras and video senders ($band), " +
                    "${f0(excess)} dB above the noise floor (${proximity(excess)}). Analog video is unencrypted: a receiver tuned here shows the picture.",
                tier, if (tier == Tier.LOUD) 0.85 else 0.6, pyRound(mhz, 1), pyRound(excess, 1), now,
                fingerprintId = rfFingerprint("camera_analog", band, mhz, width, 2.0, 4.0), protocol = "Analog FM video ($band)",
                manufacturer = "Wireless camera / AV sender", deviceId = "Analog video TX [${f0(mhz)} MHz · ${f0(width)} MHz]", threatFactors = factors)
        }
        return out
    }

    private fun wifiStreamers(now: Double): List<Finding> {
        val occ = HashMap<Double, Int>()
        val ex = HashMap<Double, MutableList<Double>>()
        for (o in hist) {
            val seen = HashSet<Double>()
            for ((b, fl) in o.blocks) {
                val mhz = b.centre / 1e6
                if (b.width < 8e6 || mhz !in 2400.0..2500.0 && mhz !in 5640.0..5940.0) continue
                val ch = Bands.wifiCentresMHz.minByOrNull { kotlin.math.abs(it - mhz) } ?: continue
                if (kotlin.math.abs(ch - mhz) > 6) continue
                if (seen.add(ch)) { occ[ch] = (occ[ch] ?: 0) + 1; ex.getOrPut(ch) { ArrayList() } += b.peakDb - fl }
            }
        }
        val out = ArrayList<Finding>()
        for ((ch, n) in occ) {
            val duty = n.toDouble() / hist.size
            val excess = ex[ch]!!.sorted()[ex[ch]!!.size / 2]
            if (duty < 0.7 || excess < 30) continue
            val key = "camera-wifi-${pyRound(ch)}"
            val lasting = now - since.getOrPut(key) { now - duty * (now - hist.first().t) }
            if (lasting < 8) continue
            val chNo = Describe.wifiChannelFor(ch)
            val ap = apOn(ch)
            val factors = mutableListOf("+Busy ${f0(duty * 100)}% of the time", "+${f0(excess)} dB — ${proximity(excess)}")
            // Only a network that matches a camera fingerprint makes this a candidate; anything else stays explained.
            val camNet = ap?.camera == true
            val who = when {
                ap == null -> "No network your phone can see uses this channel (a hidden network or a device streaming directly)."
                camNet -> "Channel $chNo carries ${apName(ap)}, which matches a camera fingerprint."
                else -> "Channel $chNo carries the Wi-Fi network ${apName(ap)}: most likely that router or a device using it."
            }
            if (camNet) factors += "+Network ${apName(ap!!)} matches a camera fingerprint"
            else if (ap != null) factors += "-Matches Wi-Fi ${apName(ap)}"
            factors += "-Routers, TVs and phones look the same; walk it down with the meter"
            out += Finding(key, "camera_wifi", "Constant Wi-Fi uploader, channel $chNo",
                "Wi-Fi on channel $chNo is busy in ${f0(duty * 100)}% of sweeps and ${f0(excess)} dB above the floor (${proximity(excess)}). " +
                    "A Wi-Fi camera streams video non-stop like this — so do a router right next to you, a smart TV or a phone streaming. $who",
                if (camNet) Tier.NOTIFY else Tier.QUIET, if (camNet) 0.65 else 0.45, ch, pyRound(excess, 1), now,
                fingerprintId = rfFingerprint("camera_wifi", "wifi", ch, 20.0, 5.0, 20.0),
                protocol = "Wi-Fi (constant uplink)", manufacturer = ap?.vendor ?: "Wi-Fi device",
                deviceId = "Wi-Fi streamer [ch $chNo]" + (ap?.let { " · ${it.ssid.ifEmpty { "(hidden)" }}" } ?: ""),
                threatFactors = factors)
        }
        return out
    }

    private fun uplink(now: Double): List<Finding> {
        val hits = HashMap<Int, MutableList<Pair<Double, Double>>>()   // band -> per-sweep (excess, MHz)
        for (o in hist) for ((band, v) in o.ulHot) hits.getOrPut(band) { ArrayList() } += v
        val out = ArrayList<Finding>()
        for ((bandLo, xs) in hits) {
            val rate = xs.size.toDouble() / hist.size
            if (rate < 0.15) continue
            val exs = xs.map { it.first }.sorted()
            val typical = exs[exs.size / 2]                  // median: one freak burst doesn't make it "close"
            val peak = exs.last()
            val mhz = xs.maxByOrNull { it.first }!!.second
            val band = uplinkName(bandLo)
            val own = ownPhoneTransmitting
            val near = typical >= UL_NEAR_DB && rate >= UL_NEAR_RATE
            val phones = nearbyPhones.filter { it.rssi >= -75 }.sortedByDescending { it.rssi }
            val factors = mutableListOf("+Uplink bursts in ${f0(rate * 100)}% of sweeps", "+${f0(typical)} dB typical — ${proximity(typical)}")
            if (own) factors += "-Your phone is transmitting too"
            if (!near) factors += "-Not strong or steady enough for this room: most likely a phone elsewhere in the building"
            if (phones.isNotEmpty()) factors += "-Phones heard on Bluetooth right now: " +
                phones.take(3).joinToString { "${it.label} (${it.rssi} dBm)" } + (if (phones.size > 3) " +${phones.size - 3} more" else "")
            val tier = if (own || !near) Tier.QUIET else Tier.NOTIFY
            out += Finding("cell-uplink-$bandLo", "cell_uplink", "Phone or 4G device transmitting ($band uplink)",
                "Phone-to-tower bursts on $band (around ${f0(mhz)} MHz) in ${f0(rate * 100)}% of sweeps, typically ${f0(typical)} dB " +
                    "(up to ${f0(peak)} dB) above the floor (${proximity(typical)}). 4G/SIM cameras and trackers send like this — so does any phone." +
                    (if (phones.isNotEmpty()) " Phones nearby on Bluetooth: ${phones.take(3).joinToString { it.label }}." else "") +
                    (if (own) " Your own phone is on mobile data, so this may be you: switch on airplane mode for an accurate room sweep." else ""),
                tier, if (tier == Tier.NOTIFY) 0.6 else 0.3, pyRound(mhz, 1), pyRound(typical, 1), now,
                fingerprintId = rfFingerprint("cell_uplink", band, bandLo.toDouble(), 5.0, 5.0, 5.0), protocol = "LTE/NR uplink",
                manufacturer = "Cellular device", deviceId = "Uplink bursts [$band]", threatFactors = factors)
        }
        return out
    }

    private fun apOn(mhz: Double): ApSeen? =
        aps.filter { kotlin.math.abs(it.centreMHz - mhz) <= maxOf(10.0, it.widthMHz / 2) }.maxByOrNull { it.rssi }

    private fun apName(a: ApSeen) = "“${a.ssid.ifEmpty { "(hidden)" }}”" + (a.vendor?.let { " · $it" } ?: "") + " at ${a.rssi} dBm"

    private fun uplinkName(lo: Int) = when (lo) {
        703 -> "B28 700"; 825 -> "B5 850"; 880, 890 -> "B8 900"; 1710 -> "B3 1800"; 1920 -> "B1 2100"; 2500 -> "B7 2600"; else -> "$lo MHz"
    }
}
