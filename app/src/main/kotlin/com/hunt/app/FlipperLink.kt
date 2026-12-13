package com.hunt.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.hunt.core.flipper.FlipperCli
import com.hunt.core.flipper.FlipperRpc
import com.hunt.core.flipper.FlipperScreenDecode
import com.hunt.core.flipper.FlipperSession
import com.hunt.core.flipper.RpcAccumulator
import com.hunt.core.flipper.SubGhzSettings
import com.hunt.core.flipper.SubGhzSettingsParser
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dual-transport connection manager for a Flipper Zero — the "third device" alongside the HackRF and
 * the ESP32 Marauder:
 * - **BLE GATT RPC ([FlipperBle])** — wireless screen mirror + D-pad remote control + read-only SD storage
 *   browser + sub-GHz settings + GATT battery/firmware info. Works simultaneously while a HackRF or ESP32
 *   occupies the phone's single USB-OTG port, and avoids USB CDC RPC framing glitches.
 * - **USB CDC-ACM ([FlipperCdc])** — full text CLI (`device_info`, `storage`, `loader`, terminal).
 */
object FlipperLink {
    enum class State { DISCONNECTED, CONNECTING, CONNECTED, SCREEN }
    enum class Transport { NONE, USB, BLE }

    data class FilePreview(val path: String, val name: String, val content: String, val truncated: Boolean)

    val state = MutableStateFlow(State.DISCONNECTED)
    val transport = MutableStateFlow(Transport.NONE)
    val info = MutableStateFlow<Map<String, String>>(emptyMap())
    val console = MutableStateFlow<List<String>>(emptyList())
    val busy = MutableStateFlow(false)
    /** Live Flipper screen as 128×64 ARGB pixels (classic orange) while mirroring, else null. */
    val screen = MutableStateFlow<IntArray?>(null)
    /** Raw 128×64 boolean pixel grid (true = pixel ON) so the UI can switch LCD backlight palettes live. */
    val screenGrid = MutableStateFlow<BooleanArray?>(null)
    val screenFrames = MutableStateFlow(0L)
    val screenFps = MutableStateFlow(0f)
    /** Parsed sub-GHz user settings (null until loaded; empty object if the file is absent/stock firmware). */
    val subghz = MutableStateFlow<SubGhzSettings?>(null)
    /** Read-only SD / internal storage browser state (works over both BLE RPC and USB CLI). */
    val dirPath = MutableStateFlow("/ext")
    val dirEntries = MutableStateFlow<List<FlipperCli.StorageEntry>>(emptyList())
    val dirLoading = MutableStateFlow(false)
    val filePreview = MutableStateFlow<FilePreview?>(null)
    /** Discovered / bonded BLE Flipper Zero devices for one-tap wireless connection. */
    val bleCandidates = MutableStateFlow<List<FlipperBle.Candidate>>(emptyList())
    val scanningBle = MutableStateFlow(false)
    /** Structured installed apps parsed from USB `loader list` (section -> app list). */
    val installedApps = MutableStateFlow<Map<String, List<String>>>(emptyMap())

    private const val SUBGHZ_SENTINEL = "@subghz"
    private const val SCREEN_SENTINEL = "@screen"
    private const val LIST_PREFIX = "@list:"
    private const val READ_PREFIX = "@read:"
    private const val SUBGHZ_PATH = "/ext/subghz/assets/setting_user"
    private const val MAX_PREVIEW_BYTES = 16 * 1024
    private const val PREFS_NAME = "hunt_flipper"
    private const val PREF_LAST_BLE_ADDR = "last_ble_addr"

    private const val ACTION_PERMISSION = "com.hunt.app.USB_PERMISSION_FLIPPER"
    private const val PX_ON = 0xFF000000.toInt()          // Flipper pixel on = black
    private const val PX_OFF = 0xFFFF8C29.toInt()         // Flipper LCD orange

    // USB CDC state
    private var port: FlipperCdc? = null
    @Volatile private var session: FlipperSession? = null
    private var worker: Thread? = null
    private val queue = LinkedBlockingQueue<String>()

    // BLE GATT RPC state
    @Volatile private var ble: FlipperBle? = null
    @Volatile private var autoMirrorOnBleReady = false

