package com.hunt.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import com.hunt.core.detect.Finding
import com.hunt.core.detect.Tier
import com.hunt.core.engine.HuntEngine
import android.util.Log
import com.hunt.core.engine.HuntState
import com.hunt.core.engine.LockedTarget
import com.hunt.core.engine.Mode
import com.hunt.core.engine.Plan
import com.hunt.core.marauder.ActiveRadio
import com.hunt.core.marauder.EspCaptureMode
import com.hunt.core.marauder.UsbRadioChoice
import com.hunt.core.marauder.UsbRadioPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class RadioSettings(val lna: Int = 32, val vga: Int = 30, val amp: Boolean = false)

/** Cross-tab request to jump straight to the Map tab and center/inspect a captured item or coordinate. */
data class MapJumpRequest(
    val deviceId: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val title: String? = null,
    val seq: Long = System.nanoTime(),
)

/** Everything the UI observes, published by the service. */
data class HubState(
    val radio: String = "No HackRF connected",
    val radioOk: Boolean = false,
    val settings: RadioSettings = RadioSettings(),
    val hunt: HuntState? = null,
    val sensors: SensorState = SensorState(),
    val mine: Set<String> = emptySet(),
    val recording: String = "",
    val flashOn: Boolean = true,
    val connLog: List<String> = emptyList(),
    val drops: Int = 0,
    val companion: Boolean = false,
    /** HackRF long-range Bluetooth mode is on, last decoded advert time, decoded packet counts, active channel & AGC. */
    val bleHackrf: Boolean = false,
    val hackrfBleLastMs: Long = 0L,
    val hackrfBlePackets: Long = 0L,
    val hackrfBleCodedPackets: Long = 0L,
    val hackrfBleChannel: Int = 37,
    val hackrfBleChannelLock: Int = 0,
    val hackrfBleAutoAgc: Boolean = true,
    val hackrfBleAgcText: String = "",
    /** Scope tab: the scan running now (Scope enum name), or null. */
    val scope: String? = null,
    /** Radio health: sweeps (or IQ blocks) per second, seconds since the last one (-1 = no radio), watchdog reopen count. */
    val dataRate: Float = 0f,
    val dataAgeS: Int = -1,
    val wdResets: Int = 0,
    /** Phone battery % (-1 unknown) and whether it is charging: OTG radios drop when the phone runs low. */
    val battery: Int = -1,
    val charging: Boolean = false,
    val recLowSpace: Boolean = false,
    /** Listen: the frequency being played (MHz, 0 = not listening), its mode and channel level (dB full scale). */
    val listenMHz: Double = 0.0,
    val listenAm: Boolean = false,
    val listenDb: Int = -99,
    val listenOpen: Boolean = false,
    /** IQ capture in progress: seconds left (0 = none), and the last finished capture's file name. */
    val iqLeftS: Int = 0,
    val iqLast: String = "",
    /** What the tuned signal looks like (classifier on the live IQ; a hint, never used for alerts), or "". */
    val listenLooks: String = "",
    val bookmarks: List<String> = emptyList(),
    val offlineMap: Boolean = false,
    val classicScan: Boolean = false,
    /** Active USB-OTG radio (strictly one at a time: NONE, HACKRF, or ESP32) and user preference. */
    val activeRadio: ActiveRadio = ActiveRadio.NONE,
    val usbRadioChoice: UsbRadioChoice = UsbRadioChoice.AUTO,
    val hackrfPresent: Boolean = false,
    val espPresent: Boolean = false,
    val espConnected: Boolean = false,
    val espCaptureMode: EspCaptureMode = EspCaptureMode.WIFI,
    val espHasGps: Boolean? = null,
    val espApCount: Int = 0,
    val espBleCount: Int = 0,
    val espRunning: String? = null,
    /** Live 1090 MHz ADS-B aircraft tracked by HackRF (time-sliced in All mode or continuous in Aircraft scope). */
    val aircraft: List<com.hunt.core.adsb.Aircraft> = emptyList(),
    val adsbHackrf: Boolean = false,
    val adsbInAll: Boolean = true,
    val adsbMessages: Long = 0L,
    val adsbLastMs: Long = 0L,
) {
    /** True when either the HackRF or ESP32 USB radio is actively connected and talking. */
    val usbOk: Boolean get() = radioOk || espConnected
}

/** Process-wide hub between the service (producer) and the UI (consumer). */
object Hub {
    val state = MutableStateFlow(HubState())
    /** Full-screen flash request (newest alert that deserves it); the UI clears it. */
    val flash = MutableStateFlow<Finding?>(null)
    val engine = HuntEngine()
    @Volatile var settings = RadioSettings()
    @Volatile var service: HuntService? = null
    @Volatile var store: Store? = null
    /** The persistent capture map (Wi-Fi / Bluetooth / cells / events with positions). */
    @Volatile var map: MapStore? = null
    fun now() = System.currentTimeMillis() / 1000.0

