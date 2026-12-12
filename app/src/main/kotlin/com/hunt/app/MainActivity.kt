package com.hunt.app

import android.Manifest
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Settings
import com.hunt.app.ui.FlashOverlay
import com.hunt.app.ui.MapScreen
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Memory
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.ui.C
import com.hunt.app.ui.AlertsScreen
import com.hunt.app.ui.DevicesScreen
import com.hunt.app.ui.ScopeScreen
import com.hunt.app.ui.HuntTheme
import com.hunt.app.ui.Mono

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
        setContent { HuntTheme { App() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) Hub.service?.connectAsync()
    }

    override fun onResume() {
        super.onResume()
        Hub.service?.connectAsync()
    }

    private fun startService() {
        val i = Intent(this, HuntService::class.java).setAction(HuntService.ACTION_CONNECT)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }
}

private enum class Screen { ALERTS, DEVICES, MAP, SCOPE, ESP, FLIPPER, SETTINGS }
private data class Tab(val screen: Screen, val label: String, val icon: ImageVector)
// One job each: Alerts (is anything wrong) · Devices (what's around + find it: List/Radar/Track) ·
// Map (where it was) · Scope (room sweep, cell network, scoped scans) · ESP (lab; "full" edition only).
// Settings is the gear in the top bar. BuildConfig.HAS_ESP drops the ESP tab in the "lite" edition.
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
    var sel by rememberSaveable { mutableStateOf(Screen.ALERTS) }
    var beforeSettings by rememberSaveable { mutableStateOf(Screen.ALERTS) }
    val goTrack by Hub.goTrack.collectAsState()
    val goMapAircraft by Hub.goMapAircraft.collectAsState()
    // Tracking anything jumps to the Devices tab; its own List/Radar/Track segment then opens Track.
    LaunchedEffect(goTrack) { if (goTrack > 0) sel = Screen.DEVICES }
    LaunchedEffect(goMapAircraft) { if (goMapAircraft != null) sel = Screen.MAP }
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().background(C.bg).statusBarsPadding().navigationBarsPadding()) {
        // The gear toggles Settings and returns to the tab you came from.
        TopBar(hub, settingsOpen = sel == Screen.SETTINGS, onSettings = {
            if (sel == Screen.SETTINGS) sel = beforeSettings else { beforeSettings = sel; sel = Screen.SETTINGS }
        })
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
                Column(
                    Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clickable { sel = t.screen }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(t.icon, t.label, tint = if (on) C.cyan else C.muted, modifier = Modifier.size(22.dp))
                    Text(t.label, color = if (on) C.cyan else C.muted, fontSize = 11.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
                }
            }
        }
    }
    flash?.let { FlashOverlay(it, onTrack = { sel = Screen.DEVICES }) }
    }
}

private val Color0 = androidx.compose.ui.graphics.Color(0xFF0B1219)

@Composable
private fun TopBar(hub: HubState, settingsOpen: Boolean, onSettings: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(Color0).padding(horizontal = 14.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("HUNT", color = C.green, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 16.sp, letterSpacing = 4.sp)
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier
                    .size(8.dp)
                    .background(if (hub.usbOk) C.green else C.red, CircleShape)
                    .semantics { contentDescription = if (hub.usbOk) "USB radio connected" else "USB radio disconnected" }
            )
            Spacer(Modifier.width(6.dp))
            // Two lines max so long connection messages are readable instead of cut off.
            Text(hub.radio, color = C.muted, fontSize = 12.sp, maxLines = 2, lineHeight = 14.sp, modifier = Modifier.weight(1f))
            hub.hunt?.learning?.values?.maxOrNull()?.let { Text("learning ${(it * 100).toInt()}%", color = C.blue, fontSize = 11.sp, maxLines = 1, modifier = Modifier.padding(start = 4.dp)) }
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .size(48.dp)
                    .clickable(onClick = onSettings),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Filled.Settings, "Settings", tint = if (settingsOpen) C.cyan else C.muted,
                    modifier = Modifier.size(26.dp))
            }
        }
    }
}
