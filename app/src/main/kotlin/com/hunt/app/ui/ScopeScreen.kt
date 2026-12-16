package com.hunt.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import com.hunt.app.Hub
import com.hunt.app.HubState
import com.hunt.core.adsb.Aircraft
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.adsb.EmergencyStatus
import com.hunt.core.detect.Tier
import com.hunt.core.engine.Mode
import com.hunt.core.ident.RuleDb
import com.hunt.core.map.MapAgg

/**
 * One focused RF / counter-surveillance mission: what the HackRF sweeps ([mode] = dedicated narrow band plan,
 * [hackrfBle] = long-range Bluetooth, or [hackrfAdsb] = continuous 1090 MHz ADS-B aircraft radar)
 * and what phone-radio + engine hits belong to it.
 */
enum class Scope(
    val icon: String,
    val title: String,
    val subtitle: String,
    val mode: Mode?,
    val hackrfBle: Boolean,
    val kinds: Set<String>,
    val bleKinds: Set<String>,
    val wifiKinds: Set<String>,
    val ruleCats: Set<String>,
    val color: Color,
    val what: String,
    val hackrfAdsb: Boolean = false,
) {
    POLICE(
        "🚓", "Police & emergency", "400 MHz P25 · Police · Fire · Ambo · Mil",
        Mode.GOV, false,
        setOf("gov_radio", "vhf_radio", "police_ble", "fire_ble", "ambulance_ble", "military_ble", "safety_ble", "emergency_vehicle", "gunshot_sensor", "alpr_camera", "surveillance_hub", "surveillance_kit", "aircraft_police", "aircraft_military"),
        setOf("police", "fire_rescue", "ambulance", "military", "public_safety", "emergency_vehicle", "gunshot", "alpr", "surveillance_hub"),
        setOf("police", "fire_rescue", "ambulance", "military", "public_safety", "alpr", "surveillance_hub"),
        setOf(RuleDb.LAW, RuleDb.EMS), Color(0xFF3D7BFF),
        "HackRF: 400–440 MHz government radio (QLD GWN P25 police, ambulance, fire, SES) and VHF 148–174 MHz (RFSQ rural fire). " +
            "Phone: police bodycams/Tasers/stations, ambulance ZOLL/Stryker/Corpuls gear, fire truck MSA/Dräger SCBA, military comms, ALPR and lightbars.",
    ),
    DRONES(
        "🛸", "Drones", "900M / 2.4G / 5.8G · FPV · Remote ID",
        Mode.DRONE, false,
        setOf("drone_link", "fpv_video", "rc_2g4", "rc_900", "hopping", "drone_wifi", "user_label"),
        setOf("remote_id", "drone_ble"), setOf("drone"), setOf(RuleDb.DRONE), C.red,
        "HackRF: dedicated 900 MHz, 2.4 GHz & 5.8 GHz drone control + FPV video bands. " +
            "Phone: ASTM Remote ID broadcasts and drone Wi-Fi.",
    ),
    AIRCRAFT(
        "✈", "Aircraft (ADS-B)", "1090 MHz · live radar · police · military",
        null, false,
        setOf("aircraft_police", "aircraft_military", "aircraft_orbit"),
        emptySet(), emptySet(), emptySet(), Color(0xFF38BDF8),
        "HackRF: direct off-the-air 1090 MHz ADS-B Mode S Extended Squitter decoder (2 Msps, zero internet, unfiltered — catches blocked police & military transponders). " +
            "Also runs automatically during All capture (2.5 s every 12 s) and plots live rotated aircraft + trails on the Map tab.",
        hackrfAdsb = true,
    ),
    TRACKERS(
        "📍", "Trackers", "Long-range BLE · AirTag · followers",
        null, true,
        setOf("follower", "tracker_burst"), setOf("tracker", "notice"), emptySet(),
        setOf(RuleDb.TRACKER), C.violet,
        "HackRF: long-range Bluetooth listening plus the phone's own Bluetooth. " +
            "Catches AirTags, SmartTags, Tile, Chipolo, RTLS beacons and co-travelling followers.",
    ),
    CAMERAS(
        "📷", "Hidden cameras", "Room sweep · 1.2 / 2.4 / 5.8G · hubs",
        Mode.ROOM, false,
        setOf("camera_analog", "camera_wifi", "camera_wifi_ap", "camera_glasses", "surveillance_hub"),
        setOf("camera_glasses", "camera", "surveillance_hub"), setOf("camera", "surveillance_hub"), emptySet(), Color(0xFFAA4DFF),
        "Room sweep across analog video bands (1.2 / 2.4 / 5.8 GHz), hidden camera Wi-Fi APs, surveillance hubs, smart glasses and cellular uplinks.",
    ),
    CELLS(
        "📡", "Fake cell towers", "AU mobile bands · 2G downgrade · IMSI",
        Mode.CELL, false,
        setOf("cell_narrow", "cell_overload", "cell_sim", "cell_downgrade", "cell_new"),
        emptySet(), emptySet(), emptySet(), C.amber,
        "HackRF: Australian mobile downlink bands. Phone: live cell tower roster watching for 2G downgrades, foreign PLMNs and TAC jumps.",
    ),
    DEW(
        "⚡", "Directed energy", "L / S / C-band HPM · tracking radar",
        Mode.DEW, false,
        setOf("hpm_pulse", "radar_sweep", "rf_frontend_shock", "rf_jammer", "military_ble", "surveillance_kit"),
        setOf("public_safety", "military"), setOf("public_safety", "military", "drone"), setOf(RuleDb.LAW, RuleDb.EMS), Color(0xFFFF3D00),
        "HackRF: L-band (1.215–1.4 GHz), S-band (2.7–3.5 GHz) & C-band (5.25–5.65 GHz, masking visible Wi-Fi) — looks for " +
            "pulsed high-power RF / HPM bursts, periodic acquisition/tracking radar sweeps, and transient frontend overload shocks. " +
            "Phone: watches for DEW/C-UAS support hardware (radar, fiber-laser, EO/IR trackers, tactical C2). " +
            "Note: 1 µm optical lasers & 95 GHz mmWave cannot be received directly on a 6 GHz SDR — Hunt watches their RF cueing radars & support kit.",
    ),
    HACKING(
        "⚠", "Hacking tools", "Flipper · Pineapple · Marauder · spam",
        null, true,
        setOf("deauth_attack", "ssid_spam", "wifi_pineapple", "hacking_tool", "ble_spam"),
        emptySet(), emptySet(), setOf(RuleDb.ATTACK), C.cyan,
        "HackRF: long-range Bluetooth listening. Phone: Bluetooth and Wi-Fi identities of Flipper Zero, Wi-Fi Pineapple, " +
            "ESP32 Marauder / deauthers, BLE pairing-flood spammers and RF tools.",
    ),
    WORKS(
        "🚧", "Works & gov", "UHF CB 476 MHz · fleet · lightbars",
        Mode.WORKS, false,
        setOf("uhf_cb", "gov_radio", "vhf_radio"), setOf("emergency_vehicle"), emptySet(),
        setOf(RuleDb.FLEET), Color(0xFFFFB347),
        "HackRF: UHF CB 476–477 MHz (road-work crews, traffic control, trucks), 400 MHz government radio and VHF 148–174 MHz. " +
            "Phone: fleet / council vehicle trackers and lightbar controllers.",
    ),
}

