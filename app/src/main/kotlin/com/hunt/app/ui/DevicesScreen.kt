package com.hunt.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Search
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.BleDev
import com.hunt.app.BuildConfig
import com.hunt.app.CellObs
import com.hunt.app.ClassicDev
import com.hunt.app.ClassicScanner
import com.hunt.app.EspTargets
import com.hunt.app.GattInspector
import com.hunt.app.Hub
import com.hunt.app.HubState
import com.hunt.app.MapStore
import com.hunt.app.TrackerRinger
import com.hunt.app.UserSignatures
import com.hunt.app.WifiNet
import com.hunt.core.adsb.Aircraft
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.adsb.EmergencyStatus
import com.hunt.core.detect.Category
import com.hunt.core.detect.Finding
import com.hunt.core.detect.SignatureFromAdvert
import com.hunt.core.detect.WifiChannelInfo
import com.hunt.core.engine.Mode
import com.hunt.core.engine.RadarTracker
import com.hunt.core.ident.AdvDecoder
import com.hunt.core.ident.AdvParser
import com.hunt.core.ident.RuleDb
import com.hunt.core.ident.Vendors
import com.hunt.core.map.MapAgg
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Every strict category shown on the Map (threats first, then everyday devices & infrastructure). */
val AllDeviceCategories: List<Category> = Category.entries.filter { it != Category.OTHER }
private val ClosedByDefault = setOf(Category.UNNAMED.title, "Yours")

private enum class DeviceSource(val label: String) {
    ALL("All"), BT("BT"), WIFI("Wi-Fi"), CELLS("Cells"), AIR("Air")
}

private enum class DeviceSort(val label: String) {
    STRONGEST("Strongest"), NEWEST("Newest"), NAME("A–Z")
}

/** One live item in the unified Devices list, tagged with its exact Map [Category]. */
private sealed class LiveEntry(val key: String, val category: Category, val sortRssi: Int, val seenMs: Long, val sortName: String) {
    class Ble(val dev: BleDev, cat: Category) : LiveEntry("b-${dev.addr}", cat, dev.rssi, dev.lastSeen, dev.label)
    class Classic(val dev: ClassicDev, cat: Category) : LiveEntry("btc-${dev.mac}", cat, dev.rssi, dev.lastMs, dev.label)
    class Wifi(val net: WifiNet, cat: Category) : LiveEntry("w-${net.bssid}", cat, net.rssi, net.seenMs, net.label ?: net.ssid)
    class Cell(val obs: CellObs, val id: String, val flag: String?, cat: Category) : LiveEntry("c-$id", cat, obs.dbm, Long.MAX_VALUE, obs.cellId)
    class Air(val ac: Aircraft, cat: Category) : LiveEntry("a-${ac.icao}", cat, ac.levelDbfs.toInt(), (ac.lastSeen * 1000).toLong(), ac.displayName)
    class Rf(val finding: Finding, cat: Category) : LiveEntry("f-${finding.key}", cat, finding.strengthDb.toInt(), (finding.t * 1000).toLong(), finding.title)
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

@Suppress("UNUSED_PARAMETER")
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
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var sortIdx by rememberSaveable { mutableIntStateOf(0) }
    val sortMode = DeviceSort.entries[sortIdx % DeviceSort.entries.size]
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    val open = remember { mutableStateMapOf<String, Boolean>() }
    var inspected by remember { mutableStateOf<BleDev?>(null) }
    val liveInspected = inspected?.let { cur -> hub.sensors.ble.firstOrNull { it.addr == cur.addr } ?: cur }
    var inspectedWifi by remember { mutableStateOf<WifiNet?>(null) }
    val liveInspectedWifi = inspectedWifi?.let { cur -> hub.sensors.wifi.firstOrNull { it.bssid == cur.bssid } ?: cur }
    var inspectedCell by remember { mutableStateOf<Triple<CellObs, String, String?>?>(null) }
    val classicDevs by ClassicScanner.devices.collectAsState()

