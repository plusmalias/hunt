package com.hunt.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hunt.app.FlipperBle
import com.hunt.app.FlipperLink
import com.hunt.app.Hub
import com.hunt.app.Sessions
import com.hunt.core.flipper.FlipperCli
import com.hunt.core.flipper.FlipperRpc
import com.hunt.core.flipper.FlipperScreenDecode
import com.hunt.core.flipper.FlipperSignal
import com.hunt.core.flipper.FlipperSignalParser
import com.hunt.core.flipper.SubGhzSettings

/** Commands that change the Flipper's state/SD — gated behind a confirm (read-only is the default posture). */
private val DESTRUCTIVE = listOf("remove", "rename", "mkdir", "write", "format", "factory", "reboot", "setdt")
private fun isDestructive(cmd: String) =
    DESTRUCTIVE.any { cmd.trim().lowercase().startsWith(it) || cmd.lowercase().contains(" $it ") }

private val FLIPPER_TABS = listOf("REMOTE", "FILES", "RADIO", "CLI")

private enum class LcdPalette(
    val label: String,
    val bgArgb: Int,
    val fgArgb: Int,
    val bgColor: Color,
    val fgColor: Color,
    val gridColor: Color,
) {
    ORANGE(
        label = "ORANGE",
        bgArgb = 0xFFFF8C29.toInt(),
        fgArgb = 0xFF0A0A0A.toInt(),
        bgColor = Color(0xFFFF8C29),
        fgColor = Color(0xFF0A0A0A),
        gridColor = Color(0x22000000),
    ),
    PHOSPHOR(
        label = "PHOSPHOR",
        bgArgb = 0xFF071714.toInt(),
        fgArgb = 0xFF55E0C3.toInt(),
        bgColor = Color(0xFF071714),
        fgColor = Color(0xFF55E0C3),
        gridColor = Color(0x1E55E0C3),
    ),
    AMBER(
        label = "NIGHT",
        bgArgb = 0xFF140D04.toInt(),
        fgArgb = 0xFFFFB74D.toInt(),
        bgColor = Color(0xFF140D04),
        fgColor = Color(0xFFFFB74D),
        gridColor = Color(0x1FFFB74D),
    ),
    MONO(
        label = "CRISP",
        bgArgb = 0xFF0A0F14.toInt(),
        fgArgb = 0xFFE7EEF2.toInt(),
        bgColor = Color(0xFF0A0F14),
        fgColor = Color(0xFFE7EEF2),
        gridColor = Color(0x1AE7EEF2),
    ),
}

@Composable
fun FlipperScreen() {
    val ctx = LocalContext.current
    val state by FlipperLink.state.collectAsState()
    val transport by FlipperLink.transport.collectAsState()
    val info by FlipperLink.info.collectAsState()
    val console by FlipperLink.console.collectAsState()
    val busy by FlipperLink.busy.collectAsState()
    val screenGrid by FlipperLink.screenGrid.collectAsState()
    val screenFrames by FlipperLink.screenFrames.collectAsState()
    val screenFps by FlipperLink.screenFps.collectAsState()
    val subghz by FlipperLink.subghz.collectAsState()
    val dirPath by FlipperLink.dirPath.collectAsState()
    val dirEntries by FlipperLink.dirEntries.collectAsState()
    val dirLoading by FlipperLink.dirLoading.collectAsState()
    val filePreview by FlipperLink.filePreview.collectAsState()
    val bleCandidates by FlipperLink.bleCandidates.collectAsState()
    val scanningBle by FlipperLink.scanningBle.collectAsState()
    val installedApps by FlipperLink.installedApps.collectAsState()
    val hubState by Hub.state.collectAsState()

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var logOpen by rememberSaveable { mutableStateOf(false) }
    var paletteIdx by rememberSaveable { mutableIntStateOf(0) }
    var pixelGrid by rememberSaveable { mutableStateOf(true) }
    var confirmCmd by remember { mutableStateOf<String?>(null) }
    val cmdHistory = remember { mutableStateListOf("device_info", "power info", "storage list /ext", "loader list") }

    val palette = LcdPalette.entries[paletteIdx % LcdPalette.entries.size]
    val connected = state == FlipperLink.State.CONNECTED
    val mirroring = state == FlipperLink.State.SCREEN
    val isBle = transport == FlipperLink.Transport.BLE
    val isUsb = transport == FlipperLink.Transport.USB
    val linkOnline = connected || mirroring

    LaunchedEffect(Unit) { FlipperLink.refreshKnownBle(ctx) }

    Column(Modifier.fillMaxSize().background(C.bg)) {
        FlipperTopHeader(
            state = state,
            transport = transport,
            info = info,
            scanningBle = scanningBle,
            onPrimaryAction = {
                if (state == FlipperLink.State.DISCONNECTED) FlipperLink.mirrorViaBle(ctx)
                else FlipperLink.disconnect()
            },
        )
        FlipperLogTicker(
            console = console,
            busy = busy,
            open = logOpen,
            onToggle = { logOpen = !logOpen },
            ctx = ctx,
        )
        Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            Seg(FLIPPER_TABS, tab) { tab = it }
        }
        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> RemoteDeckTab(
                    ctx = ctx,
                    state = state,
                    transport = transport,
                    grid = screenGrid,
                    frames = screenFrames,
                    fps = screenFps,
                    palette = palette,
                    pixelGrid = pixelGrid,
                    bleCandidates = bleCandidates,
                    scanningBle = scanningBle,
                    onCyclePalette = { paletteIdx = (paletteIdx + 1) % LcdPalette.entries.size },
                    onToggleGrid = { pixelGrid = !pixelGrid },
                )
                1 -> FilesBrowserTab(
                    ctx = ctx,
                    linkOnline = linkOnline,
                    isBle = isBle,
                    mirroring = mirroring,
                    dirPath = dirPath,
                    entries = dirEntries,
                    loading = dirLoading,
                    busy = busy,
                )
                2 -> RadioSettingsTab(
                    ctx = ctx,
                    linkOnline = linkOnline,
                    isBle = isBle,
                    mirroring = mirroring,
                    subghz = subghz,
                    busy = busy,
                    hackrfConnected = hubState.radioOk,
                    bookmarks = hubState.bookmarks,
                )
                else -> DeviceCliTab(
                    ctx = ctx,
                    state = state,
                    transport = transport,
                    info = info,
                    console = console,
                    busy = busy,
                    bleCandidates = bleCandidates,
                    scanningBle = scanningBle,
                    installedApps = installedApps,
                    history = cmdHistory,
                    onSubmitCommand = { raw ->
                        val cmd = raw.trim()
                        if (cmd.isNotEmpty() && isUsb && connected) {
                            if (!cmdHistory.contains(cmd)) cmdHistory.add(0, cmd)
                            if (isDestructive(cmd)) confirmCmd = cmd else FlipperLink.send(cmd)
                        }
                    },
                )
            }
        }
    }

    filePreview?.let { pv ->
        FilePreviewDialog(ctx = ctx, preview = pv, hackrfConnected = hubState.radioOk, onDismiss = { FlipperLink.closeFilePreview() })
    }

    confirmCmd?.let { cmd ->
        AlertDialog(
            onDismissRequest = { confirmCmd = null },
            confirmButton = {
                TextButton(onClick = { FlipperLink.send(cmd); confirmCmd = null }) {
                    Text("Run anyway", color = C.red, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmCmd = null }) { Text("Cancel", color = C.cyan) }
            },
            title = { Text("Modify Flipper storage/state?", color = C.text) },
            text = {
                Text(
                    "“$cmd” can modify the Flipper or its SD card. Hunt keeps the Flipper strictly read-only by default. Execute anyway?",
                    color = C.muted,
                )
            },
            containerColor = C.panel,
        )
    }
}