/** Is [s] the scan running right now? */
private fun running(hub: HubState, s: Scope) = hub.scope == s.name ||
    (s.hackrfAdsb && hub.adsbHackrf) ||
    (s.mode != null && !hub.bleHackrf && !hub.adsbHackrf && hub.hunt?.mode == s.mode && s.mode != Mode.ALL)

/** Count of live hits (engine findings + nearby phone radio / aircraft matches) for a mission tile badge. */
private fun scopeHitCounts(hub: HubState, s: Scope): Pair<Int, Int> {
    val activeFindings = hub.hunt?.active.orEmpty().count { it.kind in s.kinds && it.tier != Tier.QUIET }
    if (s == Scope.AIRCRAFT) {
        val watchAir = hub.aircraft.count { it.circling || it.emergency != EmergencyStatus.NONE || it.role == AircraftRole.POLICE || it.role == AircraftRole.MILITARY }
        return maxOf(activeFindings, watchAir) to hub.aircraft.size
    }
    val bleHits = hub.sensors.ble.count { it.addr !in hub.mine && (it.kind in s.bleKinds || it.rule?.rule?.category in s.ruleCats) }
    val wifiHits = hub.sensors.wifi.count {
        it.bssid !in hub.mine && (it.kind in s.wifiKinds || it.rule?.rule?.category in s.ruleCats || (s == Scope.DRONES && it.rid != null))
    }
    val cellAlerts = if (s == Scope.CELLS) {
        hub.sensors.cells.count { MapAgg.cellFlag(it.rat, it.mccMnc, it.serving, hub.sensors.roaming, it.earfcnInt) != null }
    } else 0
    return (activeFindings + cellAlerts) to (bleHits + wifiHits)
}

