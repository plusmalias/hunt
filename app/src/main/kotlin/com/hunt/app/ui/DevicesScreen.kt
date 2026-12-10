package com.hunt.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.BleDev
import com.hunt.app.CellObs
import com.hunt.app.GattInspector
import com.hunt.app.Hub
import com.hunt.app.HubState
import com.hunt.app.MapStore
import com.hunt.app.TrackerRinger
import com.hunt.app.WifiNet
import com.hunt.core.adsb.Aircraft
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.adsb.EmergencyStatus
import com.hunt.core.detect.Category
import com.hunt.core.detect.Finding
import com.hunt.core.engine.Mode
import com.hunt.core.ident.AdvDecoder
import com.hunt.core.ident.AdvParser
import com.hunt.core.ident.RuleDb
import com.hunt.core.ident.Vendors
import com.hunt.core.map.MapAgg

/** Every strict category shown on the Map (threats first, then everyday devices & infrastructure). */
val AllDeviceCategories: List<Category> = Category.entries.filter { it != Category.OTHER }
private val ClosedByDefault = setOf(Category.UNNAMED.title, "Yours")

private enum class DeviceSource(val label: String) {
    ALL("All"), BT("BT"), WIFI("Wi-Fi"), CELLS("Cells"), AIR("Air")
}

/** One live item in the unified Devices list, tagged with its exact Map [Category]. */
private sealed class LiveEntry(val key: String, val category: Category, val sortRssi: Int) {
    class Ble(val dev: BleDev, cat: Category) : LiveEntry("b-${dev.addr}", cat, dev.rssi)
    class Wifi(val net: WifiNet, cat: Category) : LiveEntry("w-${net.bssid}", cat, net.rssi)
    class Cell(val obs: CellObs, val id: String, val flag: String?, cat: Category) : LiveEntry("c-$id", cat, obs.dbm)
    class Air(val ac: Aircraft, cat: Category) : LiveEntry("a-${ac.icao}", cat, ac.levelDbfs.toInt())
    class Rf(val finding: Finding, cat: Category) : LiveEntry("f-${finding.key}", cat, finding.strengthDb.toInt())
}

internal fun bleCategoryOf(d: BleDev): Category {
    val fromGroup = Category.ofGroup(d.group)
    if (fromGroup != Category.UNNAMED) return fromGroup
    val inferred = Category.ofGroup(MapAgg.bleGroupFor(d.kind, d.label))
    return inferred
}

internal fun wifiCategoryOf(w: WifiNet): Category {
    if (w.rid != null) return Category.DRONES
    when (w.rule?.rule?.category) {
        RuleDb.LAW -> return Category.POLICE
        RuleDb.EMS -> return Category.EMERGENCY
        RuleDb.FLEET -> return Category.FLEET
        RuleDb.DRONE -> return Category.DRONES
        RuleDb.ATTACK -> return Category.HACKING
        RuleDb.TRACKER -> return Category.TRACKERS
    }
    val lbl = w.label ?: w.ssid.ifEmpty { "(hidden network)" }
    return MapAgg.wifiCategory(w.kind ?: "ap", lbl, w.ident.orEmpty())
}

private fun cellCategoryOf(c: CellObs, flag: String?): Category =
    if (flag != null) Category.FAKE_CELLS else Category.TOWERS

private fun aircraftCategoryOf(ac: Aircraft): Category = when {
    ac.role == AircraftRole.POLICE -> Category.POLICE
    ac.role == AircraftRole.MILITARY -> Category.MILITARY
    ac.circling || ac.emergency != EmergencyStatus.NONE -> Category.AIRCRAFT_WATCH
    else -> Category.AIRCRAFT
}

/**
 * One tab for the whole browse -> locate flow (List / Radar / Sectors / Track):
 * - List shows EVERY live category from the Map across Bluetooth, Wi-Fi, Cells, Live Aircraft, and HackRF RF emitters,
 *   with a zero-slide Category Picker bar + wrapped active chips + full 2-column Tactical Category Grid sheet.
 * - Radar = compass-bearing direction view; Sectors = all-category view from the classic radar.
 * - Track = signal meter + direction finder on one locked target.
 */
@Composable
fun DevicesScreen(hub: HubState) {
    var seg by rememberSaveable { mutableIntStateOf(0) }
    val goTrack by Hub.goTrack.collectAsState()
    LaunchedEffect(goTrack) { if (goTrack > 0) seg = 2 }
    // Keep the saved index 2 mapped to Track for users upgrading from the previous 3-tab UI.
    val selectedTab = when (seg) { 3 -> 2; 2 -> 3; else -> seg }
    Column(Modifier.fillMaxSize()) {
        if (seg != 2) TrackBar(hub, onOpen = { seg = 2 })
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            Seg(listOf("List", "Radar", "Sectors", "Track"), selectedTab, Modifier.padding(vertical = 8.dp)) {
                seg = when (it) { 2 -> 3; 3 -> 2; else -> it }
            }
            Box(Modifier.weight(1f)) {
                when (seg) {
                    0 -> NearbyList(hub)
                    1 -> RadarScreen(hub)
                    3 -> RadarScreen(hub, sectorMode = true)
                    else -> TrackScreen(hub)
                }
            }
        }
    }
}