    @Volatile private var appCtx: Context? = null
    @Volatile private var receiverRegistered = false

    // --- RPC screen-mirror mode ---
    @Volatile private var screenMode = false
    @Volatile private var lastFrameAtMs = 0L
    @Volatile private var smoothedFps = 0f
    private val inputQueue = LinkedBlockingQueue<ByteArray>()
    private val cmdId = AtomicInteger(1)

    fun devicePresent(usb: UsbManager) = usb.deviceList.values.any { FlipperCdc.isFlipper(it) }

    /** Populate known/bonded BLE Flippers when the tab opens (passive, does not start an active scan). */
    fun refreshKnownBle(ctx: Context) {
        appCtx = ctx.applicationContext
        val client = ensureBleClient(ctx)
        bleCandidates.value = client.collectKnownCandidates()
    }

    fun clearConsole() {
        console.value = emptyList()
    }

    fun closeFilePreview() {
        filePreview.value = null
    }

    private fun push(line: String) {
        for (l in line.split('\n')) console.value = (console.value + l).takeLast(600)
    }

    private fun recordFrame(grid: BooleanArray, count: Long) {
        val now = System.currentTimeMillis()
        val prev = lastFrameAtMs
        if (prev > 0L) {
            val dt = (now - prev).coerceAtLeast(1L)
            if (dt < 2_500L) {
                val inst = 1000f / dt.toFloat()
                smoothedFps = if (smoothedFps <= 0.1f) inst else (smoothedFps * 0.75f + inst * 0.25f)
                screenFps.value = smoothedFps
            }
        }
        lastFrameAtMs = now
        screenFrames.value = count
        screenGrid.value = grid
        screen.value = gridToArgb(grid, PX_ON, PX_OFF)
    }

    fun gridToArgb(grid: BooleanArray, onColor: Int, offColor: Int): IntArray {
        val px = IntArray(grid.size)
        for (i in grid.indices) px[i] = if (grid[i]) onColor else offColor
        return px
    }

