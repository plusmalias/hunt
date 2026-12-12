package com.hunt.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.GnssStatus
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult as WifiScan
import android.net.wifi.WifiManager
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.os.Looper
import android.os.ParcelUuid
import android.provider.Settings
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import com.hunt.core.detect.PublicSafetyIds
import com.hunt.core.ident.AdvParser
import com.hunt.core.ident.BleFingerprinter
import com.hunt.core.ident.DeviceKind
import com.hunt.core.ident.VendorDb
import com.hunt.core.ident.WifiFingerprinter
import com.hunt.core.ident.WifiIes
import com.hunt.core.ident.Vendors
import com.hunt.core.ident.Makers
import com.hunt.core.ident.RemoteId
import com.hunt.core.engine.Location
import com.hunt.core.engine.RadioSighting
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap

data class WifiNet(val ssid: String, val bssid: String, val centreMHz: Double, val widthMHz: Double, val rssi: Int,
                   val kind: String?, val label: String?, val vendor: String?, val rid: RemoteId.Rid? = null,
                   val ident: String? = null,   // e.g. "NETGEAR R7000", "Phone hotspot" (decoded, best effort)
                   val rule: com.hunt.core.ident.RuleDb.Match? = null,   // police / fleet / drone / attack-tool rule packs
                   val seenMs: Long = 0L)                                // when this scan result was really heard
data class BleDev(val addr: String, val kind: String, val label: String, val rssi: Int, val lastSeen: Long,
                  val detail: String = "", val vendor: String? = null, val name: String? = null, val firstSeen: Long = lastSeen,
                  val phone: String? = null,   // "iPhone/iPad/Mac" etc. when the advert says it's a phone/computer
                  val specific: Boolean = false,   // label names the device (not a "Maker device" / "Unknown" fallback)
                  val viaHackRf: Boolean = false,  // last heard by the HackRF (long-range mode), not the phone
                  val group: String = "Unnamed",   // Devices-tab category (see ui/DevicesScreen.BleGroups)
                  val rid: RemoteId.Rid? = null,   // drone Remote ID: carries the drone's and pilot's real coordinates
                  val adv: String = "",            // maker + service ids from the advert ("c:004C s:FE9F"), saved with the capture
                  val rule: com.hunt.core.ident.RuleDb.Match? = null,   // police / EMS / fleet / drone / attack-tool rule packs
                  val rawAdvHex: String = "",      // latest raw AD payload bytes as hex (for on-demand Advert Inspector)
                  val phy: String = "",            // BLE PHY label ("LE 1M", "LE Coded", "LE 2M", "LE Ext", "HackRF", "Wi-Fi NAN")
                  val txPower1m: Int? = null,      // calibrated 1 m RSSI (dBm) from iBeacon/AltBeacon/Eddystone/AD 0x0A
                  val isRandomAddr: Boolean? = null) // over-the-air TxAdd bit when known (HackRF)

/** Devices-tab group from Hunt's own kind first (threat categories), then the general identification. */
internal fun bleGroup(kind: String, fpKind: DeviceKind?, specific: Boolean, phone: String?): String = when (kind) {
    "tracker", "notice" -> "Trackers"
    "fleet" -> "Fleet & GPS trackers"
    "police", "gunshot" -> "Police gear"
    "fire_rescue", "fire_ble" -> "Fire & rescue"
    "ambulance", "ambulance_ble" -> "Ambulance & EMS"
    "military", "military_ble" -> "Military & defence"
    "surveillance_hub" -> "Surveillance & stations"
    "public_safety", "emergency_vehicle" -> "Emergency services"
    "remote_id", "drone_ble", "drone" -> "Drones"
    "camera" -> "Cameras"
    "camera_glasses" -> "Camera glasses"
    "alpr" -> "Licence-plate cameras"
    "hacking", "attack" -> "Hacking tools"
    // Apple gear near its owner (Find My "owner nearby"): someone's iPhone / AirPods, not a tracker following you.
    "apple" -> when (fpKind) {
        DeviceKind.AUDIO -> "Headphones & speakers"
        DeviceKind.WEARABLE -> "Watches & fitness"
        DeviceKind.HEALTH -> "Health & medical"
        DeviceKind.COMPUTER -> "Computers"
        DeviceKind.TV_MEDIA -> "TVs & streaming"
        else -> "Phones & tablets"
    }
    else -> when (fpKind) {
        DeviceKind.TRACKER -> "Trackers"
        DeviceKind.FLEET -> "Fleet & GPS trackers"
        DeviceKind.LAW_ENFORCEMENT -> "Police gear"
        DeviceKind.EMERGENCY -> "Emergency services"
        DeviceKind.MILITARY -> "Military & defence"
        DeviceKind.SURVEILLANCE_HUB -> "Surveillance & stations"
        DeviceKind.DRONE -> "Drones"
        DeviceKind.ATTACK_TOOL -> "Hacking tools"
        DeviceKind.CAMERA_IOT -> "Cameras"
        DeviceKind.PHONE, DeviceKind.HOTSPOT -> "Phones & tablets"
        DeviceKind.COMPUTER -> "Computers"
        DeviceKind.AUDIO -> "Headphones & speakers"
        DeviceKind.WEARABLE -> "Watches & fitness"
        DeviceKind.HEALTH -> "Health & medical"
        DeviceKind.TV_MEDIA -> "TVs & streaming"
        DeviceKind.SMART_HOME -> "Smart home"
        DeviceKind.LOCK -> "Locks & access"
        DeviceKind.ENERGY -> "Solar & energy"
        DeviceKind.TOOL -> "Tools & trade"
        DeviceKind.RETAIL_POS -> "Retail & POS"
        DeviceKind.VEHICLE -> "Vehicles"
        DeviceKind.MARINE -> "Marine & boating"
        DeviceKind.AGRICULTURE -> "Agriculture & rural"
        DeviceKind.ENVIRONMENT -> "Weather & flood"
        DeviceKind.INFRASTRUCTURE -> "Roads & industrial"
        DeviceKind.INPUT -> "Keyboards & controllers"
        DeviceKind.BEACON -> "Beacons"
        DeviceKind.NETWORK -> "Other named devices"
        null, DeviceKind.UNKNOWN -> if (phone != null) "Phones & tablets" else if (specific) "Other named devices" else "Unnamed"
    }
}
data class CellObs(val rat: String, val serving: Boolean, val mccMnc: String, val cellId: String, val tacLac: String,
                   val channel: String, val pciPsc: String, val dbm: Int,
                   val timingAdvance: Int? = null, val earfcnInt: Int? = null, val pciInt: Int? = null,
                   val bandLabel: String? = null, val trusted: Boolean = true)

data class SensorState(
    val location: Location? = null,
    val headingDeg: Double? = null,
    val wifi: List<WifiNet> = emptyList(),
    val ble: List<BleDev> = emptyList(),
    val cells: List<CellObs> = emptyList(),
    val airplane: Boolean = false,
    val mobileData: Boolean = true,
    val twoG: Boolean = false,
    val threeGAu: Boolean = false,
    val roaming: Boolean = false,
    val gnssUsedSats: Int? = null,
    val gnssMeanCn0DbHz: Double? = null,
    val cellSecurityStatus: String? = null,
    /** The walk line, in pieces (accurate GPS only, split at gaps, last 3 hours). */
    val track: List<List<Location>> = emptyList(),
)

