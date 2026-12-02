package com.hunt.core.marauder

/**
 * One thing an ESP32 Marauder board said over its serial CLI. Formats come from real captures (Marauder v1.10.2 on
 * hardware "v6.1", core/src/test/resources/marauder/) and, for attack detections that can't be produced at home, from the
 * Marauder v1.10.2 source (esp32_marauder/WiFiScan.cpp). Receive-only: Hunt never sends Marauder attack commands.
 */
sealed class MarauderEvent {
    /** Beacon from an access point (`sniffbeacon`, `scanall`, `scanap`). [ssid] is "" for hidden networks. */
    data class Ap(val rssi: Int, val channel: Int, val bssid: String, val ssid: String) : MarauderEvent()
    /** `scanall`: the two capability bytes of the beacon just reported; [privacy] = encrypted network. */
    data class ApCaps(val bssid: String, val privacy: Boolean) : MarauderEvent()
    /** `scanall`: a client seen talking to an AP. */
    data class Station(val station: String, val ap: String) : MarauderEvent()
    /** `scanall`: the AP answered with WPS configuration. */
    data class Wps(val ssid: String) : MarauderEvent()
    /** `sniffprobe`: a client looking for a network ([ssid] "" = wildcard probe). */
    data class Probe(val rssi: Int, val channel: Int, val client: String, val ssid: String) : MarauderEvent()
    /** `sniffdeauth`: a deauthentication or disassociation frame [src] -> [dst] (dst ff:ff:.. = everyone). */
    data class Deauth(val rssi: Int, val channel: Int, val src: String, val dst: String) : MarauderEvent()
    /** `sniffbt`: a Bluetooth LE device. Marauder prints the name INSTEAD of the address when the device has one. */
    data class Ble(val rssi: Int, val mac: String?, val name: String?) : MarauderEvent()
    /** `sniffbt -t flipper`: a Flipper Zero (matched by Marauder on its Bluetooth service ids). */
    data class Flipper(val rssi: Int, val mac: String, val name: String) : MarauderEvent()
    /** `sniffbt -t airtag`: an Apple Find My tag (matched by Marauder on its advert bytes). */
    data class AirTag(val rssi: Int, val mac: String, val payloadLen: Int) : MarauderEvent()
    /** `sniffpinescan`: Marauder's own Wi-Fi Pineapple check. [detection] = SUSP_OUI, TAG+SUSP_CAP or OTHER. */
    data class PineAp(val mac: String, val channel: Int, val rssi: Int, val detection: String, val ssid: String) : MarauderEvent()
    /** `sniffmultissid`: one radio broadcasting [ssidCount] different network names (Karma / evil portal / spam). */
    data class MultiSsid(val mac: String, val channel: Int, val rssi: Int, val ssidCount: Int, val ssid: String) : MarauderEvent()
    /** `sniffpwn`: a Pwnagotchi (Wi-Fi handshake-collecting gadget) beacon. */
    data class Pwnagotchi(val name: String) : MarauderEvent()
    /** `info` reply. */
    data class Info(val firmware: String?, val version: String?, val hardware: String?, val staMac: String?) : MarauderEvent()
    /** The board (re)booted: its boot ROM banner or Marauder's start-up text. */
    object Booted : MarauderEvent() { override fun toString() = "Booted" }
    /** "CLI Ready" — the board accepts commands. */
    object Ready : MarauderEvent() { override fun toString() = "Ready" }
    /** A login captured by the evil portal (firmware prints `u: <user> p: <pass>` on form submit). */
    data class Credential(val user: String, val pass: String) : MarauderEvent()
    /** Valid GPS fix from an ESP32 board that has a UART GPS module attached (NMEA GGA/RMC). */
    data class GpsFix(val lat: Double, val lon: Double, val sats: Int = 0, val accM: Double = 12.0) : MarauderEvent()
    /** Board explicitly reported no GPS module attached (so Hunt should stamp ESP captures with phone GPS). */
    object GpsMissing : MarauderEvent() { override fun toString() = "GpsMissing" }
    /** Anything else (status text, echo, prompt), kept for the raw console. */
    data class Text(val line: String) : MarauderEvent()
}

/**
 * Line parser for the Marauder serial CLI. Stateful only where Marauder prints one record over two lines
 * (Flipper "Name:", AirTag "Payload Len:", scanall "Beacon:" capability bytes, multi-line `info`).
 */
class MarauderParser {
    private var pendingFlipper: Pair<Int, String>? = null
    private var pendingAirTag: Pair<Int, String>? = null
    private var lastApBssid: String? = null
    private var info = HashMap<String, String>()

