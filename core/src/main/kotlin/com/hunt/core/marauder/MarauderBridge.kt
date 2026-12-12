package com.hunt.core.marauder

import com.hunt.core.detect.Finding
import com.hunt.core.detect.Tier
import com.hunt.core.engine.Location
import com.hunt.core.engine.RadioSighting
import com.hunt.core.ident.Makers
import com.hunt.core.ident.RuleDb
import com.hunt.core.ident.Vendors

/** Rich Wi-Fi AP capture from the ESP32 Marauder for direct MapStore / wardrive ingestion. */
data class EspWifiCapture(
    val bssid: String,
    val ssid: String,
    val channel: Int,
    val freqMHz: Double,
    val rssi: Int,
    val kind: String?,
    val label: String?,
    val vendor: String?,
    val rule: RuleDb.Match?,
    val seenMs: Long,
)

/** Rich BLE capture from the ESP32 Marauder for direct MapStore / wardrive ingestion. */
data class EspBleCapture(
    val id: String,
    val label: String,
    val kind: String,
    val rssi: Int,
    val detail: String,
    val vendor: String?,
    val seenMs: Long,
)

/**
 * Turns Marauder serial events into Hunt's own data: [RadioSighting]s, rich wardrive captures ([EspWifiCapture] /
 * [EspBleCapture]), optional ESP GPS fixes, and attack [Finding]s (deauth floods, Pineapple/Karma, SSID spam,
 * Pwnagotchi). Pure Kotlin, JVM-tested.
 *
 * Attack alerts fire only on STRONG evidence (strict evidence rule): a deauth burst must exceed a rate threshold, not a
 * single frame; a Pineapple/Karma/Pwnagotchi detection is Marauder's own confirmed hit.
 */
class MarauderBridge(private val nowMs: () -> Long = { System.currentTimeMillis() }) {

    private data class Seen(val s: RadioSighting, val t: Long)
    private val wifi = HashMap<String, Seen>()             // bssid -> engine sighting
    private val ble = HashMap<String, Seen>()              // mac/name -> engine sighting
    private val probes = HashMap<String, Seen>()           // client|ssid -> surveillance probe sighting
    private val wifiCaptures = HashMap<String, EspWifiCapture>()
    private val bleCaptures = HashMap<String, EspBleCapture>()
    private val deauthWindow = HashMap<String, ArrayDeque<Long>>()   // bssid -> frame times
    private val alerts = ArrayList<Finding>()
    private val raisedAttack = HashMap<String, Long>()               // de-dupe key -> last raised
    private var lastGps: Pair<Location, Long>? = null
    @Volatile var totalWifiSeen: Int = 0; private set
    @Volatile var totalBleSeen: Int = 0; private set