// ============================================================================
// Pinned Header + Collapsible Live Log Ticker
// ============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlipperTopHeader(
    state: FlipperLink.State,
    transport: FlipperLink.Transport,
    info: Map<String, String>,
    scanningBle: Boolean,
    onPrimaryAction: () -> Unit,
) {
    val online = state == FlipperLink.State.CONNECTED || state == FlipperLink.State.SCREEN
    val connecting = state == FlipperLink.State.CONNECTING || scanningBle
    val dotColor = when {
        state == FlipperLink.State.SCREEN -> C.cyan
        online -> C.green
        connecting -> C.amber
        else -> C.red
    }
    val unitName = info["ble_name"]
        ?: info["hardware_name"]?.let { "Flipper · $it" }
        ?: "Flipper Zero"
    val fw = info["firmware_version"] ?: info["software_revision"]
    val batteryRaw = info["battery"] ?: info["charge_level"]
    val batteryPct = batteryRaw?.filter { it.isDigit() }?.toIntOrNull()
    val batteryColor = when {
        batteryPct == null -> C.green
        batteryPct <= 20 -> C.red
        batteryPct <= 45 -> C.amber
        else -> C.green
    }
    val statusLine = when (state) {
        FlipperLink.State.SCREEN -> "LIVE MIRROR · ${transport.name}"
        FlipperLink.State.CONNECTED -> "ONLINE · ${transport.name}"
        FlipperLink.State.CONNECTING -> "CONNECTING · ${transport.name}…"
        FlipperLink.State.DISCONNECTED -> if (scanningBle) "SCANNING BLE…" else "OFFLINE · BLE RPC / USB CLI"
    }

    Row(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFF0B1219))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(10.dp)
                .background(dotColor, CircleShape)
                .semantics { contentDescription = statusLine }
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    unitName,
                    color = C.text,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (transport == FlipperLink.Transport.BLE) Chip("BLE", C.cyan)
                else if (transport == FlipperLink.Transport.USB) Chip("USB", C.amber)
                if (!fw.isNullOrBlank()) Chip(fw.take(14), C.violet)
                if (!batteryRaw.isNullOrBlank()) {
                    val bText = if (batteryRaw.endsWith("%")) batteryRaw else "$batteryRaw%"
                    Chip("🔋 $bText", batteryColor)
                }
            }
            Text(
                statusLine,
                color = if (online) C.cyan else if (connecting) C.amber else C.muted,
                fontSize = 10.5.sp,
                fontFamily = Mono,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(8.dp))
        ActionPill(
            text = if (state == FlipperLink.State.DISCONNECTED) "Mirror BLE" else "Disconnect",
            icon = if (state == FlipperLink.State.DISCONNECTED) Icons.Filled.Bluetooth else Icons.Filled.Close,
            color = if (state == FlipperLink.State.DISCONNECTED) C.cyan else C.red,
            onClick = onPrimaryAction,
        )
    }
}

@Composable
private fun FlipperLogTicker(
    console: List<String>,
    busy: Boolean,
    open: Boolean,
    onToggle: () -> Unit,
    ctx: Context,
) {
    val listState = rememberLazyListState()
    val recent = remember(console) { console.takeLast(200) }
    LaunchedEffect(recent.size, open) {
        if (open && recent.isNotEmpty()) listState.scrollToItem(recent.size - 1)
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(C.panel, RoundedCornerShape(8.dp))
                .border(1.dp, C.line, RoundedCornerShape(8.dp))
                .clickable(onClick = onToggle)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (open) "▾" else "▸", color = C.cyan, fontSize = 11.sp)
            Spacer(Modifier.width(8.dp))
            val latest = when {
                busy -> "Working… ${console.lastOrNull().orEmpty()}"
                console.isNotEmpty() -> console.last()
                else -> "Ready — tap Mirror BLE for wireless screen control (no cable needed)"
            }
            Text(
                latest,
                color = if (console.isEmpty()) C.muted else C.text,
                fontSize = 11.sp,
                fontFamily = Mono,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text("${console.size}", color = C.muted, fontSize = 10.sp, fontFamily = Mono)
        }
        if (open) {
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(145.dp)
                    .background(Color(0xFF060A0E), RoundedCornerShape(8.dp))
                    .border(1.dp, C.line, RoundedCornerShape(8.dp))
                    .padding(8.dp),
            ) {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(end = 56.dp)) {
                    items(recent) { line ->
                        val col = when {
                            line.startsWith("> ") -> C.cyan
                            line.contains("error", ignoreCase = true) || line.contains("failed", ignoreCase = true) -> C.red
                            line.contains("pairing", ignoreCase = true) || line.contains("confirm", ignoreCase = true) -> C.amber
                            line.contains("Connected", ignoreCase = true) -> C.green
                            else -> C.muted
                        }
                        Text(line, color = col, fontSize = 10.5.sp, fontFamily = Mono)
                    }
                }
                Row(Modifier.align(Alignment.TopEnd), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    SmallIconBtn(Icons.Filled.ContentCopy, "Copy log", C.blue) {
                        copyToClipboard(ctx, "Flipper log", recent.joinToString("\n"))
                    }
                    SmallIconBtn(Icons.Filled.Close, "Clear log", C.muted) {
                        FlipperLink.clearConsole()
                    }
                }
            }
        }
    }
}

