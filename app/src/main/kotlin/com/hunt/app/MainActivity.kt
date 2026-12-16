package com.hunt.app

import android.Manifest
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wifi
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.ui.AlertsScreen
import com.hunt.app.ui.C
import com.hunt.app.ui.DevicesScreen
import com.hunt.app.ui.FlashOverlay
import com.hunt.app.ui.HuntTheme
import com.hunt.app.ui.MapScreen
import com.hunt.app.ui.Mono
import com.hunt.app.ui.ScopeScreen
import com.hunt.core.detect.Tier
import com.hunt.core.engine.Mode
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startService() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        val want = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 31) {
            want += Manifest.permission.BLUETOOTH_SCAN
            want += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= 33) { want += Manifest.permission.NEARBY_WIFI_DEVICES; want += Manifest.permission.POST_NOTIFICATIONS }
        perms.launch(want.toTypedArray())
        handleUsbIntent(intent)
        setContent { HuntTheme { App() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val dev: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
        if (BuildConfig.HAS_FLIPPER && dev != null && FlipperCdc.isFlipper(dev)) {
            goFlipperUsb.value++
            FlipperLink.connect(this)
        } else {
            Hub.service?.connectAsync()
        }
    }

    override fun onResume() {
        super.onResume()
        Hub.service?.connectAsync()
    }

    private fun startService() {
        val i = Intent(this, HuntService::class.java).setAction(HuntService.ACTION_CONNECT)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    companion object {
        internal val goFlipperUsb = MutableStateFlow(0)
    }
}

private enum class Screen { ALERTS, DEVICES, MAP, SCOPE, ESP, FLIPPER, SETTINGS }
private data class Tab(val screen: Screen, val label: String, val icon: ImageVector)
// One job each: Alerts (is anything wrong) · Devices (what's around + find it: List/Radar/Sectors/Track) ·
// Map (where it was) · Scope (room sweep, cell network, scoped scans) · ESP & Flipper (full edition).
// Settings is the gear in the top bar. BuildConfig.HAS_ESP / HAS_FLIPPER drop hardware lab tabs in "lite".
private val tabs: List<Tab> = buildList {
    add(Tab(Screen.ALERTS, "Alerts", Icons.Filled.Radar))
    add(Tab(Screen.DEVICES, "Devices", Icons.Filled.Devices))
    add(Tab(Screen.MAP, "Map", Icons.Filled.Map))
    add(Tab(Screen.SCOPE, "Scope", Icons.Filled.CenterFocusStrong))
    if (BuildConfig.HAS_ESP) add(Tab(Screen.ESP, "ESP", Icons.Filled.Wifi))
    if (BuildConfig.HAS_FLIPPER) add(Tab(Screen.FLIPPER, "Flipper", Icons.Filled.Memory))
}

@Composable
private fun App() {
    val hub by Hub.state.collectAsState()
    val flash by Hub.flash.collectAsState()
    val flipperState by FlipperLink.state.collectAsState()
    val flipperTransport by FlipperLink.transport.collectAsState()
    val flipperInfo by FlipperLink.info.collectAsState()
    val espStatus by Esp.status.collectAsState()

    var sel by rememberSaveable { mutableStateOf(Screen.ALERTS) }
    var beforeSettings by rememberSaveable { mutableStateOf(Screen.ALERTS) }
    val goTrack by Hub.goTrack.collectAsState()
    val goAlerts by Hub.goAlerts.collectAsState()
    val goMapAircraft by Hub.goMapAircraft.collectAsState()
    val goMapTarget by Hub.goMapTarget.collectAsState()
    val goFlipper by MainActivity.goFlipperUsb.collectAsState()

    LaunchedEffect(goTrack) { if (goTrack > 0) sel = Screen.DEVICES }
    LaunchedEffect(goAlerts) { if (goAlerts > 0) sel = Screen.ALERTS }
    LaunchedEffect(goMapAircraft) { if (goMapAircraft != null) sel = Screen.MAP }
    LaunchedEffect(goMapTarget) { if (goMapTarget != null) sel = Screen.MAP }
    val goVideo by com.hunt.app.Video.goVideo.collectAsState()
    val videoStatus by com.hunt.app.Video.status.collectAsState()
    LaunchedEffect(goVideo) { if (goVideo > 0) sel = Screen.SCOPE }
    LaunchedEffect(goFlipper) { if (goFlipper > 0 && BuildConfig.HAS_FLIPPER) sel = Screen.FLIPPER }

    val alertCount = remember(hub.hunt?.active, hub.sensors.ble, hub.mine) {
        val activeNonQuiet = hub.hunt?.active.orEmpty().filter { it.kind != "rx_artefact" && it.tier != Tier.QUIET }
        val extraTrackers = hub.sensors.ble.count { d ->
            d.kind == "tracker" && d.addr !in hub.mine && activeNonQuiet.none { it.deviceId == d.addr }
        }
        activeNonQuiet.size + extraTrackers
    }
    val hasLoudAlert = remember(hub.hunt?.active) {
        hub.hunt?.active.orEmpty().any { it.kind != "rx_artefact" && it.tier == Tier.LOUD }
    }
    val scopeActive = hub.scope != null || hub.bleHackrf || hub.adsbHackrf ||
        (hub.hunt?.mode ?: Mode.ALL) in setOf(Mode.ROOM, Mode.GOV, Mode.WORKS, Mode.DEW)
    val trackLocked = hub.hunt?.lock != null
    val flipperOnline = flipperState == FlipperLink.State.CONNECTED || flipperState == FlipperLink.State.SCREEN

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(C.bg).statusBarsPadding().navigationBarsPadding()) {
            // The gear toggles Settings and returns to the tab you came from.
            TopBar(
                hub = hub,
                flipperState = flipperState,
                flipperTransport = flipperTransport,
                flipperInfo = flipperInfo,
                settingsOpen = sel == Screen.SETTINGS,
                onSettings = {
                    if (sel == Screen.SETTINGS) sel = beforeSettings else { beforeSettings = sel; sel = Screen.SETTINGS }
                },
            )
            Box(Modifier.weight(1f)) {
                when (sel) {
                    Screen.ALERTS -> AlertsScreen(hub, onTools = { sel = Screen.SCOPE }, onDevices = { sel = Screen.DEVICES })
                    Screen.DEVICES -> DevicesScreen(hub)
                    Screen.MAP -> MapScreen(hub)
                    Screen.SCOPE -> ScopeScreen(hub)
                    Screen.ESP -> com.hunt.app.ui.EspScreen()
                    Screen.FLIPPER -> com.hunt.app.ui.FlipperScreen()
                    Screen.SETTINGS -> com.hunt.app.ui.SettingsScreen(hub)
                }
            }
            Row(Modifier.fillMaxWidth().background(Color0).padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                tabs.forEach { t ->
                    val on = t.screen == sel
                    val dotColor: Color? = when (t.screen) {
                        Screen.DEVICES -> if (trackLocked) C.cyan else null
                        Screen.MAP -> if (hub.aircraft.isNotEmpty()) Color(0xFF38BDF8) else null
                        Screen.SCOPE -> if (videoStatus.active) (if (videoStatus.locked) C.green else C.amber) else if (scopeActive) C.green else null
                        Screen.ESP -> if (espStatus.armed) C.red else if (hub.espConnected) C.green else null
                        Screen.FLIPPER -> if (flipperState == FlipperLink.State.SCREEN) C.cyan else if (flipperOnline) C.green else null
                        else -> null
                    }
                    Column(
                        Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clickable { sel = t.screen }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(t.icon, t.label, tint = if (on) C.cyan else C.muted, modifier = Modifier.size(22.dp))
                            if (t.screen == Screen.ALERTS && alertCount > 0) {
                                val badgeCol = if (hasLoudAlert) C.red else C.amber
                                Text(
                                    if (alertCount > 99) "99+" else "$alertCount",
                                    color = C.bg,
                                    fontSize = 8.5.sp,
                                    fontFamily = Mono,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 8.dp, y = (-4).dp)
                                        .background(badgeCol, RoundedCornerShape(7.dp))
                                        .padding(horizontal = 4.dp, vertical = 0.5.dp),
                                )
                            } else if (dotColor != null) {
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 4.dp, y = (-2).dp)
                                        .size(7.dp)
                                        .background(dotColor, CircleShape)
                                        .border(1.dp, Color0, CircleShape),
                                )
                            }
                        }
                        Text(
                            t.label,
                            color = if (on) C.cyan else C.muted,
                            fontSize = 11.sp,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
        flash?.let { FlashOverlay(it, onTrack = { sel = Screen.DEVICES }) }
    }
}

