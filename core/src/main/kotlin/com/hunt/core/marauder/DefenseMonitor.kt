package com.hunt.core.marauder

import com.hunt.core.detect.Tier

/**
 * The blue-team half of the ESP tab. Where [MarauderBridge] feeds Hunt's engine with transient alerts, this keeps a
 * live, de-duplicated THREAT TABLE for the DEFEND view: each distinct attack is one row that counts up and tracks
 * first/last-seen while it's active. It turns the board's passive detectors (deauth sniff, Pineapple, SSID-spam,
 * Pwnagotchi, BLE trackers) plus Hunt's own evil-twin check into something a learner can watch and understand.
 *
 * Pure Kotlin, receive-only, JVM-tested. Severity reuses [Tier] (LOUD = active attack, NOTIFY = suspicious, QUIET = fyi).
 */
data class Threat(
    val key: String,          // stable de-dupe key, e.g. "deauth:aa:bb:.."
    val kind: String,         // deauth_attack | wifi_pineapple | ssid_spam | evil_twin | pwnagotchi | flipper | airtag | ble_spam
    val title: String,
    val detail: String,
    val tier: Tier,
    val count: Int,           // times observed since first seen (intensity)
    val firstMs: Long,
    val lastMs: Long,
) {
    /** Key into [MarauderGuide] for the "what / what you'd see / how to defend" card. */
    val teachKey get() = "threat:$kind"
}

class DefenseMonitor(private val nowMs: () -> Long = { System.currentTimeMillis() }) {

    private val threats = LinkedHashMap<String, Threat>()
    private val deauthWindow = HashMap<String, ArrayDeque<Long>>()     // src -> frame times
    private val ssidToBssids = HashMap<String, LinkedHashSet<String>>() // ssid -> BSSIDs claiming it

    /** Feed one parsed event. Only receive-side events matter here. */
    fun ingest(e: MarauderEvent) {
        val now = nowMs()
        when (e) {
            is MarauderEvent.Deauth -> onDeauth(e, now)
            is MarauderEvent.PineAp -> bump("pine:${e.mac}", "wifi_pineapple", "Wi-Fi Pineapple / rogue AP",
                "${e.ssid.ifEmpty { "(hidden)" }} · ${e.mac} · ${e.detection} · ${e.rssi} dBm", Tier.LOUD, now)
            is MarauderEvent.MultiSsid -> bump("multi:${e.mac}", "ssid_spam", "SSID spam / karma radio",
                "${e.mac} broadcasting ${e.ssidCount} names · ch${e.channel} · ${e.rssi} dBm",
                if (e.ssidCount >= 10) Tier.LOUD else Tier.NOTIFY, now)
            is MarauderEvent.Pwnagotchi -> bump("pwn:${e.name}", "pwnagotchi", "Pwnagotchi nearby",
                "Handshake collector “${e.name}”", Tier.NOTIFY, now)
            is MarauderEvent.Flipper -> bump("flipper:${e.mac}", "flipper", "Flipper Zero in range",
                "${e.name.ifEmpty { "Flipper Zero" }} · ${e.mac} · ${e.rssi} dBm", Tier.NOTIFY, now)
            is MarauderEvent.AirTag -> bump("airtag:${e.mac}", "airtag", "Unknown tracker (Find My)",
                "${e.mac} · ${e.rssi} dBm — check if it's following you", Tier.NOTIFY, now)
            is MarauderEvent.Ap -> onAp(e, now)
            else -> {}
        }
    }

    /** A burst of deauths from one source in a short window is an attack, not the odd stray frame. */
    private fun onDeauth(e: MarauderEvent.Deauth, now: Long) {
        val q = deauthWindow.getOrPut(e.src) { ArrayDeque() }
        q.addLast(now)
        while (q.isNotEmpty() && now - q.first() > WINDOW_MS) q.removeFirst()
        if (q.size >= DEAUTH_BURST) bump("deauth:${e.src}", "deauth_attack", "Deauth attack in progress",
            "${q.size} frames from ${e.src} in ${WINDOW_MS / 1000}s · ch${e.channel}", Tier.LOUD, now)
    }

    /** Evil-twin check: a named network advertised from two or more BSSIDs is a cloned AP. */
    private fun onAp(e: MarauderEvent.Ap, now: Long) {
        if (e.ssid.isBlank()) return                    // hidden networks have no name to clone
        val set = ssidToBssids.getOrPut(e.ssid) { LinkedHashSet() }
        set.add(e.bssid)
        if (set.size >= 2) bump("twin:${e.ssid}", "evil_twin", "Evil twin — duplicate SSID",
            "“${e.ssid}” seen from ${set.size} radios: ${set.joinToString(", ")}", Tier.LOUD, now)
    }

    private fun bump(key: String, kind: String, title: String, detail: String, tier: Tier, now: Long) {
        val prev = threats[key]
        threats[key] = Threat(key, kind, title, detail, tier,
            count = (prev?.count ?: 0) + 1, firstMs = prev?.firstMs ?: now, lastMs = now)
    }

    /** Current threats, most severe first then most recent. [staleMs] > 0 drops rows not seen in that long. */
    fun threats(staleMs: Long = 0): List<Threat> {
        val cut = if (staleMs > 0) nowMs() - staleMs else Long.MIN_VALUE
        return threats.values.filter { it.lastMs >= cut }
            .sortedWith(compareBy<Threat> { it.tier.ordinal }.thenByDescending { it.lastMs })  // LOUD=0 first
    }

    fun activeCount(staleMs: Long = 0) = threats(staleMs).size

    fun clear() { threats.clear(); deauthWindow.clear(); ssidToBssids.clear() }

    companion object {
        private const val WINDOW_MS = 5_000L
        private const val DEAUTH_BURST = 8
    }
}
