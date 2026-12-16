package com.hunt.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.BuildConfig
import com.hunt.app.FlipperLink
import com.hunt.app.Hub
import com.hunt.app.HubState
import com.hunt.core.detect.Finding
import com.hunt.core.detect.RfPresets
import com.hunt.core.detect.Tier
import com.hunt.core.engine.LogEntry
import com.hunt.core.engine.Mode
import com.hunt.core.marauder.ActiveRadio
import com.hunt.core.marauder.EspCaptureMode
import com.hunt.core.marauder.UsbRadioChoice

/** Alert categories, in the order they're shown everywhere (tiles, sections). */
/** Short names of every threat category, in display order (see core Category: the app's one category list). */
internal val CategoryList = com.hunt.core.detect.Tile.entries.map { it.short }
private val TileList = com.hunt.core.detect.Tile.tiles.map { it.short }
private val CategoryTitle = com.hunt.core.detect.Tile.entries.associate { it.short to it.title } + ("Other" to "Other")

/** The Alerts tile a finding belongs to. */
internal fun category(kind: String) = com.hunt.core.detect.Category.of(kind).tile?.short ?: "Other"

private data class SessionAlertRow(
    val latest: LogEntry,
    val count: Int,
)

/**
 * Alerts: "is anything wrong right now" + quick review of alerts that fired earlier in this session while the phone
 * was in your pocket. Radios status (and what the HackRF watches) at the top, category tiles that filter, then
 * active threats grouped by category, live spectrum/waterfall, recent session history, and background RF notes.
 */