private val Color0 = Color(0xFF0B1219)

@Composable
private fun TopBar(
    hub: HubState,
    flipperState: FlipperLink.State,
    flipperTransport: FlipperLink.Transport,
    flipperInfo: Map<String, String>,
    settingsOpen: Boolean,
    onSettings: () -> Unit,
) {
    val flipperOnline = flipperState == FlipperLink.State.CONNECTED || flipperState == FlipperLink.State.SCREEN
    val anyHardwareOnline = hub.usbOk || flipperOnline
    val flipperTag = if (flipperOnline) {
        val fName = flipperInfo["ble_name"] ?: flipperInfo["hardware_name"] ?: "Flipper"
        val modeTag = if (flipperState == FlipperLink.State.SCREEN) "Mirror" else flipperTransport.name
        "$fName ($modeTag)"
    } else null
    val statusText = when {
        hub.usbOk && flipperTag != null -> "${hub.radio} · $flipperTag"
        !hub.usbOk && flipperTag != null -> "Flipper $flipperTag · Phone BLE/Wi-Fi/Cell active"
        else -> hub.radio
    }

    Column(Modifier.fillMaxWidth().background(Color0).padding(horizontal = 14.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("HUNT", color = C.green, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 16.sp, letterSpacing = 4.sp)
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier
                    .size(8.dp)
                    .background(
                        when {
                            anyHardwareOnline -> C.green
                            flipperState == FlipperLink.State.CONNECTING -> C.amber
                            else -> C.red
                        },
                        CircleShape,
                    )
                    .semantics { contentDescription = if (anyHardwareOnline) "Hardware radio connected" else "No external radio connected" },
            )
            Spacer(Modifier.width(6.dp))
            // Two lines max so long connection messages are readable instead of cut off.
            Text(statusText, color = C.muted, fontSize = 12.sp, maxLines = 2, lineHeight = 14.sp, modifier = Modifier.weight(1f))
            hub.hunt?.learning?.values?.maxOrNull()?.let {
                Text("learning ${(it * 100).toInt()}%", color = C.blue, fontSize = 11.sp, maxLines = 1, modifier = Modifier.padding(start = 4.dp))
            }
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .size(48.dp)
                    .clickable(onClick = onSettings),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Settings,
                    "Settings",
                    tint = if (settingsOpen) C.cyan else C.muted,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
    }
}