    // Restarting a sweep blocks (control transfers + waiting for the reader thread): never on the UI thread.
    fun setMode(m: Mode) { engine.setMode(m, now()); service?.replanAsync() }
    fun setRadio(s: RadioSettings) {
        val changed = s != settings
        settings = s
        if (changed) engine.onGainChanged()
        service?.replanAsync()
    }
    fun lock(t: LockedTarget?) = engine.lockTarget(t)
    fun clearTrackDf() = engine.clearDirectionSamples()
    /** Bumped to ask the UI to show the Track tab. */
    val goTrack = MutableStateFlow(0)
    /** Bumped to ask the UI to show the Alerts tab (e.g. when tuning HackRF Listen from Flipper). */
    val goAlerts = MutableStateFlow(0)
    /** Set to an ICAO hex to jump straight to the Map tab centered on that live aircraft. */
    val goMapAircraft = MutableStateFlow<String?>(null)
    /** Set to jump straight to the Map tab centered on a specific captured device or coordinate. */
    val goMapTarget = MutableStateFlow<MapJumpRequest?>(null)
    /** Live 1090 MHz ADS-B aircraft tracker (decodes DF17/DF18 position, velocity, callsign, police/mil & orbit detection). */
    val adsb = com.hunt.core.adsb.AdsbTracker()
    /** Field diagnostics: rolling log of distinct raw BLE adverts heard, exportable to pin down real signatures. */
    val bleRawLog = BleRawLog()
    /** Passive radar: direction of each Bluetooth device from level vs heading (see RadarTracker). */
    val radar = com.hunt.core.engine.RadarTracker()
    /** Where each Bluetooth device was heard, for the radar's signal chart. */
    val locate = com.hunt.core.engine.LocateTracker()
    /** Real-time BLE pairing-flood, Axon activation burst, and packet-cadence analyzer. */
    val cadence = com.hunt.core.detect.BleCadenceAnalyzer()
    /** Serving-cell RAT downgrade & stationary cell-jump watcher. */
    val cellWatch = com.hunt.core.detect.CellDowngradeWatch()
    /** Number of custom user-imported RSI-1 fingerprint rules currently overlaid. */
    val userSigCount = MutableStateFlow(0)
    /** Track a Bluetooth / Wi-Fi device by the phone's own signal strength. */
    fun trackRadio(id: String, label: String) { lock(LockedTarget("radio-$id", label, 0.0, 0.0, radioId = id)); goTrack.value++ }
    fun toggleMine(id: String) {
        val had = id in engine.mine || id.lowercase() in engine.mine || id.uppercase() in engine.mine
        if (had) engine.unmarkMine(id) else engine.markMine(id)
        store?.setMine(engine.mine.toSet())
    }
    fun setFlash(on: Boolean) { store?.flash = on }
    /** Long-range Bluetooth: the HackRF decodes Bluetooth instead of sweeping (drone / cell sweeps pause). */
    @Volatile var bleHackrf = false
    /** 0 = auto hop 37/38/39, or pin 37 / 38 / 39 (Ch 39 = 2480 MHz, cleanest with zero Wi-Fi overlap). */
    @Volatile var bleChannelLock = 0; private set
    /** Auto-AGC in Long-Range BLE: enables +14 dB RF amp & high LNA/VGA and backs down automatically on ADC clipping. */
    @Volatile var bleAutoAgc = true; private set
    fun setBleChannelLock(ch: Int) { bleChannelLock = if (ch in 37..39) ch else 0 }
    fun setBleAutoAgc(on: Boolean) { bleAutoAgc = on; if (bleHackrf) service?.replanAsync() }
    /** Dedicated 1090 MHz ADS-B aircraft radar: the HackRF listens continuously at 1090 MHz 2 Msps. */
    @Volatile var adsbHackrf = false
    /** Listen (analog voice / OOK): the HackRF leaves the sweep and plays this frequency until stopped. 0 = off. */
    @Volatile var listenMHz = 0.0
    @Volatile var listenAmOverride: Boolean? = null
    fun listen(mhz: Double, amOverride: Boolean? = null) {
        Video.offForOtherMode()
        listenMHz = mhz
        listenAmOverride = amOverride
        service?.replanAsync()
    }
    fun listenFromExternalTab(mhz: Double, amOverride: Boolean? = null) {
        listen(mhz, amOverride)
        goAlerts.value++
    }
    fun toggleListenModulation() {
        if (listenMHz <= 0.0) return
        val cur = listenIsAm(listenMHz)
        listenAmOverride = !cur
        service?.replanAsync()
    }
    fun stepListenKhz(deltaKhz: Double) {
        if (listenMHz <= 0.0) return
        val next = (listenMHz + deltaKhz / 1000.0).coerceIn(1.0, 6000.0)
        listenMHz = next
        service?.replanAsync()
    }
    fun stopListen() { listenMHz = 0.0; listenAmOverride = null; service?.replanAsync() }
    /** While listening: save [seconds] of raw IQ (signed 8-bit I/Q, 2 Msps, ~4 MB/s) + a SigMF description. */
    fun recordIq(seconds: Int) { service?.startIqCaptureAsync(seconds) }
    fun toggleBookmark(mhz: Double) { store?.toggleBookmark("%.4f".format(java.util.Locale.US, mhz)) }
    fun setOfflineMap(on: Boolean) { store?.offlineMap = on }
    fun setClassicScan(on: Boolean) { store?.btClassicScan = on; service?.let { ClassicScanner.setEnabled(it, on) } }
    fun setAdsbInAll(on: Boolean) { store?.adsbInAll = on; service?.replanAsync() }
    /** Airband (108-137) and OOK ISM (315/433.92) default to AM; voice LMR defaults to NFM; user override wins. */
    fun listenIsAm(mhz: Double): Boolean = listenAmOverride ?: com.hunt.core.detect.RfPresets.defaultAm(mhz)
    /** What the HackRF sweeps (All / Drones / Cells / Room); also leaves long-range Bluetooth & dedicated ADS-B modes. */
    fun watch(m: Mode) { Video.offForOtherMode(); bleHackrf = false; adsbHackrf = false; scope = null; listenMHz = 0.0; listenAmOverride = null; setMode(m) }
    /** The Scope tab's running scan (name), or null. Set by startScope; any other mode change clears it. */
    @Volatile var scope: String? = null
    /** Scoped scan: the HackRF looks only for this (its own bands, long-range Bluetooth, or continuous 1090 MHz ADS-B). */
    fun startScope(name: String, mode: Mode?, hackrfBle: Boolean, hackrfAdsb: Boolean = false) {
        Video.offForOtherMode()
        listenMHz = 0.0
        when {
            hackrfAdsb -> { setMode(Mode.ALL); dedicatedAdsb(true) }
            hackrfBle -> { setMode(Mode.ALL); longRangeBle(true) }
            else -> watch(mode ?: Mode.ALL)
        }
        scope = name
    }
    /** Lock onto an alert and open the Track tab (routes phone-radio BLE/Wi-Fi findings to RSSI track, RF findings to HackRF). */
    fun trackFinding(f: Finding) {
        val isPhoneRadio = f.deviceId.isNotEmpty() && (
            f.freqMHz == 0.0 ||
                f.fingerprintId.startsWith("ble:") ||
                f.fingerprintId.startsWith("wifi:") ||
                f.fingerprintId.startsWith("rid:") ||
                f.kind in setOf("police_ble", "safety_ble", "emergency_vehicle", "camera_glasses", "camera_wifi_ap", "drone_wifi", "alpr_camera", "gunshot_sensor", "follower")
            )
        if (isPhoneRadio) {
            trackRadio(f.deviceId, f.title)
        } else {
            lock(LockedTarget(f.key, f.title, f.freqMHz, when { f.kind.startsWith("cell_n") -> 0.4; f.kind in setOf("gov_radio", "uhf_cb", "vhf_radio") -> 0.3; else -> 20.0 }))
            goTrack.value++
        }
    }
    fun clearMine() { engine.mine.clear(); store?.setMine(emptySet()) }
    fun longRangeBle(on: Boolean) { bleHackrf = on; if (on) { Video.offForOtherMode(); adsbHackrf = false; listenMHz = 0.0 }; service?.replanAsync() }
    fun dedicatedAdsb(on: Boolean) { adsbHackrf = on; if (on) { Video.offForOtherMode(); bleHackrf = false; listenMHz = 0.0 }; service?.replanAsync() }
    /** Video took the HackRF: listen / long-range BLE / dedicated ADS-B / scoped sweep stop (they resume as normal sweeping after). */
    fun clearOtherHackRfModes() { listenMHz = 0.0; listenAmOverride = null; bleHackrf = false; adsbHackrf = false; scope = null }
    fun showAircraftOnMap(icao: String) { goMapAircraft.value = icao }
    fun showDeviceOnMap(deviceId: String, title: String? = null) {
        goMapTarget.value = MapJumpRequest(deviceId = deviceId, title = title)
    }
    fun showCoordOnMap(lat: Double, lon: Double, title: String? = null) {
        goMapTarget.value = MapJumpRequest(lat = lat, lon = lon, title = title)
    }
    /** Companion on: the PortaPack stays in Mayhem and gets the phone's time + GPS. Off: switch it to HackRF as before. */
    fun setCompanion(on: Boolean) { store?.companion = on; service?.let { s -> s.scopeLaunchConnect() } }
    /** Switch preferred USB radio (Auto / HackRF / ESP32) — strictly one active at a time. */
    fun setUsbRadioChoice(choice: UsbRadioChoice) { store?.usbRadio = choice.name; service?.scopeLaunchConnect() }
    /** Choose what the ESP32 passively captures for Map / Wardrive when it is the active USB radio. */
    fun setEspCaptureMode(mode: EspCaptureMode) { store?.espCaptureMode = mode.name; Esp.setCaptureMode(mode) }

    /** Kinds that get the full-screen flash (strong, specific evidence only). */
    fun flashWorthy(f: Finding) = when (f.kind) {
        "police_ble", "fire_ble", "ambulance_ble", "emergency_vehicle", "follower", "ble_spam" -> true
        "gov_radio", "safety_ble", "military_ble", "surveillance_hub", "camera_wifi_ap", "surveillance_kit",
        "camera_glasses", "cell_downgrade", "cell_narrow", "cell_overload",
        "drone_link", "fpv_video", "camera_analog",
        "aircraft_police", "aircraft_military", "aircraft_orbit",
        "hpm_pulse", "rf_frontend_shock",
        "deauth_attack", "wifi_pineapple" -> f.tier == Tier.LOUD
        else -> false
    }
}