@Composable
fun AlertsScreen(hub: HubState, onTools: () -> Unit, onDevices: () -> Unit) {
    val h = hub.hunt
    val (active, alerts, background) = remember(h?.active) {
        val act = h?.active.orEmpty().filter { it.kind != "rx_artefact" }
        val (al, bg) = act.partition { it.tier != Tier.QUIET }
        Triple(act, al, bg)
    }
    // Item trackers away from their owner are threats even before the follower logic fires.
    val trackers = remember(hub.sensors.ble, hub.mine) { hub.sensors.ble.filter { it.kind == "tracker" && it.addr !in hub.mine } }
    // Earlier non-quiet alerts from this session that have since gone quiet (not currently active).
    val recentHistory = remember(h?.log, alerts, hub.mine) {
        val activeKeys = alerts.mapTo(HashSet()) { it.key }
        val eligible = h?.log.orEmpty().filter { e ->
            e.finding.tier != Tier.QUIET &&
                e.finding.kind != "rx_artefact" &&
                e.finding.key !in activeKeys &&
                (e.finding.deviceId.isEmpty() || e.finding.deviceId !in hub.mine)
        }
        eligible
            .groupBy { it.finding.key }
            .values
            .map { grp -> SessionAlertRow(latest = grp.maxBy { it.t }, count = grp.size) }
            .sortedByDescending { it.latest.t }
            .take(25)
    }

    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    var showHistory by rememberSaveable { mutableStateOf(false) }
    var showBg by rememberSaveable { mutableStateOf(false) }
    val filteredHistory = remember(recentHistory, filter) {
        if (filter == null) recentHistory else recentHistory.filter { category(it.latest.finding.kind) == filter }
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Spacer(Modifier.height(2.dp)) }
        alerts.firstOrNull { it.tier == Tier.LOUD }?.let { f -> item { AlertBanner(f) } }
        item { RadioCard(hub, onTools, onDevices) }
        item { CategoryTiles(active, trackers.size, filter) { c -> filter = if (filter == c) null else c } }
        val groups = (CategoryList + "Other").filter { filter == null || it == filter }.mapNotNull { cat ->
            val inCat = alerts.filter { category(it.kind) == cat }
            val extra = if (cat == "Trackers") trackers.filter { d -> inCat.none { it.deviceId == d.addr } } else emptyList()
            if (inCat.isEmpty() && extra.isEmpty()) null else Triple(cat, inCat, extra)
        }
        if (groups.isEmpty()) item {
            Card {
                Text(if (filter != null) "No ${CategoryTitle[filter]?.lowercase()} alerts" else "No threats right now",
                    color = C.text, fontWeight = FontWeight.SemiBold)
                val historyNote = if (filter == null && recentHistory.isNotEmpty()) {
                    " · ${recentHistory.size} earlier alert${if (recentHistory.size == 1) "" else "s"} logged below."
                } else ""
                Text((if (filter != null) "Tap the tile again to show everything."
                    else if (hub.radioOk) "Watching the airwaves and checking phone radios"
                    else "Phone radios are still checking for trackers, Remote ID drones and fake cells") + historyNote,
                    color = C.muted, fontSize = 12.sp)
            }
        }
        for ((cat, inCat, extra) in groups) {
            item(key = "h-$cat") { SectionTitle("${CategoryTitle[cat]} (${inCat.size + extra.size})", Modifier.padding(top = 4.dp)) }
            items(inCat, key = { it.key }) { f -> FindingCard(f, hub) }
            items(extra, key = { "trk-" + it.addr }) { d ->
                DevRow("📍", d.label, listOfNotNull(d.detail.ifEmpty { null }, d.vendor).joinToString(" · "), d.rssi, C.violet,
                    id = d.addr, hackrf = d.viaHackRf)
            }
        }
        if (hub.radioOk && h?.radioLive == true && !hub.bleHackrf && !hub.adsbHackrf) item { SpectrumCard(hub) }
        if (filteredHistory.isNotEmpty()) {
            item(key = "hist-exp") {
                Expander("Earlier this session (quiet now)", filteredHistory.size, showHistory) { showHistory = !showHistory }
            }
            if (showHistory) {
                items(filteredHistory, key = { "hist-" + it.latest.finding.key }) { row ->
                    SessionHistoryRow(row, hub)
                }
            }
        }
        if (background.isNotEmpty()) {
            item { Expander("Background — not threats", background.size, showBg) { showBg = !showBg } }
            if (showBg) items(background, key = { "bg-" + it.key }) { f -> FindingCard(f, hub) }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun SessionHistoryRow(row: SessionAlertRow, hub: HubState) {
    val e = row.latest
    val f = e.finding
    val col = C.tier(f.tier)
    val ageSec = (Hub.now() - e.t).toInt().coerceAtLeast(1)
    val ageText = when {
        ageSec < 60 -> "${ageSec}s ago"
        ageSec < 3600 -> "${ageSec / 60}m ago"
        else -> "${ageSec / 3600}h ${(ageSec % 3600) / 60}m ago"
    }
    val hasMap = (e.lat != null && e.lon != null) || (f.deviceId.isNotEmpty() && Hub.map?.findByDeviceId(f.deviceId) != null)
    Card(accent = col.copy(alpha = 0.65f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).background(col, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(
                f.title + if (row.count > 1) "  ×${row.count}" else "",
                color = C.text,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(ageText, color = C.muted, fontSize = 11.sp, fontFamily = Mono)
        }
        val meta = listOfNotNull(
            f.assessment?.mostLikely,
            if (f.freqMHz > 0) "${"%.2f".format(f.freqMHz)} MHz" else null,
            if (f.strengthDb != 0.0) "${"%.0f".format(f.strengthDb)} dB" else null,
        ).joinToString(" · ")
        if (meta.isNotEmpty()) {
            Text(meta, color = C.muted, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
        }
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PillButton("⌖ Track", C.cyan) { Hub.trackFinding(f) }
            if (hub.radioOk && f.freqMHz > 0 && f.kind in setOf("gov_radio", "vhf_radio", "uhf_cb")) {
                PillButton("Listen", C.green) { Hub.listen(f.freqMHz) }
            }
            if (hub.radioOk && f.kind in setOf("fpv_video", "camera_analog") && f.freqMHz in 5000.0..6000.0) {
                PillButton("📺 Watch video", C.violet) { com.hunt.app.Video.watchFromAlert(f.freqMHz) }
            }
            if (hasMap) {
                PillButton("🗺 Map", C.blue) {
                    if (f.deviceId.isNotEmpty() && Hub.map?.findByDeviceId(f.deviceId) != null) {
                        Hub.showDeviceOnMap(f.deviceId, f.title)
                    } else if (e.lat != null && e.lon != null) {
                        Hub.showCoordOnMap(e.lat!!, e.lon!!, f.title)
                    }
                }
            }
        }
    }
}

@Composable
private fun AlertBanner(f: Finding) {
    val canMap = f.deviceId.isNotEmpty() && Hub.map?.findByDeviceId(f.deviceId) != null
    Box(Modifier.fillMaxWidth().background(Color(0xFF3A0F17), RoundedCornerShape(14.dp)).border(1.dp, C.red, RoundedCornerShape(14.dp)).padding(14.dp)) {
        Column {
            Text("⚠ ${f.title}", color = Color(0xFFFFD3D9), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            f.assessment?.let { Text("Most likely: ${it.mostLikely} (${it.likelihood})", color = Color(0xFFFFC2CA), fontSize = 13.sp) }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Track it", C.red) { Hub.trackFinding(f) }
                if (canMap) {
                    PillButton("Show on Map", C.cyan) { Hub.showDeviceOnMap(f.deviceId, f.title) }
                }
            }
        }
    }
}

/** What each radio is doing, and the one place to pick active USB radio (HackRF or ESP32, one at a time) and its watch mode. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RadioCard(hub: HubState, onTools: () -> Unit, onDevices: () -> Unit) {
    val mode = hub.hunt?.mode ?: Mode.ALL
    val espMode = hub.activeRadio == ActiveRadio.ESP32 || (!hub.radioOk && hub.usbRadioChoice == UsbRadioChoice.ESP32)
    val flipperState = FlipperLink.state.value
    val flipperInfo = FlipperLink.info.value
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).background(if (hub.usbOk) C.green else C.red, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(
                if (espMode) "ESP32" else "HackRF",
                color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(70.dp),
            )
            Text(when {
                espMode && hub.espConnected -> buildString {
                    val run = hub.espRunning?.let { com.hunt.core.marauder.MarauderCommands.byId[it]?.title ?: it }
                    append(run ?: "ready")
                    if (hub.espApCount > 0 || hub.espBleCount > 0) append(" · ${hub.espApCount} AP · ${hub.espBleCount} BLE")
                }
                espMode && hub.espPresent -> "connecting…"
                espMode -> "not connected"
                !hub.radioOk -> "not connected"
                hub.listenMHz > 0 -> "listening"
                hub.adsbHackrf -> "1090 MHz ADS-B aircraft (${hub.aircraft.size} live)"
                hub.bleHackrf -> "long-range Bluetooth"
                hub.scope != null || mode in setOf(Mode.ROOM, Mode.GOV, Mode.WORKS, Mode.DEW) -> "scoped scan: " + (Scope.entries.firstOrNull { it.name == hub.scope }?.title ?: mode.label)
                mode == Mode.ALL && hub.adsbInAll -> if (hub.aircraft.isNotEmpty()) "watching · ADS-B (${hub.aircraft.size} air)" else "watching · ADS-B on"
                else -> "watching"
            }, color = C.muted, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
        }
        // One-at-a-time USB radio switcher (full edition): Auto picks whichever is plugged in, or lock to HackRF / ESP32.
        if (BuildConfig.HAS_ESP) {
            val choices = UsbRadioChoice.entries
            Seg(
                listOf("Auto", "HackRF", "ESP32"),
                choices.indexOf(hub.usbRadioChoice).coerceAtLeast(0),
                Modifier.padding(top = 8.dp),
            ) { Hub.setUsbRadioChoice(choices[it]) }
        }
        // ESP32 wardrive status + passive capture mode selector (feeds Map + Recorder + Engine with phone or ESP GPS).
        if (espMode && BuildConfig.HAS_ESP) {
            val gpsLine = when {
                hub.espHasGps == true -> "GPS: ESP32 module fix"
                hub.espHasGps == false && hub.sensors.location != null ->
                    "GPS: phone (±${hub.sensors.location.accM.toInt()} m) · ESP GPS not detected"
                hub.espHasGps == false -> "ESP GPS not detected · waiting for phone GPS"
                hub.sensors.location != null -> "GPS: phone (±${hub.sensors.location.accM.toInt()} m)"
                else -> "Waiting for GPS…"
            }
            Text(gpsLine, color = C.muted, fontSize = 11.sp, fontFamily = Mono, modifier = Modifier.padding(start = 17.dp, top = 4.dp))
            if (hub.espConnected) {
                val modes = EspCaptureMode.entries
                Seg(
                    modes.map { it.label },
                    modes.indexOf(hub.espCaptureMode).coerceAtLeast(0),
                    Modifier.padding(top = 6.dp),
                ) { Hub.setEspCaptureMode(modes[it]) }
                Text(hub.espCaptureMode.blurb, color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 3.dp))
            }
        }
        // Health: is data really flowing, and is the phone able to keep powering the radio?
        if (hub.radioOk) {
            val stalled = hub.dataAgeS >= 3
            val lowBatt = hub.battery in 0..20 && !hub.charging
            val parts = listOfNotNull(
                if (stalled) "no data for ${hub.dataAgeS} s" else "%.1f %s/s".format(hub.dataRate, if (hub.bleHackrf || hub.adsbHackrf) "blocks" else "sweeps"),
                if (hub.drops > 0) "${hub.drops} USB drop${if (hub.drops == 1) "" else "s"}" else null,
                if (hub.wdResets > 0) "${hub.wdResets} auto-reopen${if (hub.wdResets == 1) "" else "s"}" else null,
                if (hub.battery >= 0) "phone ${hub.battery}%" + (if (hub.charging) " charging" else "") else null,
                if (hub.recLowSpace) "storage almost full" else null)
            Text(parts.joinToString(" · ") + if (lowBatt) " — low battery: the HackRF may drop" else "",
                color = if (stalled || lowBatt || hub.recLowSpace) C.amber else C.muted, fontSize = 11.5.sp, fontFamily = Mono,
                modifier = Modifier.padding(start = 17.dp, top = 2.dp))
        }
        if (hub.radioOk && hub.listenMHz > 0) {
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Listening ${"%.4f".format(hub.listenMHz)} MHz ${if (hub.listenAm) "AM" else "NFM"} · " +
                    (if (hub.listenOpen) "ON AIR" else "quiet") + " ${hub.listenDb} dB" +
                    (if (hub.listenLooks.isNotEmpty()) "\nLooks like: ${hub.listenLooks}" else "") + "\nScanning is paused while listening.",
                    color = if (hub.listenOpen) C.green else C.amber, fontSize = 12.sp, modifier = Modifier.weight(1f))
                val saved = "%.4f".format(java.util.Locale.US, hub.listenMHz) in hub.bookmarks
                PillButton(if (saved) "★" else "☆", if (saved) C.amber else C.muted) { Hub.toggleBookmark(hub.listenMHz) }
                PillButton("Stop", C.red) { Hub.stopListen() }
            }
            // Fine-tuning & modulation switch (AM/NFM + ±12.5 kHz channel step).
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PillButton("◀ -12.5k", C.muted) { Hub.stepListenKhz(-12.5) }
                PillButton("+12.5k ▶", C.muted) { Hub.stepListenKhz(+12.5) }
                PillButton(if (hub.listenAm) "Mode: AM" else "Mode: NFM", C.cyan) { Hub.toggleListenModulation() }
            }
        }
        // Raw IQ capture of what is being listened to (opens in inspectrum / URH / GQRX via its SigMF file).
        if (hub.radioOk && hub.listenMHz > 0) Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (hub.iqLeftS > 0) "Saving raw IQ… ${hub.iqLeftS} s left" else if (hub.iqLast.isNotEmpty()) "Saved: ${hub.iqLast}" else "Raw IQ capture: 40 MB per 10 s, saved in this walk's folder",
                color = if (hub.iqLeftS > 0) C.red else C.muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
            if (hub.iqLeftS == 0) { PillButton("Rec 10 s", C.cyan) { Hub.recordIq(10) }; PillButton("30 s", C.cyan) { Hub.recordIq(30) } }
        }
        // Manual tune + 1-tap tactical field presets & user bookmarks.
        if (hub.radioOk && hub.listenMHz == 0.0) {
            var mhz by rememberSaveable { mutableStateOf("") }
            val f = mhz.replace(',', '.').toDoubleOrNull()
            val ok = f != null && f in 1.0..6000.0
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.OutlinedTextField(mhz, { v -> mhz = v.filter { it.isDigit() || it == '.' || it == ',' }.take(9) },
                    modifier = Modifier.weight(1f), singleLine = true,
                    label = { Text("Tune to MHz (e.g. 477.400)", fontSize = 11.sp) },
                    textStyle = androidx.compose.ui.text.TextStyle(color = C.text, fontSize = 14.sp, fontFamily = Mono),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal))
                Spacer(Modifier.width(8.dp))
                PillButton("Listen", if (ok) C.green else C.muted) { if (ok) Hub.listen(f!!) }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (b in hub.bookmarks) {
                    Text(
                        "★ $b",
                        color = C.amber,
                        fontSize = 11.5.sp,
                        fontFamily = Mono,
                        modifier = Modifier
                            .border(1.dp, C.amber.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                            .clickable { b.toDoubleOrNull()?.let { Hub.listen(it) } }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
                for (p in RfPresets.fieldListenPresets) {
                    Text(
                        "${p.shortLabel} · ${"%.3f".format(p.freqMHz).trimEnd('0').trimEnd('.')}",
                        color = C.cyan,
                        fontSize = 11.sp,
                        fontFamily = Mono,
                        modifier = Modifier
                            .background(C.raised, RoundedCornerShape(14.dp))
                            .border(1.dp, C.line, RoundedCornerShape(14.dp))
                            .clickable { Hub.listen(p.freqMHz, amOverride = p.am) }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }
        }
        when {
            !hub.radioOk -> {}
            hub.adsbHackrf -> Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Open Scope", C.cyan, onTools); PillButton("Back to All", C.muted) { Hub.watch(Mode.ALL) }
            }
            hub.bleHackrf -> Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("See devices", C.cyan, onDevices); PillButton("Back to All", C.muted) { Hub.watch(Mode.ALL) }
            }
            hub.scope != null || mode in setOf(Mode.ROOM, Mode.GOV, Mode.WORKS, Mode.DEW) -> Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Open Scope", C.cyan, onTools); PillButton("Back to All", C.muted) { Hub.watch(Mode.ALL) }
            }
            else -> {
                val opts = listOf(Mode.ALL, Mode.DRONE, Mode.CELL)
                Seg(listOf("All", "Drones", "Cells"), opts.indexOf(mode).coerceAtLeast(0), Modifier.padding(top = 8.dp)) { Hub.watch(opts[it]) }
            }
        }
        hub.hunt?.active?.firstOrNull { it.kind == "rx_artefact" }?.let { a ->
            Text("⚠ ${a.title} — move the antenna away from the phone/router or lower LNA gain.", color = C.amber, fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp))
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp).clickable(onClick = onDevices), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).background(C.green, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text("Phone", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(70.dp))
            val s = hub.sensors
            val flipTag = if (flipperState == FlipperLink.State.CONNECTED || flipperState == FlipperLink.State.SCREEN) {
                val fn = flipperInfo["ble_name"] ?: flipperInfo["hardware_name"] ?: "Flipper"
                " · $fn ✓"
            } else ""
            Text("BT ${s.ble.size} · Wi-Fi ${s.wifi.size} · ${if (s.location != null) "GPS ok" else "no GPS yet"}$flipTag",
                color = C.muted, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
            Text("›", color = C.muted, fontSize = 18.sp)
        }
    }
}

/** Six category tiles: count (or ✓), coloured by worst tier. Tap = show only that category. */
@Composable
private fun CategoryTiles(active: List<Finding>, awayTrackers: Int, filter: String?, onTap: (String) -> Unit) {
    val stats = remember(active, awayTrackers) {
        val grouped = active.groupBy { category(it.kind) }
        TileList.map { c ->
            val inCat = grouped[c].orEmpty()
            val worst = inCat.minByOrNull { it.tier.ordinal }?.tier
            val n = inCat.count { it.tier != Tier.QUIET } + if (c == "Trackers") awayTrackers else 0
            Triple(c, n, when { worst == Tier.LOUD -> C.red; n > 0 -> C.amber; else -> C.green })
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        for ((c, n, col) in stats) {
            val sel = filter == c
            Column(Modifier.weight(1f).background(if (sel) col.copy(alpha = 0.15f) else C.panel, RoundedCornerShape(12.dp))
                .border(if (sel) 2.dp else 1.dp, col.copy(alpha = if (sel) 0.9f else 0.4f), RoundedCornerShape(12.dp))
                .clickable { onTap(c) }.padding(vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (n > 0) "$n" else "✓", color = col, fontSize = 20.sp, fontWeight = FontWeight.Bold, fontFamily = Mono)
                Text(c, color = C.muted, fontSize = 10.sp, maxLines = 1, softWrap = false)
            }
        }
    }
}