/**
 * Phone-side sensing that the HackRF can't do: GPS, compass heading, Wi-Fi/Bluetooth identities
 * (trackers, Remote ID, cameras, police gear) and the phone's own view of the cell network.
 */
class Sensors(private val ctx: Context) : SensorEventListener {
    val state = MutableStateFlow(SensorState())
    var onSightings: ((List<RadioSighting>) -> Unit)? = null
    /** Immediate low-latency callback for priority threats (police / emergency / Remote ID / ALPR) without waiting for the 5 s poll. */
    var onUrgentSighting: ((RadioSighting) -> Unit)? = null
    var onLocation: ((Location) -> Unit)? = null
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
    private val tm = ctx.getSystemService(TelephonyManager::class.java)
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val ble = ConcurrentHashMap<String, BleDev>()

    companion object {
        /** Rough shift from HackRF dB-full-scale (LNA 32 / VGA 24) to phone-like dBm. Uncalibrated: for ordering only. */
        const val HACKRF_DBFS_TO_DBM = 60.0
    }
    @Volatile private var running = false
    private val handler = android.os.Handler(Looper.getMainLooper())
    private val sensorExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "hunt-sensors").apply { isDaemon = true }
    }
    private val track = com.hunt.core.map.TrackBuilder()

    private var lastFusedMs = 0L
    private var lastGpsMs = 0L
    @Volatile private var lastLocationMs = 0L
    @Volatile private var lastCellWatchFedMs = 0L
    private var lastStationaryEmitMs = 0L
    private val locFilter = com.hunt.core.map.LocationFilter()
    @Volatile private var gnssUsedSats: Int? = null
    @Volatile private var gnssMeanCn0DbHz: Double? = null
    @Volatile private var lastGnssStatusMs = 0L
    @Volatile private var wifiAwareSession: WifiAwareSession? = null
    @Volatile private var wifiAwareSub: SubscribeDiscoverySession? = null
    @Volatile private var lastWifiBssids: Map<String, Int> = emptyMap()
    @Volatile private var lastWifiBssidsMs = 0L
    @Volatile private var lastWifiScanStamp = 0L
    @Volatile private var lastWifiScanCount = -1
    private var accelGravity = 0.0
    private var accelStartMs = 0L
    private var lastMotionMs = 0L
    private val lastUrgentMs = ConcurrentHashMap<String, Long>()
    private val advCache = ConcurrentHashMap<String, Pair<Int, Long>>()   // addr -> (rawBytesHash, lastFullParseMs)
    private val urgentKinds = setOf(
        "police", "public_safety", "emergency_vehicle", "fire_rescue", "ambulance", "military", "surveillance_hub",
        "remote_id", "drone_ble", "drone_wifi", "alpr", "gunshot",
    )
    private val stickyThreatKinds = setOf(
        "police", "public_safety", "emergency_vehicle", "fire_rescue", "ambulance", "military", "surveillance_hub",
        "tracker", "alpr", "camera_glasses", "gunshot", "remote_id", "drone_ble", "fleet",
    )
    @Volatile private var screenOff = false
    @Volatile private var forceLegacyBle = false
    @Volatile private var bleFailStreak = 0
    @Volatile private var bleBackoffUntilMs = 0L

    private fun isDeviceStill(nowMs: Long): Boolean =
        accelStartMs > 0L && nowMs - accelStartMs >= 10_000L && nowMs - lastMotionMs >= 10_000L

    private fun fireUrgent(r: RadioSighting) {
        if (r.kind !in urgentKinds) return
        val now = System.currentTimeMillis()
        val prev = lastUrgentMs[r.id] ?: 0L
        if (now - prev < 2_000L) return
        lastUrgentMs[r.id] = now
        if (lastUrgentMs.size > 512) lastUrgentMs.entries.removeAll { now - it.value > 60_000L }
        runCatching { onUrgentSighting?.invoke(r) }.onFailure { android.util.Log.w("Hunt", "urgent sighting callback failed", it) }
    }

    private val wifiScanReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: android.content.Intent?) {
            if (!running) return
            sensorExec.execute { runCatching { pollWifi() } }
        }
    }

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: android.content.Intent?) {
            if (!running) return
            when (intent?.action) {
                android.content.Intent.ACTION_SCREEN_OFF -> {
                    screenOff = true
                    // Android 8.1+ pauses unfiltered BLE scans when the screen turns off; switch to priority filters.
                    if (Build.VERSION.SDK_INT >= 27) startBle()
                }
                android.content.Intent.ACTION_SCREEN_ON -> {
                    screenOff = false
                    if (Build.VERSION.SDK_INT >= 27) startBle()
                }
            }
        }
    }

    private val gnssStatusCb = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val total = status.satelliteCount
            var used = 0
            var usedCn0Sum = 0.0
            val visibleCn0 = ArrayList<Double>(total)
            for (i in 0 until total) {
                val cn0 = status.getCn0DbHz(i).toDouble()
                if (cn0 > 0.0) visibleCn0 += cn0
                if (status.usedInFix(i)) {
                    used++
                    if (cn0 > 0.0) usedCn0Sum += cn0
                }
            }
            val meanCn0 = when {
                used > 0 && usedCn0Sum > 0.0 -> usedCn0Sum / used
                visibleCn0.isNotEmpty() -> visibleCn0.sortedDescending().take(4).average()
                else -> null
            }
            gnssUsedSats = used
            gnssMeanCn0DbHz = meanCn0
            lastGnssStatusMs = System.currentTimeMillis()
        }
    }

    private val locListener = LocationListener { l ->
        val nowMs = System.currentTimeMillis()
        val fixAgeMs = (android.os.SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000L
        if (fixAgeMs > 10_000L || nowMs - l.time > 15_000L) return@LocationListener   // stale cached fix
        val isFused = Build.VERSION.SDK_INT >= 31 && l.provider == LocationManager.FUSED_PROVIDER
        val isGps = l.provider == LocationManager.GPS_PROVIDER
        when {
            isFused -> lastFusedMs = nowMs
            isGps -> {
                // Prefer Android's sensor-fused provider (API 31+) whenever it is active; fall back to raw GPS if it stalls.
                if (nowMs - lastFusedMs < 15_000L) return@LocationListener
                lastGpsMs = nowMs
            }
            else -> {
                val lastHi = maxOf(lastFusedMs, lastGpsMs)
                if (nowMs - lastHi < 30_000L) return@LocationListener                 // coarse network fix while GNSS/fused is working
                if (nowMs - lastHi < 300_000L && (!l.hasAccuracy() || l.accuracy > 35f)) return@LocationListener
            }
        }
        val isHighAccuracy = isFused || isGps
        val accM = if (l.hasAccuracy()) l.accuracy.toDouble() else 999.0
        val gnssFresh = nowMs - lastGnssStatusMs <= 15_000L
        val out = locFilter.accept(
            tS = l.time / 1000.0,
            lat = l.latitude,
            lon = l.longitude,
            accM = accM,
            highAccuracy = isHighAccuracy,
            speedMps = if (l.hasSpeed()) l.speed.toDouble() else null,
            deviceStill = isDeviceStill(nowMs),
            wifiBssids = if (nowMs - lastWifiBssidsMs <= 25_000L) lastWifiBssids else emptyMap(),
            gnssUsedSats = if (gnssFresh) gnssUsedSats else null,
            gnssMeanCn0DbHz = if (gnssFresh) gnssMeanCn0DbHz else null,
        ) ?: return@LocationListener

        val loc = out.loc
        lastLocationMs = nowMs
        if (out.stationaryHeld) {
            // Keep UI anchor crisp and emit a 10 s heartbeat so MapStore.recentFixes stays fresh at home
            // without drawing fake indoor walk segments or flooding track.csv.
            if (state.value.location != loc) state.value = state.value.copy(location = loc)
            if (nowMs - lastStationaryEmitMs >= 10_000L) {
                lastStationaryEmitMs = nowMs
                runCatching { onLocation?.invoke(loc) }.onFailure { android.util.Log.e("Hunt", "location callback failed", it) }
            }
            return@LocationListener
        }
        lastStationaryEmitMs = nowMs
        val changed = track.add(loc, l.time, gps = isHighAccuracy)
        // Copy the track only when it changed, not on every 2 s fix while standing still.
        state.value = state.value.copy(location = loc, track = if (changed) track.segments() else state.value.track)
        // Main thread: a failing consumer (e.g. the recorder) must not crash the app.
        runCatching { onLocation?.invoke(loc) }.onFailure { android.util.Log.e("Hunt", "location callback failed", it) }
    }


    @SuppressLint("MissingPermission")
    fun start() {
        running = true
        locFilter.reset()
        accelGravity = 0.0; accelStartMs = 0L; lastMotionMs = 0L; lastStationaryEmitMs = 0L
        // The ported identifier reads the same vendor lists from the app's assets (not bundled twice).
        VendorDb.open = { path -> runCatching { ctx.assets.open(path.removePrefix("/")) }.getOrNull() }
        Thread {
            Vendors.load(ctx)
            runCatching { VendorDb.company(0x004C) }   // pre-warm VendorDb off the main/BLE thread
        }.start()
        runCatching {
            val wf = android.content.IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(wifiScanReceiver, wf, Context.RECEIVER_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") ctx.registerReceiver(wifiScanReceiver, wf)
        }
        runCatching {
            val sf = android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_SCREEN_OFF)
                addAction(android.content.Intent.ACTION_SCREEN_ON)
            }
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(screenReceiver, sf, Context.RECEIVER_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") ctx.registerReceiver(screenReceiver, sf)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 31 && LocationManager.FUSED_PROVIDER in lm.allProviders) {
                runCatching {
                    val req = android.location.LocationRequest.Builder(2000L)
                        .setQuality(android.location.LocationRequest.QUALITY_HIGH_ACCURACY)
                        .setMinUpdateDistanceMeters(1f)
                        .build()
                    lm.requestLocationUpdates(LocationManager.FUSED_PROVIDER, req, ctx.mainExecutor, locListener)
                }
            }
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER))
                // Register even if Location is off right now: updates start when it is switched on.
                runCatching { lm.requestLocationUpdates(p, 2000L, 1f, locListener, Looper.getMainLooper()) }
            runCatching {
                if (Build.VERSION.SDK_INT >= 30) lm.registerGnssStatusCallback(ctx.mainExecutor, gnssStatusCb)
                else @Suppress("DEPRECATION") lm.registerGnssStatusCallback(gnssStatusCb, handler)
            }
        }
        sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        startBle()
        startWifiNan()
        handler.post(poll)
    }

    fun stop() {
        running = false
        runCatching { ctx.unregisterReceiver(wifiScanReceiver) }
        runCatching { ctx.unregisterReceiver(screenReceiver) }
        runCatching { lm.removeUpdates(locListener) }
        runCatching { lm.unregisterGnssStatusCallback(gnssStatusCb) }
        sm.unregisterListener(this)
        runCatching { scanner()?.stopScan(bleCb) }
        stopWifiNan()
        handler.removeCallbacks(poll)
        sensorExec.shutdownNow()
    }

    /**
     * Passive Wi-Fi Aware (NAN) subscription for ASTM F3411-22a §5.4.5 OpenDroneID ("org.opendroneid.remoteid").
     * Strictly receive-only passive subscribe; silently skipped on devices without Wi-Fi Aware hardware.
     */
    @SuppressLint("MissingPermission")
    private fun startWifiNan() {
        if (Build.VERSION.SDK_INT < 26) return
        if (!ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_AWARE)) return
        runCatching {
            val mgr = ctx.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager ?: return
            if (!mgr.isAvailable) return
            mgr.attach(object : AttachCallback() {
                override fun onAttached(session: WifiAwareSession) {
                    if (!running) { runCatching { session.close() }; return }
                    wifiAwareSession = session
                    val cfg = SubscribeConfig.Builder()
                        .setServiceName("org.opendroneid.remoteid")
                        .setSubscribeType(SubscribeConfig.SUBSCRIBE_TYPE_PASSIVE)
                        .build()
                    runCatching {
                        session.subscribe(cfg, object : DiscoverySessionCallback() {
                            override fun onSubscribeStarted(sub: SubscribeDiscoverySession) {
                                wifiAwareSub = sub
                            }
                            override fun onServiceDiscovered(
                                peerHandle: PeerHandle,
                                serviceSpecificInfo: ByteArray?,
                                matchFilter: List<ByteArray>?,
                            ) {
                                val payload = serviceSpecificInfo ?: return
                                if (!running || payload.isEmpty()) return
                                sensorExec.execute {
                                    runCatching {
                                        val parsed = RemoteId.parse(payload)
                                            ?: com.hunt.core.ident.RemoteIdParser.parseMessage(payload, 0)?.let(RemoteId::fromInfo)
                                        if (parsed != null) {
                                            val now = System.currentTimeMillis()
                                            val key = "NAN:%08X".format(peerHandle.hashCode())
                                            val prev = ble[key]
                                            val merged = prev?.rid?.merge(parsed) ?: parsed
                                            ble[key] = BleDev(
                                                addr = key, kind = "remote_id", label = merged.title, rssi = -70,
                                                lastSeen = now, detail = merged.detail, firstSeen = prev?.firstSeen ?: now,
                                                group = "Drones", specific = true, rid = merged, phy = "Wi-Fi NAN",
                                            )
                                            fireUrgent(RadioSighting(key, "wifi", merged.title, "remote_id", -70, merged.detail))
                                        }
                                    }
                                }
                            }
                        }, handler)
                    }
                }
            }, handler)
        }
    }

    private fun stopWifiNan() {
        runCatching { wifiAwareSub?.close() }
        runCatching { wifiAwareSession?.close() }
        wifiAwareSub = null
        wifiAwareSession = null
    }

    private val rot = FloatArray(9)
    private val ori = FloatArray(3)
    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            val nowMs = System.currentTimeMillis()
            val mag = kotlin.math.sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble())
            if (accelGravity == 0.0) {
                accelGravity = mag
                accelStartMs = nowMs
                lastMotionMs = nowMs
            } else {
                accelGravity = 0.85 * accelGravity + 0.15 * mag
                if (kotlin.math.abs(mag - accelGravity) >= 0.25) lastMotionMs = nowMs
            }
            return
        }
        if (e.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        SensorManager.getRotationMatrixFromVector(rot, e.values)
        SensorManager.getOrientation(rot, ori)
        val deg = (Math.toDegrees(ori[0].toDouble()) + 360) % 360
        val prev = state.value.headingDeg
        val smooth = if (prev == null) deg else {
            val d = ((deg - prev + 540) % 360) - 180
            (prev + 0.25 * d + 360) % 360
        }
        // Deadband tiny stationary compass jitter (< 0.5 deg) to avoid 15 Hz StateFlow recompositions.
        if (prev == null || kotlin.math.abs(((smooth - prev + 540) % 360) - 180) >= 0.5) {
            Hub.radar.observeHeading(smooth, System.currentTimeMillis())
            state.value = state.value.copy(headingDeg = smooth)
        }
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private var pollN = 0
    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            // Runs on the main thread: keep it lightweight and offload heavy Wi-Fi parsing to sensorExec.
            try {
                val wifiThrottled = Build.VERSION.SDK_INT >= 30 && runCatching { wm.isScanThrottleEnabled }.getOrDefault(true)
                val scanMod = if (wifiThrottled) 6 else 3   // 30 s when OS throttle is on (Android limit: 4/2min), 15 s when off
                if (pollN++ % scanMod == 0) runCatching { @Suppress("DEPRECATION") wm.startScan() }
                sensorExec.execute { runCatching { pollWifi() } }
                runCatching { pollCells() }; runCatching { pollPhone() }; runCatching { keepBleAlive() }
                val cutoff = System.currentTimeMillis() - 60_000
                ble.values.removeAll { it.lastSeen < cutoff }
                if (advCache.size > 2000) advCache.values.removeAll { cutoff > it.second }
                val devs = ble.values.sortedByDescending { it.rssi }
                state.value = state.value.copy(ble = devs)
                runCatching { onSightings?.invoke(sightings(devs, state.value.wifi)) }
                    .onFailure { android.util.Log.e("Hunt", "sightings callback failed", it) }
            } catch (e: Exception) {
                android.util.Log.e("Hunt", "sensor poll failed", e)
            } finally {
                if (running) handler.postDelayed(this, 5000)
            }
        }
    }

    /** Everything recent the phone radios saw, as engine sightings (only devices heard in the last 15 s). */
    private fun sightings(devs: List<BleDev>, nets: List<WifiNet>): List<RadioSighting> {
        val recent = System.currentTimeMillis() - 15_000
        val out = ArrayList<RadioSighting>()
        for (d in devs) if (d.lastSeen >= recent) out += RadioSighting(d.addr, "ble", d.label, d.kind, d.rssi, d.detail)
        for (w in nets) {
            if (w.rid != null) out += RadioSighting(w.bssid, "wifi", w.rid.title, "remote_id", w.rssi, w.rid.detail)
            else if (w.kind != null) out += RadioSighting(w.bssid, "wifi", w.label ?: w.ssid, w.kind, w.rssi,
                "Network “${w.ssid.ifEmpty { "(hidden)" }}” ${w.bssid}" + (w.vendor?.let { " · $it" } ?: ""))
        }
        return out
    }

    private fun isGenericVehicleInfraRule(label: String): Boolean {
        val l = label.lowercase()
        return "modem" in l || "router" in l || "mdt" in l || "mobile data terminal" in l || "hospital" in l
    }

    @SuppressLint("MissingPermission")
    private fun pollWifi() {
        runCatching {
            val results = wm.scanResults ?: return
            val maxStamp = results.maxOfOrNull { it.timestamp } ?: 0L
            if (maxStamp > 0L && maxStamp == lastWifiScanStamp && results.size == lastWifiScanCount) return
            lastWifiScanStamp = maxStamp
            lastWifiScanCount = results.size
            val nets = results.map { r ->
                val width = when (r.channelWidth) {
                    WifiScan.CHANNEL_WIDTH_40MHZ -> 40.0; WifiScan.CHANNEL_WIDTH_80MHZ -> 80.0
                    WifiScan.CHANNEL_WIDTH_160MHZ, WifiScan.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> 160.0; else -> 20.0
                }
                val centre = if (r.centerFreq0 > 0 && width > 20) r.centerFreq0.toDouble() else r.frequency.toDouble()
                @Suppress("DEPRECATION") val ssid = r.SSID ?: ""
                val id = Makers.wifi(ssid, r.BSSID)
                var rid: RemoteId.Rid? = null
                val ies = ArrayList<Pair<Int, ByteArray>>()
                if (Build.VERSION.SDK_INT >= 30) runCatching {
                    for (ie in r.informationElements) {
                        val b = ByteArray(ie.bytes.remaining()); ie.bytes.duplicate().get(b)
                        ies += ie.id to b
                        if (ie.id == 221) RemoteId.fromWifiIe(b)?.let { parsed ->
                            rid = rid?.merge(parsed) ?: parsed
                        }
                    }
                }
                // What the AP says it is (WPS maker/model/name, hotspot, Wi-Fi Direct, SSID hints, OUI identity).
                val fp = runCatching { WifiFingerprinter.fingerprint(ssid.ifEmpty { null }, r.BSSID ?: "", WifiIes.parse(ies)) }.getOrNull()
                val ident = fp?.let { f ->
                    (f.model ?: f.kind.takeIf { k -> k != DeviceKind.NETWORK && k != DeviceKind.UNKNOWN }?.label)
                        ?.let { m -> listOfNotNull(f.name?.takeIf { n -> n != ssid }, m).joinToString(" · ") }
                }
                val rule = runCatching { com.hunt.core.ident.RuleDb.matchWifi(r.BSSID ?: "", ssid) }.getOrNull()
                // Only promote hardware-OUI PRIORITY law-enforcement hits that FingerprintDb didn't explicitly classify as SUPPORT/NOTICE,
                // never promoting generic Cradlepoint/Sierra vehicle modems, MDTs, or hospital routers.
                val fpMatches = com.hunt.core.detect.FingerprintDb.bundled.matchWifi(
                    if (r.BSSID != null && Vendors.isPublicWifi(r.BSSID)) r.BSSID else null, ssid
                )
                val promoted = if (id == null && fpMatches.none { it.fp.category != "identity" } &&
                    rule != null && rule.why.startsWith("address prefix") &&
                    rule.rule.category == com.hunt.core.ident.RuleDb.LAW && rule.rule.threat == "PRIORITY" &&
                    !isGenericVehicleInfraRule(rule.rule.label)
                ) {
                    "police" to rule.rule.label
                } else null
                WifiNet(ssid, r.BSSID ?: "", centre, width, r.level, id?.kind ?: promoted?.first, id?.label ?: promoted?.second,
                    Vendors.ouiName(r.BSSID) ?: fp?.brand, rid, ident, rule,
                    seenMs = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - r.timestamp / 1000))
            }
            state.value = state.value.copy(wifi = nets.sortedByDescending { it.rssi })
            val nowMs = System.currentTimeMillis()
            val env = HashMap<String, Int>()
            for (w in nets) {
                if (w.bssid.isNotEmpty() && w.rssi >= -82 && w.seenMs >= nowMs - 25_000L &&
                    w.ident?.contains("hotspot", ignoreCase = true) != true) {
                    env[w.bssid] = w.rssi
                }
            }
            if (env.isNotEmpty()) {
                lastWifiBssids = env
                lastWifiBssidsMs = nowMs
            }
            val recentMs = nowMs - 15_000L
            for (w in nets) {
                if (w.seenMs < recentMs || w.bssid.isEmpty()) continue
                if (w.rid != null) fireUrgent(RadioSighting(w.bssid, "wifi", w.rid.title, "remote_id", w.rssi, w.rid.detail))
                else if (w.kind != null && w.kind in urgentKinds) {
                    fireUrgent(RadioSighting(w.bssid, "wifi", w.label ?: w.ssid, w.kind, w.rssi,
                        "Network “${w.ssid.ifEmpty { "(hidden)" }}” ${w.bssid}" + (w.vendor?.let { " · $it" } ?: "")))
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun pollCells() {
        // Two feeds used to both drive the CSS watcher, so every poll ran observe() twice — once on the fresh
        // modem list, once on the stale allCellInfo cache. When those two lists disagreed on the serving cell
        // (routine during carrier aggregation / reselection) it manufactured a phantom "cell changed in 0 s"
        // event, which was the real source of the constant false PCI-collision / cell-jump alerts.
        //
        // Now the fresh requestCellInfoUpdate callback is the ONLY feed for the detector; the allCellInfo cache
        // still refreshes the UI list (feedWatch = false) and only feeds the detector as a fallback if the modem
        // callback has gone silent for a while (or on API < 29, where the callback does not exist).
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                tm.requestCellInfoUpdate(ctx.mainExecutor, object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(list: MutableList<CellInfo>) { runCatching { applyCells(list, feedWatch = true) } }
                })
            }
            val stale = System.currentTimeMillis() - lastCellWatchFedMs > 10_000L
            runCatching { applyCells(tm.allCellInfo ?: emptyList(), feedWatch = stale) }
        } else {
            runCatching { applyCells(tm.allCellInfo ?: emptyList(), feedWatch = true) }
        }
    }

    private fun cleanInt(v: Int): String = if (v == Int.MAX_VALUE || v < 0) "?" else v.toString()
    private fun cleanLong(v: Long): String = if (v == Long.MAX_VALUE || v < 0L) "?" else v.toString()
    private fun cleanDbm(dbm: Int): Int = if (dbm in -150..-20) dbm else Int.MIN_VALUE

    @Suppress("DEPRECATION")
    private fun plmn(mccStr: () -> String?, mncStr: () -> String?, mccInt: () -> Int, mncInt: () -> Int): String {
        if (Build.VERSION.SDK_INT >= 28) {
            return "${mccStr() ?: ""}${mncStr() ?: ""}"
        }
        val mc = mccInt().takeIf { it != Int.MAX_VALUE && it > 0 } ?: return ""
        val mn = mncInt().takeIf { it != Int.MAX_VALUE && it >= 0 } ?: return ""
        return "%03d%02d".format(mc, mn)
    }

    @androidx.annotation.RequiresApi(29)
    private fun cellObsNr(ci: CellInfo): CellObs? {
        if (ci !is CellInfoNr) return null
        val id = ci.cellIdentity as? android.telephony.CellIdentityNr ?: return null
        val dbm = cleanDbm(ci.cellSignalStrength.dbm)
        return CellObs("5G NR", ci.isRegistered, "${id.mccString ?: ""}${id.mncString ?: ""}",
            cleanLong(id.nci), cleanInt(id.tac), "NR-ARFCN ${cleanInt(id.nrarfcn)}", "PCI ${cleanInt(id.pci)}",
            if (dbm == Int.MIN_VALUE) -120 else dbm)
    }

    @SuppressLint("MissingPermission")
    private fun applyCells(infos: List<CellInfo>, feedWatch: Boolean = true) {
        run {
            val cells = infos.mapNotNull { ci ->
                when {
                    ci is CellInfoLte -> {
                        val id = ci.cellIdentity
                        val ss = ci.cellSignalStrength
                        val dbm = cleanDbm(ss.dbm)
                        val ta = ss.timingAdvance.takeIf { it in 0..1282 }
                        val earfcnInt = id.earfcn.takeIf { it in 1..65535 }
                        val pciInt = id.pci.takeIf { it in 0..503 }
                        // Trust gate: if the modem reports the operating band(s) (API 30+) and none of them matches the
                        // band the downlink EARFCN belongs to, the snapshot's RF fields are internally contradictory
                        // (seen in the wild as EARFCN 9260/B28 reported with mBands=[7]). Such a frame must not feed
                        // the cross-snapshot CSS heuristics or it manufactures phantom "cell jumps" / PCI collisions.
                        val trusted = if (Build.VERSION.SDK_INT >= 30 && earfcnInt != null) {
                            val reported = runCatching { id.bands }.getOrNull()
                            val mapped = com.hunt.core.map.MapAgg.lteBandNumber(earfcnInt)
                            reported == null || reported.isEmpty() || mapped == null || reported.contains(mapped)
                        } else true
                        @Suppress("DEPRECATION")
                        val p = plmn({ id.mccString }, { id.mncString }, { id.mcc }, { id.mnc })
                        CellObs("4G LTE", ci.isRegistered, p, cleanInt(id.ci), cleanInt(id.tac),
                            "EARFCN ${cleanInt(id.earfcn)}", "PCI ${cleanInt(id.pci)}", if (dbm == Int.MIN_VALUE) -120 else dbm,
                            timingAdvance = ta, earfcnInt = earfcnInt, pciInt = pciInt,
                            bandLabel = earfcnInt?.let { com.hunt.core.map.MapAgg.lteBandLabel(it) }, trusted = trusted)
                    }
                    Build.VERSION.SDK_INT >= 29 && ci is CellInfoNr -> cellObsNr(ci)
                    ci is CellInfoWcdma -> {
                        val id = ci.cellIdentity
                        val dbm = cleanDbm(ci.cellSignalStrength.dbm)
                        @Suppress("DEPRECATION")
                        val p = plmn({ id.mccString }, { id.mncString }, { id.mcc }, { id.mnc })
                        CellObs("3G", ci.isRegistered, p, cleanInt(id.cid), cleanInt(id.lac),
                            "UARFCN ${cleanInt(id.uarfcn)}", "PSC ${cleanInt(id.psc)}", if (dbm == Int.MIN_VALUE) -120 else dbm)
                    }
                    ci is CellInfoGsm -> {
                        val id = ci.cellIdentity
                        val dbm = cleanDbm(ci.cellSignalStrength.dbm)
                        @Suppress("DEPRECATION")
                        val p = plmn({ id.mccString }, { id.mncString }, { id.mcc }, { id.mnc })
                        CellObs("2G GSM", ci.isRegistered, p, cleanInt(id.cid), cleanInt(id.lac),
                            "ARFCN ${cleanInt(id.arfcn)}", "BSIC ${cleanInt(id.bsic)}", if (dbm == Int.MIN_VALUE) -120 else dbm)
                    }
                    else -> null
                }
            }
            // In Australia both 2G (2016-18) and 3G (Oct 2024) are switched off: seeing either on AU PLMNs is a real red flag.
            val roaming = runCatching { tm.isNetworkRoaming }.getOrDefault(false)
            val sortedCells = cells.sortedByDescending { it.serving }
            val threeGAu = !roaming && cells.any { it.rat.startsWith("3G") && it.mccMnc.startsWith("505") }
            state.value = state.value.copy(
                cells = sortedCells,
                twoG = cells.any { it.rat.startsWith("2G") },
                threeGAu = threeGAu,
                roaming = roaming,
            )
            // Feed the serving cell + neighbor count + LTE TA/EARFCN/PCI into the modern CSS watcher (phone-only, no
            // HackRF needed). Only the fresh modem feed drives it (feedWatch) — see pollCells. The serving cell is
            // chosen deterministically (strongest registered cell), never by list order, so a CA PCell/SCell pair or
            // a mid-handover double-registration can't flip the "serving" cell between back-to-back snapshots.
            val serving = if (feedWatch) cells.filter { it.serving }.maxByOrNull { it.dbm } else null
            serving?.let { srv ->
                runCatching {
                    val nowMs = System.currentTimeMillis()
                    val nowS = nowMs / 1000.0
                    val freshLoc = if (nowMs - lastLocationMs <= 30_000L) state.value.location else null
                    val neighborCount = cells.count { !it.serving }
                    val findings = Hub.cellWatch.observe(
                        com.hunt.core.detect.CellDowngradeWatch.ServingCell(
                            rat = srv.rat, mccMnc = srv.mccMnc, cellId = srv.cellId, tacLac = srv.tacLac, dbm = srv.dbm,
                            pci = srv.pciInt, earfcn = srv.earfcnInt, timingAdvance = srv.timingAdvance,
                            neighborCount = neighborCount, roaming = roaming, trusted = srv.trusted,
                        ),
                        nowS, freshLoc?.lat, freshLoc?.lon,
                    )
                    lastCellWatchFedMs = nowMs
                    for (f in findings) Hub.engine.ingestFinding(f, nowS)
                }.onFailure { android.util.Log.w("Hunt", "cellWatch failed", it) }
            }
        }
    }

    private fun probeCellSecurityPosture(): String {
        if (Build.VERSION.SDK_INT < 34) return "Android ${Build.VERSION.RELEASE} (OS null-cipher / 2G-block APIs require Android 14+)"
        val parts = ArrayList<String>(2)
        runCatching {
            val m = TelephonyManager::class.java.getMethod("isNullCipherNotificationsEnabled")
            val on = m.invoke(tm) as? Boolean
            if (on != null) parts += "Null-cipher alerts: ${if (on) "ON" else "OFF"}"
        }
        runCatching {
            val m = TelephonyManager::class.java.getMethod("isCellularIdentifierDisclosureNotificationsEnabled")
            val on = m.invoke(tm) as? Boolean
            if (on != null) parts += "IMSI/SUCI disclosure alerts: ${if (on) "ON" else "OFF"}"
        }
        return if (parts.isNotEmpty()) parts.joinToString(" · ")
        else "Android 14+ modem HAL (cipher-notification status restricted by OS/carrier)"
    }

    private fun pollPhone() {
        val airplane = Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        val mobile = !airplane && (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true ||
            runCatching { @Suppress("DEPRECATION") (tm.dataState == TelephonyManager.DATA_CONNECTED) }.getOrDefault(true))
        val gnssFresh = System.currentTimeMillis() - lastGnssStatusMs <= 15_000L
        state.value = state.value.copy(
            airplane = airplane,
            mobileData = mobile,
            gnssUsedSats = if (gnssFresh) gnssUsedSats else null,
            gnssMeanCn0DbHz = if (gnssFresh) gnssMeanCn0DbHz else null,
            cellSecurityStatus = state.value.cellSecurityStatus ?: probeCellSecurityPosture(),
        )
    }

    private fun scanner() = ctx.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner

    @Volatile private var lastBleResult = 0L
    private var lastBleStart = 0L

    private val bleCb = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) {
            // Never zero lastBleStart (that causes an infinite Android BLE throttle lockout): apply exponential backoff.
            if (errorCode == SCAN_FAILED_FEATURE_UNSUPPORTED || errorCode == SCAN_FAILED_APPLICATION_REGISTRATION_FAILED) {
                forceLegacyBle = true
            }
            bleFailStreak = (bleFailStreak + 1).coerceAtMost(4)
            val backoffMs = minOf(120_000L, 30_000L * (1L shl (bleFailStreak - 1)))
            bleBackoffUntilMs = System.currentTimeMillis() + backoffMs
            android.util.Log.w("Hunt", "BLE scan failed (code=$errorCode), backing off ${backoffMs / 1000}s")
        }

        override fun onScanResult(type: Int, r: ScanResult) {
            val now = System.currentTimeMillis()
            lastBleResult = now
            bleFailStreak = 0
            // Offload raw advert decoding + database/regex matching off the main thread for smooth 60 FPS UI.
            if (!running) return
            sensorExec.execute {
                try { handle(r) } catch (e: Exception) { android.util.Log.w("Hunt", "bad BLE advert ignored", e) }
            }
        }

        @SuppressLint("MissingPermission")
        private fun handle(r: ScanResult) {
            val rec = r.scanRecord ?: return
            val addr = r.device.address ?: return
            val bytes = rec.bytes ?: return
            val now = System.currentTimeMillis()
            val adv = AdvParser.fromRawAdvBytes(bytes, addr, r.rssi, now)
            val phy = when {
                r.primaryPhy == android.bluetooth.BluetoothDevice.PHY_LE_CODED ||
                    r.secondaryPhy == android.bluetooth.BluetoothDevice.PHY_LE_CODED -> "LE Coded"
                r.secondaryPhy == android.bluetooth.BluetoothDevice.PHY_LE_2M -> "LE 2M"
                !r.isLegacy -> "LE Ext"
                else -> "LE 1M"
            }
            ingest(addr, adv, r.rssi, rec.deviceName ?: runCatching { r.device.name }.getOrNull(), hackrf = false, rawBytes = bytes, phy = phy)
        }
    }

    private val hackRfMerger = com.hunt.core.ident.BleAdvertMerger()
    private val hackRfPacketCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val hackRfCodedCounter = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile var hackRfChannel = 37
    @Volatile var lastHackRfAdvert = 0L
    @Volatile private var lastHackRfPublishMs = 0L

    val hackRfPackets: Long get() = hackRfPacketCounter.get()
    val hackRfCodedPackets: Long get() = hackRfCodedCounter.get()

    fun resetHackRfBle() {
        hackRfMerger.clear()
        hackRfPacketCounter.set(0L)
        hackRfCodedCounter.set(0L)
        hackRfChannel = 37
    }

    /**
     * An advert the HackRF decoded itself (long-range Bluetooth mode: 1M PHY + BLE 5 Coded PHY S=8/S=2).
     * Offloaded onto [sensorExec] so the 4 Msps USB IQ reader thread never stalls on regex/DB matching.
     * Merges split ADV_IND + SCAN_RSP packets per address and uses the exact over-the-air TxAdd bit
     * (`!p.randomAddress`) for OUI fingerprinting.
     */
    fun onHackRfAdvert(p: com.hunt.core.ble.BlePacket) {
        val now = System.currentTimeMillis()
        lastHackRfAdvert = now
        hackRfPacketCounter.incrementAndGet()
        if (p.phy != "1M") hackRfCodedCounter.incrementAndGet()
        if (!running) return
        sensorExec.execute {
            try {
                val rssi = (p.levelDbfs - HACKRF_DBFS_TO_DBM).toInt().coerceIn(-120, -10)
                val merged = hackRfMerger.merge(p.address, p.advData, rssi, now)
                val phyLabel = if (p.phy == "1M") "HackRF ch${p.channel}" else "HackRF ${p.phy} ch${p.channel}"
                ingest(
                    addr = p.address,
                    adv = merged.adv,
                    rssi = rssi,
                    advName = null,
                    hackrf = true,
                    rawBytes = merged.rawBytes,
                    phy = phyLabel,
                    publicAddrOverride = !p.randomAddress,
                )
                // Publish live HackRF discoveries at up to 1 Hz instead of waiting up to 5 s for poll.
                if (now - lastHackRfPublishMs >= 1_000L) {
                    lastHackRfPublishMs = now
                    val devs = ble.values.sortedByDescending { it.rssi }
                    state.value = state.value.copy(ble = devs)
                }
            } catch (e: Exception) { android.util.Log.w("Hunt", "bad HackRF advert ignored", e) }
        }
    }

    private fun ingest(
        addr: String,
        adv: com.hunt.core.ident.BleAdvertisement,
        rssi: Int,
        advName: String?,
        hackrf: Boolean,
        rawBytes: ByteArray = ByteArray(0),
        phy: String = "",
        publicAddrOverride: Boolean? = null,
    ) {
            val now = System.currentTimeMillis()
            val prev = ble[addr]
            // Feed live BLE readings directly into RadarTracker (with current heading) for both phone & HackRF.
            state.value.headingDeg?.let { h -> Hub.radar.observe(addr, rssi, h, now) }
            val first = prev?.firstSeen ?: now
            // A name sent in one advert is kept for this address (devices alternate adverts with and without it).
            val name = advName ?: adv.localName ?: prev?.name
            val pub = publicAddrOverride ?: Vendors.maybePublic(addr)
            runCatching {
                val findings = Hub.cadence.observe(addr, now, rssi, adv, name, pub)
                for (f in findings) Hub.engine.ingestFinding(f, now / 1000.0)
            }.onFailure { android.util.Log.w("Hunt", "cadence analyzer failed", it) }
            // Fast-path identical repeated adverts from the same address within 1.5 s (skips redundant regex/DB churn).
            val rawHash = if (rawBytes.isNotEmpty()) java.util.Arrays.hashCode(rawBytes) else 0
            if (prev != null && rawHash != 0 && !hackrf && prev.kind != "remote_id") {
                val cached = advCache[addr]
                if (cached != null && cached.first == rawHash && now - cached.second < 1_500L) {
                    ble[addr] = prev.copy(rssi = rssi, lastSeen = now)
                    if (prev.kind in urgentKinds) {
                        fireUrgent(RadioSighting(addr, "ble", prev.label, prev.kind, rssi, prev.detail))
                    }
                    return
                }
            }
            val rawHex = if (rawBytes.isNotEmpty()) com.hunt.core.ident.Hex.upper(rawBytes) else (prev?.rawAdvHex ?: "")
            val phyLabel = phy.ifEmpty { prev?.phy ?: "" }
            // ASTM F3411 Remote ID over Bluetooth: service data on UUID 0xFFFA.
            adv.serviceData16[0xFFFA]?.let { sd ->
                val rid = RemoteId.parse(sd)
                // Drones send Basic ID, Location, Self-ID, System, and Operator ID in separate rotating adverts: merge all fields.
                val was = prev?.rid
                val merged = when {
                    was != null && rid != null -> was.merge(rid)
                    else -> rid ?: was
                }
                val mergedTitle = merged?.title ?: "Drone Remote ID"
                val mergedDetail = merged?.detail ?: ""
                val calTx = com.hunt.core.ident.AdvDecoder.calibratedTxPower1m(adv) ?: prev?.txPower1m
                ble[addr] = BleDev(addr, "remote_id", mergedTitle, rssi, now, mergedDetail, firstSeen = first,
                    viaHackRf = hackrf, group = "Drones", specific = true, rid = merged, rawAdvHex = rawHex,
                    phy = phyLabel, txPower1m = calTx, isRandomAddr = publicAddrOverride?.let { !it } ?: prev?.isRandomAddr)
                fireUrgent(RadioSighting(addr, "ble", mergedTitle, "remote_id", rssi, mergedDetail))
                return
            }
            val rec = adv
            val cids = Makers.companyIds(rec)
            val svcs16 = Makers.services16(rec)
            val vendor = (if (pub) Vendors.ouiName(addr) else null) ?: cids.firstNotNullOfOrNull { Vendors.company(it) }
            val matchedRule = runCatching { com.hunt.core.ident.RuleDb.matchBle(addr, pub, cids, svcs16, name) }.getOrNull() ?: prev?.rule
            val rawId = Makers.ble(rec, addr, name, pub)
            // Promote hardware-verified (OUI/CID/UUID) PRIORITY law-enforcement rule-pack hits when FingerprintDb
            // found no real classification — either nothing, or only a generic vendor/"other" label (which must not
            // silently block a robust police hardware match). Still never overrides a NOTICE or a real threat kind.
            val id = if ((rawId == null || rawId.kind == "other") && matchedRule != null && !matchedRule.why.startsWith("name contains") &&
                matchedRule.rule.category == com.hunt.core.ident.RuleDb.LAW && matchedRule.rule.threat == "PRIORITY" &&
                !isGenericVehicleInfraRule(matchedRule.rule.label)
            ) {
                Makers.BleId("police", matchedRule.rule.label, "Matched ${matchedRule.why}")
            } else rawId
            // General identification (ported from RFWatch): Apple / Fast Pair / Samsung models, Microsoft, beacons,
            // appearance, service and name hints. Hunt's own threat labels (trackers, police, drones...) still win.
            val fp = runCatching { BleFingerprinter.fingerprint(adv, name) }.getOrNull()
            val shownName = name ?: fp?.name
            val model = fp?.model?.let { m -> fp.brand?.takeIf { b -> !m.contains(b, ignoreCase = true) }?.let { "$it $m" } ?: m }
            var specific = true
            var label = when {
                id != null && id.kind != "other" -> id.label + (shownName?.let { " “$it”" } ?: "")
                shownName != null -> shownName + (model?.let { " · $it" } ?: "")
                model != null -> {
                    if (fp.kind == DeviceKind.UNKNOWN && "no payload" in model.lowercase()) specific = false
                    model
                }
                fp != null && fp.kind != DeviceKind.UNKNOWN -> listOfNotNull(fp.brand ?: vendor, fp.kind.label).joinToString(" ")
                id != null -> id.label
                else -> { specific = false; (fp?.brand ?: vendor)?.let { "$it device" } ?: Makers.identity(rec) ?: "Unknown Bluetooth device" }
            }
            // Keep a better label / threat kind / group learned from this device's other adverts rather than dropping back on empty packets.
            val prevWasSpecific = prev != null && prev.specific
            if (!specific && prevWasSpecific) { label = prev!!.label; specific = true }
            val phone = Makers.phoneHint(rec) ?: prev?.phone      // keep the hint across this device's other adverts
            val rawKind = id?.kind ?: "other"
            val finalKind = if (rawKind == "other" && prev != null && prev.kind in stickyThreatKinds) prev.kind else rawKind
            val finalDetail = id?.detail?.ifEmpty { null }
                ?: fp?.evidence?.takeIf { it != "no identifying payload" && !it.startsWith("advert carries only flags") }
                ?: prev?.detail?.ifEmpty { null }
                ?: fp?.evidence ?: ""
            val computedGroup = when {
                com.hunt.core.map.MapAgg.isHackingTool(label) -> "Hacking tools"
                fp?.kind == DeviceKind.FLEET -> "Fleet & GPS trackers"
                else -> bleGroup(
                    finalKind.let { k -> if (k == "notice" && !com.hunt.core.map.MapAgg.isItemTag(label)) "other" else k },
                    fp?.kind, specific, phone,
                )
            }
            val finalGroup = if ((computedGroup == "Unnamed" || computedGroup == "Other named devices") &&
                prev != null && prev.group != "Unnamed" && prev.group != "Other named devices"
            ) prev.group else computedGroup
            val calTx1m = com.hunt.core.ident.AdvDecoder.calibratedTxPower1m(rec) ?: prev?.txPower1m
            val advSummary = listOfNotNull(
                cids.takeIf { it.isNotEmpty() }?.joinToString(",", "c:") { "%04X".format(it) },
                svcs16.takeIf { it.isNotEmpty() }?.joinToString(",", "s:") { "%04X".format(it) },
                rec.serviceUuids128.takeIf { it.isNotEmpty() }?.joinToString(",", "u:") { it.take(8) },
                calTx1m?.let { "tx:$it" },
            ).joinToString(" ").ifEmpty { prev?.adv ?: "" }
            // When the phone recently heard this device (< 10 s), keep the phone's calibrated RSSI for pinpointing,
            // while still merging any richer fingerprint/threat/name/raw bytes decoded by the HackRF.
            val phoneFresh = hackrf && prev != null && !prev.viaHackRf && now - prev.lastSeen < 10_000
            val outRssi = if (phoneFresh) prev!!.rssi else rssi
            val outViaHackRf = if (phoneFresh) false else hackrf
            val outPhy = if (phoneFresh) prev!!.phy else phyLabel
            if (ble.size > 2000) {
                val oldest = ble.entries.minByOrNull { it.value.lastSeen }?.key
                if (oldest != null && oldest != addr) ble.remove(oldest)
            }
            if (rawHash != 0) advCache[addr] = rawHash to now
            // Field diagnostics: record the distinct raw advert (survives live-list eviction) so the
            // exact over-the-air payload of real gear can be exported and turned into a precise signature.
            runCatching {
                Hub.bleRawLog.record(addr, pub, rssi, phyLabel, name, finalKind, label, advSummary, rawHex, matchedRule?.why, hackrf, now)
            }
            ble[addr] = BleDev(addr, finalKind, label, outRssi, now, finalDetail,
                vendor ?: fp?.brand ?: prev?.vendor, name, first, phone, specific, viaHackRf = outViaHackRf,
                group = finalGroup,
                adv = advSummary,
                rule = matchedRule,
                rawAdvHex = if (rawHex.length >= (prev?.rawAdvHex?.length ?: 0)) rawHex else prev!!.rawAdvHex,
                phy = outPhy,
                txPower1m = calTx1m,
                isRandomAddr = publicAddrOverride?.let { !it } ?: prev?.isRandomAddr)
            if (finalKind in urgentKinds) {
                fireUrgent(RadioSighting(addr, "ble", label, finalKind, rssi, finalDetail))
            }
    }

    /** Non-empty priority ScanFilters so Android 8.1–14 keeps catching police/fire/ambulance/military/drones/trackers with screen off. */
    private fun screenOffBleFilters(compact: Boolean = false): List<android.bluetooth.le.ScanFilter> {
        fun mfr(cid: Int) = android.bluetooth.le.ScanFilter.Builder()
            .setManufacturerData(cid, byteArrayOf(), byteArrayOf()).build()
        fun svc16(u16: Int) = android.bluetooth.le.ScanFilter.Builder()
            .setServiceUuid(ParcelUuid.fromString("0000%04x-0000-1000-8000-00805f9b34fb".format(u16))).build()
        fun sd16(u16: Int) = android.bluetooth.le.ScanFilter.Builder()
            .setServiceData(ParcelUuid.fromString("0000%04x-0000-1000-8000-00805f9b34fb".format(u16)), byteArrayOf(), byteArrayOf()).build()
        val core = listOf(
            mfr(0x034D),  // Axon / TASER (police)
            mfr(0x04EC),  // Motorola Solutions (police/fire/ambo)
            mfr(0x088F),  // Tait Communications (QLD/AU P25)
            mfr(0x01A4),  // MSA Safety SCBA (fire trucks)
            mfr(0x04BC),  // Dräger SCBA (fire trucks)
            mfr(0x0A5F),  // Stryker Power-PRO / LIFEPAK (ambulances)
            svc16(0xFE22), // ZOLL X Series defibrillator (QAS ambulances)
            mfr(0x104F),  // Safety Lighting Research AU (emergency lightbars)
            mfr(0x004C),  // Apple (AirTag / Find My / Continuity)
            mfr(0x0075),  // Samsung (SmartTag / Galaxy)
            mfr(0x08AA),  // DJI
            svc16(0xFCB2), // DULT unwanted tracking
            sd16(0xFFFA),  // ASTM F3411 Drone Remote ID
        )
        if (compact) return core
        return core + listOf(
            svc16(0xFC81), svc16(0xFE6B), // Axon services
            svc16(0xFE23), // ZOLL secondary service
            svc16(0xFC6E), // Stryker EMS service
            svc16(0xFCDA), // Dräger SCBA service
            mfr(0x01CA),   // Laerdal Medical EMS
            mfr(0x0B47),   // Gentex / Ops-Core military comms
            mfr(0x0D46),   // Thales defence
            mfr(0x0CCC),   // Kord Defence AU
            mfr(0x0E29),   // Flipper Zero
            svc16(0xFEED), // Tile
            sd16(0xFEAA),  // Google Find My / Eddystone
        )
    }

    @SuppressLint("MissingPermission")
    private fun startBle() {
        val now = System.currentTimeMillis()
        if (now < bleBackoffUntilMs) return
        lastBleStart = now
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        val sc = adapter?.bluetoothLeScanner ?: return
        runCatching { sc.stopScan(bleCb) }
        val filters = if (screenOff && Build.VERSION.SDK_INT >= 27) screenOffBleFilters(compact = false)
            else listOf(android.bluetooth.le.ScanFilter.Builder().build())
        // Enable BLE 5 Extended Advertising + Coded PHY (Long Range Remote ID / beacons) when supported,
        // with automatic fallback to compact filter set / legacy-only scanning on older/quirky controllers.
        val startedExt = !forceLegacyBle && runCatching {
            val sb = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            if (adapter.isLeExtendedAdvertisingSupported) sb.setLegacy(false)
            if (adapter.isLeCodedPhySupported || adapter.isLe2MPhySupported) sb.setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
            sc.startScan(filters, sb.build(), bleCb)
        }.isSuccess
        if (!startedExt) {
            val fallbackFilters = if (screenOff && Build.VERSION.SDK_INT >= 27) screenOffBleFilters(compact = true) else filters
            runCatching {
                sc.startScan(fallbackFilters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), bleCb)
            }
        }
    }

    /**
     * Android silently gives no results while Location or Bluetooth is off (and fails a scan started then), so
     * restart the scan when nothing has arrived for 30 s. Android allows ~5 starts per 30 s; this respects backoff.
     */
    private fun keepBleAlive() {
        val now = System.currentTimeMillis()
        if (now < bleBackoffUntilMs) return
        if (now - lastBleResult > 30_000 && now - lastBleStart > 30_000) startBle()
    }
}
