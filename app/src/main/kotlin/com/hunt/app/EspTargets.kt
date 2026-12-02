package com.hunt.app

import com.hunt.core.ident.Vendors
import com.hunt.core.marauder.MarauderEvent
import kotlinx.coroutines.flow.MutableStateFlow

/** A scanned access point, as the ESP TARGETS list shows it. [idx] is the board's own list index (for `select -a`). */
data class EspAp(
    val idx: Int, val bssid: String, val ssid: String, val channel: Int, val rssi: Int,
    val vendor: String?, val encrypted: Boolean, val wps: Boolean, val clients: Int, val selected: Boolean,
) { val name get() = ssid.ifEmpty { "(hidden) $bssid" } }

/** A client/station seen talking to an AP. */
data class EspSta(val idx: Int, val mac: String, val ap: String, val apName: String, val selected: Boolean)

/** A probe request captured during `sniffprobe`. [idx] is the capture order = the board's `karma -p <index>`. */
data class EspProbe(val idx: Int, val rssi: Int, val client: String, val ssid: String)

/**
 * The live scan results for the ESP tab's TARGETS view, built from the parsed Marauder stream. APs keep the order
 * they were discovered in, which matches the board's own list order, so a selection maps straight to `select -a`.
 */
object EspTargets {
    val aps = MutableStateFlow<List<EspAp>>(emptyList())
    val stations = MutableStateFlow<List<EspSta>>(emptyList())
    /** Probe requests from the current sniffprobe run, in capture order — their position is the board's karma index. */
    val probes = MutableStateFlow<List<EspProbe>>(emptyList())
    private val probeList = ArrayList<EspProbe>()
    private const val MAX_PROBES = 300

    private class Ap(val idx: Int, val bssid: String, var ssid: String, var channel: Int, var rssi: Int, var vendor: String?,
                     var encrypted: Boolean = false, var wps: Boolean = false,
                     val clients: LinkedHashSet<String> = LinkedHashSet(), var selected: Boolean = false)
    private class Sta(val idx: Int, val mac: String, var ap: String, var selected: Boolean = false)

    private val apMap = LinkedHashMap<String, Ap>()
    private val staMap = LinkedHashMap<String, Sta>()

    @Synchronized fun clear() { apMap.clear(); staMap.clear(); publish() }
    /** Reset the probe list — call when a fresh sniffprobe starts so our indexes match the board's. */
    @Synchronized fun clearProbes() { probeList.clear(); probes.value = emptyList() }

    @Synchronized fun ingest(e: MarauderEvent) {
        when (e) {
            is MarauderEvent.Ap -> {
                val ap = apMap.getOrPut(e.bssid) { Ap(apMap.size, e.bssid, e.ssid, e.channel, e.rssi, Vendors.ouiName(e.bssid)) }
                if (e.ssid.isNotEmpty()) ap.ssid = e.ssid
                ap.channel = e.channel; ap.rssi = e.rssi
                publish()
            }
            is MarauderEvent.ApCaps -> apMap[e.bssid]?.let { it.encrypted = e.privacy; publish() }
            is MarauderEvent.Wps -> { apMap.values.firstOrNull { it.ssid == e.ssid }?.let { it.wps = true; publish() } }
            is MarauderEvent.Station -> {
                apMap[e.ap]?.clients?.add(e.station)
                staMap.getOrPut(e.station) { Sta(staMap.size, e.station, e.ap) }.ap = e.ap
                publish()
            }
            is MarauderEvent.Probe -> {
                // Append in arrival order (no dedup) so the index lines up with the board's probe list for karma.
                if (probeList.size < MAX_PROBES) {
                    probeList.add(EspProbe(probeList.size, e.rssi, e.client, e.ssid))
                    probes.value = probeList.toList()
                }
            }
            else -> {}
        }
    }

    @Synchronized fun toggleAp(bssid: String) { apMap[bssid]?.let { it.selected = !it.selected; publish() } }
    @Synchronized fun toggleSta(mac: String) { staMap[mac]?.let { it.selected = !it.selected; publish() } }
    @Synchronized fun selectAllAps(on: Boolean) { apMap.values.forEach { it.selected = on }; publish() }
    @Synchronized fun selectAllStations(on: Boolean) { staMap.values.forEach { it.selected = on }; publish() }
    @Synchronized fun clearSelection() { apMap.values.forEach { it.selected = false }; staMap.values.forEach { it.selected = false }; publish() }

    @Synchronized fun selectedApIndexes(): List<Int> = apMap.values.filter { it.selected }.map { it.idx }
    @Synchronized fun selectedStaIndexes(): List<Int> = staMap.values.filter { it.selected }.map { it.idx }
    fun selectedApCount() = aps.value.count { it.selected }

    private fun publish() {
        aps.value = apMap.values.map {
            EspAp(it.idx, it.bssid, it.ssid, it.channel, it.rssi, it.vendor, it.encrypted, it.wps, it.clients.size, it.selected)
        }
        val names = apMap.values.associate { it.bssid to it.ssid.ifEmpty { "(hidden)" } }
        stations.value = staMap.values.map { EspSta(it.idx, it.mac, it.ap, names[it.ap] ?: it.ap, it.selected) }
    }
}