/**
 * Scope tab:
 * - Default view is a clean 2-column Tactical Mission Grid showing all 8 focused scans at once (no horizontal pill sliding!),
 *   complete with live per-scope alert/device badges and an active-scan control bar.
 * - Tapping any mission tile opens its dedicated full-screen Mission Console with a clean `← Scopes` back header.
 */
@Composable
fun ScopeScreen(hub: HubState) {
    // null = 2-column mission grid; non-null = focused mission console for that Scope
    var openScopeName by rememberSaveable { mutableStateOf<String?>(null) }
    val openScope = openScopeName?.let { n -> Scope.entries.firstOrNull { it.name == n } }
    // Drones mission: 0 = detection list, 1 = live analog FPV video (HackRF raw IQ -> PAL/NTSC picture).
    var dronesView by rememberSaveable { mutableStateOf(0) }
    val goVideo by com.hunt.app.Video.goVideo.collectAsState()
    LaunchedEffect(goVideo) { if (goVideo > 0) { openScopeName = Scope.DRONES.name; dronesView = 1 } }

    BackHandler(enabled = openScope != null) { openScopeName = null }

    if (openScope == null) {
        ScopeMissionGrid(hub = hub, onOpen = { openScopeName = it.name })
    } else {
        ScopeMissionDetail(hub = hub, scope = openScope, onBack = { openScopeName = null }, dronesView = dronesView, onDronesView = { dronesView = it })
    }
}

@Composable
private fun ScopeMissionGrid(hub: HubState, onOpen: (Scope) -> Unit) {
    val activeScope = Scope.entries.firstOrNull { running(hub, it) }
    val rows = remember { Scope.entries.chunked(2) }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { Spacer(Modifier.height(2.dp)) }

        // Hardware & active mission status banner
        item {
            if (activeScope != null) {
                val (alerts, devices) = scopeHitCounts(hub, activeScope)
                val summary = listOfNotNull(
                    if (alerts > 0) "$alerts alert${if (alerts == 1) "" else "s"}" else null,
                    if (devices > 0) "$devices nearby" else null,
                ).joinToString(" · ").ifEmpty { if (hub.radioOk) "HackRF narrow-band sweeping" else "Phone radios active" }
                Row(
                    Modifier.fillMaxWidth()
                        .background(activeScope.color.copy(alpha = 0.16f), RoundedCornerShape(14.dp))
                        .border(1.5.dp, activeScope.color, RoundedCornerShape(14.dp))
                        .clickable { onOpen(activeScope) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(9.dp).background(C.green, CircleShape))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${activeScope.icon} ${activeScope.title} · SCANNING",
                            color = C.text, fontSize = 13.5.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(summary, color = C.muted, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.width(8.dp))
                    PillButton("Open", activeScope.color) { onOpen(activeScope) }
                    Spacer(Modifier.width(6.dp))
                    PillButton("Stop", C.muted) { Hub.watch(Mode.ALL) }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth()
                        .background(C.panel, RoundedCornerShape(12.dp))
                        .border(1.dp, C.line, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(8.dp).background(if (hub.radioOk) C.green else C.amber, CircleShape))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Pick a focused mission", color = C.text, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (hub.radioOk) "HackRF ready — narrow scans sweep 5–10× faster than All mode"
                            else "Phone BLE/Wi-Fi/cell active — plug HackRF in for RF spectrum bands",
                            color = C.muted, fontSize = 11.sp,
                        )
                    }
                }
            }
        }

        // 2-column grid of all 8 missions (everything visible at a glance)
        items(rows, key = { it.joinToString("-") { s -> s.name } }) { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (s in pair) {
                    ScopeTile(
                        hub = hub,
                        scope = s,
                        modifier = Modifier.weight(1f),
                        onClick = { onOpen(s) },
                    )
                }
            }
        }

        item { Spacer(Modifier.height(14.dp)) }
    }
}