    /** Last command sent, so "-60 MAC: xx" lines can be told apart (flipper vs airtag mode). */
    var mode: String = ""

    fun parse(rawLine: String): List<MarauderEvent> {
        val out = ArrayList<MarauderEvent>(1)
        // Prompt "> " is printed before the next output line; echo lines start with '#'. Strip non-printables.
        var line = rawLine.replace(Regex("[\\u0000-\\u0008\\u000B-\\u001F\\uFFFD]"), "").trim()
        while (line.startsWith("> ") || line == ">") line = line.removePrefix(">").trim()
        if (line.isEmpty()) return out

        // Two-line records.
        pendingFlipper?.let { (rssi, mac) ->
            pendingFlipper = null
            NAME.matchEntire(line)?.let { out += MarauderEvent.Flipper(rssi, mac, it.groupValues[1].trim()); return out }
            out += MarauderEvent.Flipper(rssi, mac, "")
        }
        pendingAirTag?.let { (rssi, mac) ->
            pendingAirTag = null
            PAYLOAD.matchEntire(line)?.let { out += MarauderEvent.AirTag(rssi, mac, it.groupValues[1].toInt()); return out }
            out += MarauderEvent.AirTag(rssi, mac, 0)
        }

        when {
            line.startsWith("ets ") || line.startsWith("rst:") -> out += MarauderEvent.Booted
            line == "CLI Ready" -> out += MarauderEvent.Ready
            line.startsWith("#") -> out += MarauderEvent.Text(line)
            else -> parseRecord(line, out)
        }
        return out
    }

    private fun parseRecord(line: String, out: MutableList<MarauderEvent>) {
        if (line.equals("GPS Not Found", true) || line.contains("GPS Module not detected", true)) {
            out += MarauderEvent.GpsMissing; return
        }
        parseNmeaGps(line)?.let { out += it; return }
        CRED.matchEntire(line)?.let { m -> out += MarauderEvent.Credential(m.groupValues[1].trim(), m.groupValues[2].trim()); return }
        DEAUTH.matchEntire(line)?.let { m ->
            out += MarauderEvent.Deauth(m.i(1), m.i(2), m.mac(3), m.mac(4)); return
        }
        AP.matchEntire(line)?.let { m ->
            val bssid = m.mac(3)
            var ssid = m.groupValues[5].trim()
            if (ssid.equals(bssid, ignoreCase = true)) ssid = ""            // scanall prints the BSSID for hidden networks
            lastApBssid = bssid
            out += MarauderEvent.Ap(m.i(1), m.i(2), bssid, ssid); return
        }
        BEACON_CAPS.matchEntire(line)?.let { m ->
            val b0 = m.groupValues[1].toInt(16)
            lastApBssid?.let { out += MarauderEvent.ApCaps(it, (b0 and 0x10) != 0) }
            return
        }
        STATION.matchEntire(line)?.let { m -> out += MarauderEvent.Station(m.mac(1), m.mac(2)); return }       // sta: G1 -> ap: G2
        STATION_REV.matchEntire(line)?.let { m -> out += MarauderEvent.Station(m.mac(2), m.mac(1)); return }   // ap: G1 -> sta: G2
        PROBE.matchEntire(line)?.let { m -> out += MarauderEvent.Probe(m.i(1), m.i(2), m.mac(3), m.groupValues[4].trim()); return }
        PINE.matchEntire(line)?.let { m ->
            out += MarauderEvent.PineAp(m.mac(1), m.i(2), m.i(3), m.groupValues[4], m.groupValues[5].trim().let { if (it == "[hidden]") "" else it }); return
        }
        MULTI.matchEntire(line)?.let { m ->
            out += MarauderEvent.MultiSsid(m.mac(1), m.i(2), m.i(3), m.i(4), m.groupValues[5].trim().let { if (it == "[hidden]") "" else it }); return
        }
        BLE.matchEntire(line)?.let { m ->
            val who = m.groupValues[2].trim()
            out += if (MAC_ONLY.matches(who)) MarauderEvent.Ble(m.i(1), who.lowercase(), null) else MarauderEvent.Ble(m.i(1), null, who)
            return
        }
        RSSI_MAC.matchEntire(line)?.let { m ->
            val rssi = m.i(1); val mac = m.mac(2)
            if (mode.contains("airtag")) pendingAirTag = rssi to mac else pendingFlipper = rssi to mac
            return
        }
        WPS.matchEntire(line)?.let { m -> out += MarauderEvent.Wps(m.groupValues[1]); return }
        PWN.matchEntire(line)?.let { m -> out += MarauderEvent.Pwnagotchi(m.groupValues[1].trim()); return }
        INFO.matchEntire(line)?.let { m ->
            info[m.groupValues[1]] = m.groupValues[2].trim()
            if (m.groupValues[1] == "Station MAC" || m.groupValues[1] == "Hardware") {
                out += MarauderEvent.Info(info["Firmware"], info["Version"], info["Hardware"], info["Station MAC"]?.lowercase())
            }
            return
        }
        out += MarauderEvent.Text(line)
    }