    /** Feed one parsed event. */
    @Synchronized
    fun ingest(e: MarauderEvent) {
        val now = nowMs()
        when (e) {
            is MarauderEvent.Ap -> {
                val cap = wifiCapture(e, now)
                if (e.bssid !in wifiCaptures) totalWifiSeen++
                wifiCaptures[e.bssid] = cap
                wifi[e.bssid] = Seen(wifiSighting(e, cap), now)
            }
            is MarauderEvent.Ble -> {
                val key = e.mac ?: e.name ?: return
                val cap = bleCapture(key, e.name, "other", e.rssi, now)
                if (key !in bleCaptures) totalBleSeen++
                bleCaptures[key] = cap
                ble[key] = Seen(bleSighting(key, e.name, e.rssi), now)
            }
            is MarauderEvent.Flipper -> {
                val label = e.name.ifEmpty { "Flipper Zero" }
                if (e.mac !in bleCaptures) totalBleSeen++
                bleCaptures[e.mac] = EspBleCapture(e.mac, label, "notice", e.rssi, "Flipper Zero (ESP) ${e.mac}", "Flipper Devices", now)
                ble[e.mac] = Seen(RadioSighting(e.mac, "ble", label, "notice", e.rssi,
                    "Flipper Zero (ESP) ${e.mac}"), now)
                attack("flipper:${e.mac}", now, Finding("esp-flipper-${e.mac}", "hacking_tool",
                    "Flipper Zero nearby", "$label · ${e.rssi} dBm (ESP)", Tier.NOTIFY,
                    0.9, 2440.0, e.rssi.toDouble(), now / 1000.0, protocol = "Bluetooth LE", deviceId = e.mac,
                    threatFactors = mutableListOf("+Flipper Zero Bluetooth identity (ESP board)")))
            }
            is MarauderEvent.AirTag -> {
                if (e.mac !in bleCaptures) totalBleSeen++
                bleCaptures[e.mac] = EspBleCapture(e.mac, "AirTag / Find My tag", "tracker", e.rssi, "Apple Find My (ESP) ${e.mac}", "Apple, Inc.", now)
                ble[e.mac] = Seen(RadioSighting(e.mac, "ble", "AirTag / Find My tag", "tracker", e.rssi,
                    "Apple Find My (ESP) ${e.mac}"), now)
            }
            is MarauderEvent.GpsFix -> lastGps = Location(e.lat, e.lon, e.accM) to now
            is MarauderEvent.Deauth -> onDeauth(e, now)
            is MarauderEvent.PineAp -> attack("pine:${e.mac}", now, Finding("esp-pine-${e.mac}", "wifi_pineapple",
                "Wi-Fi Pineapple / Karma AP", "${e.ssid.ifEmpty { "(hidden)" }} · ${e.mac} · ${e.detection} · ${e.rssi} dBm (ESP)",
                Tier.LOUD, 0.9, chFreq(e.channel), e.rssi.toDouble(), now / 1000.0, protocol = "Wi-Fi", deviceId = e.mac,
                threatFactors = mutableListOf("+Marauder Pineapple detector: ${e.detection}")))
            is MarauderEvent.MultiSsid -> attack("multi:${e.mac}", now, Finding("esp-multi-${e.mac}", "ssid_spam",
                "SSID spam / Karma radio", "${e.mac} broadcasting ${e.ssidCount} names · ${e.rssi} dBm (ESP)",
                if (e.ssidCount >= 10) Tier.LOUD else Tier.NOTIFY, 0.85, chFreq(e.channel), e.rssi.toDouble(), now / 1000.0,
                protocol = "Wi-Fi", deviceId = e.mac, threatFactors = mutableListOf("+One radio, ${e.ssidCount} SSIDs (beacon spam / Karma)")))
            is MarauderEvent.Pwnagotchi -> attack("pwn:${e.name}", now, Finding("esp-pwn-${e.name}", "hacking_tool",
                "Pwnagotchi nearby", "Handshake-collector “${e.name}” (ESP)", Tier.NOTIFY, 0.85, 2437.0, -50.0, now / 1000.0,
                protocol = "Wi-Fi", threatFactors = mutableListOf("+Pwnagotchi beacon")))
            is MarauderEvent.Probe -> onProbe(e, now)
            else -> {}
        }
    }

    /**
     * A probe request leaks a network a nearby device remembers. If that remembered network matches a
     * surveillance / ALPR / camera / public-safety signature, surface it — but only as a NOTICE: a probe
     * proves a device *once joined* that network, not that the gear itself is here, so it never flashes.
     */
    private fun onProbe(e: MarauderEvent.Probe, now: Long) {
        if (e.ssid.isBlank()) return
        val id = runCatching { Makers.wifi(e.ssid, e.client) }.getOrNull() ?: return
        if (id.kind !in PROBE_SURVEILLANCE_KINDS) return
        val key = "${e.client}|${e.ssid}"
        probes[key] = Seen(RadioSighting(e.client, "wifi", "Device probing for ${id.label}", "notice", e.rssi,
            "Probe for “${e.ssid}” from ${e.client} — ${id.evidence} (ESP)"), now)
    }

    private fun onDeauth(e: MarauderEvent.Deauth, now: Long) {
        val q = deauthWindow.getOrPut(e.src) { ArrayDeque() }
        q.addLast(now)
        while (q.isNotEmpty() && now - q.first() > WINDOW_MS) q.removeFirst()
        // Strong evidence: a burst, not one stray management frame.
        if (q.size >= DEAUTH_BURST) attack("deauth:${e.src}", now, Finding("esp-deauth-${e.src}", "deauth_attack",
            "Deauth attack in progress", "${q.size} deauth frames from ${e.src} in ${WINDOW_MS / 1000}s · ch${e.channel} (ESP)",
            Tier.LOUD, 0.95, chFreq(e.channel), -40.0, now / 1000.0, protocol = "Wi-Fi", deviceId = e.src,
            threatFactors = mutableListOf("+${q.size} deauth frames in a burst")))
    }