// ============================================================================
// Tab 0: REMOTE — Hardware LCD Bezel + Tactile Circular D-Pad + Wireless BLE Picker
// ============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteDeckTab(
    ctx: Context,
    state: FlipperLink.State,
    transport: FlipperLink.Transport,
    grid: BooleanArray?,
    frames: Long,
    fps: Float,
    palette: LcdPalette,
    pixelGrid: Boolean,
    bleCandidates: List<FlipperBle.Candidate>,
    scanningBle: Boolean,
    onCyclePalette: () -> Unit,
    onToggleGrid: () -> Unit,
) {
    val mirroring = state == FlipperLink.State.SCREEN
    val connected = state == FlipperLink.State.CONNECTED
    val connecting = state == FlipperLink.State.CONNECTING
    val isBle = transport == FlipperLink.Transport.BLE
    val isUsb = transport == FlipperLink.Transport.USB

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Hardware-styled Flipper 128x64 LCD Chassis
        item {
            FlipperHardwareBezel(
                ctx = ctx,
                grid = grid,
                frames = frames,
                fps = fps,
                mirroring = mirroring,
                connecting = connecting,
                connected = connected,
                transport = transport,
                palette = palette,
                pixelGrid = pixelGrid,
                onCyclePalette = onCyclePalette,
                onToggleGrid = onToggleGrid,
                onLaunchBleMirror = { FlipperLink.mirrorViaBle(ctx) },
                onStartCurrentMirror = { FlipperLink.startScreenMirror() },
            )
        }

        // 2. Sculpted Tactile Circular D-Pad + Offset Back Deck
        item {
            Card(accent = if (mirroring) C.cyan else null) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionTitle("Tactile D-Pad Controller")
                    Text(
                        if (mirroring) "TAP = SHORT · HOLD = LONG" else "START MIRROR TO ENABLE",
                        color = if (mirroring) C.cyan else C.muted,
                        fontSize = 10.sp,
                        fontFamily = Mono,
                    )
                }

                Spacer(Modifier.height(12.dp))
                TacticalFlipperPad(enabled = mirroring)
                Spacer(Modifier.height(12.dp))

                // Quick hold & stream controls (Hold Back is how Flipper exits running apps!)
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (mirroring) {
                        ActionPill("Hold Back (Exit App)", null, C.amber) {
                            FlipperLink.sendKey(FlipperRpc.KEY_BACK, FlipperRpc.TYPE_LONG)
                        }
                        ActionPill("Hold OK", null, C.blue) {
                            FlipperLink.sendKey(FlipperRpc.KEY_OK, FlipperRpc.TYPE_LONG)
                        }
                        ActionPill("Stop Mirror", Icons.Filled.Stop, C.red) {
                            FlipperLink.stopScreenMirror()
                        }
                    } else if (connected && isBle) {
                        ActionPill("Start BLE Mirror", Icons.Filled.PlayArrow, C.cyan) {
                            FlipperLink.startScreenMirror()
                        }
                    } else if (connected && isUsb) {
                        ActionPill("Switch to BLE Mirror", Icons.Filled.Bluetooth, C.cyan) {
                            FlipperLink.mirrorViaBle(ctx)
                        }
                        ActionPill("Mirror over USB", Icons.Filled.Usb, C.amber) {
                            FlipperLink.startScreenMirror()
                        }
                    } else {
                        ActionPill("Mirror via BLE", Icons.Filled.Bluetooth, C.cyan) {
                            FlipperLink.mirrorViaBle(ctx)
                        }
                        ActionPill(if (scanningBle) "Scanning…" else "Scan BLE", Icons.AutoMirrored.Filled.BluetoothSearching, C.blue) {
                            FlipperLink.scanBle(ctx)
                        }
                        ActionPill("Connect USB", Icons.Filled.Usb, C.amber) {
                            FlipperLink.connect(ctx)
                        }
                    }
                }
            }
        }

        // 3. Nearby / Paired Flipper BLE quick-pick cards when disconnected
        if (state == FlipperLink.State.DISCONNECTED && bleCandidates.isNotEmpty()) {
            item {
                Card {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        SectionTitle("Paired & Nearby Flippers")
                        Text("${bleCandidates.size} found", color = C.cyan, fontSize = 11.sp, fontFamily = Mono)
                    }
                    Spacer(Modifier.height(8.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (cand in bleCandidates) {
                            BleCandidateRow(
                                candidate = cand,
                                primaryLabel = "Mirror",
                                onClick = { FlipperLink.mirrorViaBle(ctx, address = cand.address) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlipperHardwareBezel(
    ctx: Context,
    grid: BooleanArray?,
    frames: Long,
    fps: Float,
    mirroring: Boolean,
    connecting: Boolean,
    connected: Boolean,
    transport: FlipperLink.Transport,
    palette: LcdPalette,
    pixelGrid: Boolean,
    onCyclePalette: () -> Unit,
    onToggleGrid: () -> Unit,
    onLaunchBleMirror: () -> Unit,
    onStartCurrentMirror: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(listOf(Color(0xFF192430), Color(0xFF0C131A))),
                RoundedCornerShape(18.dp),
            )
            .border(
                width = 1.5.dp,
                color = if (mirroring) C.cyan.copy(alpha = 0.65f) else Color(0xFF2B3B48),
                shape = RoundedCornerShape(18.dp),
            )
            .padding(12.dp),
    ) {
        // Bezel top telemetry & display controls
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier
                        .size(7.dp)
                        .background(if (mirroring && frames > 0) C.green else if (mirroring || connecting) C.amber else C.muted, CircleShape)
                )
                val badge = when {
                    mirroring && fps >= 0.5f -> "128×64 · ${"%.1f".format(fps)} fps · #$frames"
                    mirroring -> "128×64 · STREAMING #$frames"
                    connecting -> "LINKING ${transport.name}…"
                    connected -> "128×64 · READY (${transport.name})"
                    else -> "128×64 · STANDBY"
                }
                Text(badge, color = if (mirroring) C.cyan else C.muted, fontSize = 10.5.sp, fontFamily = Mono, fontWeight = FontWeight.SemiBold)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                BezelMicroBtn(palette.label, palette.fgColor.takeIf { palette != LcdPalette.ORANGE } ?: Color(0xFFFF9E44), onCyclePalette)
                BezelMicroBtn(if (pixelGrid) "GRID ON" else "GRID", if (pixelGrid) C.cyan else C.muted, onToggleGrid)
                if (grid != null) {
                    BezelMicroIconBtn(Icons.Filled.CameraAlt, "Save screen PNG", C.green) {
                        runCatching { FlipperLink.saveScreenSnapshot(ctx, palette.fgArgb, palette.bgArgb) }
                            .onSuccess { Toast.makeText(ctx, "Saved Downloads/$it", Toast.LENGTH_SHORT).show() }
                            .onFailure { Toast.makeText(ctx, "Snapshot failed: ${it.message}", Toast.LENGTH_SHORT).show() }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Inner recessed LCD frame
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f) // Exact 128:64 = 2:1
                .clip(RoundedCornerShape(10.dp))
                .background(if (mirroring) palette.bgColor else Color(0xFF0A1117))
                .border(2.dp, Color(0xFF060A0E), RoundedCornerShape(10.dp))
                .padding(5.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (mirroring && grid != null && grid.size == FlipperScreenDecode.WIDTH * FlipperScreenDecode.HEIGHT) {
                val img = remember(grid, frames, palette) {
                    val argb = FlipperLink.gridToArgb(grid, palette.fgArgb, palette.bgArgb)
                    Bitmap.createBitmap(argb, FlipperScreenDecode.WIDTH, FlipperScreenDecode.HEIGHT, Bitmap.Config.ARGB_8888).asImageBitmap()
                }
                Canvas(Modifier.fillMaxSize()) {
                    val w = size.width.toInt().coerceAtLeast(1)
                    val h = size.height.toInt().coerceAtLeast(1)
                    drawImage(
                        image = img,
                        dstSize = IntSize(w, h),
                        filterQuality = FilterQuality.None,
                    )
                    // Subtle authentic LCD dot-matrix gridlines when screen is wide enough (>= 3px per dot)
                    if (pixelGrid && size.width >= 384f) {
                        val stepX = size.width / FlipperScreenDecode.WIDTH
                        val stepY = size.height / FlipperScreenDecode.HEIGHT
                        for (x in 1 until FlipperScreenDecode.WIDTH) {
                            val px = x * stepX
                            drawLine(palette.gridColor, Offset(px, 0f), Offset(px, size.height), strokeWidth = 0.6f)
                        }
                        for (y in 1 until FlipperScreenDecode.HEIGHT) {
                            val py = y * stepY
                            drawLine(palette.gridColor, Offset(0f, py), Offset(size.width, py), strokeWidth = 0.6f)
                        }
                    }
                }
            } else if (mirroring) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "AWAITING FIRST RPC FRAME…",
                        color = if (palette == LcdPalette.ORANGE) Color(0xCC0A0A0A) else palette.fgColor,
                        fontSize = 12.sp,
                        fontFamily = Mono,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "fe61 GATT indications active",
                        color = if (palette == LcdPalette.ORANGE) Color(0x990A0A0A) else C.muted,
                        fontSize = 10.5.sp,
                        fontFamily = Mono,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            } else if (connecting) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("NEGOTIATING BLE GATT RPC…", color = C.cyan, fontSize = 12.sp, fontFamily = Mono, fontWeight = FontWeight.Bold)
                    Text("If prompted, confirm the 6-digit PIN on Flipper & phone", color = C.muted, fontSize = 10.5.sp, modifier = Modifier.padding(top = 4.dp))
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (connected && transport == FlipperLink.Transport.BLE) "BLE RPC LINK READY"
                        else "WIRELESS FLIPPER REMOTE",
                        color = C.text,
                        fontSize = 12.5.sp,
                        fontFamily = Mono,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Streams live 128×64 display over BLE (keeps USB-OTG free for HackRF)",
                        color = C.muted,
                        fontSize = 10.5.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    ActionPill(
                        text = if (connected && transport == FlipperLink.Transport.BLE) "Start Screen Stream" else "Mirror via BLE",
                        icon = if (connected && transport == FlipperLink.Transport.BLE) Icons.Filled.PlayArrow else Icons.Filled.Bluetooth,
                        color = C.cyan,
                        onClick = if (connected && transport == FlipperLink.Transport.BLE) onStartCurrentMirror else onLaunchBleMirror,
                    )
                }
            }
        }
    }
}

/**
 * Sculpted circular D-pad + center OK disc + offset Back button matching the physical Flipper Zero layout.
 */
@Composable
private fun TacticalFlipperPad(enabled: Boolean) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.Bottom,
    ) {
        // 204dp Circular Directional Ring + 68dp Center OK Button
        Box(
            Modifier
                .size(204.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(Color(0xFF1D2A36), Color(0xFF0E161E)),
                    )
                )
                .border(1.5.dp, if (enabled) C.line else Color(0xFF1B2630), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            // Subtle crosshairs dividing the directional ring
            Canvas(Modifier.fillMaxSize()) {
                val pad = 28.dp.toPx()
                val c = Color(0xFF22313D)
                drawLine(c, Offset(pad, pad), Offset(size.width - pad, size.height - pad), strokeWidth = 1.2f)
                drawLine(c, Offset(size.width - pad, pad), Offset(pad, size.height - pad), strokeWidth = 1.2f)
            }

            // UP
            DirectionalSectorButton(
                symbol = "▲",
                contentDesc = "Flipper Up",
                key = FlipperRpc.KEY_UP,
                enabled = enabled,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp),
            )
            // DOWN
            DirectionalSectorButton(
                symbol = "▼",
                contentDesc = "Flipper Down",
                key = FlipperRpc.KEY_DOWN,
                enabled = enabled,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp),
            )
            // LEFT
            DirectionalSectorButton(
                symbol = "◀",
                contentDesc = "Flipper Left",
                key = FlipperRpc.KEY_LEFT,
                enabled = enabled,
                modifier = Modifier.align(Alignment.CenterStart).padding(start = 6.dp),
            )
            // RIGHT
            DirectionalSectorButton(
                symbol = "▶",
                contentDesc = "Flipper Right",
                key = FlipperRpc.KEY_RIGHT,
                enabled = enabled,
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp),
            )

            // Center raised circular OK button
            TactileHardwareKey(
                label = "OK",
                subLabel = null,
                contentDesc = "Flipper OK (tap short, hold long)",
                key = FlipperRpc.KEY_OK,
                enabled = enabled,
                accent = C.cyan,
                width = 72.dp,
                height = 72.dp,
                circle = true,
            )
        }

        Spacer(Modifier.width(16.dp))

        // Offset physical BACK button at bottom-right (matches real Flipper Zero thumb position)
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.offset(y = (-8).dp),
        ) {
            TactileHardwareKey(
                label = "↩",
                subLabel = "BACK",
                contentDesc = "Flipper Back (tap back, hold exit)",
                key = FlipperRpc.KEY_BACK,
                enabled = enabled,
                accent = C.amber,
                width = 68.dp,
                height = 62.dp,
                circle = false,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DirectionalSectorButton(
    symbol: String,
    contentDesc: String,
    key: Int,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fg = when {
        !enabled -> C.muted.copy(alpha = 0.38f)
        pressed -> C.cyan
        else -> C.text
    }
    Box(
        modifier
            .size(60.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (pressed && enabled) C.cyan.copy(alpha = 0.22f) else Color.Transparent)
            .then(
                if (enabled) {
                    Modifier.combinedClickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            FlipperLink.sendKey(key, FlipperRpc.TYPE_SHORT)
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            FlipperLink.sendKey(key, FlipperRpc.TYPE_LONG)
                        },
                    )
                } else Modifier
            )
            .semantics { contentDescription = contentDesc },
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, color = fg, fontSize = 18.sp, fontFamily = Mono, fontWeight = FontWeight.Bold)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TactileHardwareKey(
    label: String,
    subLabel: String?,
    contentDesc: String,
    key: Int,
    enabled: Boolean,
    accent: Color,
    width: Dp,
    height: Dp,
    circle: Boolean,
) {
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = if (circle) CircleShape else RoundedCornerShape(16.dp)
    val borderCol = when {
        !enabled -> C.line.copy(alpha = 0.5f)
        pressed -> accent
        else -> accent.copy(alpha = 0.6f)
    }
    val bgCol = when {
        !enabled -> Color(0xFF101820)
        pressed -> accent.copy(alpha = 0.28f)
        else -> Color(0xFF16222D)
    }
    Box(
        Modifier
            .size(width, height)
            .clip(shape)
            .background(bgCol)
            .border(1.5.dp, borderCol, shape)
            .then(
                if (enabled) {
                    Modifier.combinedClickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            FlipperLink.sendKey(key, FlipperRpc.TYPE_SHORT)
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            FlipperLink.sendKey(key, FlipperRpc.TYPE_LONG)
                        },
                    )
                } else Modifier
            )
            .semantics { contentDescription = contentDesc },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                label,
                color = if (enabled) accent else C.muted.copy(alpha = 0.4f),
                fontSize = if (circle) 16.sp else 17.sp,
                fontFamily = Mono,
                fontWeight = FontWeight.Bold,
            )
            if (subLabel != null) {
                Text(
                    subLabel,
                    color = if (enabled) accent.copy(alpha = 0.85f) else C.muted.copy(alpha = 0.35f),
                    fontSize = 9.5.sp,
                    fontFamily = Mono,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

// ============================================================================
// Tab 1: FILES — Read-Only SD (/ext) & Internal (/int) Browser (BLE RPC + USB CLI)
// ============================================================================

private val QUICK_FOLDERS = listOf(
    "/ext" to "/ext",
    "Sub-GHz" to "/ext/subghz",
    "NFC" to "/ext/nfc",
    "125k RFID" to "/ext/lfrfid",
    "Infrared" to "/ext/infrared",
    "BadUSB" to "/ext/badusb",
    "Apps Data" to "/ext/apps_data",
    "/int" to "/int",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilesBrowserTab(
    ctx: Context,
    linkOnline: Boolean,
    isBle: Boolean,
    mirroring: Boolean,
    dirPath: String,
    entries: List<FlipperCli.StorageEntry>,
    loading: Boolean,
    busy: Boolean,
) {
    val canBrowse = linkOnline && (isBle || !mirroring)
    var fileQuery by rememberSaveable { mutableStateOf("") }
    var extFilter by rememberSaveable { mutableStateOf("ALL") }

    val filteredEntries = remember(entries, fileQuery, extFilter) {
        val q = fileQuery.trim()
        entries.filter { e ->
            val ext = e.name.substringAfterLast('.', "").lowercase()
            val typeOk = when (extFilter) {
                "DIR" -> e.isDir
                "SUB" -> !e.isDir && ext == "sub"
                "NFC" -> !e.isDir && ext == "nfc"
                "RFID" -> !e.isDir && ext == "rfid"
                "IR" -> !e.isDir && ext == "ir"
                else -> true
            }
            typeOk && (q.isEmpty() || e.name.contains(q, ignoreCase = true))
        }
    }

    LaunchedEffect(canBrowse) {
        if (canBrowse && entries.isEmpty() && !loading) {
            FlipperLink.browseDirectory(dirPath)
        }
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Card {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("SD & Flash Browser (Read-Only)")
                    Chip(if (isBle) "BLE RPC" else if (linkOnline) "USB CLI" else "OFFLINE", if (canBrowse) C.cyan else C.muted)
                }
                if (!linkOnline) {
                    Text(
                        "Connect over BLE or USB to browse saved Sub-GHz (.sub), NFC (.nfc), RFID, IR and config files wirelessly without touching the SD card.",
                        color = C.muted,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionPill("Connect BLE", Icons.Filled.Bluetooth, C.cyan) {
                            FlipperLink.connectBle(ctx, autoMirror = false)
                        }
                        ActionPill("Connect USB", Icons.Filled.Usb, C.amber) {
                            FlipperLink.connect(ctx)
                        }
                    }
                } else if (!canBrowse) {
                    Text(
                        "USB screen mirror owns the single serial port — stop USB mirror (or use BLE) to browse files.",
                        color = C.amber,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                } else {
                    // Quick jump folder pills
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for ((label, target) in QUICK_FOLDERS) {
                            val active = dirPath == target
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (active) C.cyan.copy(alpha = 0.18f) else C.raised)
                                    .border(1.dp, if (active) C.cyan else C.line, RoundedCornerShape(8.dp))
                                    .clickable { FlipperLink.browseDirectory(target) }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Text(label, color = if (active) C.cyan else C.muted, fontSize = 11.sp, fontFamily = Mono, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    // Breadcrumb path + Up / Refresh
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                            .background(C.raised, RoundedCornerShape(8.dp))
                            .border(1.dp, C.line, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            dirPath,
                            color = C.cyan,
                            fontSize = 12.sp,
                            fontFamily = Mono,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (dirPath != "/ext" && dirPath != "/int" && dirPath != "/") {
                            SmallIconBtn(Icons.Filled.ArrowUpward, "Parent folder", C.text) {
                                FlipperLink.browseParent()
                            }
                        }
                        SmallIconBtn(Icons.Filled.Refresh, "Refresh folder", C.cyan) {
                            FlipperLink.browseDirectory(dirPath)
                        }
                    }

                    if (entries.size > 4) {
                        OutlinedTextField(
                            value = fileQuery,
                            onValueChange = { fileQuery = it },
                            singleLine = true,
                            placeholder = { Text("Filter ${entries.size} entries in $dirPath…", color = C.muted, fontSize = 11.5.sp) },
                            textStyle = TextStyle(color = C.text, fontSize = 12.sp, fontFamily = Mono),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = C.cyan, unfocusedBorderColor = C.line),
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        )
                        Row(
                            Modifier.fillMaxWidth().padding(top = 6.dp).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (ft in listOf("ALL", "DIR", "SUB", "NFC", "RFID", "IR")) {
                                val on = extFilter == ft
                                BezelMicroBtn(ft, if (on) C.cyan else C.muted) { extFilter = ft }
                            }
                        }
                    }
                }
            }
        }

        if (canBrowse) {
            if (loading) {
                item {
                    Card {
                        Text("Reading $dirPath…", color = C.cyan, fontSize = 12.sp, fontFamily = Mono)
                    }
                }
            } else if (entries.isEmpty()) {
                item {
                    Card {
                        Text("Empty directory (or tap ↻ to load).", color = C.muted, fontSize = 12.sp, fontFamily = Mono)
                    }
                }
            } else if (filteredEntries.isEmpty()) {
                item {
                    Card {
                        Text("No files match current filter in $dirPath.", color = C.muted, fontSize = 12.sp, fontFamily = Mono)
                    }
                }
            } else {
                items(filteredEntries, key = { "${it.isDir}:${it.name}" }) { entry ->
                    StorageEntryRow(
                        dirPath = dirPath,
                        entry = entry,
                        busy = busy,
                        onOpenDir = { next -> FlipperLink.browseDirectory(next) },
                        onPreviewFile = { file -> FlipperLink.openFilePreview(file) },
                    )
                }
            }
        }
    }
}

@Composable
private fun StorageEntryRow(
    dirPath: String,
    entry: FlipperCli.StorageEntry,
    busy: Boolean,
    onOpenDir: (String) -> Unit,
    onPreviewFile: (String) -> Unit,
) {
    val fullPath = if (dirPath.endsWith("/")) "$dirPath${entry.name}" else "$dirPath/${entry.name}"
    val ext = entry.name.substringAfterLast('.', "").lowercase()
    val (tag, accent) = when {
        entry.isDir -> "DIR" to C.cyan
        ext == "sub" -> "SUB" to C.green
        ext == "nfc" -> "NFC" to C.blue
        ext == "rfid" -> "RFID" to C.amber
        ext == "ir" -> "IR" to C.violet
        ext == "fap" -> "FAP" to C.muted
        ext in setOf("txt", "log", "conf", "json", "csv", "md") || !entry.name.contains('.') -> "TXT" to C.text
        else -> ext.take(4).uppercase().ifEmpty { "FILE" } to C.muted
    }
    val inspectable = !entry.isDir && ext !in setOf("fap", "bin", "png", "bm", "ibtn") && (entry.sizeBytes ?: 0L) <= 256_000L

    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 50.dp)
            .background(C.panel, RoundedCornerShape(10.dp))
            .border(1.dp, C.line, RoundedCornerShape(10.dp))
            .clickable(enabled = entry.isDir || (inspectable && !busy)) {
                if (entry.isDir) onOpenDir(fullPath) else onPreviewFile(fullPath)
            }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (entry.isDir) Icons.Filled.Folder else Icons.Filled.Description,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                color = C.text,
                fontSize = 13.sp,
                fontFamily = Mono,
                fontWeight = if (entry.isDir) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = when {
                entry.isDir -> "Directory · tap to open"
                inspectable -> "${formatBytes(entry.sizeBytes)} · tap to inspect"
                else -> "${formatBytes(entry.sizeBytes)} · binary"
            }
            Text(sub, color = C.muted, fontSize = 10.5.sp)
        }
        Chip(tag, accent)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilePreviewDialog(
    ctx: Context,
    preview: FlipperLink.FilePreview,
    hackrfConnected: Boolean,
    onDismiss: () -> Unit,
) {
    val parsedSignal = remember(preview.content) { FlipperSignalParser.parse(preview.content) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = {
                    copyToClipboard(ctx, preview.name, preview.content)
                }) { Text("Copy", color = C.blue) }
                TextButton(onClick = {
                    runCatching {
                        Sessions.exportTextToDownloads(ctx, "Flipper-${preview.name}", "text/plain", preview.content)
                    }.onSuccess {
                        Toast.makeText(ctx, "Saved Downloads/$it", Toast.LENGTH_SHORT).show()
                    }.onFailure {
                        Toast.makeText(ctx, "Export failed: ${it.message}", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Save to Downloads", color = C.green) }
                TextButton(onClick = onDismiss) { Text("Close", color = C.cyan) }
            }
        },
        title = {
            Column {
                Text(preview.name, color = C.text, fontSize = 15.sp, fontWeight = FontWeight.Bold, fontFamily = Mono)
                Text(
                    preview.path + if (preview.truncated) " (first 16 KB)" else "",
                    color = C.muted,
                    fontSize = 10.5.sp,
                    fontFamily = Mono,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (parsedSignal != null) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(C.raised, RoundedCornerShape(8.dp))
                            .border(1.dp, C.cyan.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("DECODED SIGNAL SUMMARY", color = C.cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                        Text(FlipperSignalParser.formatSummaryLine(parsedSignal), color = C.text, fontSize = 12.sp, fontFamily = Mono, fontWeight = FontWeight.SemiBold)
                        when (parsedSignal) {
                            is FlipperSignal.SubGhz -> {
                                parsedSignal.keyHex?.let { Text("Key: $it" + (parsedSignal.teUs?.let { te -> " · TE ${te}µs" } ?: ""), color = C.green, fontSize = 11.sp, fontFamily = Mono) }
                                if (parsedSignal.frequencyMHz >= 1.0) {
                                    FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        BezelMicroBtn(
                                            if (hackrfConnected) "🎧 Tune HackRF (${"%.3f".format(parsedSignal.frequencyMHz)} MHz)" else "🎧 Set Listen MHz",
                                            C.green,
                                        ) {
                                            val wantAm = parsedSignal.modulation.startsWith("AM")
                                            Hub.listenFromExternalTab(parsedSignal.frequencyMHz, amOverride = wantAm)
                                            onDismiss()
                                        }
                                        BezelMicroBtn("★ Bookmark MHz", C.amber) {
                                            Hub.toggleBookmark(parsedSignal.frequencyMHz)
                                            Toast.makeText(ctx, "Bookmarked ${"%.4f".format(parsedSignal.frequencyMHz)} MHz in Hunt Listen", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            }
                            is FlipperSignal.Nfc -> {
                                val extras = listOfNotNull(parsedSignal.atqa?.let { "ATQA $it" }, parsedSignal.sak?.let { "SAK $it" }).joinToString(" · ")
                                if (extras.isNotEmpty()) Text(extras, color = C.muted, fontSize = 11.sp, fontFamily = Mono)
                            }
                            is FlipperSignal.Rfid -> {}
                            is FlipperSignal.Infrared -> {
                                if (parsedSignal.buttonNames.isNotEmpty()) {
                                    Text("Buttons: ${parsedSignal.buttonNames.take(12).joinToString(", ")}", color = C.muted, fontSize = 10.5.sp, fontFamily = Mono)
                                }
                            }
                        }
                    }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 320.dp)
                        .background(Color(0xFF070C10), RoundedCornerShape(8.dp))
                        .border(1.dp, C.line, RoundedCornerShape(8.dp))
                        .padding(10.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    for (line in preview.content.lines()) {
                        val colon = line.indexOf(':')
                        if (colon in 1..28 && !line.trimStart().startsWith("#")) {
                            Row(Modifier.fillMaxWidth()) {
                                Text(
                                    line.substring(0, colon + 1),
                                    color = C.cyan,
                                    fontSize = 11.sp,
                                    fontFamily = Mono,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    line.substring(colon + 1),
                                    color = C.text,
                                    fontSize = 11.sp,
                                    fontFamily = Mono,
                                )
                            }
                        } else {
                            Text(
                                line,
                                color = if (line.trimStart().startsWith("#")) C.muted else C.text,
                                fontSize = 11.sp,
                                fontFamily = Mono,
                            )
                        }
                    }
                }
            }
        },
        containerColor = C.panel,
    )
}

// ============================================================================
// Tab 2: RADIO — ARF Sub-GHz Frequencies, Hopper & Custom CC1101 Presets
// ============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RadioSettingsTab(
    ctx: Context,
    linkOnline: Boolean,
    isBle: Boolean,
    mirroring: Boolean,
    subghz: SubGhzSettings?,
    busy: Boolean,
    hackrfConnected: Boolean,
    bookmarks: List<String>,
) {
    val canLoad = linkOnline && (isBle || !mirroring)
    var freqQuery by rememberSaveable { mutableStateOf("") }

    fun onTapFlipperFreq(hz: Long) {
        val mhzVal = hz / 1_000_000.0
        if (hackrfConnected) {
            Hub.listenFromExternalTab(mhzVal)
            Toast.makeText(ctx, "Tuning HackRF Listen to ${"%.3f".format(mhzVal)} MHz", Toast.LENGTH_SHORT).show()
        } else {
            Hub.toggleBookmark(mhzVal)
            Toast.makeText(ctx, "Toggled ★ bookmark ${"%.4f".format(mhzVal)} MHz in Hunt Listen", Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(canLoad) {
        if (canLoad && subghz == null && !busy) {
            FlipperLink.loadSubGhz()
        }
    }

    val filteredFreqs = remember(subghz?.frequencies, freqQuery) {
        val list = subghz?.frequencies.orEmpty().sorted()
        val q = freqQuery.trim()
        if (q.isEmpty()) list else list.filter { mhz(it).contains(q, ignoreCase = true) || it.toString().contains(q) }
    }
    val filteredPresets = remember(subghz?.customPresets, freqQuery) {
        val list = subghz?.customPresets.orEmpty()
        val q = freqQuery.trim()
        if (q.isEmpty()) list else list.filter { it.name.contains(q, true) || it.module.contains(q, true) }
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("Sub-GHz Radio Profile (ARF)")
                    if (canLoad) {
                        ActionPill(if (busy) "Reading…" else "Reload", Icons.Filled.Refresh, C.cyan) {
                            FlipperLink.loadSubGhz()
                        }
                    }
                }
                Text(
                    "Reads /ext/subghz/assets/setting_user over ${if (isBle) "BLE Protobuf RPC" else "USB CLI"} (strictly read-only).",
                    color = C.muted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )

                if (!linkOnline) {
                    Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionPill("Connect BLE", Icons.Filled.Bluetooth, C.cyan) {
                            FlipperLink.connectBle(ctx, autoMirror = false)
                        }
                        ActionPill("Connect USB", Icons.Filled.Usb, C.amber) {
                            FlipperLink.connect(ctx)
                        }
                    }
                } else if (subghz != null && !subghz.isEmpty) {
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatTile("DEFAULT", subghz.defaultFrequency?.let { mhz(it) } ?: "Stock", C.cyan, Modifier.weight(1f))
                        StatTile("FREQS", "${subghz.frequencies.size}", C.green, Modifier.weight(1f))
                        StatTile("HOPPER", "${subghz.hopperFrequencies.size}", C.amber, Modifier.weight(1f))
                        StatTile("PRESETS", "${subghz.customPresets.size}", C.violet, Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(8.dp))
                    KV("Include standard firmware freqs", if (subghz.addStandardFrequencies) "Enabled" else "Custom list only")
                    Text(
                        if (hackrfConnected) "Tip: Tap any frequency chip below to tune HackRF Listen directly to that channel."
                        else "Tip: Tap any frequency chip below to ★ bookmark it in Hunt's HackRF Listen bank.",
                        color = C.cyan,
                        fontSize = 10.5.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    OutlinedTextField(
                        value = freqQuery,
                        onValueChange = { freqQuery = it },
                        singleLine = true,
                        placeholder = { Text("Filter frequencies or presets (e.g. 433, 915, FM)…", color = C.muted, fontSize = 11.5.sp) },
                        textStyle = TextStyle(color = C.text, fontSize = 12.sp, fontFamily = Mono),
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = C.cyan, unfocusedBorderColor = C.line),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                } else if (subghz != null && subghz.isEmpty) {
                    Text(
                        "No custom setting_user found on SD — Flipper is using built-in firmware defaults.",
                        color = C.amber,
                        fontSize = 11.5.sp,
                        fontFamily = Mono,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            }
        }

        if (subghz != null && subghz.frequencies.isNotEmpty()) {
            val grouped = filteredFreqs.groupBy { hz ->
                when {
                    hz < 360_000_000L -> "300–359 MHz (Legacy Garage / Remotes)"
                    hz < 405_000_000L -> "360–404 MHz (390 MHz Security / Gate)"
                    hz < 470_000_000L -> "410–469 MHz (433.92 ISM / AU Keyfobs)"
                    else -> "860–928 MHz (868 / 915AU LoRa & Industrial)"
                }
            }
            if (grouped.isNotEmpty()) item {
                Card {
                    SectionTitle("Configured Scan Frequencies (${filteredFreqs.size})")
                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        for ((band, list) in grouped) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(band, color = C.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    for (hz in list) {
                                        val isDef = hz == subghz.defaultFrequency
                                        val saved = "%.4f".format(java.util.Locale.US, hz / 1e6) in bookmarks
                                        Chip(
                                            text = (if (isDef) "★ " else if (saved) "☆ " else "") + mhz(hz),
                                            color = if (isDef) C.cyan else if (saved) C.amber else C.green,
                                            modifier = Modifier.clickable { onTapFlipperFreq(hz) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (subghz != null && subghz.hopperFrequencies.isNotEmpty()) {
            item {
                Card {
                    SectionTitle("Frequency Hopper Channels")
                    FlowRow(
                        Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (hz in subghz.hopperFrequencies) {
                            Chip(mhz(hz), C.amber, modifier = Modifier.clickable { onTapFlipperFreq(hz) })
                        }
                    }
                }
            }
        }

        if (subghz != null && subghz.customPresets.isNotEmpty()) {
            if (filteredPresets.isNotEmpty()) item {
                Card {
                    SectionTitle("Custom CC1101 Presets (${filteredPresets.size})")
                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (p in filteredPresets) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .background(C.raised, RoundedCornerShape(8.dp))
                                    .border(1.dp, C.line, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(p.name, color = C.text, fontSize = 12.5.sp, fontFamily = Mono, fontWeight = FontWeight.SemiBold)
                                    if (p.data.isNotBlank()) {
                                        Text(
                                            "${p.data.trim().split(Regex("\\s+")).size} register/PA bytes",
                                            color = C.muted,
                                            fontSize = 10.5.sp,
                                        )
                                    }
                                }
                                Chip(p.module, C.violet)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// Tab 3: CLI — Transport Deck, Telemetry Grid & Interactive USB CLI Terminal
// ============================================================================

private val USB_QUICK_CMDS = listOf(
    "device_info" to "Device Info",
    "power info" to "Battery & Power",
    "storage info /ext" to "SD Card Space",
    "free" to "RAM / Heap",
    "ps" to "Threads (ps)",
    "loader list" to "Installed Apps",
    "bt info" to "Bluetooth Info",
    "uptime" to "Uptime",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceCliTab(
    ctx: Context,
    state: FlipperLink.State,
    transport: FlipperLink.Transport,
    info: Map<String, String>,
    console: List<String>,
    busy: Boolean,
    bleCandidates: List<FlipperBle.Candidate>,
    scanningBle: Boolean,
    installedApps: Map<String, List<String>>,
    history: List<String>,
    onSubmitCommand: (String) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    val connected = state == FlipperLink.State.CONNECTED
    val mirroring = state == FlipperLink.State.SCREEN
    val isUsb = transport == FlipperLink.Transport.USB
    val isBle = transport == FlipperLink.Transport.BLE
    val cliEnabled = connected && isUsb

    val termListState = rememberLazyListState()
    LaunchedEffect(console.size) { if (console.isNotEmpty()) termListState.animateScrollToItem(console.size - 1) }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Transport Connection Manager
        item {
            Card(accent = if (connected || mirroring) C.green else null) {
                SectionTitle("Transport & Link Control")
                Text(
                    "BLE GATT RPC runs wirelessly alongside a USB HackRF/ESP32 (Screen Mirror, D-Pad, Files, Sub-GHz). " +
                        "Plug Flipper into USB-OTG when you want the raw text CLI shell.",
                    color = C.muted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
                FlowRow(
                    Modifier.padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state == FlipperLink.State.DISCONNECTED) {
                        ActionPill("Mirror via BLE", Icons.Filled.Bluetooth, C.cyan) { FlipperLink.mirrorViaBle(ctx) }
                        ActionPill("Connect BLE", Icons.Filled.Bluetooth, C.blue) { FlipperLink.connectBle(ctx, autoMirror = false) }
                        ActionPill(if (scanningBle) "Scanning…" else "Scan BLE", Icons.AutoMirrored.Filled.BluetoothSearching, C.blue) { FlipperLink.scanBle(ctx) }
                        ActionPill("Connect USB", Icons.Filled.Usb, C.amber) { FlipperLink.connect(ctx) }
                    } else {
                        ActionPill("Disconnect", Icons.Filled.Close, C.red) { FlipperLink.disconnect() }
                        if (isUsb && !mirroring) {
                            ActionPill("Switch to BLE", Icons.Filled.Bluetooth, C.cyan) { FlipperLink.connectBle(ctx, autoMirror = false) }
                        }
                        if (isBle) {
                            ActionPill("Switch to USB", Icons.Filled.Usb, C.amber) { FlipperLink.connect(ctx) }
                        }
                    }
                }

                if (bleCandidates.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text("Discovered / Bonded BLE Flippers:", color = C.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (cand in bleCandidates) {
                            BleCandidateRow(
                                candidate = cand,
                                primaryLabel = if (isBle && info["ble_address"].equals(cand.address, ignoreCase = true)) "Connected" else "Connect",
                                onClick = { FlipperLink.connectBle(ctx, address = cand.address, autoMirror = false) },
                            )
                        }
                    }
                }
            }
        }

        // 2. Formatted Device Telemetry (refresh works over both USB CLI and BLE GATT Battery/DIS!)
        if (info.isNotEmpty()) {
            item {
                Card {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        SectionTitle("Device Telemetry")
                        if (cliEnabled || (isBle && (connected || mirroring))) {
                            BezelMicroBtn("REFRESH", C.cyan) { FlipperLink.refreshInfo() }
                        }
                    }
                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for ((k, v) in info.entries.take(18)) {
                            KV(prettyTelemetryKey(k), v)
                        }
                    }
                }
            }
        }

        // 2b. Structured Installed Apps Inventory (populated when `loader list` runs on USB CLI)
        if (installedApps.isNotEmpty()) {
            item {
                Card {
                    val totalApps = installedApps.values.sumOf { it.size }
                    SectionTitle("Installed Flipper Apps ($totalApps)")
                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((sec, list) in installedApps) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("$sec (${list.size})", color = C.cyan, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    for (app in list) {
                                        Chip(app, C.muted)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. USB CLI Quick Actions
        if (cliEnabled) {
            item {
                Card {
                    SectionTitle("Quick CLI Probes (Read-Only)")
                    FlowRow(
                        Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for ((cmd, label) in USB_QUICK_CMDS) {
                            BezelMicroBtn(label, C.blue) { FlipperLink.send(cmd) }
                        }
                    }
                }
            }
        }

        // 4. Full Console & USB CLI Input
        item {
            Card {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle(
                        when {
                            busy -> "Serial & RPC Console · running…"
                            isBle -> "BLE RPC Log (CLI requires USB)"
                            else -> "USB Serial CLI Terminal"
                        }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        BezelMicroBtn("COPY", C.blue) { copyToClipboard(ctx, "Flipper console", console.joinToString("\n")) }
                        BezelMicroBtn("CLEAR", C.muted) { FlipperLink.clearConsole() }
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 150.dp, max = 300.dp)
                        .padding(top = 8.dp)
                        .background(Color(0xFF060A0E), RoundedCornerShape(8.dp))
                        .border(1.dp, C.line, RoundedCornerShape(8.dp))
                        .padding(8.dp),
                    state = termListState,
                ) {
                    items(console) { line ->
                        Text(
                            line,
                            color = if (line.startsWith("> ")) C.cyan else C.text,
                            fontSize = 11.sp,
                            fontFamily = Mono,
                        )
                    }
                }

                if (cliEnabled && history.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (h in history.take(8)) {
                            BezelMicroBtn(h, C.muted) { input = h }
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        enabled = cliEnabled,
                        placeholder = {
                            Text(
                                if (isBle) "Raw CLI requires USB-OTG (BLE uses RPC)" else "CLI command (e.g. help, subghz, power info)",
                                color = C.muted,
                                fontSize = 12.sp,
                                fontFamily = Mono,
                            )
                        },
                        textStyle = TextStyle(color = C.text, fontSize = 12.sp, fontFamily = Mono),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = C.cyan,
                            unfocusedBorderColor = C.line,
                            cursorColor = C.cyan,
                            focusedContainerColor = C.raised,
                            unfocusedContainerColor = C.raised,
                        ),
                    )
                    ActionPill("Send", null, if (cliEnabled) C.cyan else C.muted) {
                        if (cliEnabled && input.isNotBlank()) {
                            onSubmitCommand(input)
                            input = ""
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// Shared Micro-Components & Formatters
// ============================================================================

@Composable
private fun BleCandidateRow(
    candidate: FlipperBle.Candidate,
    primaryLabel: String,
    onClick: () -> Unit,
) {
    val rssi = candidate.rssi
    val sigColor = when {
        rssi == null -> C.muted
        rssi >= -68 -> C.green
        rssi >= -84 -> C.amber
        else -> C.red
    }
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 50.dp)
            .background(C.raised, RoundedCornerShape(10.dp))
            .border(1.dp, if (candidate.bonded) C.green.copy(alpha = 0.4f) else C.line, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Bluetooth, contentDescription = null, tint = if (candidate.bonded) C.green else C.cyan, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(candidate.name, color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (candidate.bonded) Chip("PAIRED", C.green)
            }
            Text(
                buildString {
                    append(candidate.address)
                    if (rssi != null) append(" · $rssi dBm")
                },
                color = sigColor,
                fontSize = 10.5.sp,
                fontFamily = Mono,
            )
        }
        ActionPill(primaryLabel, null, C.cyan, onClick = onClick)
    }
}

@Composable
private fun ActionPill(
    text: String,
    icon: ImageVector?,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier
            .defaultMinSize(minHeight = 40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(15.dp))
        }
        Text(text, color = color, fontSize = 12.sp, fontFamily = Mono, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun BezelMicroBtn(text: String, color: Color, onClick: () -> Unit) {
    Text(
        text,
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.15f))
            .border(1.dp, color.copy(alpha = 0.38f), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        color = color,
        fontSize = 10.sp,
        fontFamily = Mono,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
    )
}

@Composable
private fun BezelMicroIconBtn(icon: ImageVector, desc: String, color: Color, onClick: () -> Unit) {
    Box(
        Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .semantics { contentDescription = desc },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(15.dp))
    }
}

@Composable
private fun SmallIconBtn(icon: ImageVector, desc: String, color: Color, onClick: () -> Unit) {
    Box(
        Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .semantics { contentDescription = desc },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun StatTile(label: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier
            .background(C.raised, RoundedCornerShape(10.dp))
            .border(1.dp, C.line, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(value, color = accent, fontSize = 13.sp, fontFamily = Mono, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, color = C.muted, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, maxLines = 1)
    }
}

@Composable
private fun KV(k: String, v: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(k, color = C.muted, fontSize = 11.sp, fontFamily = Mono)
        Text(
            v,
            color = C.text,
            fontSize = 11.sp,
            fontFamily = Mono,
            textAlign = TextAlign.End,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

private fun mhz(hz: Long) = "%.3f MHz".format(hz / 1e6)

private fun formatBytes(bytes: Long?): String = when {
    bytes == null -> "—"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.2f MB".format(bytes / (1024.0 * 1024.0))
}

private fun prettyTelemetryKey(raw: String): String =
    raw.split('_').joinToString(" ") { part ->
        when (part.lowercase()) {
            "ble" -> "BLE"
            "mtu" -> "MTU"
            "uid" -> "UID"
            "mac" -> "MAC"
            "git" -> "Git"
            "hw" -> "HW"
            "fw" -> "FW"
            else -> part.replaceFirstChar { it.uppercase() }
        }
    }

private fun copyToClipboard(ctx: Context, label: String, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(ctx, "Copied $label", Toast.LENGTH_SHORT).show()
}
