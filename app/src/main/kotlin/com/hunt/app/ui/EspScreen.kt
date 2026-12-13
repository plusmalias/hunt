package com.hunt.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.Esp
import com.hunt.app.EspAp
import com.hunt.app.EspDefense
import com.hunt.app.EspEvidence
import com.hunt.app.EspSta
import com.hunt.app.EspTargets
import kotlinx.coroutines.launch
import com.hunt.core.marauder.MarArg
import com.hunt.core.marauder.MarArgKind
import com.hunt.core.marauder.MarCmd
import com.hunt.core.marauder.MarGroup
import com.hunt.core.marauder.MarPhase
import com.hunt.core.marauder.MarauderCommands

/**
 * The ESP tab: a workspace for the full ESP32 Marauder command set, as a GUI. Sub-tabs follow the pentest workflow:
 * SCAN (run a scan) → TARGETS (live list, tap to select) → ATTACK (acts on the selection) → BLE → TOOLS (everything
 * else, as tiles). Transmit actions are gated by the Arm switch. For authorised lab testing.
 */
private val SUBS = listOf("RUN", "OVERVIEW", "SCAN", "TARGETS", "ATTACK", "DEFEND", "PLAYS", "BLE", "TOOLS", "PHISH")

@Composable
fun EspScreen() {
    val ctx = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val status by Esp.status.collectAsState()
    var sub by rememberSaveable { mutableStateOf(0) }
    var argFor by remember { mutableStateOf<MarCmd?>(null) }
    var showEvilPortal by remember { mutableStateOf(false) }
    var showKarma by remember { mutableStateOf(false) }
    var showTwinPortal by remember { mutableStateOf(false) }
    var showSsidPool by remember { mutableStateOf(false) }
    var consoleOpen by remember { mutableStateOf(false) }
    var teach by remember { mutableStateOf<String?>(null) }   // guide key for the ⓘ learn dialog
    var apDetail by remember { mutableStateOf<EspAp?>(null) }
    var play by remember { mutableStateOf<com.hunt.core.marauder.Playbook?>(null) }

    val connected = status.phase >= MarPhase.READY
    val goTab: (String) -> Unit = { name -> SUBS.indexOf(name.uppercase()).let { if (it >= 0) sub = it } }
    val doExport: () -> Unit = {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val r = runCatching { EspEvidence.exportZip(ctx) }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                android.widget.Toast.makeText(ctx, r.fold({ "Saved Downloads/$it" }, { "Export failed: ${it.message}" }), android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    // USB arbitration is managed by HuntService (one USB radio at a time: HackRF or ESP32).
    // Prompt a reconnect check when the ESP tab opens only if not locked to HackRF.
    val hubState by com.hunt.app.Hub.state.collectAsState()
    androidx.compose.runtime.LaunchedEffect(hubState.activeRadio, hubState.usbRadioChoice) {
        if (hubState.activeRadio == com.hunt.core.marauder.ActiveRadio.ESP32 &&
            Esp.status.value.phase == MarPhase.OFFLINE && Esp.devicePresent(usbOf(ctx))
        ) {
            Esp.connect(ctx)
        }
    }

    Column(Modifier.fillMaxSize().background(C.bg)) {
        EspHeader(status, connected, hubState, ctx)
        // The board's live serial output sits near the top: collapsed to its latest line, tap to expand.
        ConsoleStrip(consoleOpen) { consoleOpen = !consoleOpen }
        SubTabs(sub) { sub = it }
        Box(Modifier.weight(1f)) {
            when (SUBS[sub]) {
                "RUN" -> RunStepperTab(status, connected, onEvilPortal = { showEvilPortal = true }, onKarma = { showKarma = true },
                    onArg = { argFor = it }, onInfo = { teach = it }, onTwinPortal = { showTwinPortal = true },
                    onSsidPool = { showSsidPool = true }, onDetail = { apDetail = it }, onExport = doExport)
                "OVERVIEW" -> OverviewTab(status, connected, onGoto = goTab, onExport = doExport)
                "SCAN" -> ScanTab(status, connected, onInfo = { teach = it })
                "TARGETS" -> TargetsTab(onDetail = { apDetail = it })
                "ATTACK" -> AttackTab(status, connected, onEvilPortal = { showEvilPortal = true }, onKarma = { showKarma = true },
                    onArg = { argFor = it }, onInfo = { teach = it }, onTwinPortal = { showTwinPortal = true }, onSsidPool = { showSsidPool = true })
                "DEFEND" -> DefendTab(connected, onInfo = { teach = it }, onExport = doExport)
                "PLAYS" -> PlaysTab(onOpen = { play = it })
                "BLE" -> BleTab(status, connected, onArg = { argFor = it }, onInfo = { teach = it })
                "TOOLS" -> ToolsTab(connected, onArg = { argFor = it }, onInfo = { teach = it })
                else -> PhishTab(status, connected, onLaunch = { showEvilPortal = true }, onExport = doExport)
            }
        }
    }

    argFor?.let { cmd -> ArgDialog(cmd, onDismiss = { argFor = null }, onRun = { vals -> argFor = null
        if (cmd.tx) Esp.runAttack(cmd, vals) else Esp.run(cmd, vals) }) }
    teach?.let { key -> TeachDialog(key) { teach = null } }
    apDetail?.let { ap -> ApDetailDialog(ap, status.armed, connected,
        onDismiss = { apDetail = null }, onInfo = { teach = it },
        onTwinPortal = { apDetail = null; showTwinPortal = true }) }
    play?.let { pb -> PlaybookDialog(pb, armed = status.armed, onGoto = { goTab(it); play = null },
        onRun = { Esp.run(MarauderCommands.byId[it] ?: return@PlaybookDialog) }, onExport = doExport, onDismiss = { play = null }) }
    if (showEvilPortal) EvilPortalDialog(armed = status.armed, onDismiss = { showEvilPortal = false },
        onStart = { name, html -> showEvilPortal = false; Esp.runEvilPortal(name, html) })
    if (showKarma) KarmaDialog(armed = status.armed, onDismiss = { showKarma = false },
        onStart = { idx -> showKarma = false; Esp.runKarma(idx) },
        onStrongest = { showKarma = false; Esp.runKarmaStrongest() })
    if (showTwinPortal) {
        val sel = EspTargets.aps.collectAsState().value.singleOrNull { it.selected }
        EvilPortalDialog(armed = status.armed, lockedName = sel?.ssid, onDismiss = { showTwinPortal = false },
            onStart = { _, html -> showTwinPortal = false; Esp.runEvilTwinPortal(html) })
    }
    if (showSsidPool) SsidPoolDialog(armed = status.armed, onDismiss = { showSsidPool = false },
        onStart = { names -> showSsidPool = false; Esp.runBeaconSwarm(names) })
}

private val HIT_TAGS = listOf("AP ", "STA ", "PROBE", "DEAUTH", "BLE ", "FLIPPER", "AIRTAG", "PINEAPPLE", "SSID-SPAM", "PWNAGOTCHI", "CAPTURED")

/** Live serial console pinned under the header. Collapsed shows the latest line; expanded adds filter, search, copy and clear. */
@Composable
private fun ConsoleStrip(open: Boolean, onToggle: () -> Unit) {
    val ctx = LocalContext.current
    val console by Esp.console.collectAsState()
    var filter by remember { mutableStateOf(0) }   // 0 all, 1 sent, 2 recv, 3 hits
    var query by remember { mutableStateOf("") }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val shown = remember(console, filter, query) {
        console.filter { l ->
            (when (filter) { 1 -> l.startsWith(">"); 2 -> !l.startsWith(">"); 3 -> HIT_TAGS.any { l.contains(it) }; else -> true }) &&
                (query.isBlank() || l.contains(query, ignoreCase = true))
        }.takeLast(300)
    }
    androidx.compose.runtime.LaunchedEffect(shown.size, open) {
        if (open && shown.isNotEmpty()) listState.scrollToItem(shown.size - 1)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Row(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(8.dp))
            .clickable { onToggle() }.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (open) "▾" else "▸", color = C.muted, fontSize = 11.sp)
            Spacer(Modifier.width(8.dp))
            Text(console.lastOrNull() ?: "Console — board output appears here", color = if (console.isEmpty()) C.muted else C.text,
                fontSize = 11.sp, fontFamily = Mono, maxLines = 1, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Text("${console.size}", color = C.muted, fontSize = 10.sp)
        }
        if (open) {
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Seg(listOf("All", "Sent", "Recv", "Hits"), filter) { filter = it }
                Spacer(Modifier.width(8.dp))
                Text("⧉", color = C.blue, fontSize = 16.sp, modifier = Modifier.clickable {
                    val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("console", shown.joinToString("\n")))
                    android.widget.Toast.makeText(ctx, "Copied ${shown.size} lines", android.widget.Toast.LENGTH_SHORT).show()
                }.padding(horizontal = 6.dp))
                Text("✕", color = C.muted, fontSize = 15.sp, modifier = Modifier.clickable { Esp.clearConsole() }.padding(horizontal = 4.dp))
            }
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
                placeholder = { Text("Filter…", color = C.muted, fontSize = 11.sp) },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = C.text),
                modifier = Modifier.fillMaxWidth().height(50.dp))
            Spacer(Modifier.height(4.dp))
            androidx.compose.foundation.lazy.LazyColumn(state = listState,
                modifier = Modifier.fillMaxWidth().height(170.dp)
                    .background(C.bg, RoundedCornerShape(8.dp)).border(1.dp, C.line, RoundedCornerShape(8.dp)).padding(8.dp)) {
                items(shown) { Text(it, color = consoleColor(it), fontSize = 10.sp, fontFamily = Mono) }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

private fun consoleColor(l: String): androidx.compose.ui.graphics.Color = when {
    l.startsWith(">") -> C.green
    l.contains("CAPTURED") -> C.amber
    l.contains("DEAUTH") || l.contains("PINEAPPLE") || l.contains("SSID-SPAM") -> C.red
    HIT_TAGS.any { l.contains(it) } -> C.text
    else -> C.muted
}

// ---------------- header + sub-tabs ----------------

@Composable
private fun EspHeader(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean, hub: com.hunt.app.HubState, ctx: android.content.Context) {
    val hackrfBusy = hub.activeRadio == com.hunt.core.marauder.ActiveRadio.HACKRF
    val espHere = Esp.devicePresent(usbOf(ctx))
    Row(Modifier.fillMaxWidth().padding(12.dp, 10.dp, 12.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).background(if (connected) C.green else C.red, CircleShape))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text("ESP32 Marauder", color = C.text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(
                if (hackrfBusy) "HackRF is active — tap Switch to hand USB over to ESP32"
                else espStatusLine(status),
                color = if (status.armed) C.red else if (hackrfBusy) C.amber else C.muted, fontSize = 10.sp, maxLines = 1,
            )
        }
        when {
            connected -> Pill("Disconnect", C.muted) { Esp.disconnect() }
            hackrfBusy -> Pill("Switch to ESP", C.amber) { com.hunt.app.Hub.setUsbRadioChoice(com.hunt.core.marauder.UsbRadioChoice.ESP32) }
            espHere -> Pill("Connect", C.cyan) {
                com.hunt.app.Hub.setUsbRadioChoice(com.hunt.core.marauder.UsbRadioChoice.ESP32)
                Esp.connect(ctx)
            }
            else -> Pill("No board", C.muted) { com.hunt.app.Hub.service?.scopeLaunchConnect() }
        }
    }
}