    /** Flushes a two-line record whose second line never came (scan stopped). */
    fun flush(): List<MarauderEvent> {
        val out = ArrayList<MarauderEvent>()
        pendingFlipper?.let { out += MarauderEvent.Flipper(it.first, it.second, "") }
        pendingAirTag?.let { out += MarauderEvent.AirTag(it.first, it.second, 0) }
        pendingFlipper = null; pendingAirTag = null
        return out
    }

    private fun parseNmeaGps(line: String): MarauderEvent.GpsFix? {
        if (!line.startsWith("$")) return null
        val body = line.substringBefore('*')
        val p = body.split(',')
        if (p.size < 10) return null
        val type = p[0].uppercase()
        fun deg(dm: String, hemi: String): Double? {
            val v = dm.toDoubleOrNull() ?: return null
            val d = (v / 100.0).toInt()
            val m = v - d * 100.0
            val out = d + m / 60.0
            return if (hemi == "S" || hemi == "W") -out else out
        }
        return when {
            type.endsWith("GGA") -> {
                val qual = p[6].toIntOrNull() ?: 0
                if (qual <= 0) return null
                val lat = deg(p[2], p[3]) ?: return null
                val lon = deg(p[4], p[5]) ?: return null
                val sats = p[7].toIntOrNull() ?: 0
                val hdop = p[8].toDoubleOrNull() ?: 2.0
                MarauderEvent.GpsFix(lat, lon, sats, (hdop * 5.0).coerceIn(3.0, 50.0))
            }
            type.endsWith("RMC") -> {
                if (p[2] != "A") return null
                val lat = deg(p[3], p[4]) ?: return null
                val lon = deg(p[5], p[6]) ?: return null
                MarauderEvent.GpsFix(lat, lon, 0, 10.0)
            }
            else -> null
        }
    }

    private fun MatchResult.i(g: Int) = groupValues[g].toInt()
    private fun MatchResult.mac(g: Int) = groupValues[g].lowercase()

    companion object {
        private const val M = "([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})"
        // Lead with `.*?` because fast scanall output merges the tail of the previous print onto the beacon line
        // (e.g. "Be-91 Ch: 9 BSSID: ...", "-66 C-48 Ch: 12 BSSID: ...", "Failed to set AP MAC: ... 0x-76 Ch: 13 ...").
        // Anchoring at ^ dropped those APs, so Hunt's AP list fell short of the board's and attack indexes drifted.
        private val AP = Regex("^.*?(-?\\d+) Ch: (\\d+) BSSID: $M( ESSID Len: \\d+)? ESSID: ?(.*)$")
        private val DEAUTH = Regex("^(-?\\d+) Ch: (\\d+) BSSID: $M -> $M.*$")
        private val CRED = Regex("^u: (.*?) p:\\s*(.*)$")   // evil-portal capture: "u: <user> p: <pass>"
        private val BEACON_CAPS = Regex("^Beacon: ([0-9A-Fa-f]{2}) ([0-9A-Fa-f]{2})(?: .*)?$")
        private val STATION = Regex("^\\d+: sta: $M -> ap: $M$")
        private val STATION_REV = Regex("^\\d+: ap: $M -> sta: $M$")
        private val PROBE = Regex("^(-?\\d+) Ch: (\\d+) Client: $M Requesting: ?(.*)$")
        private val PINE = Regex("^MAC: $M CH: (\\d+) RSSI: (-?\\d+) DET: (\\S+) SSID: ?(.*)$")
        private val MULTI = Regex("^MAC: $M CH: (\\d+) RSSI: (-?\\d+) SSIDs: (\\d+) SSID: ?(.*)$")
        private val BLE = Regex("^(-?\\d+) +Device: (.*)$")
        private val RSSI_MAC = Regex("^(-?\\d+) MAC: $M$")
        private val NAME = Regex("^Name: ?(.*)$")
        private val PAYLOAD = Regex("^Payload Len: (\\d+)$")
        private val WPS = Regex("^(.*): RXd WPS Configs$")
        private val PWN = Regex("^Pwnagotchi Name: (.*)$")
        private val INFO = Regex("^(Firmware|Version|Hardware|ESP-IDF|Station MAC|AP MAC|SD Card|Battery Monitor): (.*)$")
        private val MAC_ONLY = Regex("^$M$")
    }
}