@Composable
private fun ScopeTile(
    hub: HubState,
    scope: Scope,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val isRunning = running(hub, scope)
    val (alerts, devices) = scopeHitCounts(hub, scope)
    val totalHits = alerts + devices
    val shape = RoundedCornerShape(14.dp)
    val bg = when {
        isRunning -> scope.color.copy(alpha = 0.16f)
        alerts > 0 -> scope.color.copy(alpha = 0.10f)
        else -> C.panel
    }
    val borderColor = when {
        isRunning -> scope.color
        alerts > 0 -> scope.color.copy(alpha = 0.7f)
        else -> C.line
    }

    Column(
        modifier.defaultMinSize(minHeight = 124.dp)
            .background(bg, shape)
            .border(if (isRunning || alerts > 0) 1.5.dp else 1.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(34.dp).background(scope.color.copy(alpha = 0.18f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(scope.icon, fontSize = 17.sp)
            }
            Spacer(Modifier.weight(1f))
            when {
                isRunning -> Row(
                    Modifier.background(C.green.copy(alpha = 0.18f), RoundedCornerShape(8.dp))
                        .border(1.dp, C.green.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(6.dp).background(C.green, CircleShape))
                    Spacer(Modifier.width(4.dp))
                    Text("ON", color = C.green, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
                alerts > 0 -> Chip("$alerts alert${if (alerts == 1) "" else "s"}", C.red)
                devices > 0 -> Chip(if (scope == Scope.AIRCRAFT) "$devices live" else "$devices near", scope.color)
                scope == Scope.AIRCRAFT && hub.radioOk && hub.adsbInAll && !hub.bleHackrf && (hub.hunt?.mode ?: Mode.ALL) == Mode.ALL ->
                    Chip("IN ALL", C.cyan)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            scope.title,
            color = C.text, fontSize = 14.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(
            scope.subtitle,
            color = C.muted, fontSize = 11.sp, lineHeight = 14.sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
        if (isRunning && totalHits > 0) {
            Text(
                listOfNotNull(
                    if (alerts > 0) "$alerts alert${if (alerts == 1) "" else "s"}" else null,
                    if (devices > 0) "$devices nearby" else null,
                ).joinToString(" · "),
                color = scope.color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun ScopeMissionDetail(hub: HubState, scope: Scope, onBack: () -> Unit, dronesView: Int = 0, onDronesView: (Int) -> Unit = {}) {
    val on = running(hub, scope)
    Column(Modifier.fillMaxSize()) {
        // Clean focused top navigation bar (replaces horizontal pill strip)
        Row(
            Modifier.fillMaxWidth()
                .background(C.panel)
                .border(0.5.dp, C.line)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.defaultMinSize(minHeight = 36.dp)
                    .background(C.raised, RoundedCornerShape(10.dp))
                    .border(1.dp, C.line, RoundedCornerShape(10.dp))
                    .clickable(onClick = onBack)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to scopes", tint = C.text, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Scopes", color = C.text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.width(10.dp))
            Text(scope.icon, fontSize = 18.sp)
            Spacer(Modifier.width(6.dp))
            Column(Modifier.weight(1f)) {
                Text(scope.title, color = C.text, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        !on -> "Standby"
                        !hub.radioOk -> "Phone radios active"
                        else -> "Scanning now"
                    },
                    color = if (on) C.green else C.muted, fontSize = 11.sp,
                )
            }
            if (scope != Scope.CAMERAS) {
                if (on) PillButton("Stop", C.muted) { Hub.watch(Mode.ALL) }
                else PillButton("Scan", scope.color) { Hub.startScope(scope.name, scope.mode, scope.hackrfBle, scope.hackrfAdsb) }
            }
        }

        Box(Modifier.weight(1f)) {
            when (scope) {
                Scope.CAMERAS -> SweepScreen(hub)
                Scope.AIRCRAFT -> AircraftScopePage(hub, scope)
                Scope.DRONES -> Column(Modifier.fillMaxSize()) {
                    val video by com.hunt.app.Video.status.collectAsState()
                    Seg(listOf("Detect", if (video.active) "📺 Live video ●" else "📺 Live video"), dronesView,
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) { onDronesView(it) }
                    Box(Modifier.weight(1f)) { if (dronesView == 1) VideoScreen(hub) else ScopePage(hub, scope) }
                }
                Scope.CELLS -> Column(Modifier.fillMaxSize()) {
                    if (scope.what.isNotEmpty()) {
                        Text(scope.what, color = C.muted, fontSize = 11.5.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                    }
                    Box(Modifier.weight(1f)) { CellScreen(hub) }
                }
                else -> ScopePage(hub, scope)
            }
        }
    }
}

@Composable
private fun ScopePage(hub: HubState, s: Scope) {
    val findings = remember(hub.hunt?.active, s) {
        hub.hunt?.active.orEmpty().filter { it.kind in s.kinds }.sortedWith(compareBy({ it.tier.ordinal }, { -it.strengthDb }))
    }
    val ble = remember(hub.sensors.ble, s, hub.mine) {
        hub.sensors.ble.filter { it.addr !in hub.mine && (it.kind in s.bleKinds || it.rule?.rule?.category in s.ruleCats) }
    }
    val wifi = remember(hub.sensors.wifi, s, hub.mine) {
        hub.sensors.wifi.filter {
            it.bssid !in hub.mine && (it.kind in s.wifiKinds || it.rule?.rule?.category in s.ruleCats ||
                (s == Scope.DRONES && it.rid != null))
        }
    }
    val on = running(hub, s)
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Spacer(Modifier.height(4.dp)) }
        if (s.what.isNotEmpty()) {
            item {
                Card(accent = if (on) s.color else null) {
                    Text(s.what, color = C.muted, fontSize = 11.5.sp, lineHeight = 16.sp)
                }
            }
        }
        if (on && hub.radioOk && s.mode != null) item {
            Card {
                SectionTitle("Strongest signal in this scope")
                val best = findings.maxOfOrNull { it.strengthDb }
                val meterVal = best?.let {
                    if (it > 0.0) (it / 50.0).coerceIn(0.0, 1.0)
                    else ((it + 100.0) / 60.0).coerceIn(0.0, 1.0)
                } ?: 0.0
                Text(
                    best?.let { if (it > 0.0) "%.0f dB above the noise floor".format(it) else "%.0f dBm".format(it) } ?: "Nothing transmitting yet",
                    color = if (best != null) C.text else C.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp),
                )
                Meter(meterVal)
            }
        }
        if (on && hub.radioOk && s.mode != null && hub.hunt?.radioLive == true) {
            item(key = "scope-spectrum") { SpectrumCard(hub) }
        }
        if (findings.isNotEmpty()) {
            item { SectionTitle("Detections (${findings.size})", Modifier.padding(top = 4.dp)) }
            items(findings, key = { "f-" + it.key }) { f -> FindingCard(f, hub) }
        }
        if (ble.isNotEmpty() || wifi.isNotEmpty()) {
            item { SectionTitle("Devices nearby (${ble.size + wifi.size})", Modifier.padding(top = 4.dp)) }
            items(ble, key = { "b-" + it.addr }) { d ->
                DevRow(
                    bleIcon(d.kind, d.group), d.rule?.rule?.label ?: d.label,
                    listOfNotNull(if (d.rule != null) d.label else null, d.rule?.why, d.vendor).joinToString(" · "),
                    d.rssi, if (d.rule?.rule?.threat == "PRIORITY") C.red else s.color, id = d.addr, hackrf = d.viaHackRf,
                )
            }
            items(wifi, key = { "w-" + it.bssid }) { w ->
                DevRow(
                    "📶", w.rule?.rule?.label ?: w.rid?.title ?: w.label ?: w.ssid.ifEmpty { "(hidden network)" },
                    listOfNotNull("“${w.ssid.ifEmpty { "hidden" }}”", w.rule?.why, w.vendor).joinToString(" · "),
                    w.rssi, s.color, id = w.bssid,
                )
            }
        }
        if (findings.isEmpty() && ble.isEmpty() && wifi.isEmpty()) item {
            Text(
                if (on) "Nothing in this scope yet. Keep scanning — results appear here as they're heard."
                else "Tap “Scan” above to focus the HackRF on this mission. Phone-radio matches still appear here meanwhile.",
                color = C.muted, fontSize = 12.5.sp, modifier = Modifier.padding(top = 8.dp),
            )
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

/** Dedicated 1090 MHz ADS-B aircraft radar console inside the Scope tab. */
@Composable
private fun AircraftScopePage(hub: HubState, s: Scope) {
    val dedicated = running(hub, s)
    val inAllActive = hub.radioOk && hub.adsbInAll && !hub.bleHackrf && !hub.adsbHackrf && (hub.hunt?.mode ?: Mode.ALL) == Mode.ALL
    val aircraft = hub.aircraft
    val positioned = remember(aircraft) { aircraft.count { it.hasPosition } }
    val loc = hub.sensors.location
    var filterIdx by rememberSaveable { mutableStateOf(0) } // 0 All, 1 Watch/Orbit, 2 Police/Mil, 3 Heli
    var sortIdx by rememberSaveable { mutableStateOf(0) }   // 0 Strongest, 1 Closest, 2 Lowest Alt

    val rangeStats = remember(aircraft, loc) {
        if (loc == null) null
        else {
            val dists = aircraft.mapNotNull { ac ->
                val lat = ac.lat; val lon = ac.lon
                if (lat != null && lon != null) ac to MapAgg.distanceBearing(loc.lat, loc.lon, lat, lon).first else null
            }
            if (dists.isEmpty()) null else dists.minBy { it.second } to dists.maxBy { it.second }
        }
    }

    val filteredAircraft = remember(aircraft, filterIdx, sortIdx, loc) {
        val sub = aircraft.filter { ac ->
            when (filterIdx) {
                1 -> ac.circling || ac.emergency != EmergencyStatus.NONE || ac.role.watchWorthy
                2 -> ac.role == AircraftRole.POLICE || ac.role == AircraftRole.MILITARY || ac.role == AircraftRole.EMERGENCY
                3 -> ac.role == AircraftRole.ROTORCRAFT || ac.category == com.hunt.core.adsb.EmitterCategory.ROTORCRAFT
                else -> true
            }
        }
        when (sortIdx) {
            1 -> sub.sortedBy { ac ->
                if (loc != null && ac.lat != null && ac.lon != null) MapAgg.distanceBearing(loc.lat, loc.lon, ac.lat!!, ac.lon!!).first
                else Double.MAX_VALUE
            }
            2 -> sub.sortedBy { it.altitudeFt ?: Int.MAX_VALUE }
            else -> sub.sortedByDescending { it.levelDbfs }
        }
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Spacer(Modifier.height(4.dp)) }
        item {
            Card(accent = if (dedicated || inAllActive) s.color else null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("1090 MHz ADS-B Receiver", Modifier.weight(1f))
                    Chip(
                        when {
                            dedicated -> "CONTINUOUS 1090 MHz"
                            inAllActive -> "ACTIVE IN ALL MODE"
                            hub.radioOk -> "STANDBY"
                            else -> "NO HACKRF"
                        },
                        when {
                            dedicated -> C.green
                            inAllActive -> C.cyan
                            else -> C.muted
                        },
                    )
                }
                Text(
                    "${aircraft.size} aircraft live ($positioned on map) · ${hub.adsbMessages} CRC-verified frames",
                    color = C.text, fontSize = 12.5.sp, fontFamily = Mono, modifier = Modifier.padding(top = 6.dp),
                )
                rangeStats?.let { (closest, farthest) ->
                    val closeKm = closest.second / 1000.0
                    val farKm = farthest.second / 1000.0
                    val farNm = farKm / 1.852
                    Text(
                        "Closest: ${closest.first.displayName} (${"%.1f".format(closeKm)} km) · Max RX range: ${"%.1f".format(farKm)} km (${"%.0f".format(farNm)} nm)",
                        color = C.cyan, fontSize = 11.5.sp, fontFamily = Mono, modifier = Modifier.padding(top = 3.dp),
                    )
                }
                Text(
                    when {
                        !hub.radioOk -> "Plug in your HackRF One via USB-OTG to decode live 1090 MHz ADS-B aircraft directly off the air (works completely offline)."
                        dedicated -> "100% continuous 1090 MHz decoding at 2 Msps. Tap Stop above to return to All capture."
                        inAllActive -> "Automatically receiving 1090 MHz for 2.5 s every 12 s while sweeping all other bands. Tap Scan above for 100% continuous ADS-B."
                        else -> "Tap Scan above for continuous 1090 MHz ADS-B, or switch back to All mode."
                    },
                    color = C.muted, fontSize = 11.5.sp, lineHeight = 15.5.sp, modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        if (aircraft.isNotEmpty()) {
            item(key = "ac-filters") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Seg(listOf("All (${aircraft.size})", "Watch", "Pol / Mil", "Rotor"), filterIdx) { filterIdx = it }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SectionTitle("Aircraft (${filteredAircraft.size})", Modifier.weight(1f))
                        val sorts = listOf("Strongest", "Closest", "Lowest Alt")
                        sorts.forEachIndexed { idx, lbl ->
                            Text(
                                lbl,
                                color = if (sortIdx == idx) C.cyan else C.muted,
                                fontSize = 11.5.sp,
                                fontWeight = if (sortIdx == idx) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.clickable { sortIdx = idx }.padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
            items(filteredAircraft, key = { "ac-${it.icao}" }) { ac ->
                AircraftRadarRow(ac = ac, userLat = loc?.lat, userLon = loc?.lon) {
                    Hub.showAircraftOnMap(ac.icao)
                }
            }
        } else {
            item {
                Text(
                    if (hub.radioOk) "Listening on 1090 MHz… aircraft transponders broadcast every ~0.5 s and will appear here and on the Map as soon as a frame passes CRC."
                    else "No live aircraft yet — connect HackRF One to receive 1090 MHz ADS-B.",
                    color = C.muted, fontSize = 12.5.sp, modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun AircraftRadarRow(
    ac: Aircraft,
    userLat: Double?,
    userLon: Double?,
    onMap: () -> Unit,
) {
    val col = aircraftColor(ac)
    val icon = aircraftIcon(ac)
    val acLat = ac.lat
    val acLon = ac.lon
    val distText = if (userLat != null && userLon != null && acLat != null && acLon != null) {
        val (d, b) = MapAgg.distanceBearing(userLat, userLon, acLat, acLon)
        MapAgg.formatDistanceBearing(d, b)
    } else null
    val badge = when {
        ac.emergency != EmergencyStatus.NONE -> ac.emergency.squawkHint.ifEmpty { "EMERG" }
        ac.circling -> "ORBIT"
        ac.role == AircraftRole.POLICE -> "POLICE"
        ac.role == AircraftRole.MILITARY -> "MIL"
        ac.role == AircraftRole.EMERGENCY -> "RESCUE"
        else -> null
    }
    Row(
        Modifier.fillMaxWidth()
            .background(C.panel, RoundedCornerShape(12.dp))
            .border(1.dp, if (badge != null) col.copy(alpha = 0.65f) else C.line, RoundedCornerShape(12.dp))
            .clickable(enabled = ac.hasPosition, onClick = onMap)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(34.dp).background(col.copy(alpha = 0.16f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(icon, fontSize = 17.sp)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    ac.displayName,
                    color = C.text, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (ac.callsign.isNotEmpty()) {
                    Spacer(Modifier.width(6.dp))
                    Text(ac.icao, color = C.muted, fontSize = 11.sp, fontFamily = Mono)
                }
                if (badge != null) {
                    Spacer(Modifier.width(6.dp))
                    Chip(badge, col)
                }
            }
            val line1 = listOfNotNull(
                ac.telemetryLine().ifEmpty { null },
                distText,
            ).joinToString(" · ")
            if (line1.isNotEmpty()) {
                Text(line1, color = C.cyan, fontSize = 11.5.sp, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val line2 = listOfNotNull(
                ac.role.label,
                ac.country.ifEmpty { null },
                "${"%.0f".format(ac.levelDbfs)} dBFS · ${ac.messages} msg",
            ).joinToString(" · ")
            Text(line2, color = C.muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (ac.hasPosition) {
            Spacer(Modifier.width(8.dp))
            PillButton("Map", col, onMap)
        }
    }
}