/** Slim "what am I tracking right now" bar, shown on every segment while a target is locked. */
@Composable
private fun TrackBar(hub: HubState, onOpen: () -> Unit) {
    val lt = hub.hunt?.lock ?: return
    val phoneTarget = lt.radioId != null
    val (trendTxt, trendCol) = when (lt.trend) { "closing" -> "▲" to C.green; "receding" -> "▼" to C.blue; else -> "●" to C.muted }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .background(C.cyan.copy(alpha = 0.12f), RoundedCornerShape(10.dp)).clickable(onClick = onOpen)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("◎", color = C.cyan, fontSize = 16.sp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text("Tracking ${lt.label}", color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            lt.currentDb?.let { Text("${"%.1f".format(it)} ${if (phoneTarget) "dBm" else "dB"} $trendTxt", color = trendCol, fontSize = 11.sp, maxLines = 1) }
        }
        Box(Modifier.size(40.dp).clickable { Hub.lock(null) }, contentAlignment = Alignment.Center) {
            Text("✕", color = C.muted, fontSize = 18.sp)
        }
    }
}

/**
 * Everything the radios hear right now across all Map categories:
 * - 5-way zero-scroll source selector: All | BT | Wi-Fi | Cells | Air
 * - Clean Category Selector bar + Threats toggle + wrapped active category chips (no horizontal sliding!)
 * - Full 2-column Tactical Category Grid sheet displaying ALL 40 Map categories (Threats & Everyday) with live counts.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NearbyList(hub: HubState) {
    var sourceIdx by rememberSaveable { mutableIntStateOf(0) }
    val source = DeviceSource.entries[sourceIdx.coerceIn(0, DeviceSource.entries.lastIndex)]
    var catFilterName by rememberSaveable { mutableStateOf<String?>(null) }
    val catFilter = catFilterName?.let { n -> Category.entries.firstOrNull { it.name == n } }
    var threatsOnly by rememberSaveable { mutableStateOf(false) }
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    val open = remember { mutableStateMapOf<String, Boolean>() }
    var inspected by remember { mutableStateOf<BleDev?>(null) }
    val liveInspected = inspected?.let { cur -> hub.sensors.ble.firstOrNull { it.addr == cur.addr } ?: cur }

    // Build unified live entries across ALL domains (excluding "mine" devices, shown in Yours at bottom)
    val allEntries = remember(hub.sensors.ble, hub.sensors.wifi, hub.sensors.cells, hub.sensors.roaming, hub.aircraft, hub.hunt?.active, hub.mine) {
        buildList {
            val bleIds = HashSet<String>(hub.sensors.ble.size)
            for (d in hub.sensors.ble) {
                if (d.addr in hub.mine) continue
                bleIds += d.addr
                add(LiveEntry.Ble(d, bleCategoryOf(d)))
            }
            val wifiIds = HashSet<String>(hub.sensors.wifi.size)
            for (w in hub.sensors.wifi) {
                if (w.bssid in hub.mine) continue
                wifiIds += w.bssid
                add(LiveEntry.Wifi(w, wifiCategoryOf(w)))
            }
            hub.sensors.cells.forEachIndexed { idx, c ->
                val cid = MapStore.cellId(c) ?: "${c.rat}|${c.mccMnc}|${c.channel}|$idx"
                val flag = MapAgg.cellFlag(c.rat, c.mccMnc, c.serving, hub.sensors.roaming, c.earfcnInt)
                add(LiveEntry.Cell(c, cid, flag, cellCategoryOf(c, flag)))
            }
            for (ac in hub.aircraft) {
                add(LiveEntry.Air(ac, aircraftCategoryOf(ac)))
            }
            // Active RF / spectrum / follower findings not already represented as a BLE/Wi-Fi/Aircraft row
            val airIds = hub.aircraft.map { it.icao }.toSet()
            for (f in hub.hunt?.active.orEmpty()) {
                if (f.kind == "rx_artefact") continue
                if (f.kind != "follower" && f.deviceId.isNotEmpty() && (f.deviceId in bleIds || f.deviceId in wifiIds || f.deviceId in airIds)) continue
                val cat = Category.of(f.kind)
                if (cat != Category.OTHER) add(LiveEntry.Rf(f, cat))
            }
        }
    }

    val sourceEntries = remember(allEntries, source) {
        when (source) {
            DeviceSource.ALL -> allEntries
            DeviceSource.BT -> allEntries.filter { it is LiveEntry.Ble || (it is LiveEntry.Rf && it.category == Category.FOLLOWERS) }
            DeviceSource.WIFI -> allEntries.filterIsInstance<LiveEntry.Wifi>()
            DeviceSource.CELLS -> allEntries.filter { it is LiveEntry.Cell || (it is LiveEntry.Rf && it.category in setOf(Category.FAKE_CELLS, Category.NEW_CELLS, Category.UPLINKS)) }
            DeviceSource.AIR -> allEntries.filter { it is LiveEntry.Air || (it is LiveEntry.Rf && it.category == Category.AIRCRAFT_WATCH) }
        }
    }

    val countsAll = remember(allEntries) { allEntries.groupingBy { it.category }.eachCount() }
    val countsInSource = remember(sourceEntries) { sourceEntries.groupingBy { it.category }.eachCount() }
    val threatCount = remember(sourceEntries) { sourceEntries.count { it.category.threat } }

    // Active categories for compact zero-slide quick chips (threats first, then highest count)
    val topActiveCats = remember(countsInSource) {
        AllDeviceCategories
            .filter { (countsInSource[it] ?: 0) > 0 }
            .sortedWith(compareByDescending<Category> { it.threat }.thenByDescending { countsInSource[it] ?: 0 })
    }

    val filteredEntries = remember(sourceEntries, catFilter, threatsOnly) {
        sourceEntries.filter { e ->
            (catFilter == null || e.category == catFilter) && (!threatsOnly || e.category.threat)
        }
    }
    val byCat = remember(filteredEntries) {
        filteredEntries.groupBy { it.category }.mapValues { (_, list) -> list.sortedByDescending { it.sortRssi } }
    }

    Column(Modifier.fillMaxSize()) {
        // 1. Fixed 5-way source switcher (zero scrolling)
        Seg(
            DeviceSource.entries.map { it.label },
            sourceIdx,
            Modifier.padding(bottom = 8.dp),
        ) { idx ->
            sourceIdx = idx
            // If switching sources makes the currently selected category empty in that source, keep UX smooth
            if (catFilter != null && idx != 0) {
                val keepInSrc = allEntries.any {
                    it.category == catFilter && when (DeviceSource.entries[idx]) {
                        DeviceSource.ALL -> true
                        DeviceSource.BT -> it is LiveEntry.Ble
                        DeviceSource.WIFI -> it is LiveEntry.Wifi
                        DeviceSource.CELLS -> it is LiveEntry.Cell
                        DeviceSource.AIR -> it is LiveEntry.Air
                    }
                }
                if (!keepInSrc) catFilterName = null
            }
        }

        // 2. Clean Category Selector Bar (replaces the horizontal sliding pill strip!)
        Row(
            Modifier.fillMaxWidth().padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val selColor = when {
                catFilter != null -> categoryColor(catFilter)
                threatsOnly -> C.red
                else -> C.cyan
            }
            Row(
                Modifier.weight(1f).defaultMinSize(minHeight = 40.dp)
                    .background(if (catFilter != null || threatsOnly) selColor.copy(alpha = 0.14f) else C.panel, RoundedCornerShape(12.dp))
                    .border(1.dp, if (catFilter != null || threatsOnly) selColor else C.line, RoundedCornerShape(12.dp))
                    .clickable { pickerOpen = true }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (catFilter != null) {
                    Box(Modifier.size(9.dp).background(selColor, CircleShape))
                    Spacer(Modifier.width(7.dp))
                    Text(categoryIcon(catFilter), fontSize = 14.sp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "${catFilter.title} (${countsInSource[catFilter] ?: 0})",
                        color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                } else if (threatsOnly) {
                    Box(Modifier.size(9.dp).background(C.red, CircleShape))
                    Spacer(Modifier.width(7.dp))
                    Text(
                        "Threats only ($threatCount)",
                        color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                } else {
                    Icon(Icons.Filled.FilterList, "Categories", tint = C.cyan, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(7.dp))
                    Text(
                        "All categories (${sourceEntries.size})",
                        color = C.text, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                }
                Text("▾", color = selColor, fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp))
            }

            if (catFilter != null || threatsOnly) {
                Row(
                    Modifier.defaultMinSize(minHeight = 40.dp)
                        .background(C.panel, RoundedCornerShape(12.dp))
                        .border(1.dp, C.amber.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                        .clickable { catFilterName = null; threatsOnly = false }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Close, "Clear filter", tint = C.amber, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Clear", color = C.amber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            } else {
                Row(
                    Modifier.defaultMinSize(minHeight = 40.dp)
                        .background(if (threatCount > 0) C.red.copy(alpha = 0.14f) else C.panel, RoundedCornerShape(12.dp))
                        .border(1.dp, if (threatCount > 0) C.red.copy(alpha = 0.7f) else C.line, RoundedCornerShape(12.dp))
                        .clickable { threatsOnly = true; catFilterName = null }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).background(if (threatCount > 0) C.red else C.muted, CircleShape))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        if (threatCount > 0) "Threats $threatCount" else "Threats",
                        color = if (threatCount > 0) C.red else C.muted,
                        fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    )
                }
            }
        }

        // 3. Wrapped quick-pick chips for top active categories (NO horizontal sliding!)
        if (catFilter == null && !threatsOnly && topActiveCats.isNotEmpty()) {
            val quick = topActiveCats.take(6)
            FlowRow(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (c in quick) {
                    val col = categoryColor(c)
                    val n = countsInSource[c] ?: 0
                    Row(
                        Modifier.defaultMinSize(minHeight = 28.dp)
                            .background(C.panel, RoundedCornerShape(10.dp))
                            .border(1.dp, col.copy(alpha = if (c.threat) 0.7f else 0.4f), RoundedCornerShape(10.dp))
                            .clickable { catFilterName = c.name }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(categoryIcon(c), fontSize = 12.sp)
                        Spacer(Modifier.width(4.dp))
                        Text(c.short, color = C.text, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                        Spacer(Modifier.width(4.dp))
                        Text("$n", color = col, fontSize = 11.sp, fontFamily = Mono, fontWeight = FontWeight.Bold)
                    }
                }
                Row(
                    Modifier.defaultMinSize(minHeight = 28.dp)
                        .background(C.raised, RoundedCornerShape(10.dp))
                        .border(1.dp, C.line, RoundedCornerShape(10.dp))
                        .clickable { pickerOpen = true }
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "All ${AllDeviceCategories.size} ▸",
                        color = C.cyan, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // 4. Live categorized device list
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (source == DeviceSource.ALL || source == DeviceSource.BT) {
                item(key = "lr") {
                    Card(accent = if (hub.bleHackrf) C.cyan else null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Long range Bluetooth (HackRF)", color = C.text, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                                val ago = (System.currentTimeMillis() - hub.hackrfBleLastMs) / 1000
                                val codedTag = if (hub.hackrfBleCodedPackets > 0) " (${hub.hackrfBleCodedPackets} Coded LR)" else ""
                                Text(
                                    when {
                                        !hub.bleHackrf -> "Off: phone BLE 5 active. On: HackRF 1M + Coded PHY S=8/S=2 + Auto-AGC."
                                        !hub.radioOk -> "Plug the HackRF in to use long range."
                                        hub.hackrfBleLastMs == 0L || ago > 30 -> "HackRF ch ${hub.hackrfBleChannel} listening · ${hub.hackrfBleAgcText.ifEmpty { "+1 MHz IF" }}…"
                                        else -> "Ch ${hub.hackrfBleChannel} · ${hub.hackrfBlePackets} pkts$codedTag (${ago}s ago) · ${hub.hackrfBleAgcText}"
                                    },
                                    color = C.muted, fontSize = 11.sp,
                                )
                            }
                            Switch(
                                hub.bleHackrf,
                                { on -> if (on) Hub.longRangeBle(true) else Hub.watch(Mode.ALL) },
                                colors = SwitchDefaults.colors(checkedTrackColor = C.cyan),
                            )
                        }
                        if (hub.bleHackrf) {
                            FlowRow(
                                Modifier.fillMaxWidth().padding(top = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                val chOptions = listOf(0 to "Hop 37-39", 39 to "Lock Ch 39", 37 to "Ch 37", 38 to "Ch 38")
                                for ((chVal, label) in chOptions) {
                                    val active = hub.hackrfBleChannelLock == chVal
                                    Row(
                                        Modifier.defaultMinSize(minHeight = 28.dp)
                                            .background(if (active) C.cyan.copy(alpha = 0.18f) else C.raised, RoundedCornerShape(8.dp))
                                            .border(1.dp, if (active) C.cyan else C.line, RoundedCornerShape(8.dp))
                                            .clickable { Hub.setBleChannelLock(chVal) }
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(label, color = if (active) C.cyan else C.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                                Row(
                                    Modifier.defaultMinSize(minHeight = 28.dp)
                                        .background(if (hub.hackrfBleAutoAgc) C.green.copy(alpha = 0.16f) else C.raised, RoundedCornerShape(8.dp))
                                        .border(1.dp, if (hub.hackrfBleAutoAgc) C.green else C.line, RoundedCornerShape(8.dp))
                                        .clickable { Hub.setBleAutoAgc(!hub.hackrfBleAutoAgc) }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(if (hub.hackrfBleAutoAgc) "Auto-AGC ON" else "Manual Gain", color = if (hub.hackrfBleAutoAgc) C.green else C.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            if (hub.hackrfBleChannelLock == 39) {
                                Text("Ch 39 (2480 MHz) sits above Wi-Fi Ch 11 — cleanest channel for max-range hunting.", color = C.muted, fontSize = 10.5.sp, modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                }
            }

            if (source == DeviceSource.AIR && hub.aircraft.isEmpty()) {
                item(key = "air-hint") {
                    Card(Modifier.padding(top = 6.dp)) {
                        Text("No live aircraft heard yet", color = C.text, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (hub.radioOk) "Listening on 1090 MHz ADS-B (2.5 s every 12 s in All mode, or open Scope -> Aircraft for 100% continuous radar)."
                            else "Plug in your HackRF One via USB-OTG to decode live 1090 MHz ADS-B aircraft.",
                            color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }

            val categoriesToShow = if (catFilter != null) listOf(catFilter) else AllDeviceCategories
            var shownAny = false
            for (cat in categoriesToShow) {
                val rows = byCat[cat].orEmpty()
                if (rows.isEmpty()) continue
                shownAny = true
                categorySection(cat, rows.size, open) {
                    items(rows.take(100), key = { it.key }) { entry ->
                        when (entry) {
                            is LiveEntry.Ble -> bleRow(hub, entry.dev) { inspected = it }
                            is LiveEntry.Wifi -> wifiRow(hub, entry.net, entry.category)
                            is LiveEntry.Cell -> cellRow(entry.obs, entry.flag, entry.category)
                            is LiveEntry.Air -> airRow(hub, entry.ac)
                            is LiveEntry.Rf -> rfFindingRow(entry.finding, entry.category)
                        }
                    }
                }
            }

            if (!shownAny) {
                item(key = "empty-state") {
                    Text(
                        when {
                            catFilter != null -> "No ${catFilter.title.lowercase()} heard right now."
                            threatsOnly -> "No active threat devices heard right now."
                            source == DeviceSource.BT -> "No Bluetooth devices heard yet (is Bluetooth on?)."
                            source == DeviceSource.WIFI -> "No Wi-Fi networks heard yet (is Wi-Fi on?)."
                            source == DeviceSource.CELLS -> "No cellular towers reported yet."
                            else -> "Scanning nearby radios…"
                        },
                        color = C.muted, fontSize = 12.5.sp, modifier = Modifier.padding(top = 12.dp, start = 2.dp),
                    )
                }
            }

            // Collapsed "Yours" section at bottom when not filtering to a specific category
            if (catFilter == null && !threatsOnly && (source == DeviceSource.ALL || source == DeviceSource.BT || source == DeviceSource.WIFI)) {
                val myBle = if (source == DeviceSource.WIFI) emptyList() else hub.sensors.ble.filter { it.addr in hub.mine }
                val myWifi = if (source == DeviceSource.BT) emptyList() else hub.sensors.wifi.filter { it.bssid in hub.mine }
                val totalMine = myBle.size + myWifi.size
                if (totalMine > 0) {
                    section("Yours", totalMine, open) {
                        items(myBle, key = { "my-b-" + it.addr }) { d -> bleRow(hub, d) { inspected = it } }
                        items(myWifi, key = { "my-w-" + it.bssid }) { w -> wifiRow(hub, w, wifiCategoryOf(w)) }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    if (pickerOpen) {
        CategoryPickerSheet(
            counts = countsAll,
            selected = catFilter,
            threatsOnly = threatsOnly,
            totalAll = allEntries.size,
            totalThreats = allEntries.count { it.category.threat },
            onSelectAll = {
                catFilterName = null
                threatsOnly = false
                pickerOpen = false
            },
            onSelectThreats = {
                catFilterName = null
                threatsOnly = true
                sourceIdx = 0
                pickerOpen = false
            },
            onSelectCategory = { cat ->
                catFilterName = cat.name
                threatsOnly = false
                // Ensure the chosen category is never hidden by a narrow radio-only source tab
                val presentInCurrent = sourceEntries.any { it.category == cat }
                if (!presentInCurrent && sourceIdx != 0) sourceIdx = 0
                pickerOpen = false
            },
            onDismiss = { pickerOpen = false },
        )
    }

    liveInspected?.let { dev ->
        BleInspectorSheet(dev = dev, mine = dev.addr in hub.mine, onDismiss = { inspected = null })
    }
}

/**
 * Organized 2-column Tactical Category Grid sheet displaying EVERY category from the Map
 * (all 19 Threat & Alert categories + all 21 Everyday & Infrastructure categories) with live counts.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CategoryPickerSheet(
    counts: Map<Category, Int>,
    selected: Category?,
    threatsOnly: Boolean,
    totalAll: Int,
    totalThreats: Int,
    onSelectAll: () -> Unit,
    onSelectThreats: () -> Unit,
    onSelectCategory: (Category) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val threatCats = remember { AllDeviceCategories.filter { it.threat } }
    val everydayCats = remember { AllDeviceCategories.filter { !it.threat } }
    val threatRows = remember(threatCats, counts) {
        threatCats.sortedByDescending { (counts[it] ?: 0) > 0 }.chunked(2)
    }
    val everydayRows = remember(everydayCats, counts) {
        everydayCats.sortedByDescending { (counts[it] ?: 0) > 0 }.chunked(2)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = C.bg,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Categories", color = C.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text("All ${AllDeviceCategories.size} Map & RF categories — active counts live", color = C.muted, fontSize = 11.5.sp)
                }
                Box(Modifier.size(36.dp).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Close, "Close categories", tint = C.muted, modifier = Modifier.size(20.dp))
                }
            }

            // Quick top preset row: All vs Threats only
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val allSel = selected == null && !threatsOnly
                Row(
                    Modifier.weight(1f).defaultMinSize(minHeight = 42.dp)
                        .background(if (allSel) C.cyan.copy(alpha = 0.18f) else C.panel, RoundedCornerShape(12.dp))
                        .border(1.5.dp, if (allSel) C.cyan else C.line, RoundedCornerShape(12.dp))
                        .clickable(onClick = onSelectAll)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("All devices", color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Text("$totalAll", color = C.cyan, fontSize = 12.5.sp, fontFamily = Mono, fontWeight = FontWeight.Bold)
                }
                Row(
                    Modifier.weight(1f).defaultMinSize(minHeight = 42.dp)
                        .background(if (threatsOnly) C.red.copy(alpha = 0.18f) else C.panel, RoundedCornerShape(12.dp))
                        .border(1.5.dp, if (threatsOnly) C.red else if (totalThreats > 0) C.red.copy(alpha = 0.5f) else C.line, RoundedCornerShape(12.dp))
                        .clickable(onClick = onSelectThreats)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(8.dp).background(C.red, CircleShape))
                    Spacer(Modifier.width(6.dp))
                    Text("Threats", color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Text("$totalThreats", color = if (totalThreats > 0) C.red else C.muted, fontSize = 12.5.sp, fontFamily = Mono, fontWeight = FontWeight.Bold)
                }
            }

            LazyColumn(
                Modifier.fillMaxWidth().weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "hdr-threats") {
                    SectionTitle("Threats & alerts (${threatCats.size})", Modifier.padding(top = 2.dp))
                }
                items(threatRows, key = { "tr-" + it.joinToString("-") { c -> c.name } }) { pair ->
                    CategoryGridRow(pair, counts, selected, onSelectCategory)
                }
                item(key = "hdr-everyday") {
                    SectionTitle("Everyday devices & infrastructure (${everydayCats.size})", Modifier.padding(top = 8.dp))
                }
                items(everydayRows, key = { "ev-" + it.joinToString("-") { c -> c.name } }) { pair ->
                    CategoryGridRow(pair, counts, selected, onSelectCategory)
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun CategoryGridRow(
    pair: List<Category>,
    counts: Map<Category, Int>,
    selected: Category?,
    onSelect: (Category) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (cat in pair) {
            val n = counts[cat] ?: 0
            val col = categoryColor(cat)
            val isSel = selected == cat
            val active = n > 0
            Row(
                Modifier.weight(1f).defaultMinSize(minHeight = 52.dp)
                    .background(
                        when {
                            isSel -> col.copy(alpha = 0.22f)
                            active -> C.panel
                            else -> C.panel.copy(alpha = 0.55f)
                        },
                        RoundedCornerShape(12.dp),
                    )
                    .border(
                        if (isSel) 1.5.dp else 1.dp,
                        when {
                            isSel -> col
                            active -> col.copy(alpha = 0.55f)
                            else -> C.line.copy(alpha = 0.6f)
                        },
                        RoundedCornerShape(12.dp),
                    )
                    .clickable { onSelect(cat) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).background(if (active || isSel) col else col.copy(alpha = 0.35f), CircleShape))
                Spacer(Modifier.width(7.dp))
                Text(categoryIcon(cat), fontSize = 14.sp)
                Spacer(Modifier.width(6.dp))
                Text(
                    cat.title,
                    color = if (active || isSel) C.text else C.muted,
                    fontSize = 12.sp,
                    fontWeight = if (active || isSel) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 2,
                    lineHeight = 14.sp,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (active) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "$n",
                        color = col,
                        fontSize = 12.sp,
                        fontFamily = Mono,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        if (pair.size == 1) Spacer(Modifier.weight(1f))
    }
}

private fun LazyListScope.categorySection(
    cat: Category,
    n: Int,
    open: SnapshotStateMap<String, Boolean>,
    rows: LazyListScope.() -> Unit,
) {
    if (n == 0) return
    val key = cat.title
    val isOpen = open[key] ?: (key !in ClosedByDefault)
    val col = categoryColor(cat)
    item(key = "catsec-${cat.name}") {
        Row(
            Modifier.fillMaxWidth().defaultMinSize(minHeight = 42.dp)
                .clickable { open[key] = !isOpen }
                .padding(top = 6.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (isOpen) "▾" else "▸", color = C.muted, fontSize = 14.sp, modifier = Modifier.width(18.dp))
            Box(Modifier.size(9.dp).background(col, CircleShape))
            Spacer(Modifier.width(7.dp))
            Text(categoryIcon(cat), fontSize = 13.sp)
            Spacer(Modifier.width(6.dp))
            Text(
                cat.title.uppercase(),
                color = if (cat.threat) col else C.muted,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.2.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text("$n", color = C.text, fontSize = 12.sp, fontFamily = Mono)
        }
    }
    if (isOpen) rows()
}

private fun LazyListScope.section(
    title: String,
    n: Int,
    open: SnapshotStateMap<String, Boolean>,
    rows: LazyListScope.() -> Unit,
) {
    if (n == 0) return
    val isOpen = open[title] ?: (title !in ClosedByDefault)
    item(key = "sec-$title") { Expander(title, n, isOpen) { open[title] = !isOpen } }
    if (isOpen) rows()
}

@Composable
private fun bleRow(hub: HubState, d: BleDev, onInspect: (BleDev) -> Unit) {
    val cat = bleCategoryOf(d)
    val accent = if (cat.threat) categoryColor(cat) else C.line
    val phyTag = d.phy.takeIf { it.isNotEmpty() && it != "LE 1M" && it != "HackRF" }
    DevRow(
        icon = bleIcon(d.kind, d.group),
        title = d.label,
        sub = listOfNotNull(phyTag, d.vendor, d.detail.takeIf { it.isNotEmpty() && it.length < 70 }, d.addr).joinToString(" · "),
        rssi = d.rssi,
        accent = accent,
        id = d.addr,
        mine = d.addr in hub.mine,
        hackrf = d.viaHackRf,
        broadcastsPos = d.rid?.lat != null,
        onClick = { onInspect(d) },
    )
}

@Composable
private fun wifiRow(hub: HubState, w: WifiNet, cat: Category) {
    val title = w.rid?.title ?: w.label?.let { "$it · ${w.ssid.ifEmpty { "(hidden)" }}" } ?: w.ssid.ifEmpty { "(hidden network)" }
    val sub = listOfNotNull(w.rid?.detail?.ifEmpty { null }, w.ident, w.vendor, "${w.centreMHz.toInt()} MHz", w.bssid).joinToString(" · ")
    DevRow(
        icon = categoryIcon(cat),
        title = title,
        sub = sub,
        rssi = w.rssi,
        accent = if (cat.threat) categoryColor(cat) else C.line,
        id = w.bssid,
        mine = w.bssid in hub.mine,
        broadcastsPos = w.rid?.lat != null,
    )
}

@Composable
private fun cellRow(c: CellObs, flag: String?, cat: Category) {
    val net = MapAgg.network(c.mccMnc)
    val title = "$net ${c.rat}" + (c.bandLabel?.let { " · $it" } ?: "") + if (c.serving) " (serving)" else ""
    val sub = listOfNotNull(
        flag?.let { "⚠ $it" },
        c.timingAdvance?.let { "TA $it (~${(it * 78.12).toInt()} m)" },
        "TAC ${c.tacLac} · CID ${c.cellId} · ${c.pciPsc} · ${c.channel}",
    ).joinToString(" · ")
    DevRow(
        icon = categoryIcon(cat),
        title = title,
        sub = sub,
        rssi = c.dbm,
        accent = if (flag != null) C.red else categoryColor(cat),
    )
}

@Composable
private fun airRow(hub: HubState, ac: Aircraft) {
    val loc = hub.sensors.location
    val acLat = ac.lat
    val acLon = ac.lon
    val dist = if (loc != null && acLat != null && acLon != null) {
        val (d, b) = MapAgg.distanceBearing(loc.lat, loc.lon, acLat, acLon)
        MapAgg.formatDistanceBearing(d, b)
    } else null
    val title = if (ac.callsign.isNotEmpty()) "${ac.callsign} (${ac.icao})" else "Aircraft ${ac.icao}"
    val sub = listOfNotNull(
        ac.role.label,
        ac.country.ifEmpty { null },
        ac.telemetryLine().ifEmpty { null },
        dist,
    ).joinToString(" · ")
    DevRow(
        icon = aircraftIcon(ac),
        title = title,
        sub = sub,
        rssi = ac.levelDbfs.toInt(),
        accent = aircraftColor(ac),
        broadcastsPos = ac.hasPosition,
        onClick = if (ac.hasPosition) ({ Hub.showAircraftOnMap(ac.icao) }) else null,
    )
}

@Composable
private fun rfFindingRow(f: Finding, cat: Category) {
    val col = categoryColor(cat)
    val sub = listOfNotNull(
        if (f.freqMHz > 0) "${"%.1f".format(f.freqMHz)} MHz" else null,
        f.protocol.ifEmpty { null },
        f.assessment?.mostLikely,
    ).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp)
            .background(C.panel, RoundedCornerShape(10.dp))
            .clickable { Hub.trackFinding(f) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(4.dp).defaultMinSize(minHeight = 52.dp).background(col, RoundedCornerShape(2.dp)))
        Spacer(Modifier.width(8.dp))
        Text(categoryIcon(cat), fontSize = 18.sp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f).padding(vertical = 7.dp)) {
            Text(f.title, color = C.text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(sub, color = C.muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text("${f.strengthDb.toInt()} dB", color = C.muted, fontFamily = Mono, fontSize = 11.5.sp, modifier = Modifier.padding(horizontal = 6.dp))
        Box(Modifier.size(44.dp).clickable { Hub.trackFinding(f) }, contentAlignment = Alignment.Center) {
            Text("⌖", color = C.cyan, fontSize = 22.sp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun BleInspectorSheet(dev: BleDev, mine: Boolean, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var gattRes by remember(dev.addr) { mutableStateOf<GattInspector.Result?>(null) }
    var gattCancel by remember(dev.addr) { mutableStateOf<(() -> Unit)?>(null) }
    var ringMsg by remember(dev.addr) { mutableStateOf<Triple<String, Boolean, Boolean>?>(null) }
    var ringCancel by remember(dev.addr) { mutableStateOf<(() -> Unit)?>(null) }

    DisposableEffect(dev.addr) {
        onDispose {
            gattCancel?.invoke()
            ringCancel?.invoke()
        }
    }

    val decoded = remember(dev.rawAdvHex, dev.rssi) {
        if (dev.rawAdvHex.isBlank()) emptyList()
        else runCatching { AdvDecoder.describe(AdvParser.hex(dev.rawAdvHex), rssi = dev.rssi) }.getOrDefault(emptyList())
    }
    val structuralFp = remember(dev.rawAdvHex) {
        if (dev.rawAdvHex.isBlank()) null
        else runCatching { AdvDecoder.structuralFingerprint(AdvParser.fromRawAdvBytes(AdvParser.hex(dev.rawAdvHex), dev.addr, dev.rssi, dev.lastSeen)) }.getOrNull()
    }
    val calDist = remember(dev.rssi, dev.txPower1m) {
        dev.txPower1m?.let { tx1m ->
            "${AdvDecoder.formatDistance(AdvDecoder.estimateDistanceM(dev.rssi, tx1m))} (calibrated TX1m $tx1m dBm)"
        }
    }
    val cadenceText = remember(dev.addr, dev.lastSeen) { Hub.cadence.cadenceText(dev.addr, System.currentTimeMillis()) }
    val canRing = remember(dev.addr, dev.kind, dev.group, dev.adv, dev.label) { TrackerRinger.supportsRing(dev) }
    val addrKind = remember(dev.addr, dev.isRandomAddr) { AdvDecoder.classifyAddress(dev.addr, dev.isRandomAddr) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = C.bg,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(bleIcon(dev.kind, dev.group), fontSize = 22.sp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(dev.label, color = if (mine) C.green else C.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(
                        listOfNotNull(dev.group, dev.vendor, dev.phy.ifEmpty { null }, "${dev.rssi} dBm").joinToString(" · "),
                        color = C.muted, fontSize = 11.5.sp,
                    )
                }
            }

            Card {
                Text("${dev.addr}  ($addrKind)", color = C.text, fontSize = 12.sp, fontFamily = Mono)
                if (calDist != null) Text("Est. range: $calDist", color = C.green, fontSize = 11.5.sp, fontFamily = Mono, modifier = Modifier.padding(top = 4.dp))
                if (structuralFp != null) Text("Radio FP: ${structuralFp.id}  (${structuralFp.summary})", color = C.cyan, fontSize = 10.5.sp, fontFamily = Mono, modifier = Modifier.padding(top = 4.dp))
                if (dev.detail.isNotBlank()) Text(dev.detail, color = C.muted, fontSize = 11.5.sp, modifier = Modifier.padding(top = 4.dp))
                if (cadenceText != null) Text("Cadence: $cadenceText", color = C.cyan, fontSize = 11.5.sp, fontFamily = Mono, modifier = Modifier.padding(top = 4.dp))
                if (dev.adv.isNotBlank()) Text("IDs: ${dev.adv}", color = C.muted, fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(top = 4.dp))
            }

            dev.rid?.info?.let { ridInfo ->
                val rows = remember(ridInfo) { ridInfo.telemetryLines() }
                Card(accent = if (ridInfo.isEmergency) C.red else C.cyan) {
                    SectionTitle(if (ridInfo.isEmergency) "⚠ Drone Emergency Telemetry" else "Live Drone Telemetry")
                    Spacer(Modifier.height(4.dp))
                    for ((k, v) in rows) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                            Text("$k:", color = C.muted, fontSize = 11.5.sp, modifier = Modifier.width(105.dp))
                            Text(v, color = if (ridInfo.isEmergency && k == "Status") C.red else C.text, fontSize = 11.5.sp, fontFamily = Mono, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("⌖ Track", C.cyan) {
                    Hub.trackRadio(dev.addr, dev.label)
                    onDismiss()
                }
                PillButton(if (mine) "★ Marked mine" else "☆ Mark mine", if (mine) C.green else C.muted) {
                    Hub.toggleMine(dev.addr)
                }
                val gattBusy = gattRes != null && !gattRes!!.done
                PillButton(if (gattBusy) "Inspecting…" else "Inspect GATT", C.cyan) {
                    if (!gattBusy) {
                        gattCancel?.invoke()
                        gattCancel = GattInspector.inspect(ctx, dev.addr) { gattRes = it }
                    }
                }
                if (canRing) {
                    val ringBusy = ringMsg != null && !ringMsg!!.second
                    PillButton(if (ringBusy) "Ringing…" else "🔊 Play Sound", C.amber) {
                        if (!ringBusy) {
                            ringCancel?.invoke()
                            ringCancel = TrackerRinger.ring(ctx, dev.addr) { msg, done, ok ->
                                ringMsg = Triple(msg, done, ok)
                            }
                        }
                    }
                }
            }

            ringMsg?.let { (msg, done, ok) ->
                Card(accent = if (ok) C.green else if (!done) C.amber else C.red) {
                    SectionTitle("Tracker Sound")
                    Text(msg, color = if (ok) C.green else C.text, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                    Text("Explicit on-demand BLE connect — works only when a separated tracker exposes DULT, Find My, or AirTag sound GATT.",
                        color = C.muted, fontSize = 10.5.sp, modifier = Modifier.padding(top = 2.dp))
                }
            }

            gattRes?.let { r ->
                Card(accent = if (r.error != null) C.amber else C.cyan) {
                    SectionTitle("GATT Inspection")
                    Text(r.status, color = if (r.error != null) C.amber else C.cyan, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                    r.error?.let { Text(it, color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp)) }
                    r.batteryPct?.let { pct ->
                        Text("Battery: $pct%", color = C.green, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp))
                    }
                    if (r.deviceInfo.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        for ((k, v) in r.deviceInfo) {
                            Text("$k: $v", color = C.text, fontSize = 11.5.sp, fontFamily = Mono)
                        }
                    }
                    if (r.services.isNotEmpty()) {
                        Text("Services (${r.services.size}):", color = C.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
                        for (s in r.services) {
                            Text("• $s", color = C.text, fontSize = 11.sp, fontFamily = Mono)
                        }
                    }
                }
            }

            Card {
                SectionTitle("Decoded Raw Advert (${decoded.size} structures)")
                if (decoded.isEmpty()) {
                    Text("No raw advertising bytes captured yet for this device.", color = C.muted, fontSize = 11.5.sp, modifier = Modifier.padding(top = 4.dp))
                } else {
                    for (line in decoded) {
                        Column(Modifier.padding(top = 6.dp)) {
                            Text(line.text, color = C.text, fontSize = 12.sp)
                            Text(line.hex, color = C.muted, fontSize = 10.5.sp, fontFamily = Mono)
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}