    /** Export a crisp 6× upscaled (768×384) PNG of the current Flipper screen into Downloads. */
    fun saveScreenSnapshot(ctx: Context, onColor: Int = PX_ON, offColor: Int = PX_OFF): String {
        val grid = screenGrid.value ?: error("No live screen frame to capture yet")
        val scale = 6
        val w = FlipperScreenDecode.WIDTH * scale
        val h = FlipperScreenDecode.HEIGHT * scale
        val scaled = IntArray(w * h)
        for (y in 0 until FlipperScreenDecode.HEIGHT) {
            for (x in 0 until FlipperScreenDecode.WIDTH) {
                val c = if (grid[y * FlipperScreenDecode.WIDTH + x]) onColor else offColor
                val baseY = y * scale
                val baseX = x * scale
                for (dy in 0 until scale) {
                    val row = (baseY + dy) * w + baseX
                    for (dx in 0 until scale) scaled[row + dx] = c
                }
            }
        }
        val bmp = Bitmap.createBitmap(scaled, w, h, Bitmap.Config.ARGB_8888)
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val fileName = "Hunt-Flipper-$ts.png"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "image/png")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val cr = ctx.contentResolver
            val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads unavailable")
            try {
                cr.openOutputStream(uri)!!.use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
                cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                runCatching { cr.delete(uri, null, null) }
                throw e
            }
        } else {
            val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
            File(dir, fileName).outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
        }
        push("Saved screen snapshot Downloads/$fileName")
        return fileName
    }

    private val bleListener = object : FlipperBle.Listener {
        override fun onLog(msg: String) = push(msg)

        override fun onCandidatesChanged(list: FlipperBleCandidateList, scanning: Boolean) {
            bleCandidates.value = list
            scanningBle.value = scanning
        }

        override fun onDeviceInfo(info: Map<String, String>) {
            if (transport.value == Transport.BLE) this@FlipperLink.info.value = info
        }

        override fun onRpcReady(address: String, name: String, mtu: Int) {
            appCtx?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()?.putString(PREF_LAST_BLE_ADDR, address)?.apply()
            transport.value = Transport.BLE
            state.value = State.CONNECTED
            push("Connected via BLE — $name ($address, MTU $mtu)")
            if (autoMirrorOnBleReady) {
                autoMirrorOnBleReady = false
                startScreenMirror()
            }
        }

        override fun onScreenFrame(grid: BooleanArray, frameCount: Long) {
            if (!screenMode) return
            recordFrame(grid, frameCount)
        }

        override fun onDisconnected(reason: String) {
            autoMirrorOnBleReady = false
            if (transport.value == Transport.BLE || session == null) {
                resetScreenState()
                busy.value = false
                dirLoading.value = false
                transport.value = Transport.NONE
                state.value = State.DISCONNECTED
            }
        }
    }

    private fun resetScreenState() {
        screenMode = false
        screen.value = null
        screenGrid.value = null
        screenFrames.value = 0L
        screenFps.value = 0f
        lastFrameAtMs = 0L
        smoothedFps = 0f
    }

    private fun ensureBleClient(ctx: Context): FlipperBle {
        val existing = ble
        if (existing != null) return existing
        val created = FlipperBle(ctx.applicationContext, bleListener)
        ble = created
        return created
    }

    /** Scan BLE for nearby Flipper Zero devices without connecting yet. */
    fun scanBle(ctx: Context) {
        appCtx = ctx.applicationContext
        ensureBleClient(ctx).scan(durationMs = 4_000L, autoConnectOnFirst = false)
    }

    /**
     * Connect to Flipper Zero over BLE GATT RPC.
     * If [autoMirror] is true ("Mirror via BLE"), immediately starts the 128×64 screen stream once RPC is ready.
     */
    fun connectBle(ctx: Context, address: String? = null, autoMirror: Boolean = false) {
        appCtx = ctx.applicationContext
        val sameTarget = address == null || info.value["ble_address"]?.equals(address, ignoreCase = true) == true
        if (sameTarget && transport.value == Transport.BLE && (state.value == State.CONNECTED || state.value == State.SCREEN)) {
            if (autoMirror && state.value == State.CONNECTED) startScreenMirror()
            return
        }
        if (session != null || port != null) closeUsbOnly()

        autoMirrorOnBleReady = autoMirror
        transport.value = Transport.BLE
        state.value = State.CONNECTING
        info.value = emptyMap()
        val lastAddr = ctx.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_LAST_BLE_ADDR, null)
        ensureBleClient(ctx).connect(address = address, preferredLastAddress = lastAddr)
    }

    /** One-tap helper: connect over BLE (if not already on BLE) and start screen mirroring immediately. */
    fun mirrorViaBle(ctx: Context, address: String? = null) =
        connectBle(ctx, address = address, autoMirror = true)

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                val dev: android.hardware.usb.UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    i.getParcelableExtra(UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (dev != null && FlipperCdc.isFlipper(dev) && transport.value == Transport.USB) {
                    disconnect("Flipper USB unplugged")
                }
                return
            }
            if (i.action != ACTION_PERMISSION) return
            val granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted) { push("Permission granted — connecting USB…"); connect(c.applicationContext) }
            else { push("USB permission denied"); if (transport.value == Transport.USB) { transport.value = Transport.NONE; state.value = State.DISCONNECTED } }
        }
    }

    private fun ensureReceiver(ctx: Context) {
        if (receiverRegistered) return
        val f = IntentFilter(ACTION_PERMISSION).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) ctx.applicationContext.registerReceiver(permReceiver, f, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") ctx.applicationContext.registerReceiver(permReceiver, f)
        receiverRegistered = true
    }

    /** Connect over USB CDC-ACM (requests permission if needed). */
    fun connect(ctx: Context) {
        appCtx = ctx.applicationContext
        if (session != null) return
        if (transport.value == Transport.BLE) {
            ble?.disconnect("Switching to USB…")
        }
        ensureReceiver(ctx)
        val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val dev = usb.deviceList.values.firstOrNull { FlipperCdc.isFlipper(it) } ?: run {
            push("No Flipper on USB — plug in via OTG for CLI, or tap Mirror via BLE for wireless control.")
            transport.value = Transport.NONE
            state.value = State.DISCONNECTED
            return
        }
        if (!usb.hasPermission(dev)) {
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(ctx.applicationContext, 9, Intent(ACTION_PERMISSION).setPackage(ctx.packageName), flags)
            usb.requestPermission(dev, pi); push("Tap Allow to use the Flipper over USB"); return
        }
        transport.value = Transport.USB
        state.value = State.CONNECTING
        push("Opening ${dev.deviceName} VID=${"%04X".format(dev.vendorId)} PID=${"%04X".format(dev.productId)}…")
        val p = FlipperCdc(usb, dev)
        if (!p.open()) {
            push("Could not open the Flipper CDC port (claim/endpoint failed)")
            transport.value = Transport.NONE
            state.value = State.DISCONNECTED
            return
        }
        port = p
        val s = FlipperSession(p)
        session = s
        queue.clear()
        worker = Thread({
            if (!s.handshake()) push("No CLI prompt yet — if this persists, check the cable/DTR.")
            val di = runCatching { s.deviceInfo() }.getOrDefault(emptyMap())
            info.value = di
            state.value = State.CONNECTED
            push("Connected via USB — ${if (di.isEmpty()) "Flipper (device_info empty)" else FlipperCli.summary(di)}")
            while (session === s) {
                val cmd = try { queue.poll(200, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { break } ?: continue
                if (cmd.isBlank()) continue
                if (cmd == SCREEN_SENTINEL) { runUsbScreenPump(s, p); continue }
                if (cmd == SUBGHZ_SENTINEL) {
                    busy.value = true
                    val out = runCatching { s.command("storage read $SUBGHZ_PATH") }.getOrDefault("")
                    subghz.value = SubGhzSettingsParser.parse(out)
                    busy.value = false
                    continue
                }
                if (cmd.startsWith(LIST_PREFIX)) {
                    val targetPath = cmd.removePrefix(LIST_PREFIX)
                    dirLoading.value = true
                    val out = runCatching { s.command("storage list $targetPath") }.getOrDefault("")
                    val parsed = FlipperCli.parseStorageList(out).sortedWith(
                        compareByDescending<FlipperCli.StorageEntry> { it.isDir }.thenBy { it.name.lowercase() }
                    )
                    dirPath.value = targetPath
                    dirEntries.value = parsed
                    dirLoading.value = false
                    continue
                }
                if (cmd.startsWith(READ_PREFIX)) {
                    val targetPath = cmd.removePrefix(READ_PREFIX)
                    busy.value = true
                    val out = runCatching { s.command("storage read $targetPath") }.getOrDefault("")
                    val cleaned = stripCliSizeHeader(out)
                    val trunc = cleaned.length > MAX_PREVIEW_BYTES
                    filePreview.value = FilePreview(
                        path = targetPath,
                        name = targetPath.substringAfterLast('/'),
                        content = if (trunc) cleaned.take(MAX_PREVIEW_BYTES) else cleaned,
                        truncated = trunc,
                    )
                    busy.value = false
                    continue
                }
                push("> $cmd")
                busy.value = true
                val out = runCatching { s.command(cmd) }.getOrElse { "error: ${it.message}" }
                if (cmd.trim() == "device_info") info.value = FlipperCli.parseInfo(out)
                if (cmd.trim() == "power info") {
                    val pi = FlipperCli.parseInfo(out)
                    pi["charge_level"]?.let { info.value = info.value + ("charge_level" to it) }
                }
                if (cmd.trim() == "loader list") {
                    val parsedApps = FlipperCli.parseLoaderList(out)
                    if (parsedApps.isNotEmpty()) installedApps.value = parsedApps
                }
                if (out.isNotBlank()) push(out)
                busy.value = false
            }
        }, "flipper-cli").apply { isDaemon = true; start() }
    }

    private fun stripCliSizeHeader(raw: String): String {
        val firstNl = raw.indexOf('\n')
        if (firstNl > 0 && raw.substring(0, firstNl).trim().startsWith("Size:")) {
            return raw.substring(firstNl + 1)
        }
        return raw
    }

    /** Enqueue a CLI command for the USB worker (terminal input). */
    fun send(cmd: String) { if (transport.value == Transport.USB && session != null) queue.offer(cmd) }

    /** Refresh the cached device_info (USB CLI) or GATT battery/firmware telemetry (BLE RPC). */
    fun refreshInfo() {
        when (transport.value) {
            Transport.USB -> if (session != null) queue.offer("device_info")
            Transport.BLE -> ble?.refreshTelemetry()
            Transport.NONE -> {}
        }
    }

    /** Browse a directory on Flipper SD (`/ext`) or internal flash (`/int`) — read-only, works on BLE RPC & USB CLI. */
    fun browseDirectory(path: String = dirPath.value) {
        val norm = path.trim().ifEmpty { "/ext" }.let { if (it.length > 1) it.trimEnd('/') else it }
        when (transport.value) {
            Transport.BLE -> {
                val b = ble ?: return
                if (!b.isReady) return
                dirLoading.value = true
                b.listDirectory(norm) { res ->
                    dirLoading.value = false
                    res.onSuccess { list ->
                        dirPath.value = norm
                        dirEntries.value = list
                    }.onFailure { err ->
                        push("List $norm failed: ${err.message}")
                    }
                }
            }
            Transport.USB -> if (session != null && !screenMode) queue.offer("$LIST_PREFIX$norm")
            Transport.NONE -> {}
        }
    }

    /** Navigate one folder up in the read-only storage browser. */
    fun browseParent() {
        val cur = dirPath.value
        if (cur == "/ext" || cur == "/int" || cur == "/") return
        val parent = cur.substringBeforeLast('/').ifEmpty { "/ext" }
        browseDirectory(parent)
    }

    /** Read-only preview of a text / `.sub` / `.nfc` / `.rfid` / `.ir` file on the Flipper. */
    fun openFilePreview(path: String) {
        when (transport.value) {
            Transport.BLE -> {
                val b = ble ?: return
                if (!b.isReady) return
                busy.value = true
                b.readFile(path) { res ->
                    busy.value = false
                    res.onSuccess { bytes ->
                        val trunc = bytes.size > MAX_PREVIEW_BYTES
                        val slice = if (trunc) bytes.copyOf(MAX_PREVIEW_BYTES) else bytes
                        val text = slice.decodeToString()
                        filePreview.value = FilePreview(
                            path = path,
                            name = path.substringAfterLast('/'),
                            content = text,
                            truncated = trunc,
                        )
                    }.onFailure { err ->
                        push("Read $path failed: ${err.message}")
                    }
                }
            }
            Transport.USB -> if (session != null && !screenMode) queue.offer("$READ_PREFIX$path")
            Transport.NONE -> {}
        }
    }

    /** Read + parse the Flipper's sub-GHz user settings file (works over both BLE RPC and USB CLI). */
    fun loadSubGhz() {
        when (transport.value) {
            Transport.BLE -> {
                val b = ble ?: return
                if (!b.isReady) return
                busy.value = true
                push("Reading $SUBGHZ_PATH over BLE RPC…")
                b.readFile(SUBGHZ_PATH) { res ->
                    busy.value = false
                    res.onSuccess { bytes ->
                        val parsed = SubGhzSettingsParser.parse(bytes.decodeToString())
                        subghz.value = parsed
                        push("Loaded sub-GHz settings (${parsed.frequencies.size} freqs, ${parsed.hopperFrequencies.size} hopper, ${parsed.customPresets.size} presets)")
                    }.onFailure { err ->
                        val msg = err.message ?: "read failed"
                        if (msg.contains("ERROR_STORAGE_NOT_EXIST")) {
                            subghz.value = SubGhzSettings()
                            push("No setting_user file on SD (ARF/Unleashed custom settings absent)")
                        } else {
                            push("Sub-GHz read failed: $msg")
                        }
                    }
                }
            }
            Transport.USB -> if (session != null && !screenMode) queue.offer(SUBGHZ_SENTINEL)
            Transport.NONE -> {}
        }
    }

    /**
     * Start mirroring the Flipper 128×64 screen over the active transport (BLE RPC preferred; USB RPC fallback).
     */
    fun startScreenMirror() {
        if (state.value != State.CONNECTED || screenMode) return
        when (transport.value) {
            Transport.BLE -> {
                val b = ble ?: return
                if (!b.isReady) return
                resetScreenState()
                screenMode = true
                state.value = State.SCREEN
                push("Starting BLE screen mirror…")
                b.startScreenStream()
            }
            Transport.USB -> {
                resetScreenState()
                screenMode = true
                inputQueue.clear()
                state.value = State.SCREEN
                push("Starting USB screen mirror (RPC)…")
                queue.offer(SCREEN_SENTINEL)
            }
            Transport.NONE -> {}
        }
    }

    /** Stop mirroring; on BLE sends `gui_stop_screen_stream` (keeping BLE RPC alive); on USB exits RPC to CLI. */
    fun stopScreenMirror() {
        if (!screenMode) return
        when (transport.value) {
            Transport.BLE -> {
                resetScreenState()
                ble?.stopScreenStream()
                if (ble?.isReady == true) state.value = State.CONNECTED else state.value = State.DISCONNECTED
                push("BLE screen mirror stopped")
            }
            Transport.USB -> {
                screenMode = false
                push("Stopping USB screen mirror…")
            }
            Transport.NONE -> resetScreenState()
        }
    }

    /**
     * Send a d-pad / OK / Back input while mirroring. Matches ARF: a tap is PRESS→SHORT→RELEASE, a long-press
     * is PRESS→LONG→RELEASE, so firmware views that distinguish them behave correctly.
     */
    fun sendKey(key: Int, type: Int = FlipperRpc.TYPE_SHORT) {
        if (!screenMode) return
        when (transport.value) {
            Transport.BLE -> ble?.sendKey(key, type)
            Transport.USB -> {
                inputQueue.offer(FlipperRpc.buildSendInput(cmdId.getAndIncrement(), key, FlipperRpc.TYPE_PRESS))
                inputQueue.offer(FlipperRpc.buildSendInput(cmdId.getAndIncrement(), key, type))
                inputQueue.offer(FlipperRpc.buildSendInput(cmdId.getAndIncrement(), key, FlipperRpc.TYPE_RELEASE))
            }
            Transport.NONE -> {}
        }
    }

    /** The USB RPC screen-mirror loop, run on the CLI worker thread (sole owner of the USB port). */
    private fun runUsbScreenPump(s: FlipperSession, p: FlipperCdc) {
        runCatching {
            p.write("start_rpc_session\r".toByteArray())
            drainEcho(p, 1000)
            p.write(FlipperRpc.buildStartScreenStream(cmdId.getAndIncrement()))
        }
        val acc = RpcAccumulator()
        var frames = 0L
        while (screenMode && session === s && port === p) {
            while (true) {
                val ev = inputQueue.poll() ?: break
                runCatching { p.write(ev) }
            }
            val chunk = runCatching { p.read(4096) }.getOrDefault(ByteArray(0))
            if (chunk.isNotEmpty()) {
                acc.append(chunk)
                var msg = acc.tryReadMessage()
                while (msg != null) {
                    val r = FlipperRpc.parseMainResponse(msg)
                    if (r.contentField == 22) {
                        val sf = FlipperRpc.parseScreenFrame(r.content)
                        FlipperScreenDecode.decode(sf.data, sf.orientation)?.let { grid ->
                            frames++
                            recordFrame(grid, frames)
                        }
                    }
                    msg = acc.tryReadMessage()
                }
            }
        }
        runCatching {
            p.write(FlipperRpc.buildStopScreenStream(cmdId.getAndIncrement()))
            p.write(FlipperRpc.buildStopSession(cmdId.getAndIncrement()))
            Thread.sleep(150)
            s.handshake()
        }
        resetScreenState()
        if (session === s && port === p) { state.value = State.CONNECTED; push("USB screen mirror stopped") }
    }

    private fun drainEcho(p: FlipperCdc, maxMs: Long) {
        val deadline = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < deadline) {
            val c = runCatching { p.read(512) }.getOrDefault(ByteArray(0))
            if (c.isNotEmpty() && c.contains('\n'.code.toByte())) return
        }
    }

    private fun closeUsbOnly() {
        resetScreenState()
        session = null
        worker?.interrupt(); worker = null
        runCatching { port?.close() }; port = null
    }

    fun disconnect(reason: String = "Disconnected") {
        autoMirrorOnBleReady = false
        val hadBle = transport.value == Transport.BLE || scanningBle.value
        closeUsbOnly()
        if (hadBle) ble?.disconnect(reason)
        busy.value = false
        dirLoading.value = false
        transport.value = Transport.NONE
        state.value = State.DISCONNECTED
        if (!hadBle) push(reason)
    }
}

private typealias FlipperBleCandidateList = List<FlipperBle.Candidate>