    private fun wifiCapture(e: MarauderEvent.Ap, now: Long): EspWifiCapture {
        val id = Makers.wifi(e.ssid, e.bssid)
        val vendor = Vendors.ouiName(e.bssid)
        val rule = runCatching { RuleDb.matchWifi(e.bssid, e.ssid) }.getOrNull()
        val label = id?.label ?: rule?.rule?.label ?: e.ssid.ifEmpty { null }
        val kind = id?.kind ?: when (rule?.rule?.category) {
            RuleDb.DRONE -> "drone_wifi"
            RuleDb.LAW -> "police"
            RuleDb.EMS -> "public_safety"
            else -> null
        }
        return EspWifiCapture(e.bssid, e.ssid, e.channel, chFreq(e.channel), e.rssi, kind, label, vendor, rule, now)
    }

    private fun wifiSighting(e: MarauderEvent.Ap, cap: EspWifiCapture): RadioSighting {
        val label = cap.label ?: e.ssid.ifEmpty { cap.vendor ?: "Access point" }
        val kind = cap.kind ?: "wifi_ap"
        val detail = "Network “${e.ssid.ifEmpty { "(hidden)" }}” ${e.bssid}" + (cap.vendor?.let { " · $it" } ?: "") + " · ch${e.channel} (ESP)"
        return RadioSighting(e.bssid, "wifi", label, kind, e.rssi, detail)
    }

    private fun bleCapture(key: String, name: String?, kind: String, rssi: Int, now: Long): EspBleCapture {
        val vendor = if (':' in key) Vendors.ouiName(key) else null
        val label = name ?: vendor ?: "Bluetooth device"
        val detail = (name?.let { "$it · " } ?: "") + "$key (ESP)"
        return EspBleCapture(key, label, kind, rssi, detail, vendor, now)
    }

    private fun bleSighting(key: String, name: String?, rssi: Int): RadioSighting {
        val label = name ?: Vendors.ouiName(key) ?: "Bluetooth device"
        return RadioSighting(key, "ble", label, "notice", rssi, (name?.let { "$it · " } ?: "") + "$key (ESP)")
    }

    private fun attack(key: String, now: Long, f: Finding) {
        val last = raisedAttack[key]
        if (last != null && now - last < RERAISE_MS) return
        raisedAttack[key] = now
        alerts += f
    }

    /** Devices seen in the last 15 s, as engine sightings. */
    @Synchronized
    fun sightings(): List<RadioSighting> {
        val cut = nowMs() - 15_000
        return (wifi.values + ble.values + probes.values).filter { it.t >= cut }.map { it.s }
    }

    /** Wi-Fi APs captured by the ESP32 in the last 15 s, ready for MapStore / wardrive ingestion. */
    @Synchronized
    fun recentWifi(): List<EspWifiCapture> {
        val cut = nowMs() - 15_000
        return wifiCaptures.values.filter { it.seenMs >= cut }
    }

    /** BLE devices captured by the ESP32 in the last 15 s, ready for MapStore / wardrive ingestion. */
    @Synchronized
    fun recentBle(): List<EspBleCapture> {
        val cut = nowMs() - 15_000
        return bleCaptures.values.filter { it.seenMs >= cut }
    }

    /** Latest valid GPS fix reported by the ESP32 board itself (null if none in the last 15 s). */
    @Synchronized
    fun espGps(): Location? = lastGps?.takeIf { nowMs() - it.second < 15_000 }?.first

    /** Attack findings raised since the last call. */
    @Synchronized
    fun drainAlerts(): List<Finding> {
        val out = ArrayList(alerts); alerts.clear(); return out
    }

    @Synchronized
    fun clear() {
        wifi.clear(); ble.clear(); wifiCaptures.clear(); bleCaptures.clear()
        deauthWindow.clear(); alerts.clear(); raisedAttack.clear()
        lastGps = null; totalWifiSeen = 0; totalBleSeen = 0
    }

    companion object {
        private const val WINDOW_MS = 5_000L
        private const val DEAUTH_BURST = 8          // >= 8 deauths from one source in 5 s = an attack, not noise
        private const val RERAISE_MS = 30_000L
        /** Probe-request SSID matches worth surfacing: only surveillance/authority gear, never everyday networks. */
        private val PROBE_SURVEILLANCE_KINDS = setOf(
            "alpr", "surveillance_hub", "camera", "camera_glasses", "police", "public_safety", "gunshot",
        )
        fun chFreq(ch: Int) = if (ch in 1..14) 2407.0 + ch * 5.0 else 2437.0
    }
}