@Composable
private fun SubTabs(sel: Int, onSel: (Int) -> Unit) {
    // Seven tabs don't fit the phone width at equal weight, so the bar scrolls horizontally.
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
        SUBS.forEachIndexed { i, label ->
            val on = i == sel
            Box(Modifier.padding(2.dp)
                .background(if (on) C.cyan.copy(alpha = 0.16f) else C.panel, RoundedCornerShape(8.dp))
                .border(1.dp, if (on) C.cyan else C.line, RoundedCornerShape(8.dp))
                .clickable { onSel(i) }.padding(horizontal = 16.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
                Text(label, color = if (on) C.cyan else C.muted, fontSize = 11.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

// ---------------- RUN (guided stepper — the default, no tab-hopping) ----------------

@Composable
private fun RunStepperTab(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean,
                          onEvilPortal: () -> Unit, onKarma: () -> Unit, onArg: (MarCmd) -> Unit, onInfo: (String) -> Unit,
                          onTwinPortal: () -> Unit, onSsidPool: () -> Unit, onDetail: (EspAp) -> Unit, onExport: () -> Unit) {
    var step by remember { mutableStateOf(0) }
    val aps by EspTargets.aps.collectAsState()
    val stations by EspTargets.stations.collectAsState()
    val sel = aps.count { it.selected } + stations.count { it.selected }
    val done = listOf(aps.isNotEmpty(), sel > 0, status.runningCmd != null, false)
    Column(Modifier.fillMaxSize()) {
        StepHeader(listOf("Scan", "Select", "Attack", "Watch"), step, done) { step = it }
        Box(Modifier.weight(1f)) {
            when (step) {
                0 -> ScanStep(status, connected, apCount = aps.size) { step = 1 }
                1 -> TargetsTab(onDetail = onDetail)
                2 -> AttackTab(status, connected, onEvilPortal = onEvilPortal, onKarma = onKarma, onArg = onArg,
                    onInfo = onInfo, onTwinPortal = onTwinPortal, onSsidPool = onSsidPool)
                else -> WatchStep(status, onExport)
            }
        }
        // Forward/back bar — the whole point: move through the flow without hunting for a tab.
        Row(Modifier.fillMaxWidth().background(C.raised).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.background(if (step > 0) C.panel else C.bg, RoundedCornerShape(8.dp))
                .clickable(enabled = step > 0) { step-- }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text("‹ Back", color = if (step > 0) C.text else C.line, fontSize = 13.sp)
            }
            Spacer(Modifier.weight(1f))
            Text(when (step) { 0 -> "Pick a scan ↑ or skip ahead"; 1 -> "$sel selected"; 2 -> if (status.armed) "Fire, then →" else "Arm + fire"; else -> "Run complete" },
                color = C.muted, fontSize = 11.sp)
            Spacer(Modifier.weight(1f))
            val nextLabel = if (step < 3) "Next ›" else "↻ New run"
            Box(Modifier.background(C.cyan.copy(alpha = 0.16f), RoundedCornerShape(8.dp)).border(1.dp, C.cyan, RoundedCornerShape(8.dp))
                .clickable { if (step < 3) step++ else { EspTargets.clearSelection(); step = 0 } }.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text(nextLabel, color = C.cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun StepHeader(labels: List<String>, step: Int, done: List<Boolean>, onJump: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(10.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
        labels.forEachIndexed { i, label ->
            val on = i == step
            val ok = done.getOrElse(i) { false }
            Row(Modifier.weight(1f).padding(horizontal = 2.dp)
                .background(if (on) C.cyan.copy(alpha = 0.16f) else C.panel, RoundedCornerShape(8.dp))
                .border(1.dp, if (on) C.cyan else C.line, RoundedCornerShape(8.dp))
                .clickable { onJump(i) }.padding(vertical = 8.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}", color = if (on) C.cyan else C.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(4.dp))
                Text(label, color = if (on) C.cyan else C.muted, fontSize = 11.sp, maxLines = 1)
                if (ok) { Spacer(Modifier.width(3.dp)); Text("✓", color = C.green, fontSize = 10.sp) }
            }
        }
    }
}

@Composable
private fun ScanStep(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean, apCount: Int, onScanned: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        Text("Step 1 — Scan the air. Pick one; the live list fills on the next step.", color = C.muted, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        // Each scan runs AND advances to Select, so one tap = scan + move on.
        val scans = listOf(
            Triple("scanall", "Scan APs + stations", "Beacons and the clients linked to them — the usual first move."),
            Triple("scanap", "Scan access points", "Just the APs around you, fast."),
            Triple("sniffbeacon", "Sniff beacons", "Every beacon incl. hidden / spammed networks."),
            Triple("sniffprobe", "Sniff probe requests", "What devices are looking for — feeds Karma."),
        )
        for ((id, title, blurb) in scans) {
            val cmd = MarauderCommands.byId[id] ?: continue
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).background(C.panel, RoundedCornerShape(10.dp))
                .border(1.dp, if (connected) C.green.copy(alpha = 0.55f) else C.line, RoundedCornerShape(10.dp))
                .clickable(enabled = connected) { Esp.run(cmd); onScanned() }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, color = if (connected) C.text else C.muted, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(blurb, color = C.muted, fontSize = 10.sp)
                }
                Text("▶", color = if (connected) C.green else C.muted, fontSize = 14.sp)
            }
        }
        Spacer(Modifier.height(10.dp))
        if (apCount > 0) Text("$apCount APs already in the list — hit Next › to select.", color = C.cyan, fontSize = 11.sp)
        if (!connected) Text("Plug the ESP in via OTG to scan.", color = C.amber, fontSize = 11.sp)
    }
}

@Composable
private fun WatchStep(status: com.hunt.core.marauder.MarauderStatus, onExport: () -> Unit) {
    val console by Esp.console.collectAsState()
    val sightings by Esp.sightings.collectAsState()
    val captures by com.hunt.app.EspPhish.captures.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        RunningBar(status)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("APs", status.apCount.toString(), C.cyan, Modifier.weight(1f))
            StatTile("Stations", status.staCount.toString(), C.blue, Modifier.weight(1f))
            StatTile("Captures", captures.size.toString(), if (captures.isEmpty()) C.muted else C.amber, Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("LIVE OUTPUT", color = C.green, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.weight(1f))
            Pill("Export", C.blue) { onExport() }
        }
        Spacer(Modifier.height(6.dp))
        Column(Modifier.fillMaxWidth().height(230.dp).background(C.bg, RoundedCornerShape(8.dp))
            .border(1.dp, C.line, RoundedCornerShape(8.dp)).padding(8.dp)) {
            val feed = console.takeLast(16)
            if (feed.isEmpty()) Text("Nothing yet — run a scan or an attack.", color = C.muted, fontSize = 11.sp)
            else feed.forEach { Text(it, color = consoleColor(it), fontSize = 10.sp, fontFamily = Mono, maxLines = 1) }
        }
        Spacer(Modifier.height(8.dp))
        Text("↻ New run clears the selection and takes you back to Scan.", color = C.muted, fontSize = 10.sp)
    }
}

// ---------------- OVERVIEW (dashboard) ----------------

@Composable
private fun OverviewTab(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean, onGoto: (String) -> Unit, onExport: () -> Unit) {
    val aps by EspTargets.aps.collectAsState()
    val stations by EspTargets.stations.collectAsState()
    val sightings by Esp.sightings.collectAsState()
    val threats by EspDefense.threats.collectAsState()
    val captures by com.hunt.app.EspPhish.captures.collectAsState()
    val entries by EspEvidence.entries.collectAsState()
    val bleCount = sightings.count { it.source == "ble" }
    val recs = aps.map { com.hunt.core.marauder.ApRecord(it.bssid, it.ssid, it.channel, it.rssi, it.vendor, it.encrypted, it.wps, it.clients) }
    val sum = com.hunt.core.marauder.EspIntel.summary(recs)
    val loads = com.hunt.core.marauder.EspIntel.channelLoads(recs)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        // Live counts (board status is already pinned in EspHeader above)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("APs", aps.size.toString(), C.cyan, Modifier.weight(1f))
            StatTile("Stations", stations.size.toString(), C.blue, Modifier.weight(1f))
            StatTile("BLE", bleCount.toString(), C.green, Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("Threats", threats.size.toString(), if (threats.isEmpty()) C.muted else C.red, Modifier.weight(1f))
            StatTile("Captures", captures.size.toString(), if (captures.isEmpty()) C.muted else C.amber, Modifier.weight(1f))
            StatTile("Open APs", sum.open.toString(), C.violet, Modifier.weight(1f))
        }
        Spacer(Modifier.height(12.dp))

        // Quick actions
        Text("QUICK ACTIONS", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("Scan all", if (connected) C.green else C.muted) { if (connected) { Esp.run(MarauderCommands.byId.getValue("scanall")); onGoto("TARGETS") } }
            Pill("Watch air", C.cyan) { onGoto("DEFEND") }
            Pill("Playbooks", C.violet) { onGoto("PLAYS") }
            Pill("Export", C.blue) { onExport() }
        }
        Spacer(Modifier.height(12.dp))

        // Channel activity
        if (loads.isNotEmpty()) {
            Text("CHANNEL ACTIVITY", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            Text(sum.busiestChannel?.let { "Busiest: ch$it · ${sum.open} open · ${sum.wps} WPS" } ?: "", color = C.muted, fontSize = 10.sp)
            Spacer(Modifier.height(6.dp))
            val maxAps = loads.maxOf { it.aps }.coerceAtLeast(1)
            Column(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).border(1.dp, C.line, RoundedCornerShape(10.dp)).padding(10.dp)) {
                for (l in loads) Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("ch${l.channel}".padEnd(5), color = C.blue, fontSize = 10.sp, fontFamily = Mono, modifier = Modifier.width(38.dp))
                    Box(Modifier.weight(1f).height(12.dp).background(C.bg, RoundedCornerShape(3.dp))) {
                        Box(Modifier.fillMaxWidth(l.aps.toFloat() / maxAps).height(12.dp).background(C.cyan.copy(alpha = 0.6f), RoundedCornerShape(3.dp)))
                    }
                    Spacer(Modifier.width(8.dp)); Text("${l.aps}", color = C.text, fontSize = 10.sp)
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        // Recent activity
        Text("RECENT ACTIVITY", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Spacer(Modifier.height(6.dp))
        Column(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).border(1.dp, C.line, RoundedCornerShape(10.dp)).padding(10.dp)) {
            if (entries.isEmpty()) Text("Nothing yet. Run a scan or an attack — it's logged here and goes into the export.", color = C.muted, fontSize = 11.sp)
            else entries.takeLast(10).asReversed().forEach {
                val col = when (it.kind) { com.hunt.core.marauder.EspLogKind.CAPTURE -> C.green; com.hunt.core.marauder.EspLogKind.THREAT -> C.red
                    com.hunt.core.marauder.EspLogKind.COMMAND -> C.blue; else -> C.muted }
                Text("${it.kind.name.take(4).lowercase()}  ${it.text}", color = col, fontSize = 10.sp, fontFamily = Mono, maxLines = 1)
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun StatTile(label: String, value: String, accent: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    Column(modifier.background(C.panel, RoundedCornerShape(10.dp)).border(1.dp, C.line, RoundedCornerShape(10.dp)).padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = accent, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(label, color = C.muted, fontSize = 10.sp)
    }
}

// ---------------- PLAYS (guided playbooks) ----------------

@Composable
private fun PlaysTab(onOpen: (com.hunt.core.marauder.Playbook) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        Text("Guided engagements — each one walks a full red- or blue-team flow step by step. For your own lab.", color = C.muted, fontSize = 11.sp)
        Spacer(Modifier.height(10.dp))
        for (p in com.hunt.core.marauder.EspPlaybooks.all) {
            val accent = if (p.blue) C.cyan else C.red
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).background(C.panel, RoundedCornerShape(10.dp))
                .border(1.dp, accent.copy(alpha = 0.5f), RoundedCornerShape(10.dp)).clickable { onOpen(p) }.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(p.title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text(if (p.blue) "BLUE" else "RED", color = accent, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.width(8.dp)); Text("${p.steps.size} steps", color = C.muted, fontSize = 10.sp)
                }
                Text(p.goal, color = C.muted, fontSize = 11.sp)
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PlaybookDialog(pb: com.hunt.core.marauder.Playbook, armed: Boolean, onGoto: (String) -> Unit, onRun: (String) -> Unit, onExport: () -> Unit, onDismiss: () -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(C.raised, RoundedCornerShape(14.dp)).padding(16.dp).verticalScroll(rememberScrollState())) {
            Text(pb.title, color = C.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(pb.goal, color = C.muted, fontSize = 11.sp)
            Spacer(Modifier.height(12.dp))
            pb.steps.forEachIndexed { i, st ->
                Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                    Box(Modifier.size(22.dp).background(C.cyan.copy(alpha = 0.16f), CircleShape), contentAlignment = Alignment.Center) {
                        Text("${i + 1}", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(st.title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Text(st.detail, color = C.muted, fontSize = 11.sp)
                        val a = st.action
                        if (a != null) {
                            Spacer(Modifier.height(4.dp))
                            when {
                                a.startsWith("tab:") -> Pill("Go to ${a.removePrefix("tab:").uppercase()}", C.cyan) { onGoto(a.removePrefix("tab:")) }
                                a == "export" -> Pill("Export", C.blue) { onExport() }
                                st.tx -> Pill(if (armed) "Run (TX)" else "Arm TX first", if (armed) C.red else C.muted) { if (armed) onRun(a) }
                                else -> Pill("Run", C.green) { onRun(a) }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { Pill("Close", C.muted) { onDismiss() } }
        }
    }
}

// ---------------- AP detail ----------------

@Composable
private fun ApDetailDialog(ap: EspAp, armed: Boolean, connected: Boolean, onDismiss: () -> Unit, onInfo: (String) -> Unit, onTwinPortal: () -> Unit) {
    fun selectOnly() { EspTargets.clearSelection(); EspTargets.toggleAp(ap.bssid) }
    val hasMapPin = remember(ap.bssid) { com.hunt.app.Hub.map?.findByDeviceId(ap.bssid) != null }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(C.raised, RoundedCornerShape(14.dp)).padding(16.dp).verticalScroll(rememberScrollState())) {
            Text(ap.name, color = C.text, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 2)
            Spacer(Modifier.height(8.dp))
            DetailLine("BSSID", ap.bssid); DetailLine("Vendor", ap.vendor ?: "—")
            DetailLine("Channel", "ch${ap.channel}"); DetailLine("Signal", "${ap.rssi} dBm")
            DetailLine("Security", if (ap.encrypted) "Encrypted" else "Open"); DetailLine("WPS", if (ap.wps) "Yes" else "No")
            DetailLine("Clients", ap.clients.toString())
            Spacer(Modifier.height(12.dp))
            Text("HUNT ENGINE", color = C.green, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("⌖ Track in Hunt", C.cyan) {
                    onDismiss()
                    com.hunt.app.Hub.trackRadio(ap.bssid, ap.name)
                }
                if (hasMapPin) {
                    Pill("🗺 Show on Map", C.blue) {
                        onDismiss()
                        com.hunt.app.Hub.showDeviceOnMap(ap.bssid, ap.name)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("ACTIONS", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Select only", C.cyan) { selectOnly() }
                Pill(if (armed) "Deauth" else "Deauth (arm)", if (armed && connected) C.red else C.muted) {
                    if (armed && connected) { selectOnly(); MarauderCommands.byId["attack_deauth"]?.let { Esp.runAttack(it) } }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(if (armed) "Spoof twin" else "Spoof (arm)", if (armed && connected && ap.ssid.isNotBlank()) C.red else C.muted) {
                    if (armed && connected && ap.ssid.isNotBlank()) { selectOnly(); Esp.runSpoofAp() }
                }
                Pill(if (armed) "Evil Twin+Portal" else "Evil Twin (arm)", if (armed && connected && ap.ssid.isNotBlank()) C.red else C.muted) {
                    if (armed && connected && ap.ssid.isNotBlank()) { selectOnly(); onTwinPortal() }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Pill("Learn: deauth", C.blue) { onInfo("attack_deauth") }
                Spacer(Modifier.weight(1f)); Pill("Close", C.muted) { onDismiss() }
            }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, color = C.muted, fontSize = 12.sp, modifier = Modifier.width(80.dp))
        Text(value, color = C.text, fontSize = 12.sp, fontFamily = Mono)
    }
}

// ---------------- SCAN ----------------

@Composable
private fun ScanTab(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean, onInfo: (String) -> Unit) {
    val console by Esp.console.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        RunningBar(status)
        // Live feed: where you actually see data coming in. Most scans stream raw lines here; APs/stations also
        // fill TARGETS and Bluetooth shows on the BLE tab.
        if (status.runningCmd != null) {
            Text("INCOMING", color = C.green, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            Spacer(Modifier.height(4.dp))
            Column(Modifier.fillMaxWidth().height(150.dp).background(C.bg, RoundedCornerShape(8.dp))
                .border(1.dp, C.line, RoundedCornerShape(8.dp)).padding(8.dp)) {
                val feed = console.filter { !it.startsWith(">") }.takeLast(10)
                if (feed.isEmpty()) Text("Listening… nothing decoded yet.", color = C.muted, fontSize = 11.sp)
                else feed.forEach { Text(it, color = C.text, fontSize = 10.sp, fontFamily = Mono, maxLines = 1) }
            }
            Text("Full scrolling output is in the console at the top.", color = C.muted, fontSize = 10.sp)
            Spacer(Modifier.height(10.dp))
        }
        val scans = MarauderCommands.group(MarGroup.SCAN)
        Text("Wi-Fi scans fill TARGETS · Bluetooth shows on BLE · everything streams to the console (top).", color = C.muted, fontSize = 11.sp)
        Spacer(Modifier.height(8.dp))
        for (cmd in scans) ActionRow(cmd, enabled = connected, accent = if (cmd.feedsEngine) C.green else C.cyan,
            onInfo = { onInfo(cmd.id) }) { Esp.run(cmd) }
        Spacer(Modifier.height(24.dp))
    }
}

// ---------------- TARGETS ----------------

@Composable
private fun TargetsTab(onDetail: (EspAp) -> Unit) {
    val aps by EspTargets.aps.collectAsState()
    val stations by EspTargets.stations.collectAsState()
    var showStations by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var apFilter by rememberSaveable { mutableStateOf(0) } // 0 All, 1 Open, 2 WPS, 3 Clients
    var apSort by rememberSaveable { mutableStateOf(0) }   // 0 RSSI, 1 Clients, 2 Channel
    val selCount = aps.count { it.selected } + stations.count { it.selected }

    val filteredAps = remember(aps, query, apFilter, apSort) {
        val q = query.trim()
        val sub = aps.filter { a ->
            val fOk = when (apFilter) {
                1 -> !a.encrypted
                2 -> a.wps
                3 -> a.clients > 0
                else -> true
            }
            fOk && (q.isEmpty() || a.ssid.contains(q, true) || a.bssid.contains(q, true) || (a.vendor?.contains(q, true) == true))
        }
        when (apSort) {
            1 -> sub.sortedWith(compareByDescending<EspAp> { it.clients }.thenByDescending { it.rssi })
            2 -> sub.sortedWith(compareBy<EspAp> { it.channel }.thenByDescending { it.rssi })
            else -> sub.sortedByDescending { it.rssi }
        }
    }
    val filteredStations = remember(stations, query) {
        val q = query.trim()
        if (q.isEmpty()) stations else stations.filter { it.mac.contains(q, true) || it.apName.contains(q, true) || it.ap.contains(q, true) }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(12.dp, 8.dp, 12.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Seg(listOf("APs ${aps.size}", "Stations ${stations.size}"), if (showStations) 1 else 0, Modifier.weight(1f)) { showStations = it == 1 }
            Spacer(Modifier.width(8.dp))
            Text("$selCount sel", color = if (selCount > 0) C.cyan else C.muted, fontSize = 11.sp, fontFamily = Mono)
        }
        if (aps.isNotEmpty() || stations.isNotEmpty()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text("Filter SSID, BSSID, vendor, station MAC…", color = C.muted, fontSize = 11.sp) },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = C.text),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(48.dp),
            )
            Spacer(Modifier.height(4.dp))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill("Select all", C.muted) { if (showStations) EspTargets.selectAllStations(true) else EspTargets.selectAllAps(true) }
            Pill("Clear sel", C.muted) { EspTargets.clearSelection() }
            if (!showStations && aps.isNotEmpty()) {
                val filters = listOf("All", "Open", "WPS", "Clients")
                filters.forEachIndexed { idx, lbl ->
                    Pill(lbl, if (apFilter == idx) C.cyan else C.muted) { apFilter = idx }
                }
                val sortNames = listOf("⇅ RSSI", "⇅ Clients", "⇅ Ch")
                Pill(sortNames[apSort], C.blue) { apSort = (apSort + 1) % sortNames.size }
            }
        }
        Spacer(Modifier.height(6.dp))
        if ((if (showStations) stations else aps).isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Nothing yet — run a scan on the SCAN tab.", color = C.muted, fontSize = 12.sp)
            }
        } else if (showStations) {
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                items(filteredStations, key = { it.mac }) { StaRow(it) { EspTargets.toggleSta(it.mac) } }
                item { Spacer(Modifier.height(12.dp)) }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                items(filteredAps, key = { it.bssid }) { ApRow(it, onDetail = { onDetail(it) }) { EspTargets.toggleAp(it.bssid) } }
                item { Spacer(Modifier.height(12.dp)) }
            }
        }
    }
}

@Composable
private fun ApRow(ap: EspAp, onDetail: () -> Unit, onTap: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)
        .background(if (ap.selected) C.cyan.copy(alpha = 0.12f) else C.panel, RoundedCornerShape(10.dp))
        .border(1.dp, if (ap.selected) C.cyan else C.line, RoundedCornerShape(10.dp))
        .clickable { onTap() }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(20.dp).border(1.5.dp, if (ap.selected) C.cyan else C.muted, RoundedCornerShape(5.dp))
            .background(if (ap.selected) C.cyan else C.bg.copy(alpha = 0f), RoundedCornerShape(5.dp)), contentAlignment = Alignment.Center) {
            if (ap.selected) Text("✓", color = C.bg, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (ap.encrypted) "🔒" else "🔓", fontSize = 10.sp)
                Spacer(Modifier.width(4.dp))
                Text(ap.name, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1)
                if (ap.wps) { Spacer(Modifier.width(5.dp)); Text("WPS", color = C.amber, fontSize = 8.sp, fontWeight = FontWeight.Bold) }
            }
            Text(ap.bssid + (ap.vendor?.let { " · $it" } ?: ""), color = C.muted, fontSize = 10.sp, maxLines = 1)
        }
        Spacer(Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text("ch${ap.channel}", color = C.blue, fontSize = 11.sp)
            RssiBar(ap.rssi)
            if (ap.clients > 0) Text("${ap.clients} sta", color = C.violet, fontSize = 9.sp)
        }
        Box(Modifier.padding(start = 6.dp).size(26.dp).clickable { onDetail() }, contentAlignment = Alignment.Center) {
            Text("›", color = C.muted, fontSize = 20.sp)
        }
    }
}

@Composable
private fun StaRow(s: EspSta, onTap: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)
        .background(if (s.selected) C.cyan.copy(alpha = 0.12f) else C.panel, RoundedCornerShape(10.dp))
        .border(1.dp, if (s.selected) C.cyan else C.line, RoundedCornerShape(10.dp))
        .clickable { onTap() }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(20.dp).border(1.5.dp, if (s.selected) C.cyan else C.muted, RoundedCornerShape(5.dp))
            .background(if (s.selected) C.cyan else C.bg.copy(alpha = 0f), RoundedCornerShape(5.dp)), contentAlignment = Alignment.Center) {
            if (s.selected) Text("✓", color = C.bg, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(s.mac, color = C.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text("→ ${s.apName}", color = C.muted, fontSize = 10.sp, maxLines = 1)
        }
    }
}

@Composable
private fun RssiBar(rssi: Int) {
    val frac = ((rssi + 100) / 70f).coerceIn(0f, 1f)   // -100 dBm → 0, -30 dBm → 1
    val col = if (rssi >= -60) C.green else if (rssi >= -80) C.amber else C.red
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(44.dp).height(5.dp).background(C.line, RoundedCornerShape(3.dp))) {
            Box(Modifier.fillMaxWidth(frac).height(5.dp).background(col, RoundedCornerShape(3.dp)))
        }
        Spacer(Modifier.width(5.dp))
        Text("$rssi", color = C.muted, fontSize = 10.sp)
    }
}

// ---------------- ATTACK ----------------

@Composable
private fun AttackTab(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean, onEvilPortal: () -> Unit, onKarma: () -> Unit,
                      onArg: (MarCmd) -> Unit, onInfo: (String) -> Unit, onTwinPortal: () -> Unit, onSsidPool: () -> Unit) {
    val aps by EspTargets.aps.collectAsState()
    val stations by EspTargets.stations.collectAsState()
    val autoKarma by Esp.autoKarma.collectAsState()
    val selected = aps.count { it.selected }
    val staSel = stations.count { it.selected }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        ArmCard(status, connected)
        Spacer(Modifier.height(8.dp))
        RunningBar(status)
        Row(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (selected > 0 || staSel > 0) "$selected AP · $staSel station selected" else "No targets selected", color = if (selected > 0 || staSel > 0) C.cyan else C.muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text("pick on TARGETS", color = C.muted, fontSize = 10.sp)
        }
        Spacer(Modifier.height(12.dp))

        // ---- Campaigns: multi-step / Pineapple-style chains ----
        Text("CAMPAIGNS", color = C.violet, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Text("Orchestrated chains. One ESP radio, so timed hand-offs — not a multi-radio Pineapple.", color = C.muted, fontSize = 10.sp)
        Spacer(Modifier.height(6.dp))
        for (cmd in MarauderCommands.group(MarGroup.ATTACK).filter { it.campaign }) {
            val need: String? = when (cmd.id) {
                "deauth_spoof", "evil_twin_portal" -> if (selected != 1) "pick 1 AP" else null
                "deauth_station" -> if (staSel == 0) "pick a station" else null
                "deauth_all" -> if (aps.isEmpty()) "scan APs" else null
                else -> null
            }
            val armReq = cmd.tx && !status.armed
            val isKarmaOn = cmd.id == "auto_karma" && autoKarma
            val blocked = !connected || (armReq && !isKarmaOn) || need != null
            val title = if (isKarmaOn) "Stop Auto-Karma" else cmd.title
            CampaignRow(title, cmd.blurb, enabled = !blocked || isKarmaOn, accent = if (isKarmaOn) C.amber else C.red,
                hint = if (armReq && !isKarmaOn) "arm first" else need, running = isKarmaOn, onInfo = { onInfo(cmd.id) }) {
                when (cmd.id) {
                    "deauth_spoof" -> Esp.runDeauthThenSpoof()
                    "evil_twin_portal" -> onTwinPortal()
                    "auto_karma" -> if (autoKarma) Esp.stopAutoKarma() else Esp.startAutoKarma()
                    "beacon_swarm" -> onSsidPool()
                    "handshake_harvest" -> Esp.runHandshakeHarvest()
                    "deauth_all" -> Esp.runDeauthAll()
                    "deauth_station" -> Esp.runDeauthStation()
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        // ---- Basic single-shot attacks ----
        Text("ATTACKS", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Spacer(Modifier.height(6.dp))
        for (cmd in MarauderCommands.group(MarGroup.ATTACK).filter { !it.campaign }) {
            val need: String? = when (cmd.id) {
                "spoofat" -> if (selected != 1) "pick 1 AP" else null
                "evilportal", "karma" -> null
                else -> if (cmd.needsSelection && selected == 0) "select targets" else null
            }
            val armReq = cmd.tx && !status.armed
            val blocked = !connected || armReq || need != null
            ActionRow(cmd, enabled = !blocked, accent = if (cmd.tx) C.red else C.cyan,
                hint = if (armReq) "arm first" else need, onInfo = { onInfo(cmd.id) }) {
                when {
                    cmd.id == "evilportal" -> onEvilPortal()
                    cmd.id == "karma" -> onKarma()
                    cmd.id == "spoofat" -> Esp.runSpoofAp()
                    cmd.args.isNotEmpty() -> onArg(cmd)
                    else -> Esp.runAttack(cmd)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** A campaign button — like ActionRow but with a violet "chain" accent and a running state. */
@Composable
private fun CampaignRow(title: String, blurb: String, enabled: Boolean, accent: androidx.compose.ui.graphics.Color, hint: String?, running: Boolean, onInfo: () -> Unit, onTap: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)
        .background(if (running) accent.copy(alpha = 0.12f) else C.panel, RoundedCornerShape(10.dp))
        .border(1.dp, if (enabled) accent.copy(alpha = 0.6f) else C.line, RoundedCornerShape(10.dp))
        .clickable(enabled = enabled) { onTap() }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) C.text else C.muted, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(blurb, color = C.muted, fontSize = 10.sp, maxLines = 3)
        }
        Text(if (running) "●" else "TX", color = if (enabled) accent else C.muted, fontSize = if (running) 12.sp else 9.sp, fontWeight = FontWeight.Bold)
        hint?.let { Spacer(Modifier.width(6.dp)); Text(it, color = C.amber, fontSize = 9.sp) }
        InfoDot(onInfo)
    }
}

@Composable
private fun ArmCard(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean) {
    Row(Modifier.fillMaxWidth().background(if (status.armed) C.red.copy(alpha = 0.14f) else C.panel, RoundedCornerShape(10.dp))
        .border(1.dp, if (status.armed) C.red else C.line, RoundedCornerShape(10.dp)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (status.armed) "TX ARMED — attacks will transmit" else "Arm TX", color = if (status.armed) C.red else C.text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Text("Lab use only. Transmitting affects real devices — keep it to networks you own.", color = C.muted, fontSize = 10.sp)
        }
        Switch(checked = status.armed, onCheckedChange = { Esp.setArmed(it) }, enabled = connected,
            colors = SwitchDefaults.colors(checkedThumbColor = C.red, checkedTrackColor = C.red.copy(alpha = 0.4f)))
    }
}

// ---------------- BLE ----------------

@Composable
private fun BleTab(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean, onArg: (MarCmd) -> Unit, onInfo: (String) -> Unit) {
    val sightings by Esp.sightings.collectAsState()
    val ble = sightings.filter { it.source == "ble" }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        RunningBar(status)
        for (cmd in MarauderCommands.group(MarGroup.BLE)) {
            val blocked = !connected || (cmd.tx && !status.armed)
            ActionRow(cmd, enabled = !blocked, accent = if (cmd.tx) C.red else C.green,
                hint = if (cmd.tx && !status.armed) "arm first" else null, onInfo = { onInfo(cmd.id) }) {
                if (cmd.args.isEmpty() && !cmd.tx) Esp.run(cmd) else onArg(cmd)
            }
        }
        if (ble.isNotEmpty()) {
            Spacer(Modifier.height(10.dp)); Text("SEEING NOW (${ble.size})", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            ble.take(30).forEach {
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text("ᛒ", fontSize = 11.sp); Spacer(Modifier.width(6.dp))
                    Text(it.label, color = C.text, fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1)
                    Text("${it.rssi}", color = C.muted, fontSize = 11.sp)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

// ---------------- TOOLS ----------------

@Composable
private fun ToolsTab(connected: Boolean, onArg: (MarCmd) -> Unit, onInfo: (String) -> Unit) {
    // One category at a time — the old four-wall tile dump was hard to scan.
    val groups = listOf(MarGroup.TARGET, MarGroup.RECON, MarGroup.GPS, MarGroup.DEVICE)
    val labels = listOf("Targets", "Recon", "GPS", "Device")
    var sel by remember { mutableStateOf(1) }   // default to Recon (the interesting on-network tools)
    val g = groups[sel]
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Seg(labels, sel) { sel = it }
        Spacer(Modifier.height(10.dp))
        Text(toolsBlurb(g), color = C.muted, fontSize = 11.sp)
        Spacer(Modifier.height(10.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Tiles(MarauderCommands.group(g), connected, false, onInfo = onInfo) { cmd ->
                if (cmd.args.isEmpty()) Esp.run(cmd) else onArg(cmd)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun toolsBlurb(g: MarGroup): String = when (g) {
    MarGroup.TARGET -> "The board's AP / station / SSID lists. The TARGETS tab does this visually — these are the manual list, select, save and load commands."
    MarGroup.RECON -> "Join a network you're authorised to test, then scan it from the inside: live hosts, ARP map, open ports."
    MarGroup.GPS -> "GPS fix, NMEA stream and wardrive track logging to the SD card."
    MarGroup.DEVICE -> "Board info, channel, MAC randomise / clone, SD files, LED and reboot."
    else -> ""
}

// ---------------- PHISH (evil-portal dashboard) ----------------

@Composable
private fun PhishTab(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean, onLaunch: () -> Unit, onExport: () -> Unit) {
    var seg by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(12.dp, 8.dp)) { Seg(listOf("Serve", "Captures", "Library", "Study"), seg) { seg = it } }
        Box(Modifier.weight(1f)) {
            when (seg) {
                0 -> PhishLive(status, connected, onLaunch)
                1 -> PhishCaptures(onExport)
                2 -> PhishLibrary()
                else -> PhishStudyView()
            }
        }
    }
}

@Composable
private fun PhishLive(status: com.hunt.core.marauder.MarauderStatus, connected: Boolean, onLaunch: () -> Unit) {
    val ctx = LocalContext.current
    val srvRunning by com.hunt.app.HuntPhishServer.running.collectAsState()
    val srvUrl by com.hunt.app.HuntPhishServer.url.collectAsState()
    val srvAttacks by com.hunt.app.HuntPhishServer.attacks.collectAsState()
    val srvViews by com.hunt.app.HuntPhishServer.views.collectAsState()
    val srvSubmits by com.hunt.app.HuntPhishServer.submits.collectAsState()
    val portal by com.hunt.app.EspPhish.portalSsid.collectAsState()
    val ready by com.hunt.app.EspPhish.ready.collectAsState()
    val visitors by com.hunt.app.EspPhish.visitors.collectAsState()
    val captures by com.hunt.app.EspPhish.captures.collectAsState()
    val funnel = com.hunt.core.marauder.PhishAnalysis.Funnel(visitors, captures.size)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        Row(Modifier.fillMaxWidth().background(if (portal != null) C.red.copy(alpha = 0.14f) else C.panel, RoundedCornerShape(10.dp))
            .border(1.dp, if (portal != null) C.red else C.line, RoundedCornerShape(10.dp)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (portal == null) "Portal off" else "Live: $portal", color = if (portal != null) C.red else C.text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(when { portal == null -> "Open a captive portal to capture logins. Lab use only."
                    ready -> "Portal ready · $visitors device(s) connected"; else -> "Starting portal…" }, color = C.muted, fontSize = 10.sp)
            }
            if (portal != null) Pill("Stop", C.red) { Esp.stopScan() }
        }
        Spacer(Modifier.height(10.dp))
        // Conversion funnel
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("Visitors", visitors.toString(), C.blue, Modifier.weight(1f))
            StatTile("Captures", captures.size.toString(), if (captures.isEmpty()) C.muted else C.green, Modifier.weight(1f))
            StatTile("Submit rate", "${funnel.ratePct}%", C.amber, Modifier.weight(1f))
        }
        Spacer(Modifier.height(12.dp))

        // In-app HTTP server — phone is the attacker, your victim VM browses in. Serves the technique pages.
        Column(Modifier.fillMaxWidth().background(if (srvRunning) C.green.copy(alpha = 0.10f) else C.panel, RoundedCornerShape(10.dp))
            .border(1.dp, if (srvRunning) C.green else C.line, RoundedCornerShape(10.dp)).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("In-app server (phone = attacker)", color = if (srvRunning) C.green else C.text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(if (srvRunning) (srvUrl ?: "…") else "Serve the technique pages to a victim VM on your LAN / hotspot.", color = C.muted, fontSize = 10.sp, fontFamily = if (srvRunning) Mono else androidx.compose.ui.text.font.FontFamily.Default)
                }
                if (srvRunning) Pill("Stop", C.red) { com.hunt.app.HuntPhishServer.stop() }
                else Pill("Start", C.green) { com.hunt.app.HuntPhishServer.start(ctx) }
            }
            if (srvRunning) {
                val baseUrl = srvUrl ?: ""
                if (baseUrl.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill("Copy Base URL", C.cyan) {
                            val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("Hunt phish server", baseUrl))
                            android.widget.Toast.makeText(ctx, "Copied $baseUrl", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("Open on your victim VM (tap any row to copy full URL) — captures land in Captures:", color = C.muted, fontSize = 10.sp)
                Spacer(Modifier.height(4.dp))
                srvAttacks.forEach { (id, title) ->
                    val fullRoute = "${baseUrl.trimEnd('/')}/a/$id"
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(enabled = baseUrl.isNotEmpty()) {
                                val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("Phish route", fullRoute))
                                android.widget.Toast.makeText(ctx, "Copied $fullRoute", android.widget.Toast.LENGTH_SHORT).show()
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(title, color = C.text, fontSize = 11.sp, modifier = Modifier.weight(1f), maxLines = 1)
                        Text("/a/$id ⧉", color = C.blue, fontSize = 10.sp, fontFamily = Mono)
                        Spacer(Modifier.width(8.dp))
                        Text("${srvViews[id] ?: 0}▸ ${srvSubmits[id] ?: 0}✓", color = C.muted, fontSize = 9.sp, fontFamily = Mono)
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        Text("ESP Wi-Fi portal", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Spacer(Modifier.height(6.dp))
        val canTx = connected && status.armed
        PhishButton("Launch portal", "Pick a Wi-Fi name + login page, then broadcast it.", canTx) { onLaunch() }
        PhishButton("Karma portal", "Bait the strongest network a nearby device is probing for (sniff probes first).", canTx) {
            Esp.runKarmaPortal(com.hunt.core.marauder.PortalTemplates.default.html)
        }
        if (!status.armed) {
            Spacer(Modifier.height(6.dp))
            ArmCard(status, connected)
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PhishCaptures(onExport: () -> Unit) {
    val captures by com.hunt.app.EspPhish.captures.collectAsState()
    val creds = remember(captures) { captures.map { com.hunt.core.marauder.CredRecord(it.user, it.pass, it.portal, it.timeMs) } }
    val reused = remember(creds) { com.hunt.core.marauder.PhishAnalysis.reusedPasswords(creds) }
    val sum = remember(creds) { com.hunt.core.marauder.PhishAnalysis.summary(creds) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("CAPTURED LOGINS (${captures.size})", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.weight(1f))
            Pill("Export", C.blue) { onExport() }
            if (captures.isNotEmpty()) { Spacer(Modifier.width(6.dp)); Pill("Clear", C.muted) { com.hunt.app.EspPhish.clearCaptures() } }
        }
        Spacer(Modifier.height(8.dp))
        if (captures.isEmpty()) {
            Text("Nothing yet. Logins submitted on the portal appear here, each analysed for strength and reuse.", color = C.muted, fontSize = 12.sp)
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile("Weak", "${sum.weak}/${sum.total}", C.red, Modifier.weight(1f))
                StatTile("Reused", sum.reused.toString(), if (sum.reused > 0) C.amber else C.muted, Modifier.weight(1f))
                StatTile("Top lure", (sum.topLure ?: "—").take(8), C.violet, Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            captures.asReversed().forEach { c ->
                val a = com.hunt.core.marauder.PhishAnalysis.analyze(c.pass)
                val col = when (a.strength) { com.hunt.core.marauder.PassStrength.WEAK -> C.red
                    com.hunt.core.marauder.PassStrength.MEDIUM -> C.amber; else -> C.green }
                Column(Modifier.fillMaxWidth().padding(vertical = 3.dp).background(C.panel, RoundedCornerShape(8.dp))
                    .border(1.dp, C.green.copy(alpha = 0.4f), RoundedCornerShape(8.dp)).padding(10.dp)) {
                    Text("user: ${c.user}", color = C.text, fontSize = 13.sp, fontFamily = Mono)
                    Text("pass: ${c.pass}", color = C.green, fontSize = 13.sp, fontFamily = Mono)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Chip(a.strength.name, col)
                        if (c.pass in reused) { Spacer(Modifier.width(5.dp)); Chip("REUSED", C.amber) }
                        Spacer(Modifier.width(6.dp))
                        Text(a.reasons.joinToString(" · "), color = C.muted, fontSize = 9.sp, maxLines = 1)
                    }
                    Text("${c.portal} · ${hhmm(c.timeMs)}", color = C.muted, fontSize = 10.sp)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PhishLibrary() {
    val ctx = LocalContext.current
    val choices = remember { portalChoices(ctx) }
    var q by remember { mutableStateOf("") }
    val filtered = choices.filter { q.isBlank() || it.title.contains(q, true) || it.note.contains(q, true) }
    val groups = remember(filtered) { filtered.groupBy { com.hunt.core.marauder.PhishingStudy.leverFor(it.note).name } }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text("${choices.size} lab lures, grouped by the psychological lever they pull. Generic archetypes for study.", color = C.muted, fontSize = 11.sp)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(value = q, onValueChange = { q = it }, singleLine = true,
            placeholder = { Text("Search lures…", color = C.muted, fontSize = 11.sp) },
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = C.text), modifier = Modifier.fillMaxWidth().height(52.dp))
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.fillMaxSize()) {
            groups.forEach { (lever, items) ->
                item { Text(lever.uppercase() + "  (${items.size})", color = C.violet, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(vertical = 6.dp)) }
                items(items, key = { it.id }) { t ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp).background(C.panel, RoundedCornerShape(8.dp)).border(1.dp, C.line, RoundedCornerShape(8.dp)).padding(10.dp)) {
                        Text(t.title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Text(t.note, color = C.muted, fontSize = 10.sp)
                        Spacer(Modifier.height(3.dp)); Text("Harvests: ${t.harvests}", color = C.amber, fontSize = 10.sp)
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun PhishStudyView() {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        for (s in com.hunt.core.marauder.PhishingStudy.reference) {
            Text(s.title, color = C.cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(s.body, color = C.text, fontSize = 12.sp)
            Spacer(Modifier.height(5.dp))
            s.points.forEach { Row(Modifier.padding(vertical = 2.dp)) {
                Text("•  ", color = C.violet, fontSize = 12.sp); Text(it, color = C.muted, fontSize = 11.sp)
            } }
            Spacer(Modifier.height(14.dp))
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun PhishButton(title: String, sub: String, enabled: Boolean, onTap: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).background(C.panel, RoundedCornerShape(10.dp))
        .border(1.dp, if (enabled) C.red.copy(alpha = 0.55f) else C.line, RoundedCornerShape(10.dp))
        .clickable(enabled = enabled) { onTap() }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) C.text else C.muted, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(sub, color = C.muted, fontSize = 10.sp, maxLines = 2)
        }
        Text("TX", color = if (enabled) C.red else C.muted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
    }
}

private fun hhmm(ms: Long): String {
    val d = java.util.Date(ms)
    return java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(d)
}

// ---------------- DEFEND (blue-team monitor) ----------------

@Composable
private fun DefendTab(connected: Boolean, onInfo: (String) -> Unit, onExport: () -> Unit) {
    val threats by com.hunt.app.EspDefense.threats.collectAsState()
    val watching by com.hunt.app.EspDefense.watching.collectAsState()
    val detector by com.hunt.app.EspDefense.currentDetector.collectAsState()
    val aps by EspTargets.aps.collectAsState()
    val hygiene = remember(aps) {
        val recs = aps.map { com.hunt.core.marauder.ApRecord(it.bssid, it.ssid, it.channel, it.rssi, it.vendor, it.encrypted, it.wps, it.clients) }
        com.hunt.core.marauder.EspIntel.hygieneAudit(recs)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        // Watch control — receive-only, so no Arm needed.
        Row(Modifier.fillMaxWidth().background(if (watching) C.green.copy(alpha = 0.12f) else C.panel, RoundedCornerShape(10.dp))
            .border(1.dp, if (watching) C.green else C.line, RoundedCornerShape(10.dp)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (watching) "Watching the air" else "Watch the air", color = if (watching) C.green else C.text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(when {
                    watching && detector != null -> "Listening: $detector"
                    watching -> "Cycling detectors…"
                    else -> "Cycles the passive detectors (deauth, rogue AP, SSID spam, Pwnagotchi, trackers). Receive-only — no Arm."
                }, color = C.muted, fontSize = 10.sp, maxLines = 2)
            }
            if (watching) Pill("Stop", C.red) { com.hunt.app.EspDefense.stopWatch() }
            else Pill("Start", if (connected) C.green else C.muted) { if (connected) com.hunt.app.EspDefense.startWatch() }
        }
        if (aps.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            val hasTwins = hygiene.evilTwinSuspects.isNotEmpty()
            Column(
                Modifier.fillMaxWidth()
                    .background(if (hasTwins) C.red.copy(alpha = 0.10f) else C.panel, RoundedCornerShape(10.dp))
                    .border(1.dp, if (hasTwins) C.red else C.line, RoundedCornerShape(10.dp))
                    .padding(12.dp),
            ) {
                Text(
                    "PASSIVE AIRSPACE HYGIENE (${aps.size} SCANNED APs)",
                    color = if (hasTwins) C.red else C.cyan,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Open APs: ${hygiene.openCount} · WPS enabled: ${hygiene.wpsCount} · Hidden SSIDs: ${hygiene.hiddenCount} · Evil-Twin mismatches: ${hygiene.evilTwinSuspects.size}",
                    color = C.text,
                    fontSize = 11.5.sp,
                    fontFamily = Mono,
                )
                for (tw in hygiene.evilTwinSuspects) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "⚠ Possible Evil Twin on “${tw.ssid}”: encrypted + OPEN BSSIDs both active (${tw.bssids.joinToString(", ")} · ch ${tw.channels.joinToString("/")})",
                        color = C.red,
                        fontSize = 11.sp,
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("THREATS (${threats.size})", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.weight(1f))
            Pill("Export", C.blue) { onExport() }
            if (threats.isNotEmpty()) { Spacer(Modifier.width(6.dp)); Pill("Clear", C.muted) { com.hunt.app.EspDefense.clear() } }
        }
        Spacer(Modifier.height(6.dp))
        if (threats.isEmpty()) {
            Column(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(10.dp)).border(1.dp, C.line, RoundedCornerShape(10.dp)).padding(14.dp)) {
                Text("No attacks seen.", color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text("Start watching, then run a deauth or evil portal on the ATTACK tab (or from another device) and watch it get caught here. Tap ⓘ on a threat to learn what it is and how to defend against it.",
                    color = C.muted, fontSize = 11.sp)
            }
        } else {
            threats.forEach { ThreatCard(it) { onInfo(it.teachKey) } }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ThreatCard(t: com.hunt.core.marauder.Threat, onInfo: () -> Unit) {
    val col = C.tier(t.tier)
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).background(C.panel, RoundedCornerShape(10.dp))
        .border(1.dp, col.copy(alpha = 0.55f), RoundedCornerShape(10.dp)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).background(col, CircleShape))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t.title, color = C.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                if (t.count > 1) { Text("×${t.count}", color = col, fontSize = 10.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.width(6.dp)) }
                Text(ago(t.lastMs), color = C.muted, fontSize = 9.sp)
            }
            Text(t.detail, color = C.muted, fontSize = 10.sp, maxLines = 2)
        }
        InfoDot(onInfo)
    }
}

private fun ago(ms: Long): String {
    val s = ((System.currentTimeMillis() - ms) / 1000).coerceAtLeast(0)
    return when { s < 60 -> "${s}s ago"; s < 3600 -> "${s / 60}m ago"; else -> "${s / 3600}h ago" }
}

/** The LEARN card: what an action/threat does, what you'd see, and how to defend. */
@Composable
private fun TeachDialog(key: String, onDismiss: () -> Unit) {
    val card = com.hunt.core.marauder.MarauderGuide.card(key)
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(C.raised, RoundedCornerShape(14.dp)).padding(16.dp)
            .verticalScroll(rememberScrollState())) {
            Text(card.title, color = C.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.height(12.dp))
            TeachSection("WHAT IT DOES", card.what, C.cyan)
            if (card.see.isNotBlank()) { Spacer(Modifier.height(10.dp)); TeachSection("WHAT YOU'D SEE", card.see, C.amber) }
            if (card.defend.isNotBlank()) { Spacer(Modifier.height(10.dp)); TeachSection("DEFENCE / NOTES", card.defend, C.green) }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { Pill("Close", C.muted) { onDismiss() } }
        }
    }
}

@Composable
private fun TeachSection(label: String, body: String, accent: androidx.compose.ui.graphics.Color) {
    Column {
        Text(label, color = accent, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Spacer(Modifier.height(3.dp))
        Text(body, color = C.text, fontSize = 12.sp)
    }
}

// ---------------- shared bits ----------------

@Composable
private fun RunningBar(status: com.hunt.core.marauder.MarauderStatus) {
    if (status.runningCmd == null) return
    Row(Modifier.fillMaxWidth().background(C.raised, RoundedCornerShape(10.dp)).padding(10.dp).padding(bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Running: ${MarauderCommands.byId[status.runningCmd]?.title ?: status.runningCmd}", color = C.amber, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Text("AP ${status.apCount} · STA ${status.staCount}", color = C.muted, fontSize = 10.sp)
        Spacer(Modifier.width(8.dp)); Pill("Stop", C.red) { Esp.stopScan() }
    }
    Spacer(Modifier.height(8.dp))
}

/** A full-width action button (title + blurb), used for scans and attacks. */
@Composable
private fun ActionRow(cmd: MarCmd, enabled: Boolean, accent: androidx.compose.ui.graphics.Color, hint: String? = null, onInfo: (() -> Unit)? = null, onTap: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)
        .background(C.panel, RoundedCornerShape(10.dp))
        .border(1.dp, if (enabled) accent.copy(alpha = 0.55f) else C.line, RoundedCornerShape(10.dp))
        .clickable(enabled = enabled) { onTap() }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(cmd.title, color = if (enabled) C.text else C.muted, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(cmd.blurb, color = C.muted, fontSize = 10.sp, maxLines = 2)
        }
        if (cmd.tx) Text("TX", color = if (enabled) C.red else C.muted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
        hint?.let { Spacer(Modifier.width(6.dp)); Text(it, color = C.amber, fontSize = 9.sp) }
        onInfo?.let { InfoDot(it) }
    }
}

/** The ⓘ learn affordance: tap to open the teach card for an action or threat. */
@Composable
private fun InfoDot(onTap: () -> Unit) {
    Spacer(Modifier.width(8.dp))
    Box(Modifier.size(22.dp).background(C.blue.copy(alpha = 0.14f), CircleShape)
        .border(1.dp, C.blue.copy(alpha = 0.6f), CircleShape).clickable { onTap() }, contentAlignment = Alignment.Center) {
        Text("ⓘ", color = C.blue, fontSize = 12.sp)
    }
}

@Composable
private fun Tiles(cmds: List<MarCmd>, connected: Boolean, armed: Boolean, onInfo: ((String) -> Unit)? = null, onTap: (MarCmd) -> Unit) {
    var i = 0
    while (i < cmds.size) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (j in 0..1) {
                if (i < cmds.size) { val cmd = cmds[i]; i++; Tile(cmd, connected, armed, Modifier.weight(1f), onInfo = onInfo?.let { cb -> { cb(cmd.id) } }) { onTap(cmd) } }
                else Spacer(Modifier.weight(1f))
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun Tile(cmd: MarCmd, connected: Boolean, armed: Boolean, modifier: Modifier, onInfo: (() -> Unit)? = null, onTap: () -> Unit) {
    val blocked = !connected || (cmd.tx && !armed)
    val accent = if (cmd.tx) C.red else C.cyan
    Column(modifier.background(C.panel, RoundedCornerShape(10.dp))
        .border(1.dp, if (blocked) C.line else accent.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
        .clickable(enabled = !blocked) { onTap() }.padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(cmd.title, color = if (blocked) C.muted else C.text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(1f))
            onInfo?.let { Text("ⓘ", color = C.blue, fontSize = 13.sp, modifier = Modifier.clickable { it() }.padding(start = 4.dp)) }
        }
        Spacer(Modifier.height(3.dp)); Text(cmd.blurb, color = C.muted, fontSize = 10.sp, maxLines = 3)
    }
}

@Composable
private fun Pill(label: String, color: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    Text(label, color = color, fontWeight = FontWeight.SemiBold, fontSize = 12.sp,
        modifier = Modifier.background(color.copy(alpha = 0.14f), RoundedCornerShape(8.dp)).clickable { onClick() }.padding(horizontal = 12.dp, vertical = 7.dp))
}

@Composable
private fun ArgDialog(cmd: MarCmd, onDismiss: () -> Unit, onRun: (Map<String, String>) -> Unit) {
    val values = remember { mutableStateMapOf<String, String>() }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(C.raised, RoundedCornerShape(14.dp)).padding(16.dp)) {
            Text(cmd.title, color = C.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(cmd.blurb, color = C.muted, fontSize = 11.sp)
            Spacer(Modifier.height(12.dp))
            for (a in cmd.args) ArgField(a, values[a.flag] ?: a.default) { values[a.flag] = it }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Pill("Cancel", C.muted) { onDismiss() }
                Spacer(Modifier.width(12.dp)); Pill(if (cmd.tx) "Transmit" else "Run", if (cmd.tx) C.red else C.cyan) { onRun(values.toMap()) }
            }
        }
    }
}

/**
 * Guided launch for the evil portal. The board needs a Wi-Fi name to broadcast (its ESSID) and an HTML page to
 * serve; without a name, the firmware can't bring the AP up at all. We collect both, then [onStart] runs the sequence.
 */
/** A choosable portal page: the core compact set plus the bundled lab library (assets/portals.tsv). */
private data class PortalChoice(val id: String, val title: String, val note: String, val harvests: String, val html: String)
private fun portalChoices(ctx: android.content.Context): List<PortalChoice> {
    val core = com.hunt.core.marauder.PortalTemplates.all.map { PortalChoice(it.id, it.title, it.note, it.harvests, it.html) }
    val coreIds = core.map { it.id }.toSet()
    val lab = com.hunt.app.LabPortals.all(ctx).filter { it.id !in coreIds }.map { PortalChoice(it.id, it.title, it.note, it.harvests, it.html) }
    return core + lab
}

@Composable
private fun EvilPortalDialog(armed: Boolean, onDismiss: () -> Unit, onStart: (name: String, html: String) -> Unit, lockedName: String? = null) {
    val ctx = LocalContext.current
    val choices = remember { portalChoices(ctx) }
    var name by remember { mutableStateOf(lockedName ?: "Free WiFi") }
    var tplId by remember { mutableStateOf(com.hunt.core.marauder.PortalTemplates.default.id) }
    var customHtml by remember { mutableStateOf("") }
    val isCustom = tplId == "custom"
    val twin = lockedName != null
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(C.raised, RoundedCornerShape(14.dp)).padding(16.dp).verticalScroll(rememberScrollState())) {
            Text(if (twin) "Evil Twin + Portal" else "Evil portal", color = C.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(if (twin) "Deauths the selected AP, then clones it as an open twin serving this login page. Lab use only."
                 else "Spins up an open Wi-Fi that shows a login page and logs what's typed. The page is sent to the board over USB — no SD card needed. Lab use only.", color = C.muted, fontSize = 11.sp)
            Spacer(Modifier.height(12.dp))
            if (twin) {
                Text("Cloning network", color = C.muted, fontSize = 11.sp)
                Spacer(Modifier.height(4.dp))
                Text((lockedName ?: "").ifBlank { "(no AP selected)" }, color = C.cyan, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = Mono)
            } else {
                Text("Wi-Fi name victims see", color = C.muted, fontSize = 11.sp)
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(10.dp))
            Text("Login page", color = C.muted, fontSize = 11.sp)
            Spacer(Modifier.height(4.dp))
            Text("${choices.size} lab templates — swipe", color = C.muted, fontSize = 9.sp)
            Spacer(Modifier.height(2.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (t in choices) {
                    val sel = t.id == tplId
                    Text(t.title, color = if (sel) C.bg else C.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.background(if (sel) C.cyan else C.panel, RoundedCornerShape(8.dp)).clickable { tplId = t.id }.padding(horizontal = 12.dp, vertical = 8.dp))
                }
                Text("Custom…", color = if (isCustom) C.bg else C.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.background(if (isCustom) C.cyan else C.panel, RoundedCornerShape(8.dp)).clickable { tplId = "custom" }.padding(horizontal = 12.dp, vertical = 8.dp))
            }
            if (!isCustom) choices.firstOrNull { it.id == tplId }?.let { t ->
                Spacer(Modifier.height(8.dp))
                Column(Modifier.fillMaxWidth().background(C.panel, RoundedCornerShape(8.dp)).padding(8.dp)) {
                    Text("Lure — ${t.note}", color = C.muted, fontSize = 10.sp)
                    Spacer(Modifier.height(3.dp))
                    Text("Captures: ${t.harvests}", color = C.amber, fontSize = 10.sp)
                }
            }
            if (isCustom) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = customHtml, onValueChange = { customHtml = it },
                    placeholder = { Text("Paste your own HTML page…", color = C.muted, fontSize = 11.sp) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp, max = 160.dp))
                Text("Your page, your call. Must be small and single-page — the board pushes it over serial (newlines are stripped; big pages hit the firmware byte limit).", color = C.muted, fontSize = 10.sp)
            }
            Spacer(Modifier.height(14.dp))
            if (!armed) Text("Arm TX on the ATTACK tab first.", color = C.amber, fontSize = 11.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Pill("Cancel", C.muted) { onDismiss() }
                Spacer(Modifier.width(12.dp))
                val html = if (isCustom) customHtml.replace("\n", " ").replace("\r", " ").trim()
                           else choices.firstOrNull { it.id == tplId }?.html ?: ""
                val ready = armed && name.isNotBlank() && html.isNotBlank()
                Text("Start portal", color = if (ready) C.red else C.muted, fontWeight = FontWeight.SemiBold, fontSize = 12.sp,
                    modifier = Modifier.background((if (ready) C.red else C.muted).copy(alpha = 0.14f), RoundedCornerShape(8.dp))
                        .clickable(enabled = ready) { onStart(name, html) }.padding(horizontal = 12.dp, vertical = 7.dp))
            }
        }
    }
}

/**
 * Karma answers a captured probe request and impersonates the network a device is looking for. The board's
 * `karma -p <index>` indexes its probe list, so this lists the probes Hunt saw during the last Sniff probe
 * requests run (same order) and sends the one you pick. Wildcard (no-name) probes can't be impersonated.
 */
@Composable
private fun KarmaDialog(armed: Boolean, onDismiss: () -> Unit, onStart: (Int) -> Unit, onStrongest: () -> Unit) {
    val probes by EspTargets.probes.collectAsState()
    val named = probes.count { it.ssid.isNotBlank() }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(C.raised, RoundedCornerShape(14.dp)).padding(16.dp)) {
            Text("Karma", color = C.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text("Impersonate a network a nearby device is probing for, so it connects to you. Lab use only.", color = C.muted, fontSize = 11.sp)
            Spacer(Modifier.height(10.dp))
            if (probes.isEmpty()) {
                Text("No probe requests captured. Run “Sniff probe requests” on the SCAN tab first, then come back.",
                    color = C.amber, fontSize = 12.sp)
            } else {
                if (named > 0 && armed) {
                    Text("Answer strongest named probe", color = C.red, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                        modifier = Modifier.fillMaxWidth().background(C.red.copy(alpha = 0.14f), RoundedCornerShape(8.dp))
                            .clickable { onStrongest() }.padding(vertical = 10.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Spacer(Modifier.height(10.dp))
                }
                Text("…or pick the probe to answer:", color = C.muted, fontSize = 11.sp)
                Spacer(Modifier.height(6.dp))
                androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().height(230.dp)) {
                    items(probes) { p ->
                        val named = p.ssid.isNotBlank()
                        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)
                            .background(C.panel, RoundedCornerShape(8.dp))
                            .border(1.dp, if (named && armed) C.red.copy(alpha = 0.5f) else C.line, RoundedCornerShape(8.dp))
                            .clickable(enabled = named && armed) { onStart(p.idx) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("#${p.idx}", color = C.muted, fontSize = 11.sp, fontFamily = Mono)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(if (named) p.ssid else "(wildcard — can't impersonate)", color = if (named) C.text else C.muted,
                                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text(p.client, color = C.muted, fontSize = 10.sp, fontFamily = Mono, maxLines = 1)
                            }
                            Text("${p.rssi}", color = C.muted, fontSize = 11.sp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            if (!armed) Text("Arm TX on the ATTACK tab first.", color = C.amber, fontSize = 11.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { Pill("Close", C.muted) { onDismiss() } }
        }
    }
}

/** Pick a pool of commonly-trusted SSID names to beacon as fake APs (the Pineapple "SSID pool"). */
@Composable
private fun SsidPoolDialog(armed: Boolean, onDismiss: () -> Unit, onStart: (List<String>) -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(C.raised, RoundedCornerShape(14.dp)).padding(16.dp).verticalScroll(rememberScrollState())) {
            Text("SSID Pool Swarm", color = C.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text("Beacon a pool of names devices commonly trust/auto-join, as fake APs. Lab use only.", color = C.muted, fontSize = 11.sp)
            Spacer(Modifier.height(10.dp))
            if (!armed) { Text("Arm TX on the ATTACK tab first.", color = C.amber, fontSize = 11.sp); Spacer(Modifier.height(8.dp)) }
            for (p in com.hunt.core.marauder.SsidPool.all) {
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).background(C.panel, RoundedCornerShape(10.dp))
                    .border(1.dp, if (armed) C.red.copy(alpha = 0.5f) else C.line, RoundedCornerShape(10.dp))
                    .clickable(enabled = armed) { onStart(p.names) }.padding(12.dp)) {
                    Text("${p.title}  ·  ${p.names.size} names", color = if (armed) C.text else C.muted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Text(p.note, color = C.muted, fontSize = 10.sp, maxLines = 2)
                }
            }
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).background(C.red.copy(alpha = 0.1f), RoundedCornerShape(10.dp))
                .border(1.dp, if (armed) C.red else C.line, RoundedCornerShape(10.dp))
                .clickable(enabled = armed) { onStart(com.hunt.core.marauder.SsidPool.everything) }.padding(12.dp)) {
                Text("Everything  ·  ${com.hunt.core.marauder.SsidPool.everything.size} names", color = if (armed) C.text else C.muted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text("All pools combined (capped at 30 on the board).", color = C.muted, fontSize = 10.sp)
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { Pill("Close", C.muted) { onDismiss() } }
        }
    }
}

@Composable
private fun ArgField(a: MarArg, value: String, onChange: (String) -> Unit) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Text(a.label + if (!a.optional) " *" else "", color = C.muted, fontSize = 11.sp)
        Spacer(Modifier.height(4.dp))
        when {
            a.kind == MarArgKind.NONE -> {
                var on by remember { mutableStateOf(value.isNotEmpty()) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = on, onCheckedChange = { on = it; onChange(if (it) a.flag.ifEmpty { "on" } else "") })
                    Spacer(Modifier.width(8.dp)); Text(if (on) "On" else "Off", color = C.text, fontSize = 12.sp)
                }
            }
            a.choices.isNotEmpty() -> Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                a.choices.forEach { ch ->
                    val seld = value == ch
                    Text(ch, color = if (seld) C.bg else C.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.background(if (seld) C.cyan else C.panel, RoundedCornerShape(8.dp)).clickable { onChange(ch) }.padding(horizontal = 12.dp, vertical = 8.dp))
                }
            }
            else -> {
                val numeric = a.kind in setOf(MarArgKind.CHANNEL, MarArgKind.INDEX, MarArgKind.SSID_COUNT)
                OutlinedTextField(value = value, onValueChange = onChange, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text), modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

private fun espStatusLine(s: com.hunt.core.marauder.MarauderStatus): String = when (s.phase) {
    MarPhase.OFFLINE -> "Not connected"
    MarPhase.BOOTING -> "Booting…"
    MarPhase.READY -> listOfNotNull(s.firmware, s.version, s.hardware).joinToString(" · ").ifEmpty { "Ready" } + if (s.armed) "  · ARMED" else ""
    MarPhase.RUNNING -> "Running ${s.runningCmd}" + if (s.armed) "  · ARMED" else ""
}

private fun usbOf(ctx: android.content.Context) =
    ctx.getSystemService(android.content.Context.USB_SERVICE) as android.hardware.usb.UsbManager

private operator fun MarPhase.compareTo(o: MarPhase) = ordinal - o.ordinal