    // Build unified live entries across ALL domains (excluding "mine" devices, shown in Yours at bottom)
    val allEntries = remember(hub.sensors.ble, classicDevs, hub.classicScan, hub.sensors.wifi, hub.sensors.cells, hub.sensors.roaming, hub.aircraft, hub.hunt?.active, hub.mine) {
        buildList {
            val bleIds = HashSet<String>(hub.sensors.ble.size + classicDevs.size)
            for (d in hub.sensors.ble) {
                if (d.addr in hub.mine) continue
                bleIds += d.addr
                add(LiveEntry.Ble(d, bleCategoryOf(d)))
            }
            if (hub.classicScan) {
                for (cd in classicDevs) {
                    if (cd.mac in hub.mine || cd.mac in bleIds) continue
                    bleIds += cd.mac
                    val cat = Category.ofGroup(MapAgg.bleGroupFor(cd.kind, cd.label))
                    add(LiveEntry.Classic(cd, cat))
                }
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
            DeviceSource.BT -> allEntries.filter { it is LiveEntry.Ble || it is LiveEntry.Classic || (it is LiveEntry.Rf && it.category == Category.FOLLOWERS) }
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

    val filteredEntries = remember(sourceEntries, catFilter, threatsOnly, searchQuery) {
        val q = searchQuery.trim()
        sourceEntries.filter { e ->
            val catOk = (catFilter == null || e.category == catFilter) && (!threatsOnly || e.category.threat)
            if (!catOk) return@filter false
            if (q.isEmpty()) return@filter true
            when (e) {
                is LiveEntry.Ble -> listOfNotNull(e.dev.label, e.dev.addr, e.dev.vendor, e.dev.detail, e.dev.adv, e.dev.group).any { it.contains(q, true) }
                is LiveEntry.Classic -> listOfNotNull(e.dev.label, e.dev.mac, e.dev.cls, e.dev.name).any { it.contains(q, true) }
                is LiveEntry.Wifi -> listOfNotNull(e.net.ssid, e.net.bssid, e.net.label, e.net.vendor, e.net.ident).any { it.contains(q, true) }
                is LiveEntry.Cell -> listOfNotNull(MapAgg.network(e.obs.mccMnc), e.obs.rat, e.obs.cellId, e.obs.channel, e.obs.bandLabel, e.obs.pciPsc).any { it.contains(q, true) }
                is LiveEntry.Air -> listOfNotNull(e.ac.callsign, e.ac.icao, e.ac.country, e.ac.role.label, e.ac.squawk).any { it.contains(q, true) }
                is LiveEntry.Rf -> listOfNotNull(e.finding.title, e.finding.protocol, e.finding.detail).any { it.contains(q, true) }
            }
        }
    }
    val byCat = remember(filteredEntries, sortMode) {
        filteredEntries.groupBy { it.category }.mapValues { (_, list) ->
            when (sortMode) {
                DeviceSort.STRONGEST -> list.sortedByDescending { it.sortRssi }
                DeviceSort.NEWEST -> list.sortedByDescending { it.seenMs }
                DeviceSort.NAME -> list.sortedBy { it.sortName.lowercase() }
            }
        }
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

        // 2b. Compact Instant Search + Sort Bar
        Row(
            Modifier.fillMaxWidth().padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f).height(38.dp)
                    .background(C.panel, RoundedCornerShape(10.dp))
                    .border(1.dp, if (searchQuery.isNotEmpty()) C.cyan else C.line, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Search, "Search live devices", tint = C.muted, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            "Filter name, MAC, SSID, vendor, UUID…",
                            color = C.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        textStyle = TextStyle(color = C.text, fontSize = 12.5.sp),
                        cursorBrush = SolidColor(C.cyan),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    Icon(
                        Icons.Filled.Close,
                        "Clear search",
                        tint = C.muted,
                        modifier = Modifier.size(16.dp).clickable { searchQuery = "" },
                    )
                }
            }
            Row(
                Modifier.height(38.dp)
                    .background(C.panel, RoundedCornerShape(10.dp))
                    .border(1.dp, C.line, RoundedCornerShape(10.dp))
                    .clickable { sortIdx = (sortIdx + 1) % DeviceSort.entries.size }
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("⇅ ${sortMode.label}", color = C.cyan, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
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
                val isOpenOverride = searchQuery.isNotBlank()
                categorySection(cat, rows.size, open, forceOpen = isOpenOverride) {
                    items(rows.take(100), key = { it.key }) { entry ->
                        when (entry) {
                            is LiveEntry.Ble -> bleRow(hub, entry.dev) { inspected = it }
                            is LiveEntry.Classic -> classicBtRow(hub, entry.dev, entry.category)
                            is LiveEntry.Wifi -> wifiRow(hub, entry.net, entry.category) { inspectedWifi = it }
                            is LiveEntry.Cell -> cellRow(entry.obs, entry.flag, entry.category) {
                                inspectedCell = Triple(entry.obs, entry.id, entry.flag)
                            }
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
                        items(myWifi, key = { "my-w-" + it.bssid }) { w -> wifiRow(hub, w, wifiCategoryOf(w)) { inspectedWifi = it } }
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
    liveInspectedWifi?.let { net ->
        WifiInspectorSheet(net = net, allWifi = hub.sensors.wifi, mine = net.bssid in hub.mine, onDismiss = { inspectedWifi = null })
    }
    inspectedCell?.let { (obs, id, flag) ->
        CellInspectorSheet(obs = obs, cellKey = id, flag = flag, allCells = hub.sensors.cells, onDismiss = { inspectedCell = null })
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
    forceOpen: Boolean = false,
    rows: LazyListScope.() -> Unit,
) {
    if (n == 0) return
    val key = cat.title
    val isOpen = forceOpen || (open[key] ?: (key !in ClosedByDefault))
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
private fun classicBtRow(hub: HubState, d: ClassicDev, cat: Category) {
    val vendor = Vendors.ouiName(d.mac)
    DevRow(
        icon = categoryIcon(cat),
        title = d.label,
        sub = listOfNotNull("BR/EDR · ${d.cls}", vendor, d.mac).joinToString(" · "),
        rssi = d.rssi,
        accent = if (cat.threat) categoryColor(cat) else C.cyan,
        id = d.mac,
        mine = d.mac in hub.mine,
    )
}

@Composable
private fun wifiRow(hub: HubState, w: WifiNet, cat: Category, onInspect: (WifiNet) -> Unit) {
    val title = w.rid?.title ?: w.label?.let { "$it · ${w.ssid.ifEmpty { "(hidden)" }}" } ?: w.ssid.ifEmpty { "(hidden network)" }
    val ch = WifiChannelInfo.fromFreqMHz(w.centreMHz)?.let { "Ch ${it.channel}" } ?: "${w.centreMHz.toInt()} MHz"
    val sub = listOfNotNull(w.rid?.detail?.ifEmpty { null }, w.ident, w.vendor, ch, w.bssid).joinToString(" · ")
    DevRow(
        icon = categoryIcon(cat),
        title = title,
        sub = sub,
        rssi = w.rssi,
        accent = if (cat.threat) categoryColor(cat) else C.line,
        id = w.bssid,
        mine = w.bssid in hub.mine,
        broadcastsPos = w.rid?.lat != null,
        onClick = { onInspect(w) },
    )
}

@Composable
private fun cellRow(c: CellObs, flag: String?, cat: Category, onInspect: () -> Unit) {
    val net = MapAgg.network(c.mccMnc)
    val brk = if (c.rat.startsWith("4G")) MapAgg.lteCellBreakdown(c.cellId) else null
    val mhz = if (c.rat.startsWith("4G") && c.earfcnInt != null) MapAgg.lteDownlinkMHz(c.earfcnInt) else null
    val title = "$net ${c.rat}" + (c.bandLabel?.let { " · $it" } ?: "") + (mhz?.let { " (${"%.1f".format(it)}M)" } ?: "") + if (c.serving) " (serving)" else ""
    val sub = listOfNotNull(
        flag?.let { "⚠ $it" },
        brk?.let { "eNB ${it.eNodeBId}:${it.sectorId}" },
        c.timingAdvance?.let { "TA $it (~${(it * 78.12).toInt()} m)" },
        "TAC ${c.tacLac} · ${c.pciPsc} · ${c.channel}",
    ).joinToString(" · ")
    DevRow(
        icon = categoryIcon(cat),
        title = title,
        sub = sub,
        rssi = c.dbm,
        accent = if (flag != null) C.red else categoryColor(cat),
        onClick = onInspect,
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
    val sigCandidates = remember(dev.adv) { SignatureFromAdvert.candidates(dev.adv) }
    val hasMapPin = remember(dev.addr) { Hub.map?.findByDeviceId(dev.addr) != null }
    var makeRuleOpen by remember { mutableStateOf(false) }
    var ruleSavedStatus by remember(dev.addr) { mutableStateOf("") }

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
                if (hasMapPin) {
                    PillButton("🗺 Map", C.blue) {
                        Hub.showDeviceOnMap(dev.addr, dev.label)
                        onDismiss()
                    }
                }
                PillButton(if (mine) "★ Marked mine" else "☆ Mark mine", if (mine) C.green else C.muted) {
                    Hub.toggleMine(dev.addr)
                }
                PillButton("📋 Copy", C.muted) {
                    val clip = listOfNotNull(dev.label, dev.addr, dev.vendor, "${dev.rssi} dBm", dev.adv.ifBlank { null }, dev.rawAdvHex.ifBlank { null }).joinToString(" | ")
                    copyPlain(ctx, "BLE device", clip)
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
                if (sigCandidates.isNotEmpty()) {
                    PillButton("＋ Make Rule", C.green) { makeRuleOpen = true }
                }
            }
            if (ruleSavedStatus.isNotEmpty()) {
                Text(ruleSavedStatus, color = C.green, fontSize = 11.5.sp, fontFamily = Mono)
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

    if (makeRuleOpen && sigCandidates.isNotEmpty()) {
        MakeSignatureDialog(
            initialLabel = dev.label.ifBlank { dev.name ?: "" },
            candidates = sigCandidates,
            onDismiss = { makeRuleOpen = false },
        ) { chosen, category, label ->
            val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val note = "field capture ${dev.addr} ${dev.rssi}dBm $stamp"
            val rules = chosen.map { SignatureFromAdvert.rule(it, category.trim(), label, note) }
            ruleSavedStatus = runCatching {
                val (added, total) = UserSignatures.addRules(ctx, rules)
                "Saved +$added custom rule(s) ($total active)"
            }.getOrElse { "Failed: ${it.message}" }
            makeRuleOpen = false
        }
    }
}

private fun copyPlain(ctx: Context, label: String, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(ctx, "Copied to clipboard", Toast.LENGTH_SHORT).show()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun WifiInspectorSheet(
    net: WifiNet,
    allWifi: List<WifiNet>,
    mine: Boolean,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val cat = wifiCategoryOf(net)
    val chInfo = remember(net.centreMHz) { WifiChannelInfo.fromFreqMHz(net.centreMHz) }
    val coChannelCount = remember(allWifi, net.centreMHz, net.bssid) {
        allWifi.count { it.bssid != net.bssid && kotlin.math.abs(it.centreMHz - net.centreMHz) < 3.0 }
    }
    val estRange = remember(net.rssi) { AdvDecoder.formatDistance(RadarTracker.distanceM(net.rssi, ref1m = -44)) }
    val hasMapPin = remember(net.bssid) { Hub.map?.findByDeviceId(net.bssid) != null }
    val espAps by EspTargets.aps.collectAsState()
    val espMatch = remember(espAps, net.bssid) { espAps.firstOrNull { it.bssid.equals(net.bssid, ignoreCase = true) } }
    val title = net.rid?.title ?: net.label ?: net.ssid.ifEmpty { "(hidden network)" }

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
                Text(categoryIcon(cat), fontSize = 22.sp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, color = if (mine) C.green else C.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(
                        listOfNotNull(cat.title, net.vendor, "${net.rssi} dBm").joinToString(" · "),
                        color = C.muted, fontSize = 11.5.sp,
                    )
                }
            }

            Card(accent = if (cat.threat) categoryColor(cat) else null) {
                Text("SSID: ${net.ssid.ifEmpty { "(hidden / blank SSID)" }}", color = C.text, fontSize = 12.5.sp, fontFamily = Mono)
                Text("BSSID: ${net.bssid}", color = C.cyan, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 3.dp))
                Text(
                    "RF: ${chInfo?.format() ?: "${net.centreMHz.toInt()} MHz"} · ${net.centreMHz.toInt()} MHz (${net.widthMHz.toInt()} MHz wide)",
                    color = C.text, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 3.dp),
                )
                Text(
                    "Est. range: $estRange · Co-channel APs: $coChannelCount",
                    color = C.green, fontSize = 11.5.sp, fontFamily = Mono, modifier = Modifier.padding(top = 3.dp),
                )
                net.ident?.takeIf { it.isNotBlank() }?.let {
                    Text("Fingerprint / IEs: $it", color = C.muted, fontSize = 11.5.sp, modifier = Modifier.padding(top = 4.dp))
                }
                net.rule?.let { rm ->
                    Text("Rule match: ${rm.rule.label} (${rm.why})", color = C.amber, fontSize = 11.5.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }

            net.rid?.info?.let { ridInfo ->
                val rows = remember(ridInfo) { ridInfo.telemetryLines() }
                Card(accent = if (ridInfo.isEmergency) C.red else C.cyan) {
                    SectionTitle(if (ridInfo.isEmergency) "⚠ Drone Emergency Telemetry" else "Live Wi-Fi Drone Remote ID")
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
                    Hub.trackRadio(net.bssid, title)
                    onDismiss()
                }
                if (hasMapPin) {
                    PillButton("🗺 Map", C.blue) {
                        Hub.showDeviceOnMap(net.bssid, title)
                        onDismiss()
                    }
                }
                PillButton(if (mine) "★ Marked mine" else "☆ Mark mine", if (mine) C.green else C.muted) {
                    Hub.toggleMine(net.bssid)
                }
                if (BuildConfig.HAS_ESP && espMatch != null) {
                    PillButton(if (espMatch.selected) "⚡ ESP Selected" else "⚡ Select in ESP", C.amber) {
                        EspTargets.toggleAp(espMatch.bssid)
                    }
                }
                PillButton("📋 Copy", C.muted) {
                    val clip = listOfNotNull(net.ssid.ifEmpty { "(hidden)" }, net.bssid, net.vendor, chInfo?.format(), "${net.rssi} dBm").joinToString(" | ")
                    copyPlain(ctx, "Wi-Fi AP", clip)
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CellInspectorSheet(
    obs: CellObs,
    cellKey: String,
    flag: String?,
    allCells: List<CellObs>,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val net = MapAgg.network(obs.mccMnc)
    val brk = remember(obs.cellId, obs.rat) { if (obs.rat.startsWith("4G")) MapAgg.lteCellBreakdown(obs.cellId) else null }
    val mhz = remember(obs.earfcnInt, obs.rat) {
        if (obs.rat.startsWith("4G") && obs.earfcnInt != null) MapAgg.lteDownlinkMHz(obs.earfcnInt) else null
    }
    val sameSiteCount = remember(allCells, brk) {
        if (brk == null) 0
        else allCells.count { c -> c !== obs && c.rat.startsWith("4G") && MapAgg.lteENodeBId(c.cellId) == brk.eNodeBId }
    }
    val hasMapPin = remember(cellKey) { Hub.map?.findByDeviceId(cellKey) != null }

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
                Text(if (flag != null) "🗼" else "📶", fontSize = 22.sp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "$net ${obs.rat}" + if (obs.serving) " (Serving)" else " (Neighbour)",
                        color = if (flag != null) C.red else C.text,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        listOfNotNull(obs.bandLabel, mhz?.let { "${"%.1f".format(it)} MHz DL" }, "${obs.dbm} dBm").joinToString(" · "),
                        color = C.muted,
                        fontSize = 11.5.sp,
                    )
                }
            }

            Card(accent = if (flag != null) C.red else C.cyan) {
                if (flag != null) {
                    Text("⚠ $flag", color = C.red, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 6.dp))
                }
                Text("PLMN (MCC-MNC): ${obs.mccMnc} ($net)", color = C.text, fontSize = 12.sp, fontFamily = Mono)
                if (brk != null) {
                    Text(
                        "Physical Site: eNodeB ${brk.eNodeBId} · Sector ${brk.sectorId}" +
                            if (sameSiteCount > 0) " (+$sameSiteCount other sector/carrier on this mast)" else "",
                        color = C.green, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 3.dp),
                    )
                }
                Text("Cell ID: ${obs.cellId} · ${obs.pciPsc}", color = C.text, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 3.dp))
                Text("TAC / LAC: ${obs.tacLac} · Channel: ${obs.channel}", color = C.text, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 3.dp))
                obs.timingAdvance?.let { ta ->
                    Text("Timing Advance: $ta (~${(ta * 78.12).toInt()} m radius)", color = C.cyan, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.padding(top = 3.dp))
                }
                if (!obs.trusted) {
                    Text("⚠ Modem band vs EARFCN mismatch (excluded from CSS baseline)", color = C.amber, fontSize = 11.5.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasMapPin) {
                    PillButton("🗺 Show on Map", C.cyan) {
                        Hub.showDeviceOnMap(cellKey, "$net ${obs.rat}")
                        onDismiss()
                    }
                }
                PillButton("📋 Copy Cell", C.muted) {
                    val clip = listOfNotNull(
                        "$net ${obs.rat}",
                        "PLMN ${obs.mccMnc}",
                        brk?.let { "eNodeB ${it.eNodeBId} sec ${it.sectorId}" },
                        "CID ${obs.cellId}",
                        "TAC ${obs.tacLac}",
                        obs.channel,
                        obs.pciPsc,
                        "${obs.dbm} dBm",
                    ).joinToString(" | ")
                    copyPlain(ctx, "Cell tower", clip)
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}
