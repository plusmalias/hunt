package com.hunt.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Rolling field-diagnostic log of the distinct BLE adverts actually heard — phone and HackRF alike —
 * deduped by address + raw payload and kept even after the device drops out of the live list.
 *
 * Why it exists: in a month of real scanning, no genuine police device ever put a recognisable
 * Bluetooth signature on the air (every "police" hit was a name/OUI/vendor false positive). The only
 * way to ever add a *precise* signature is to record exactly what the real gear broadcasts while you
 * are standing next to it. Clear the log, walk past the device, then export — the TSV shows every
 * company ID, service UUID and raw AD payload heard, so a correct fingerprint can be written from data
 * instead of guessed.
 */
class BleRawLog(private val cap: Int = 6000) {
    data class Rec(
        val addr: String,
        val pub: Boolean,
        val firstMs: Long,
        var lastMs: Long,
        var count: Int,
        var bestRssi: Int,
        var phy: String,
        var name: String?,
        var kind: String,
        var label: String,
        var adv: String,
        val rawHex: String,
        var ruleWhy: String?,
        var viaHackRf: Boolean,
    )

    // Insertion-ordered so eviction drops the oldest distinct advert first (a bounded ring).
    private val map = LinkedHashMap<String, Rec>(1024)

    @get:Synchronized val size: Int get() = map.size

    @Synchronized
    fun record(
        addr: String,
        pub: Boolean,
        rssi: Int,
        phy: String,
        name: String?,
        kind: String,
        label: String,
        adv: String,
        rawHex: String,
        ruleWhy: String?,
        hackrf: Boolean,
        now: Long,
    ) {
        val key = "$addr#${rawHex.hashCode()}"
        val e = map[key]
        if (e == null) {
            if (map.size >= cap) {
                val it = map.keys.iterator()
                if (it.hasNext()) { it.next(); it.remove() }
            }
            map[key] = Rec(addr, pub, now, now, 1, rssi, phy, name, kind, label, adv, rawHex, ruleWhy, hackrf)
        } else {
            e.lastMs = now
            e.count++
            if (rssi > e.bestRssi) e.bestRssi = rssi
            if (phy.isNotEmpty()) e.phy = phy
            if (name != null) e.name = name
            e.kind = kind
            e.label = label
            if (adv.isNotEmpty()) e.adv = adv
            e.ruleWhy = ruleWhy
            e.viaHackRf = e.viaHackRf || hackrf
        }
    }

    @Synchronized fun clear() = map.clear()

    /** A copy of the distinct adverts heard, most-recent first — for the "make a signature" picker. */
    @Synchronized fun snapshot(): List<Rec> = map.values.sortedByDescending { it.lastMs }.map { it.copy() }

    @Synchronized
    fun exportTsv(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder(map.size * 96 + 160)
        sb.append("first_local\tlast_local\tcount\taddr\taddr_type\tbest_rssi\tphy\tsource\tkind\tlabel\tname\tadv_ids\trule\traw_hex\n")
        fun c(s: String?) = (s ?: "").replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
        for (e in map.values.sortedBy { it.firstMs }) {
            sb.append(fmt.format(Date(e.firstMs))).append('\t')
                .append(fmt.format(Date(e.lastMs))).append('\t')
                .append(e.count).append('\t')
                .append(e.addr).append('\t')
                .append(if (e.pub) "public" else "random").append('\t')
                .append(e.bestRssi).append('\t')
                .append(c(e.phy)).append('\t')
                .append(if (e.viaHackRf) "hackrf" else "phone").append('\t')
                .append(c(e.kind)).append('\t')
                .append(c(e.label)).append('\t')
                .append(c(e.name)).append('\t')
                .append(c(e.adv)).append('\t')
                .append(c(e.ruleWhy)).append('\t')
                .append(e.rawHex).append('\n')
        }
        return sb.toString()
    }
}