class HuntService : Service() {
    // Without a handler, an exception in any launched coroutine would crash the whole app.
    private val crashGuard = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        Log.e("Hunt", "background task failed", e)
        runCatching { logConn("internal error (kept running): ${e.javaClass.simpleName}: ${e.message}") }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashGuard)
    @Volatile private var hackrf: HackRf? = null
    @Volatile private var plan: Plan? = null
    // Close-range Track: gain steps taken (amp off, then LNA -8 dB, then VGA -6 dB each); reset on lock change.
    private var trackCut = 0
    private var trackCutAt = 0.0
    private var trackKey: String? = null
    private var lastTrackRec = 0.0

    private fun effectiveGain(st: RadioSettings, steps: Int): RadioSettings {
        var lna = st.lna; var vga = st.vga; var amp = st.amp; var c = steps
        if (c > 0 && amp) { amp = false; c-- }
        while (c > 0 && lna > 0) { lna = maxOf(0, lna - 8); c-- }
        while (c > 0 && vga > 0) { vga = maxOf(0, vga - 6); c-- }
        return RadioSettings(lna = lna, vga = vga, amp = amp)
    }
    private fun cutDb(st: RadioSettings, e: RadioSettings) = (st.lna - e.lna) + (st.vga - e.vga) + (if (st.amp && !e.amp) 11 else 0)

    /** Called every tick: turn the gain down while a tracked HackRF target is near full scale. */
    private fun trackGain(now: Double) {
        val lt = Hub.engine.lockedNow()
        if (lt?.key != trackKey) { trackKey = lt?.key; trackCut = 0 }          // new/no target: user's gain (replan follows)
        if (lt == null || lt.radioId != null || hackrf == null) return
        if (now - trackCutAt < 3.0 || !Hub.engine.trackNeedsLessGain(now)) return
        val st = Hub.settings
        val before = effectiveGain(st, trackCut)
        val after = effectiveGain(st, trackCut + 1)
        if (after == before) return                                           // already at minimum
        trackCut++; trackCutAt = now
        Hub.engine.setTrackGainCut(cutDb(st, after))
        logConn("track: close range, gain -> LNA ${after.lna} VGA ${after.vga}${if (after.amp) " amp" else ""}")
        replan(force = true)
    }
    // Written from the USB receiver, the sweep thread, the companion job and the tick loop.
    @Volatile private var radioText = "No USB radio — plug in HackRF or ESP32"
    @Volatile private var radioOk = false
    @Volatile private var activeRadio = ActiveRadio.NONE
    @Volatile private var hackrfPresent = false
    @Volatile private var espPresent = false
    private lateinit var sensors: Sensors
    private lateinit var store: Store
    private var recorder: Recorder? = null
    private var wake: android.os.PowerManager.WakeLock? = null
    private val watchdog = com.hunt.core.engine.RadioWatchdog()

    // Connection diagnostics: every attach / detach / error, so drops can be told apart (power/cable vs software).
    private val connLog = java.util.ArrayDeque<String>()
    @Volatile private var drops = 0
    private val timeFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
    fun logConn(msg: String) = synchronized(connLog) {
        connLog.addFirst("${timeFmt.format(java.util.Date())}  $msg")
        while (connLog.size > 40) connLog.removeLast()
        Log.i("Hunt", "conn: $msg")
    }
    fun connLogSnapshot(): List<String> = synchronized(connLog) { connLog.toList() }

    private val usbEvents = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == ACTION_USB_PERM) {
                val granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (granted) {
                    permDenialBackoffMs = 8_000L
                    logConn("USB permission granted")
                    connectAsync()
                } else {
                    permDenialBackoffMs = 30_000L
                    lastPermAsk = android.os.SystemClock.elapsedRealtime()
                    logConn("USB permission declined — backing off 30 s")
                }
                return
            }
            val dev: android.hardware.usb.UsbDevice? = if (Build.VERSION.SDK_INT >= 33)
                i.getParcelableExtra(UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
            else @Suppress("DEPRECATION") i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            if (dev == null) return
            if (Ch34x.isCh34x(dev)) {
                when (i.action) {
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        logConn("ESP32 Marauder detached")
                        scope.launch(Dispatchers.IO) {
                            Esp.disconnect("ESP32 detached")
                            runCatching { connect() }
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        logConn("ESP32 Marauder attached")
                        scope.launch(Dispatchers.IO) { runCatching { connect() } }
                    }
                }
                return
            }
            if (dev.vendorId != HackRf.VID) return
            val what = if (dev.productId == HackRf.PID_HACKRF_ONE) "HackRF" else "PortaPack (Mayhem)"
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (dev.productId == HackRf.PID_HACKRF_ONE && hackrf != null) {
                        drops++
                        logConn("$what DISCONNECTED (USB link lost — usually power or cable)")
                        radioOk = false
                        radioText = "HackRF disconnected — reconnecting… ($drops drop${if (drops == 1) "" else "s"})"
                        // close() waits for the reader thread: off the main thread (receivers run on it)
                        scope.launch(Dispatchers.IO) {
                            synchronized(this@HuntService) { hackrf?.close(); hackrf = null; plan = null }
                            Hub.engine.onRadioReset()
                            runCatching { connect() }
                        }
                    } else logConn("$what detached")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> { logConn("$what attached"); scope.launch(Dispatchers.IO) { runCatching { connect() } } }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        Hub.service = this
        store = Store(this); Hub.store = store
        Esp.captureMode.value = runCatching { EspCaptureMode.valueOf(store.espCaptureMode) }.getOrDefault(EspCaptureMode.WIFI)
        Hub.engine.mine.addAll(store.mine())
        runCatching { UserSignatures.loadIntoDb(this) }.onFailure { Log.w("Hunt", "user signatures load failed", it) }
        runCatching { CameraPoiStore.load(this) }.onFailure { Log.w("Hunt", "camera POIs load failed", it) }
        sensors = Sensors(this)
        startForegroundCompat()
        // Keep sweeping with the screen off (walks): partial wake lock while the service runs.
        wake = getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "hunt:scan").apply { setReferenceCounted(false); acquire() }
        val rec = runCatching { Recorder(this) }.getOrNull()
        rec?.enabled = store.record
        recorder = rec
        val map = runCatching { MapStore(this, rec?.dir?.name) }.getOrNull()
        Hub.map = map
        Hub.engine.onAlert = { f -> alert(f) }
        Hub.engine.onLog = { e -> rec?.event(e); runCatching { map?.event(e) } }
        sensors.onLocation = { l -> rec?.location(Hub.now(), l); map?.fix(Hub.now(), l) }
        sensors.onUrgentSighting = { r ->
            val now = Hub.now()
            rec?.radio(now, r.source, r.id, r.kind, r.rssi, r.label)
            scope.launch { Hub.engine.onPhoneRadios(now, listOf(r)) }
        }
        sensors.onSightings = { list ->
            val now = Hub.now()
            for (r in list) rec?.radio(now, r.source, r.id, r.kind, r.rssi, r.label)
            val s = sensors.state.value
            // The recorder also keeps every unidentified Wi-Fi network and every cell (walks were missing them).
            for (w in s.wifi) if (w.kind == null && w.rid == null && w.bssid.isNotEmpty()) rec?.radio(now, "wifi", w.bssid, "ap", w.rssi, w.ssid)
            for (c in s.cells) MapStore.cellId(c)?.let { rec?.radio(now, "cell", it, c.rat, c.dbm, "${com.hunt.core.map.MapAgg.network(c.mccMnc)} ${c.rat}") }
            runCatching { map?.observe(now, s.location, s, Hub.engine.mine.toSet()) }.onFailure { Log.e("Hunt", "map observe failed", it) }
            scope.launch { Hub.engine.onPhoneRadios(now, list) }
        }
        sensors.start()
        // Opt-in Bluetooth Classic (BR/EDR) inquiry — feeds classified Classic devices into the engine
        // and the recorder, same path as BLE/Wi-Fi sightings.
        ClassicScanner.onSightings = { list ->
            val now = Hub.now()
            for (r in list) recorder?.radio(now, r.source, r.id, r.kind, r.rssi, r.label)
            runCatching { map?.observeClassic(now, sensors.state.value.location, ClassicScanner.devices.value, Hub.engine.mine.toSet()) }
            scope.launch { Hub.engine.onPhoneRadios(now, list) }
        }
        runCatching { ClassicScanner.setEnabled(this, store.btClassicScan) }
        val f = android.content.IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERM)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbEvents, f, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(usbEvents, f)
        connectAsync()   // opening the HackRF + starting a sweep blocks: not on the main thread
        scope.launch(Dispatchers.IO) {
            var tick = 0
            var lastTickErr = 0L
            var rate = 0f
            var rateAt = android.os.SystemClock.elapsedRealtime()
            var battery = -1
            var charging = false
            var lastWifiRef: List<WifiNet>? = null
            var lastBleRef: List<BleDev>? = null
            var lastEspEngineT = 0.0
            while (isActive) {
                // One bad tick (sensor glitch, engine bug) must not end the loop: the UI would freeze and
                // auto-reconnect would stop for the rest of the session.
                try {
                    if (tick++ % 5 == 0) runCatching { connect() }   // re-enumeration, unplug/replug & one-at-a-time USB arbitration
                    val monoMs = android.os.SystemClock.elapsedRealtime()
                    val nowMs = System.currentTimeMillis()
                    if (hackrf == null) { watchdog.closed(); if (audio != null) { stopAudio(); listening = 0.0 } }
                    // Attached but silent (bytes that never become sweeps, wedged firmware): close it; the line above reopens.
                    if (watchdog.shouldReset(monoMs)) {
                        logConn("watchdog: no data from the HackRF — reopening (reset ${watchdog.resets})")
                        synchronized(this@HuntService) {
                            hackrf?.let { h -> runCatching { h.close() }; hackrf = null; plan = null; bleRx = false; adsbRxMode = false; videoKey = null; Video.stopDecode()
                                radioOk = false; radioText = "HackRF stalled — reopening…" }
                        }
                        Hub.engine.onRadioReset()
                    }
                    if (monoMs - rateAt >= 2000) { rate = watchdog.takeCount() * 1000f / (monoMs - rateAt); rateAt = monoMs }
                    if (tick % 25 == 1) runCatching {
                        registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { b ->
                            val lvl = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1); val sc = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
                            battery = if (lvl >= 0 && sc > 0) lvl * 100 / sc else -1
                            charging = b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
                        }
                    }

                    val s = sensors.state.value
                    s.location?.let { Hub.engine.location = it }
                    Hub.engine.headingDeg = s.headingDeg
                    // Live BLE samples are fed directly by Sensors.ingest(); only prune stale radar entries here.
                    Hub.radar.prune(nowMs)
                    if (s.wifi !== lastWifiRef) {
                        Hub.engine.setKnownWifi(s.wifi.map { it.centreMHz to it.widthMHz })
                    }
                    if (s.wifi !== lastWifiRef || s.ble !== lastBleRef) {
                        lastWifiRef = s.wifi
                        lastBleRef = s.ble
                        val recentMs = nowMs - 30_000
                        Hub.engine.setRoomContext(
                            s.wifi.map { com.hunt.core.detect.ApSeen(it.centreMHz, it.widthMHz, it.ssid, it.vendor, it.rssi, camera = it.kind == "camera") },
                            s.ble.filter { it.phone != null && it.lastSeen >= recentMs && it.addr !in Hub.engine.mine && it.addr.lowercase() !in Hub.engine.mine }
                                .map { com.hunt.core.detect.NearPhone(it.phone!!, it.rssi) })
                    }
                    Hub.engine.setPhoneTransmitting(!s.airplane && s.mobileData)
                    // ESP32 Marauder board (when it is the active USB radio): fuse its unthrottled 2.4 GHz Wi-Fi / BLE
                    // captures into MapStore, Recorder, live SensorState, and HuntEngine alerts.
                    var publishedSensors = s
                    if (activeRadio == ActiveRadio.ESP32 && Esp.connected()) {
                        val now = Hub.now()
                        val espLoc = Esp.espGps()
                        val bestLoc = espLoc ?: s.location
                        if (espLoc != null && s.location == null) {
                            Hub.engine.location = espLoc
                            rec?.location(now, espLoc)
                            map?.fix(now, espLoc)
                        }
                        val espWifi = Esp.recentWifi()
                        val espBle = Esp.recentBle()
                        if (espWifi.isNotEmpty() || espBle.isNotEmpty()) {
                            runCatching { map?.observeEsp(now, bestLoc, espWifi, espBle, Hub.engine.mine.toSet()) }
                                .onFailure { Log.e("Hunt", "esp map observe failed", it) }
                            for (w in espWifi) rec?.radio(now, "wifi", w.bssid, w.kind ?: "ap", w.rssi, w.ssid)
                            for (b in espBle) rec?.radio(now, "ble", b.id, b.kind, b.rssi, b.label)
                            publishedSensors = mergeEspIntoSensors(s, espWifi, espBle)
                        }
                        if (now - lastEspEngineT >= 2.0) {
                            lastEspEngineT = now
                            val espSeen = Esp.engineSightings()
                            if (espSeen.isNotEmpty()) scope.launch { Hub.engine.onPhoneRadios(now, espSeen) }
                        }
                        for (espFinding in Esp.drainAlerts()) {
                            Hub.engine.ingestFinding(espFinding, now)
                        }
                    }
                    trackGain(Hub.now())
                    replan(force = false)
                    val recText = rec?.let { r ->
                        r.failure?.let { "Recording stopped: $it" }
                            ?: if (!r.enabled) "Recording off"
                            else if (r.lowSpace) "Sweep recording paused: under 100 MB free (events still saved)"
                            else "Recording · ${r.dir.name} · ${r.bytes / 1_000_000} MB"
                    } ?: ""
                    val choice = runCatching { UsbRadioChoice.valueOf(store.usbRadio) }.getOrDefault(UsbRadioChoice.AUTO)
                    val espSt = Esp.status.value
                    val espUp = activeRadio == ActiveRadio.ESP32 && Esp.connected()
                    val displayRadio = when {
                        radioOk -> radioText
                        espUp -> buildString {
                            append("ESP32")
                            espSt.runningCmd?.let { cmdId ->
                                val title = com.hunt.core.marauder.MarauderCommands.byId[cmdId]?.title ?: cmdId
                                append(" · ").append(title)
                            } ?: append(" · ready")
                            val aps = Esp.totalWifiSeen()
                            if (aps > 0) append(" · $aps APs")
                        }
                        activeRadio == ActiveRadio.ESP32 -> "ESP32 connecting…"
                        else -> radioText
                    }
                    val nowS = Hub.now()
                    val liveAircraft = Hub.adsb.snapshot(nowS)
                    if (liveAircraft.isNotEmpty() && tick % 5 == 0) {
                        runCatching { map?.observeAircraft(nowS, liveAircraft) }
                    }
                    Hub.state.value = HubState(displayRadio, radioOk, Hub.settings, Hub.engine.snapshot(nowS), publishedSensors,
                        Hub.engine.mine.toSet(), recText, store.flash, connLogSnapshot(), drops, companion = store.companion,
                        bleHackrf = Hub.bleHackrf, hackrfBleLastMs = sensors.lastHackRfAdvert,
                        hackrfBlePackets = sensors.hackRfPackets, hackrfBleCodedPackets = sensors.hackRfCodedPackets,
                        hackrfBleChannel = sensors.hackRfChannel, hackrfBleChannelLock = Hub.bleChannelLock,
                        hackrfBleAutoAgc = Hub.bleAutoAgc, hackrfBleAgcText = bleAgcText,
                        scope = Hub.scope,
                        dataRate = if (hackrf != null) rate else 0f, dataAgeS = watchdog.silentMs(monoMs).let { if (it < 0) -1 else (it / 1000).toInt() },
                        wdResets = watchdog.resets, battery = battery, charging = charging, recLowSpace = rec?.lowSpace == true,
                        listenMHz = if (listening != 0.0) (if (listenTuned != 0.0) listenTuned else listening) else 0.0,
                        listenAm = listenAmNow, listenDb = listenDb, listenOpen = listenOpen,
                        listenLooks = listenLooks, bookmarks = store.bookmarks(), offlineMap = store.offlineMap, classicScan = store.btClassicScan,
                        iqLeftS = ((iqLeft + com.hunt.core.dsp.ChannelRx.FS * 2 - 1) / (com.hunt.core.dsp.ChannelRx.FS * 2)).toInt(), iqLast = iqLast,
                        activeRadio = activeRadio, usbRadioChoice = choice, hackrfPresent = hackrfPresent, espPresent = espPresent,
                        espConnected = espUp, espCaptureMode = Esp.captureMode.value, espHasGps = espSt.hasGps,
                        espApCount = Esp.totalWifiSeen(), espBleCount = Esp.totalBleSeen(), espRunning = espSt.runningCmd,
                        aircraft = liveAircraft, adsbHackrf = Hub.adsbHackrf, adsbInAll = store.adsbInAll,
                        adsbMessages = Hub.adsb.totalMessages, adsbLastMs = adsbLastMs)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val now = System.currentTimeMillis()
                    if (now - lastTickErr > 10_000) { lastTickErr = now; logConn("internal error (kept running): ${e.javaClass.simpleName}: ${e.message}") }
                    Log.e("Hunt", "tick failed", e)
                }
                delay(400)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()   // refresh FGS types once runtime permissions (e.g. location) are granted
        if (intent?.action == ACTION_CONNECT) connectAsync()
        return START_STICKY
    }

    fun connectAsync() { scope.launch(Dispatchers.IO) { connect() } }

    /** Restart the sweep for the current mode/settings off the calling (UI) thread. */
    fun replanAsync() { scope.launch(Dispatchers.IO) { replan(force = true) } }

    private var lastPermAsk = 0L
    private var permDenialBackoffMs = 8_000L
    private var lastSwitch = 0L
    @Volatile private var switching = false

    private fun askPermission(usb: UsbManager, dev: android.hardware.usb.UsbDevice) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastPermAsk < permDenialBackoffMs) return            // don't stack system dialogs
        lastPermAsk = now
        val permIntent = Intent(ACTION_USB_PERM).setPackage(packageName)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, 0, permIntent, flags)
        usb.requestPermission(dev, pi)
    }

    /** Merge live ESP32 Wi-Fi / BLE captures into SensorState without downgrading phone WPS/IE or raw BLE details. */
    private fun mergeEspIntoSensors(
        base: SensorState,
        espWifi: List<com.hunt.core.marauder.EspWifiCapture>,
        espBle: List<com.hunt.core.marauder.EspBleCapture>,
    ): SensorState {
        val wifiByBssid = LinkedHashMap<String, WifiNet>(base.wifi.size + espWifi.size)
        for (w in base.wifi) wifiByBssid[w.bssid.lowercase()] = w
        for (ew in espWifi) {
            val k = ew.bssid.lowercase()
            val cur = wifiByBssid[k]
            if (cur == null) {
                wifiByBssid[k] = WifiNet(
                    ssid = ew.ssid, bssid = ew.bssid, centreMHz = ew.freqMHz, widthMHz = 20.0, rssi = ew.rssi,
                    kind = ew.kind, label = ew.label, vendor = ew.vendor, rid = null,
                    ident = "ESP32 · ch${ew.channel}", rule = ew.rule, seenMs = ew.seenMs,
                )
            } else if (ew.seenMs > cur.seenMs) {
                // Keep richer phone WPS/IE & 5 GHz width, refresh RSSI/timestamp from unthrottled ESP capture.
                wifiByBssid[k] = cur.copy(
                    ssid = cur.ssid.ifEmpty { ew.ssid },
                    rssi = ew.rssi,
                    seenMs = ew.seenMs,
                    vendor = cur.vendor ?: ew.vendor,
                )
            }
        }
        val bleByAddr = LinkedHashMap<String, BleDev>(base.ble.size + espBle.size)
        for (d in base.ble) bleByAddr[d.addr.lowercase()] = d
        for (eb in espBle) {
            val k = eb.id.lowercase()
            if (k !in bleByAddr) {
                bleByAddr[k] = BleDev(
                    addr = eb.id, kind = eb.kind, label = eb.label, rssi = eb.rssi, lastSeen = eb.seenMs,
                    detail = eb.detail, vendor = eb.vendor,
                    group = com.hunt.core.map.MapAgg.bleGroupFor(eb.kind, eb.label),
                )
            }
        }
        return base.copy(
            wifi = wifiByBssid.values.sortedByDescending { it.rssi },
            ble = bleByAddr.values.sortedByDescending { it.rssi },
        )
    }

    private fun closeHackRfLocked() {
        companionJob?.cancel(); companionJob = null
        hackrf?.let { h ->
            runCatching { h.close() }
            hackrf = null; plan = null; bleRx = false; adsbRxMode = false
            Hub.engine.onRadioReset()
        }
        if (videoKey != null) { videoKey = null; Video.stopDecode() }
        if (audio != null) { stopAudio(); listening = 0.0 }
        radioOk = false
    }

    @Synchronized
    fun connect() {
        val usb = getSystemService(Context.USB_SERVICE) as UsbManager
        val hackrfDev = usb.deviceList.values.firstOrNull { HackRf.isHackRf(it) }
        val ppDev = usb.deviceList.values.firstOrNull { PortaPack.isMayhem(it) }
        val hasHackrf = hackrfDev != null || ppDev != null
        val hasEsp = BuildConfig.HAS_ESP && usb.deviceList.values.any { Ch34x.isCh34x(it) }
        hackrfPresent = hasHackrf
        espPresent = hasEsp

        val choice = if (::store.isInitialized) {
            runCatching { UsbRadioChoice.valueOf(store.usbRadio) }.getOrDefault(UsbRadioChoice.AUTO)
        } else UsbRadioChoice.AUTO
        val target = UsbRadioPolicy.resolve(choice, hasHackrf, hasEsp, activeRadio)

        when (target) {
            ActiveRadio.NONE -> {
                if (hackrf != null || companionJob?.isActive == true) closeHackRfLocked()
                if (Esp.isActive()) Esp.disconnect("No active USB radio")
                activeRadio = ActiveRadio.NONE
                radioOk = false
                radioText = when {
                    !BuildConfig.HAS_ESP -> "No HackRF — plug in via USB-OTG"
                    choice == UsbRadioChoice.HACKRF -> "HackRF mode — plug in HackRF via USB-OTG"
                    choice == UsbRadioChoice.ESP32 -> "ESP32 mode — plug in ESP32 via USB-OTG"
                    else -> "No USB radio — plug in HackRF or ESP32"
                }
                return
            }
            ActiveRadio.ESP32 -> {
                if (hackrf != null || companionJob?.isActive == true) {
                    logConn("Switching USB radio: HackRF -> ESP32")
                    closeHackRfLocked()
                }
                activeRadio = ActiveRadio.ESP32
                radioOk = false
                if (!Esp.isActive()) Esp.connect(this)
                return
            }
            ActiveRadio.HACKRF -> {
                if (Esp.isActive()) {
                    logConn("Switching USB radio: ESP32 -> HackRF")
                    Esp.disconnect("Switched to HackRF")
                }
                activeRadio = ActiveRadio.HACKRF
                if (hackrf != null) return
                val dev = hackrfDev
                if (dev == null) {
                    val pp = ppDev!!
                    radioOk = false
                    if (!usb.hasPermission(pp)) { radioText = "PortaPack found — tap Allow"; askPermission(usb, pp); return }
                    if (store.companion) { startCompanion(usb, pp); return }
                    val now = System.currentTimeMillis()
                    if (switching || now - lastSwitch < 20000) { radioText = "Switching PortaPack to HackRF mode…"; return }
                    lastSwitch = now
                    switching = true
                    radioText = "Switching PortaPack to HackRF mode…"
                    scope.launch(Dispatchers.IO) {                     // blocking serial I/O: never on the main thread
                        val err = runCatching { PortaPack.switchToHackRfMode(usb, pp) { logConn(it) } }.getOrElse { "error ${it.message}" }
                        if (err != null) { logConn("PortaPack: $err"); radioText = "PortaPack: $err — pick HackRF in the Mayhem menu" }
                        switching = false
                    }
                    return
                }
                if (!usb.hasPermission(dev)) {
                    radioText = "Tap Allow to use the HackRF"
                    askPermission(usb, dev)
                    return
                }
                val h = HackRf(usb, dev)
                if (!h.open()) { radioText = "Could not open the HackRF"; logConn("open failed"); return }
                hackrf = h
                watchdog.opened(android.os.SystemClock.elapsedRealtime())
                radioOk = true
                radioText = "HackRF ${h.firmware}".trim() + if (drops > 0) " · $drops drop${if (drops == 1) "" else "s"}" else ""
                logConn("HackRF connected (${h.firmware})")
                plan = null
                replan(force = true)
            }
        }
    }

    // ---- PortaPack companion: feed the PortaPack the phone's clock + GPS (it has no GPS of its own)
    @Volatile private var companionJob: kotlinx.coroutines.Job? = null

    /** Re-evaluate the USB device after the companion switch changes (start the feed, or switch to HackRF). */
    fun scopeLaunchConnect() {
        scope.launch(Dispatchers.IO) {
            if (!store.companion) companionJob?.cancel()
            runCatching { connect() }
        }
    }

    private fun startCompanion(usb: UsbManager, pp: android.hardware.usb.UsbDevice) {
        if (companionJob?.isActive == true) return
        radioText = "PortaPack companion: connecting…"
        companionJob = scope.launch(Dispatchers.IO) {
            val (sh, msg) = runCatching { PortaPack.openShell(usb, pp) }.getOrElse { null to "error ${it.message}" }
            logConn("companion: $msg")
            if (sh == null) { radioText = "PortaPack companion: $msg"; return@launch }
            try {
                logConn(if (PortaPack.setClock(sh)) "companion: PortaPack clock set" else "companion: clock not confirmed")
                var sent = 0
                while (isActive && store.companion && usb.deviceList.values.any { it.deviceName == pp.deviceName }) {
                    val l = sensors.state.value.location
                    if (l != null) {
                        if (!PortaPack.sendGps(sh, l.lat, l.lon, 0, 0, 0)) { logConn("companion: write failed"); break }
                        sent++
                        radioText = "PortaPack companion · GPS fed ($sent) ±${l.accM.toInt()} m"
                    } else {
                        sh.read("ch>", 200)
                        radioText = "PortaPack companion · waiting for phone GPS"
                    }
                    delay(1000)
                }
            } finally {
                sh.close()
                logConn("companion: stopped")
                if (!store.companion) radioText = "No HackRF — plug in via USB-OTG"
            }
        }
    }

    @Volatile private var bleRx = false
    @Volatile private var bleAgcText = ""
    @Volatile private var adsbRxMode = false
    @Volatile private var adsbLastMs = 0L
    @Volatile private var adsbLastIqMs = 0L
    private val adsbRx = com.hunt.core.adsb.AdsbRx()

    // ---- Listen: one voice channel from IQ (core ChannelRx) to the phone speaker. Receive only.
    @Volatile private var listening = 0.0          // MHz being played (as requested), 0 = off
    @Volatile private var listenTuned = 0.0        // exact channel found by the fine search
    @Volatile private var listenAmNow = false
    @Volatile private var listenDb = -99
    @Volatile private var listenOpen = false
    @Volatile private var audio: android.media.AudioTrack? = null
    @Volatile private var listenLooks = ""
    private val classifyBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    // ---- IQ capture (only while listening): raw samples for offline analysis in SDR tools. Stays on the phone.
    private val iqLock = Any()
    @Volatile private var iqOut: java.io.OutputStream? = null
    @Volatile private var iqLeft = 0L
    @Volatile private var iqLast = ""
    private var iqFile: java.io.File? = null

    fun startIqCaptureAsync(seconds: Int) { scope.launch(Dispatchers.IO) { startIqCapture(seconds) } }

    fun startIqCapture(seconds: Int) = synchronized(iqLock) {
        val mhz = listenTuned
        val dir = recorder?.dir
        if (iqOut != null) return@synchronized
        if (mhz == 0.0) { iqLast = "wait until the channel is found, then record"; return@synchronized }
        if (dir == null) { iqLast = "no walk folder to save into"; return@synchronized }
        if (dir.usableSpace < Recorder.LOW_SPACE_BYTES + seconds * 4_000_000L) { iqLast = "not enough storage"; return@synchronized }
        val fs = com.hunt.core.dsp.ChannelRx.FS
        val lo = Math.round(mhz * 1e6) - com.hunt.core.dsp.ChannelRx.OFFSET_HZ          // what the HackRF is tuned to
        val name = "iq-" + java.text.SimpleDateFormat("HHmmss", java.util.Locale.US).format(java.util.Date()) + "-${lo}Hz-${fs}sps"
        iqLast = ""
        runCatching {
            val st = Hub.settings
            val loc = sensors.state.value.location
            java.io.File(dir, "$name.sigmf-meta").writeText(
                "{\"global\":{\"core:datatype\":\"ci8\",\"core:sample_rate\":$fs,\"core:version\":\"1.0.0\",\"core:hw\":\"HackRF One (Hunt)\"," +
                "\"core:description\":\"Signal of interest ${"%.4f".format(mhz)} MHz is ${com.hunt.core.dsp.ChannelRx.OFFSET_HZ} Hz above centre. LNA ${st.lna} VGA ${st.vga} amp ${st.amp}\"" +
                (if (loc != null) ",\"core:geolocation\":{\"type\":\"Point\",\"coordinates\":[${loc.lon},${loc.lat}]}" else "") + "}," +
                "\"captures\":[{\"core:sample_start\":0,\"core:frequency\":$lo,\"core:datetime\":\"${java.time.Instant.now()}\"}],\"annotations\":[]}\n")
            val f = java.io.File(dir, "$name.sigmf-data")
            iqFile = f
            iqLeft = seconds.toLong() * fs * 2
            iqOut = java.io.BufferedOutputStream(f.outputStream(), 1 shl 20)
            logConn("IQ capture started: $name ($seconds s)")
        }.onFailure { iqLast = "capture failed: ${it.message}"; iqOut = null; iqLeft = 0 }
    }

    /** Called from the IQ reader thread while listening. */
    private fun iqWrite(buf: ByteArray, n: Int) = synchronized(iqLock) {
        val o = iqOut ?: return
        try {
            val k = minOf(n.toLong(), iqLeft).toInt()
            o.write(buf, 0, k); iqLeft -= k
            if (iqLeft <= 0) finishIqLocked()
        } catch (e: Exception) { iqLast = "capture failed: ${e.message}"; finishIqLocked() }
    }

    private fun finishIq() = synchronized(iqLock) { finishIqLocked() }

    private fun finishIqLocked() {
        val o = iqOut ?: return
        iqOut = null; iqLeft = 0
        runCatching { o.close() }
        iqFile?.let { f -> if (!iqLast.startsWith("capture failed")) iqLast = "${f.name} (${f.length() / 1_000_000} MB)"; logConn("IQ capture saved: ${f.name}") }
    }

    private fun stopAudio() {
        finishIq()
        val a = audio; audio = null
        runCatching { a?.pause(); a?.flush(); a?.release() }
        listenTuned = 0.0; listenOpen = false; listenLooks = ""
    }

    /**
     * Sweeps place a signal to about one bin, a voice channel is 12.5 kHz: first step across +-4 channels around the
     * estimate (about 0.2 s each), keep the strongest, then play it. Squelch opens 8 dB above the quietest step.
     */
    private fun teardownHackRfAsync(h: HackRf, msg: String, stopListenAudio: Boolean = false) {
        logConn("error: $msg")
        scope.launch(Dispatchers.IO) {
            synchronized(this@HuntService) {
                if (hackrf === h) {
                    runCatching { h.close() }
                    hackrf = null; plan = null; bleRx = false; adsbRxMode = false; videoKey = null
                    if (stopListenAudio) listening = 0.0
                    radioText = msg; radioOk = false
                }
            }
            if (stopListenAudio) stopAudio()
            Hub.engine.onRadioReset()
        }
    }

    private fun startListen(h: HackRf, mhz: Double) {
        val st = Hub.settings
        val am = Hub.listenIsAm(mhz)
        listenAmNow = am
        val step = if (am) 25_000L else 12_500L
        val centre = Math.round(mhz * 1e6 / step) * step
        val rate = com.hunt.core.dsp.ChannelRx.AUDIO_HZ
        val minBuf = android.media.AudioTrack.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_OUT_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
        h.stop()          // a previous listen's reader must be gone before its speaker / capture are released
        stopAudio()
        val at = runCatching {
            @Suppress("DEPRECATION")
            android.media.AudioTrack(android.media.AudioManager.STREAM_MUSIC, rate, android.media.AudioFormat.CHANNEL_OUT_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate), android.media.AudioTrack.MODE_STREAM).apply { play() }
        }.getOrNull()
        audio = at
        val span = 4
        var rx = com.hunt.core.dsp.ChannelRx(am, step.toDouble())
        val out = ShortArray(com.hunt.core.dsp.ChannelRx.maxAudio(262_144) + 16)
        var probe = -span; var best = -999.0; var bestOff = 0; var quiet = 999.0; var got = 0L; var locked = false; var squelch = -999.0
        // Classifier input: half a second of IQ collected only while the squelch is open, judged off this thread.
        val clsBuf = ByteArray(com.hunt.core.dsp.ChannelRx.FS)
        var clsHave = 0
        fun tune(off: Int) = h.setFreq(centre + off * step - com.hunt.core.dsp.ChannelRx.OFFSET_HZ)
        logConn("listen ${"%.4f".format(centre / 1e6)} MHz ${if (am) "AM" else "NFM"}")
        h.startRx(centre + probe * step - com.hunt.core.dsp.ChannelRx.OFFSET_HZ, com.hunt.core.dsp.ChannelRx.FS.toLong(), 1_750_000, st.lna, st.vga, st.amp,
            onIq = { buf, n ->
                watchdog.data(android.os.SystemClock.elapsedRealtime())
                if (!locked) {
                    got += n
                    if (got > 160_000) rx.feed(buf, n, out, mute = true)          // skip the retune settling
                    if (got >= 800_000) {
                        val lv = rx.levelDb
                        if (lv > best) { best = lv; bestOff = probe }
                        if (lv < quiet) quiet = lv
                        probe++
                        if (probe > span) {
                            locked = true; tune(bestOff); squelch = quiet + 8
                            listenTuned = (centre + bestOff * step) / 1e6
                            logConn("listen locked ${"%.4f".format(listenTuned)} MHz (+${(best - quiet).toInt()} dB over quiet)")
                        } else tune(probe)
                        rx = com.hunt.core.dsp.ChannelRx(am, step.toDouble()); got = 0
                    }
                } else {
                    iqWrite(buf, n)
                    val open = rx.levelDb >= squelch
                    if (open && !classifyBusy.get()) {
                        val k2 = minOf(n, clsBuf.size - clsHave)
                        System.arraycopy(buf, 0, clsBuf, clsHave, k2); clsHave += k2
                        if (clsHave == clsBuf.size && classifyBusy.compareAndSet(false, true)) {
                            clsHave = 0
                            val copy = clsBuf.copyOf()
                            scope.launch(Dispatchers.Default) {
                                try {
                                    val r = com.hunt.core.dsp.SignalClassifier.classifyHackRfIq(copy, copy.size, step.toDouble())
                                    if (r.signalClass != com.hunt.core.dsp.SignalClass.UNKNOWN && r.confidence >= 0.6)
                                        listenLooks = r.signalClass.displayName
                                } finally { kotlinx.coroutines.delay(1500); classifyBusy.set(false) }
                            }
                        }
                    } else if (!open) clsHave = 0
                    val k = rx.feed(buf, n, out, mute = !open)
                    // Never block the USB reader on the speaker: drop audio rather than IQ.
                    at?.write(out, 0, k, android.media.AudioTrack.WRITE_NON_BLOCKING)
                    listenDb = rx.levelDb.toInt(); listenOpen = open
                }
            }, onError = { msg ->
                teardownHackRfAsync(h, msg, stopListenAudio = true)
            }, onRecover = { msg -> logConn(msg) })
    }

    /**
     * Long-range Bluetooth: the HackRF stops sweeping and decodes Bluetooth adverts (1M PHY + BLE 5 Coded PHY
     * S=8/S=2 + ADV_EXT_IND) at 4 Msps with +1.0 MHz IF offset, 15-tap FIR filtering, Chase 1-bit CRC recovery,
     * optional Auto-AGC (RF amp + LNA/VGA clip protection), and channel hop/pin (Ch 39 cleanest).
     */
    private fun startBleRx(h: HackRf) {
        val st = Hub.settings
        val rx = com.hunt.core.ble.BleRx(sps = 4, ifOffsetHz = com.hunt.core.ble.BleRx.IF_OFFSET_HZ)
        val agc = com.hunt.core.ble.BleAgc()
        val useAgc = Hub.bleAutoAgc
        val initLna = if (useAgc) agc.lna else st.lna
        val initVga = if (useAgc) agc.vga else st.vga
        val initAmp = if (useAgc) agc.amp else st.amp
        bleAgcText = if (useAgc) "AGC · ${agc.current().label()}" else "Manual · ${if (st.amp) "AMP ON · " else ""}LNA ${st.lna} · VGA ${st.vga}"
        var ch = Hub.bleChannelLock.takeIf { it in 37..39 } ?: 37
        rx.channel = ch
        sensors.resetHackRfBle()
        sensors.hackRfChannel = ch
        var lastHop = android.os.SystemClock.elapsedRealtime()
        logConn("Bluetooth receive (HackRF LR: 1M + Coded S=8/S=2, +1 MHz IF, $bleAgcText)")
        h.startRx(
            com.hunt.core.ble.BleRx.tuneFreqHz(ch),
            4_000_000L,
            com.hunt.core.ble.BleRx.IF_FILTER_HZ,
            initLna,
            initVga,
            initAmp,
            onIq = { buf, n ->
                rx.feed(buf, n) { p -> sensors.onHackRfAdvert(p) }
                val t = android.os.SystemClock.elapsedRealtime()
                watchdog.data(t)
                if (useAgc) {
                    agc.observe(buf, n, t)?.let { g ->
                        h.setGains(g.lna, g.vga, g.amp)
                        bleAgcText = "AGC · ${g.label()}"
                    }
                }
                val lock = Hub.bleChannelLock
                if (lock in 37..39) {
                    if (ch != lock) {
                        ch = lock
                        sensors.hackRfChannel = ch
                        h.setFreq(com.hunt.core.ble.BleRx.tuneFreqHz(ch))
                        rx.channel = ch
                        lastHop = t
                    }
                } else if (t - lastHop >= 1200) {
                    lastHop = t
                    ch = if (ch == 39) 37 else ch + 1
                    sensors.hackRfChannel = ch
                    h.setFreq(com.hunt.core.ble.BleRx.tuneFreqHz(ch))
                    rx.channel = ch
                }
            },
            onError = { msg -> teardownHackRfAsync(h, msg) },
            onRecover = { msg -> logConn(msg) },
        )
    }

    /** Feeds 1090 MHz 2 Msps IQ into [AdsbRx] -> [AdsbTracker], updating live aircraft & emitting surveillance alerts. */
    private fun handleAdsbIq(buf: ByteArray, n: Int) {
        val monoMs = android.os.SystemClock.elapsedRealtime()
        val nowMs = System.currentTimeMillis()
        watchdog.data(monoMs)
        if (monoMs - adsbLastIqMs > 500L) adsbRx.reset()
        adsbLastIqMs = monoMs
        val nowS = nowMs / 1000.0
        val loc = sensors.state.value.location
        adsbRx.feed(buf, n) { msg ->
            adsbLastMs = nowMs
            val (_, finding) = Hub.adsb.observe(msg, nowS, loc)
            if (finding != null) Hub.engine.ingestFinding(finding, nowS)
        }
    }

    /** Continuous 1090 MHz ADS-B aircraft receive (dedicated Aircraft scope). */
    private fun startAdsbRx(h: HackRf) {
        val st = Hub.settings
        adsbRx.reset()
        logConn("ADS-B 1090 MHz receive (HackRF continuous)")
        h.startRx(
            com.hunt.core.adsb.AdsbRx.FREQ_HZ,
            com.hunt.core.adsb.AdsbRx.SAMPLE_RATE_HZ,
            com.hunt.core.adsb.AdsbRx.FILTER_HZ,
            st.lna, st.vga, st.amp,
            onIq = { buf, n -> handleAdsbIq(buf, n) },
            onError = { msg -> teardownHackRfAsync(h, msg) },
            onRecover = { msg -> logConn(msg) },
        )
    }

    @Volatile private var videoKey: String? = null

    @Synchronized
    fun replan(force: Boolean) {
        val h = hackrf ?: return
        // Live FPV video owns the HackRF while wanted (20 Msps raw IQ; everything else pauses).
        if (Video.wanted) {
            val key = Video.configKey()
            if (!force && videoKey == key) return
            if (listening != 0.0) { listening = 0.0; h.stop(); stopAudio() }
            videoKey = key; bleRx = false; adsbRxMode = false; plan = null
            logConn("video ${"%.1f".format(Video.wantMhz)} MHz @ ${Video.rate / 1_000_000.0} Msps")
            Video.start(h, this,
                onData = { watchdog.data(android.os.SystemClock.elapsedRealtime()) },
                onError = { msg -> videoKey = null; teardownHackRfAsync(h, msg) })
            return
        }
        if (videoKey != null) { videoKey = null; plan = null; h.stop(); Video.stopDecode(); logConn("video stopped") }
        val lf = Hub.listenMHz
        if (lf > 0) {
            val wantAm = Hub.listenIsAm(lf)
            if (!force && listening == lf && listenAmNow == wantAm) return
            listening = lf; bleRx = false; adsbRxMode = false; plan = null
            startListen(h, lf)
            return
        }
        // Stop the radio thread first: it writes to the speaker and the capture file that stopAudio() releases.
        if (listening != 0.0) { listening = 0.0; plan = null; h.stop(); stopAudio(); logConn("listen stopped") }
        if (Hub.adsbHackrf) {
            if (!force && adsbRxMode) return
            adsbRxMode = true; bleRx = false; plan = null
            startAdsbRx(h)
            return
        }
        if (adsbRxMode) { adsbRxMode = false; plan = null }
        if (Hub.bleHackrf) {
            if (!force && bleRx) return
            bleRx = true; plan = null
            startBleRx(h)
            return
        }
        if (bleRx) { bleRx = false; plan = null }
        val want = Hub.engine.desiredPlan(Hub.now())
        if (!force && want == plan) return
        plan = want
        val st = if (want.name == "track") effectiveGain(Hub.settings, trackCut) else Hub.settings
        val sliceAdsb = want.name == "all" && store.adsbInAll
        logConn("sweep ${want.name} (${want.rangesMHz.size} ranges${if (sliceAdsb) " + 1090 MHz ADS-B" else ""})")
        h.startSweep(
            want, st.lna, st.vga, st.amp,
            onSweep = { sw ->
                watchdog.data(android.os.SystemClock.elapsedRealtime())
                val rec = recorder
                if (sw.mode == "track") {   // fast narrow sweeps: record at most 4/s
                    if (sw.t - lastTrackRec >= 0.25) { lastTrackRec = sw.t; rec?.sweep(sw) }
                } else if (sw.mode == "all") {     // record in Sentinel-compatible per-plan form (skip subset alloc when throttled)
                    if (rec?.wantsSweep("drone", sw.t) == true) rec.sweep(sw.subset(HuntEngine.DRONE_RANGES, "drone"))
                    if (rec?.wantsSweep("cell", sw.t) == true) rec.sweep(sw.subset(com.hunt.core.detect.SweepPlans.cell, "cell"))
                } else rec?.sweep(sw)
                Hub.engine.onSweep(sw)
            },
            onError = { msg -> teardownHackRfAsync(h, msg) },
            onRecover = { msg -> logConn(msg) },
            adsbSliceMs = if (sliceAdsb) 2_500L else 0L,
            adsbEveryMs = 12_000L,
            onAdsbIq = if (sliceAdsb) ({ buf, n -> handleAdsbIq(buf, n) }) else null,
        )
    }

    private fun alert(f: Finding) {
        val nm = getSystemService(NotificationManager::class.java)
        val a = f.assessment
        val highUrgency = f.tier == Tier.LOUD || Hub.flashWorthy(f)
        val n = Notification.Builder(this, CH_ALERT)
            .setSmallIcon(R.drawable.ic_hunt)
            .setContentTitle((if (f.tier == Tier.LOUD) "⚠ " else "") + f.title)
            .setContentText(a?.let { "Most likely: ${it.mostLikely} (${it.likelihood})" } ?: f.detail)
            .setStyle(Notification.BigTextStyle().bigText(a?.let { "Most likely: ${it.mostLikely} (${it.likelihood}). ${f.detail}" } ?: f.detail))
            .setCategory(if (highUrgency) Notification.CATEGORY_ALARM else Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .build()
        nm.notify(f.key.hashCode(), n)
        if (store.flash && Hub.flashWorthy(f)) Hub.flash.value = f
        if (highUrgency) {
            val pattern = longArrayOf(0, 300, 150, 300, 150, 600)
            val effect = VibrationEffect.createWaveform(pattern, -1)
            val vib = if (Build.VERSION.SDK_INT >= 31) {
                getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib != null) {
                if (Build.VERSION.SDK_INT >= 33) {
                    val attrs = android.os.VibrationAttributes.Builder()
                        .setUsage(android.os.VibrationAttributes.USAGE_ALARM)
                        .build()
                    vib.vibrate(effect, attrs)
                } else {
                    val audioAttrs = android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    @Suppress("DEPRECATION")
                    vib.vibrate(effect, audioAttrs)
                }
            }
        }
    }

    @SuppressLint("ForegroundServiceType")
    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_RUN, "Hunt running", NotificationManager.IMPORTANCE_LOW))
        // Replace legacy channel whose vibration flag was created disabled (Android locks channel vibration after creation).
        runCatching { nm.deleteNotificationChannel("alert") }
        val alertCh = NotificationChannel(CH_ALERT, "Hunt alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 300, 150, 300, 150, 600)
            enableLights(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(alertCh)
        val n = Notification.Builder(this, CH_RUN)
            .setSmallIcon(R.drawable.ic_hunt)
            .setContentTitle("Hunt is scanning")
            .setContentText("Receive only · tap to open")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            val hasLoc = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val type = if (Build.VERSION.SDK_INT >= 30) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or (if (hasLoc) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            } else {
                if (hasLoc) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
            }
            // Location type needs location permission already granted; fall back to CONNECTED_DEVICE or 0.
            runCatching { startForeground(1, n, type) }.onFailure {
                runCatching { startForeground(1, n, if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0) }
            }
        } else startForeground(1, n)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(usbEvents) }
        scope.cancel()
        if (::sensors.isInitialized) runCatching { sensors.stop() }
        runCatching { hackrf?.close() }; hackrf = null
        runCatching { Esp.disconnect("Hunt stopped") }
        runCatching { ClassicScanner.setEnabled(this, false) }
        stopAudio()
        runCatching { recorder?.close() }
        runCatching { Hub.map?.close() }; Hub.map = null
        runCatching { wake?.release() }
        Hub.service = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONNECT = "com.hunt.app.CONNECT"
        const val ACTION_USB_PERM = "com.hunt.app.USB_PERMISSION"
        private const val CH_RUN = "run"
        private const val CH_ALERT = "alert_v2"
    }
}
