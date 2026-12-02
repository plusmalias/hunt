package com.hunt.core.detect

import com.hunt.core.ident.BleAdvertisement
import kotlin.math.sqrt

/**
 * Real-time BLE packet-rate and cadence analyzer (pure Kotlin, phone-radio only — no ESP32 needed).
 *
 * Three defensive jobs:
 * 1. **BLE Pairing Flood (ble_spam):** detects bursts of Apple Continuity pairing/action frames,
 *    Google Fast Pair discoverable frames, Microsoft Swift Pair, or Samsung EasySetup coming from
 *    many distinct random addresses at similar signal strength in a short window (classic Flipper /
 *    ESP32 BLE-spam signature, per Fieldwatch PairingFlood).
 * 2. **Axon activation burst:** detects an Axon/TASER emitter spiking to ~15+ packets/sec over a
 *    2 s window (holster/lights trigger tell, per Flock-You-Android & Hunt research notes).
 *    Honesty rule: an activation beacon spike does not prove a camera is recording.
 * 3. **Cadence / jitter stats:** per-device packets/sec, mean inter-arrival interval, and jitter
 *    coefficient of variation (CV) to spot regular engineered beacons vs bursty consumer traffic.
 */
class BleCadenceAnalyzer(
    private val floodWindowMs: Long = 10_000L,
    private val floodMinAddrs: Int = 6,
    private val floodMaxRssiSpreadDb: Int = 18,
    private val axonWindowMs: Long = 2_000L,
    private val axonBurstPps: Double = 15.0,
) {
    data class CadenceStats(
        val packets: Int,
        val pps: Double,
        val meanIntervalMs: Double,
        val jitterCv: Double,
        val engineeredBeacon: Boolean,
    )

    private class PairingHit(val tMs: Long, val addr: String, val rssi: Int, val proto: String)

    private val lock = Any()
    private val pairingHits = ArrayDeque<PairingHit>()
    private val recentByAddr = LinkedHashMap<String, ArrayDeque<Long>>(64, 0.75f, true)
    private var lastFloodAlertMs = -60_000L
    private val lastAxonAlertMs = HashMap<String, Long>()

    companion object {
        private val AXON_AB_RE = Regex("^ab[234][ _-]")
        private val AXON_SIGNAL_RE = Regex("^signal[ _-]?(sidearm|vehicle|performance)")
        private val AXON_BWC_TAG = "BWCDEVICE".toByteArray(Charsets.US_ASCII)
        private val AXON_METRO_TAG = "METROPOLISDEVICE".toByteArray(Charsets.US_ASCII)
        // Apple Continuity 0x0F Nearby Action types that trigger unsolicited pairing/setup modals (BLE spam tools),
        // excluding routine ambient phone actions (e.g. Wi-Fi password share / handoff background noise).
        private val APPLE_SPAM_ACTIONS = setOf(
            0x01, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C,
            0x0D, 0x0E, 0x0F, 0x13, 0x14, 0x15, 0x17, 0x19, 0x1B, 0x20, 0x21, 0x27, 0x2B,
        )
    }

    /**
     * Feed every raw BLE advertisement as it arrives (before any 5 s UI throttle).
     * Returns zero or more immediate findings (BLE pairing flood and/or Axon activation burst).
     */
    fun observe(
        addr: String,
        nowMs: Long,
        rssi: Int,
        adv: BleAdvertisement,
        name: String? = adv.localName,
        publicAddr: Boolean = false,
    ): List<Finding> = synchronized(lock) {
        val out = ArrayList<Finding>(1)

        // 1. Track per-address packet timestamps (last 10 s, max 80 samples per address).
        val q = recentByAddr.getOrPut(addr) { ArrayDeque(16) }
        q.addLast(nowMs)
        while (q.size > 80 || (q.isNotEmpty() && nowMs - q.first() > 10_000L)) q.removeFirst()
        if (recentByAddr.size > 2000) {
            pruneLocked(nowMs)
            while (recentByAddr.size > 2000) recentByAddr.remove(recentByAddr.keys.first())
        }

        // 2. Check for BLE pairing spam / flood bursts from rotating random MACs.
        val proto = pairingProtocol(adv)
        if (proto != null && !publicAddr) {
            pairingHits.addLast(PairingHit(nowMs, addr, rssi, proto))
            while (pairingHits.size > 500 || (pairingHits.isNotEmpty() && nowMs - pairingHits.first().tMs > floodWindowMs)) {
                pairingHits.removeFirst()
            }
            checkFloodLocked(nowMs)?.let { out += it }
        }

        // 3. Check for Axon / TASER activation spike (>= 15 pps over 2 s window).
        if (isAxonEmitter(addr, publicAddr, adv, name)) {
            val burstCount = q.count { nowMs - it <= axonWindowMs }
            val pps = burstCount * 1000.0 / axonWindowMs.toDouble()
            val prevAlert = lastAxonAlertMs[addr] ?: -60_000L
            if (pps >= axonBurstPps && nowMs - prevAlert >= 15_000L) {
                lastAxonAlertMs[addr] = nowMs
                val label = name?.takeIf { it.isNotBlank() } ?: addr
                out += Finding(
                    key = "axon-burst-$addr",
                    kind = "police_ble",
                    title = "Axon activation burst (~${pps.toInt()} pkt/s)",
                    detail = "$label spiked to ${"%.1f".format(pps)} pkt/s ($rssi dBm) — consistent with Signal holster/lightbar trigger. Does not prove recording.",
                    tier = Tier.LOUD,
                    confidence = 0.88,
                    freqMHz = 2440.0,
                    strengthDb = rssi.toDouble(),
                    t = nowMs / 1000.0,
                    fingerprintId = "ble:$addr",
                    protocol = "Bluetooth LE (Axon Signal burst)",
                    manufacturer = "Axon",
                    deviceId = addr,
                    threatFactors = mutableListOf(
                        "+Axon identifier",
                        "+Advertising burst (${"%.0f".format(pps)} pkt/s over ${axonWindowMs / 1000}s)",
                        "-Trigger beacon burst does not prove any camera is recording",
                    ),
                )
            }
        }
        out
    }

    /** Inter-arrival cadence statistics for one device over the recent window, or null if < 3 packets. */
    fun cadence(addr: String, nowMs: Long): CadenceStats? = synchronized(lock) {
        val q = recentByAddr[addr] ?: return null
        val times = q.filter { nowMs - it <= 10_000L }
        if (times.size < 3) return null
        val intervals = ArrayList<Double>(times.size - 1)
        for (i in 1 until times.size) {
            val dt = (times[i] - times[i - 1]).toDouble()
            if (dt > 0.0) intervals += dt
        }
        if (intervals.size < 2) return null
        val mean = intervals.average()
        if (mean <= 0.0) return null
        val variance = intervals.sumOf { (it - mean) * (it - mean) } / intervals.size
        val cv = sqrt(variance) / mean
        val spanS = maxOf(0.5, (times.last() - times.first()) / 1000.0)
        val pps = times.size / spanS
        val engineered = intervals.size >= 4 && cv <= 0.18 && mean in 50.0..2500.0
        CadenceStats(times.size, pps, mean, cv, engineered)
    }

    fun cadenceText(addr: String, nowMs: Long): String? {
        val c = cadence(addr, nowMs) ?: return null
        val tag = if (c.engineeredBeacon) " · regular beacon" else ""
        return "${"%.1f".format(c.pps)} pkt/s · avg ${c.meanIntervalMs.toInt()} ms (jitter ${"%.0f".format(c.jitterCv * 100)}%)$tag"
    }

    fun clear() = synchronized(lock) {
        pairingHits.clear()
        recentByAddr.clear()
        lastFloodAlertMs = -60_000L
        lastAxonAlertMs.clear()
    }

    private fun pruneLocked(nowMs: Long) {
        recentByAddr.entries.removeAll { (_, q) -> q.isEmpty() || nowMs - q.last() > 30_000L }
        lastAxonAlertMs.entries.removeAll { (_, t) -> nowMs - t > 120_000L }
    }

    private fun checkFloodLocked(nowMs: Long): Finding? {
        if (nowMs - lastFloodAlertMs < 15_000L) return null
        val byAddr = HashMap<String, PairingHit>()
        for (h in pairingHits) byAddr[h.addr] = h
        if (byAddr.size < floodMinAddrs) return null
        // Sliding RSSI window: find the largest cluster of distinct addresses within floodMaxRssiSpreadDb,
        // so one distant legitimate iPhone at -92 dBm cannot mask a nearby Flipper spamming at -55 dBm.
        val sorted = byAddr.values.sortedBy { it.rssi }
        var bestLo = 0; var bestHi = -1; var lo = 0
        for (hi in sorted.indices) {
            while (sorted[hi].rssi - sorted[lo].rssi > floodMaxRssiSpreadDb) lo++
            if (hi - lo > bestHi - bestLo) { bestLo = lo; bestHi = hi }
        }
        val cluster = if (bestHi >= bestLo) sorted.subList(bestLo, bestHi + 1) else emptyList()
        if (cluster.size < floodMinAddrs) return null
        val spread = cluster.last().rssi - cluster.first().rssi
        lastFloodAlertMs = nowMs
        val protos = cluster.map { it.proto }.distinct().joinToString(" / ")
        val strongest = cluster.last().rssi
        val avg = cluster.map { it.rssi }.average().toInt()
        return Finding(
            key = "ble-pairing-flood",
            kind = "ble_spam",
            title = "BLE pairing flood (${cluster.size} addresses)",
            detail = "${cluster.size} rotating BLE addresses sent $protos pairing frames in ${floodWindowMs / 1000}s at similar strength (avg $avg dBm, spread $spread dB). Consistent with a Flipper/ESP32 BLE spammer.",
            tier = Tier.LOUD,
            confidence = 0.90,
            freqMHz = 2440.0,
            strengthDb = strongest.toDouble(),
            t = nowMs / 1000.0,
            fingerprintId = "ble:pairing-flood",
            protocol = "Bluetooth LE ($protos)",
            deviceId = "${cluster.size} rotating MACs",
            threatFactors = mutableListOf(
                "+${cluster.size} distinct random addresses in ${floodWindowMs / 1000}s",
                "+Tight RSSI spread ($spread dB) points to one nearby transmitter",
                "+Pairing protocols: $protos",
            ),
        )
    }

    private fun pairingProtocol(adv: BleAdvertisement): String? {
        adv.manufacturerData[0x004C]?.let { d ->
            var i = 0
            while (i < d.size) {
                val type = d[i].toInt() and 0xFF
                val len = if (i + 1 < d.size) (d[i + 1].toInt() and 0xFF) else 0
                val off = i + 2
                when (type) {
                    0x07 -> return "Apple Proximity Pairing"
                    0x0F -> {
                        val action = if (off + 1 < d.size) (d[off + 1].toInt() and 0xFF) else -1
                        if (action in APPLE_SPAM_ACTIONS) return "Apple Nearby Action"
                    }
                }
                if (len == 0 || off + len > d.size) break
                i = off + len
            }
        }
        adv.serviceData16[0xFE2C]?.let { d ->
            if (d.size == 3) return "Google Fast Pair"
        }
        adv.manufacturerData[0x0006]?.let { d ->
            if (d.isNotEmpty() && (d[0].toInt() and 0xFF) == 0x03) return "Microsoft Swift Pair"
        }
        adv.manufacturerData[0x0075]?.let { d ->
            if (d.size >= 10 && (d[0].toInt() and 0xFF) == 0x42 && (d[1].toInt() and 0xFF) == 0x09) return "Samsung EasySetup"
            if (d.size >= 11 && (d[0].toInt() and 0xFF) == 0x00 && (d[1].toInt() and 0xFF) == 0x01 && (d[10].toInt() and 0xFF) == 0x43) return "Samsung EasySetup"
        }
        return null
    }

    private fun containsBytes(hay: ByteArray, needle: ByteArray): Boolean {
        if (hay.size < needle.size) return false
        outer@ for (i in 0..(hay.size - needle.size)) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    private fun isAxonEmitter(addr: String, publicAddr: Boolean, adv: BleAdvertisement, name: String?): Boolean {
        if (0x034D in adv.manufacturerData) return true
        if (0xFC81 in adv.serviceUuids16 || 0xFE6B in adv.serviceUuids16 || 0xFE6C in adv.serviceUuids16) return true
        if (publicAddr && addr.uppercase().startsWith("00:25:DF")) return true
        for (p in adv.serviceData16.values) if (containsBytes(p, AXON_BWC_TAG) || containsBytes(p, AXON_METRO_TAG)) return true
        for (p in adv.serviceData128.values) if (containsBytes(p, AXON_BWC_TAG) || containsBytes(p, AXON_METRO_TAG)) return true
        for (p in adv.manufacturerData.values) if (containsBytes(p, AXON_BWC_TAG) || containsBytes(p, AXON_METRO_TAG)) return true
        val n = name?.trim()?.lowercase() ?: return false
        return n.startsWith("axon") || n.startsWith("taser") ||
            AXON_AB_RE.containsMatchIn(n) ||
            AXON_SIGNAL_RE.containsMatchIn(n)
    }
}
