package com.hunt.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.hunt.core.flipper.FlipperBleProtocol
import com.hunt.core.flipper.FlipperBleRpcEngine
import com.hunt.core.flipper.FlipperRpc
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Android BLE GATT transport for the Flipper Zero Serial + Protobuf RPC service (0xFE60).
 *
 * Adapted from the ARF Android companion's FlipperBleClient (D4C1-Labs, GPL-3.0; Hunt is GPL-3.0),
 * hardened for Android 8–17 (API 26–37):
 * - Uses a single FIFO [GattOp] queue across descriptor writes, characteristic reads, and chunked RPC
 *   writes so Android's single-operation `BluetoothGatt` never silently drops concurrent operations.
 * - Requests `CONNECTION_PRIORITY_HIGH` (11.25–15 ms interval) + MTU 512 so multi-chunk `fe61` GATT
 *   indications stream 128×64 screen frames smoothly without round-trip lag.
 * - Handles first-time 6-digit BLE pairing (`ACTION_BOND_STATE_CHANGED` -> `BOND_BONDED`) and transient
 *   GATT 133 connection retries cleanly.
 * - Over BLE the Flipper auto-enters Protobuf RPC (never send `start_rpc_session` or `stop_session`).
 */
@SuppressLint("MissingPermission")
class FlipperBle(
    context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onLog(msg: String)
        fun onCandidatesChanged(list: List<Candidate>, scanning: Boolean)
        fun onDeviceInfo(info: Map<String, String>)
        fun onRpcReady(address: String, name: String, mtu: Int)
        fun onScreenFrame(grid: BooleanArray, frameCount: Long)
        fun onDisconnected(reason: String)
    }

    data class Candidate(
        val address: String,
        val name: String,
        val rssi: Int? = null,
        val bonded: Boolean = false,
    )

    private sealed interface GattOp {
        data class WriteDesc(val desc: BluetoothGattDescriptor, val value: ByteArray, val label: String, val rpcCritical: Boolean) : GattOp
        data class ReadChar(val char: BluetoothGattCharacteristic, val label: String) : GattOp
        data class WriteChar(val char: BluetoothGattCharacteristic, val value: ByteArray) : GattOp
        data object NotifyRpcReady : GattOp
    }

    private val appCtx = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private val opLock = Any()
    private val opQueue = ConcurrentLinkedQueue<GattOp>()
    @Volatile private var opInFlight: GattOp? = null
    private var opWatchdog: Runnable? = null
    private var connectTimeout: Runnable? = null

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var rpcWriteChar: BluetoothGattCharacteristic? = null
    @Volatile private var rpcIndicateChar: BluetoothGattCharacteristic? = null
    @Volatile private var rpcOverflowChar: BluetoothGattCharacteristic? = null
    @Volatile private var targetDevice: BluetoothDevice? = null
    @Volatile private var negotiatedMtu: Int = 23
    @Volatile private var rpcReady = false
    @Volatile private var awaitingBond = false
    @Volatile private var closing = false
    private var connectAttempt = 0
    private var bondReceiverRegistered = false

    private val discovered = LinkedHashMap<String, Candidate>()
    private var activeScanCallback: ScanCallback? = null
    private var stopScanRunnable: Runnable? = null
    @Volatile private var scanning = false

    private val devInfo = LinkedHashMap<String, String>()

    private val engine = FlipperBleRpcEngine(
        sendChunk = { chunk -> enqueueRpcChunk(chunk) },
        onScreenFrame = { grid -> listener.onScreenFrame(grid, currentFrameCount()) },
    )

    private fun currentFrameCount(): Long = engine.framesReceived

    val isReady: Boolean get() = rpcReady && gatt != null && rpcWriteChar != null

    private fun log(msg: String) {
        android.util.Log.d(TAG, msg)
        listener.onLog(msg)
    }

    private fun hasConnectPerm(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun hasScanPerm(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    private fun adapter(): BluetoothAdapter? =
        appCtx.getSystemService(BluetoothManager::class.java)?.adapter

    /** Seed candidates from Android's bonded devices and Hunt's passive BLE scanner. */
    fun collectKnownCandidates(): List<Candidate> {
        val bt = adapter() ?: return emptyList()
        if (!bt.isEnabled || !hasConnectPerm()) return emptyList()

        val passiveFlippers = Hub.state.value.sensors.ble
            .filter { d ->
                val fresh = System.currentTimeMillis() - d.lastSeen <= 90_000L
                val isFlip = d.label.contains("Flipper", ignoreCase = true) ||
                    d.adv.contains("0E29", ignoreCase = true) ||
                    d.adv.contains("3080", ignoreCase = true) ||
                    d.adv.contains("3081", ignoreCase = true) ||
                    d.adv.contains("3082", ignoreCase = true) ||
                    d.adv.contains("3083", ignoreCase = true)
                fresh && isFlip
            }
            .associateBy { it.addr.uppercase() }

        synchronized(discovered) {
            for (b in bt.bondedDevices.orEmpty()) {
                val addr = b.address?.uppercase() ?: continue
                val uuids = b.uuids?.map { it.uuid.toString() }.orEmpty()
                val passive = passiveFlippers[addr]
                if (FlipperBleProtocol.isFlipperCandidate(
                        name = b.name,
                        serviceUuids = uuids,
                        knownFlipperFromScan = passive != null,
                    )
                ) {
                    val label = b.name?.takeIf { it.isNotBlank() } ?: passive?.name ?: "Flipper Zero"
                    discovered[addr] = Candidate(addr, label, rssi = passive?.rssi, bonded = true)
                }
            }
            for ((addr, d) in passiveFlippers) {
                val existing = discovered[addr]
                val label = d.name?.takeIf { it.isNotBlank() } ?: existing?.name ?: "Flipper Zero"
                discovered[addr] = Candidate(
                    address = addr,
                    name = label,
                    rssi = d.rssi,
                    bonded = existing?.bonded == true,
                )
            }
            return sortedCandidatesLocked()
        }
    }

    private fun sortedCandidatesLocked(): List<Candidate> =
        discovered.values.sortedWith(
            compareByDescending<Candidate> { it.bonded }
                .thenByDescending { it.rssi ?: -120 }
        )

    private fun publishCandidates() {
        val snap = synchronized(discovered) { sortedCandidatesLocked() }
        listener.onCandidatesChanged(snap, scanning)
    }

    /**
     * Scan for nearby Flipper Zero BLE advertisements for [durationMs].
     * If [autoConnectOnFirst] is true, connects immediately to the first Flipper discovered.
     */
    fun scan(durationMs: Long = 4_000L, autoConnectOnFirst: Boolean = false) {
        if (!hasConnectPerm() || !hasScanPerm()) {
            log("Grant Nearby Devices (Bluetooth Scan & Connect) permission to use Flipper over BLE.")
            if (autoConnectOnFirst) listener.onDisconnected("Bluetooth permission missing")
            return
        }
        val bt = adapter()
        if (bt == null || !bt.isEnabled) {
            log("Bluetooth is turned off — enable Bluetooth on the phone.")
            if (autoConnectOnFirst) listener.onDisconnected("Bluetooth is off")
            return
        }
        stopScan()
        collectKnownCandidates()
        val scanner = bt.bluetoothLeScanner
        if (scanner == null) {
            log("BLE scanner unavailable on this device.")
            if (autoConnectOnFirst) {
                val fallback = synchronized(discovered) { sortedCandidatesLocked().firstOrNull() }
                if (fallback != null) connectAddress(fallback.address)
                else listener.onDisconnected("BLE scanner unavailable")
            }
            return
        }

        scanning = true
        publishCandidates()
        log("Scanning BLE for Flipper Zero…")

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address?.uppercase() ?: return
                val rec = result.scanRecord
                val name = rec?.deviceName?.takeIf { it.isNotBlank() } ?: dev.name
                val uuids = rec?.serviceUuids?.map { it.uuid.toString() }.orEmpty()
                val cids = buildList {
                    val msd = rec?.manufacturerSpecificData
                    if (msd != null) for (i in 0 until msd.size()) add(msd.keyAt(i))
                }
                val knownPassive = Hub.state.value.sensors.ble.any {
                    it.addr.equals(addr, ignoreCase = true) && it.label.contains("Flipper", ignoreCase = true)
                }
                if (!FlipperBleProtocol.isFlipperCandidate(name, uuids, cids, knownPassive)) return

                val bonded = dev.bondState == BluetoothDevice.BOND_BONDED
                val displayName = name?.takeIf { it.isNotBlank() } ?: "Flipper Zero"
                val isNew = synchronized(discovered) {
                    val fresh = !discovered.containsKey(addr)
                    discovered[addr] = Candidate(addr, displayName, rssi = result.rssi, bonded = bonded)
                    fresh
                }
                if (isNew) log("Found $displayName ($addr, ${result.rssi} dBm${if (bonded) ", bonded" else ""})")
                publishCandidates()

                if (autoConnectOnFirst && gatt == null) {
                    stopScan()
                    connectDevice(dev, displayName)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                log("BLE scan failed (code $errorCode)")
                stopScan()
                if (autoConnectOnFirst && gatt == null) {
                    val best = synchronized(discovered) { sortedCandidatesLocked().firstOrNull() }
                    if (best != null) connectAddress(best.address)
                    else listener.onDisconnected("BLE scan failed ($errorCode)")
                }
            }
        }

        activeScanCallback = cb
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val started = runCatching { scanner.startScan(null, settings, cb); true }.getOrElse {
            log("Could not start BLE scan: ${it.message}")
            false
        }
        if (!started) {
            scanning = false
            activeScanCallback = null
            publishCandidates()
            if (autoConnectOnFirst) listener.onDisconnected("Could not start BLE scan")
            return
        }

        val stopTask = Runnable {
            val wasAuto = autoConnectOnFirst && gatt == null
            stopScan()
            val list = synchronized(discovered) { sortedCandidatesLocked() }
            if (wasAuto) {
                val pick = list.firstOrNull()
                if (pick != null) {
                    connectAddress(pick.address)
                } else {
                    log("No Flipper Zero found over BLE — enable Bluetooth on Flipper (Settings → Bluetooth → ON).")
                    listener.onDisconnected("No Flipper found over BLE")
                }
            } else {
                log("BLE scan finished (${list.size} Flipper candidate${if (list.size == 1) "" else "s"}).")
            }
        }
        stopScanRunnable = stopTask
        main.postDelayed(stopTask, durationMs)
    }

    fun stopScan() {
        stopScanRunnable?.let { main.removeCallbacks(it) }
        stopScanRunnable = null
        val cb = activeScanCallback
        activeScanCallback = null
        if (cb != null) {
            runCatching { adapter()?.bluetoothLeScanner?.stopScan(cb) }
        }
        if (scanning) {
            scanning = false
            publishCandidates()
        }
    }

    /**
     * Connect to [address] if given, else auto-pick a known/bonded/live Flipper or scan & auto-connect.
     */
    fun connect(address: String? = null, preferredLastAddress: String? = null) {
        if (!hasConnectPerm()) {
            log("Grant Nearby Devices (Bluetooth Connect) permission in Android Settings.")
            listener.onDisconnected("Bluetooth Connect permission required")
            return
        }
        val bt = adapter()
        if (bt == null || !bt.isEnabled) {
            log("Bluetooth is turned off — enable Bluetooth first.")
            listener.onDisconnected("Bluetooth is off")
            return
        }

        if (!address.isNullOrBlank()) {
            connectAddress(address.uppercase())
            return
        }

        val known = collectKnownCandidates()
        publishCandidates()

        // 1. Prefer the last successfully connected Flipper if bonded or currently heard live.
        val preferred = preferredLastAddress?.uppercase()?.let { last ->
            known.firstOrNull { it.address == last && (it.bonded || it.rssi != null) }
        }
        if (preferred != null) {
            connectAddress(preferred.address)
            return
        }
        // 2. If there is a Flipper heard live right now, or a single bonded Flipper, connect immediately.
        val liveOrSingleBonded = known.firstOrNull { it.rssi != null }
            ?: known.singleOrNull { it.bonded }
        if (liveOrSingleBonded != null) {
            connectAddress(liveOrSingleBonded.address)
            return
        }
        // 3. Otherwise scan actively and auto-connect on first Flipper advert.
        scan(durationMs = 4_000L, autoConnectOnFirst = true)
    }

    fun connectAddress(address: String) {
        val bt = adapter() ?: run { listener.onDisconnected("Bluetooth unavailable"); return }
        val dev = runCatching { bt.getRemoteDevice(address.uppercase()) }.getOrNull() ?: run {
            log("Invalid BLE address: $address")
            listener.onDisconnected("Invalid BLE address")
            return
        }
        val label = synchronized(discovered) { discovered[address.uppercase()]?.name }
            ?: dev.name?.takeIf { it.isNotBlank() }
            ?: "Flipper Zero"
        connectDevice(dev, label)
    }

    private fun connectDevice(device: BluetoothDevice, displayName: String) {
        stopScan()
        closeGattInternal()
        closing = false
        rpcReady = false
        awaitingBond = false
        negotiatedMtu = 23
        connectAttempt = 1
        targetDevice = device
        devInfo.clear()
        devInfo["transport"] = "BLE RPC"
        devInfo["ble_address"] = device.address
        if (displayName.isNotBlank()) devInfo["ble_name"] = displayName
        engine.reset()
        registerBondReceiver()
        openGattAttempt(device, displayName)
    }

    private fun openGattAttempt(device: BluetoothDevice, displayName: String) {
        log("Connecting BLE to $displayName (${device.address})${if (connectAttempt > 1) " [retry]" else ""}…")
        scheduleConnectTimeout()
        val g = runCatching {
            device.connectGatt(appCtx, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        if (g == null) {
            cancelConnectTimeout()
            log("connectGatt() returned null")
            listener.onDisconnected("BLE connect failed")
            return
        }
        gatt = g
    }

    private fun scheduleConnectTimeout() {
        cancelConnectTimeout()
        val task = Runnable {
            if (!rpcReady && !closing) {
                val msg = if (awaitingBond) {
                    "Timed out waiting for Bluetooth pairing confirmation"
                } else {
                    "BLE connection timed out — keep Flipper nearby with Bluetooth ON"
                }
                log(msg)
                disconnect(msg)
            }
        }
        connectTimeout = task
        main.postDelayed(task, if (awaitingBond) 35_000L else 15_000L)
    }

    private fun cancelConnectTimeout() {
        connectTimeout?.let { main.removeCallbacks(it) }
        connectTimeout = null
    }

    // --- High-level RPC actions delegated to FlipperBleRpcEngine ---

    fun startScreenStream() {
        if (!isReady) return
        engine.startScreenStream()
    }

    fun stopScreenStream() {
        if (!isReady) return
        engine.stopScreenStream()
    }

    fun sendKey(key: Int, type: Int = FlipperRpc.TYPE_SHORT) {
        if (!isReady) return
        engine.sendKey(key, type)
    }

    fun readFile(path: String, onComplete: (Result<ByteArray>) -> Unit) {
        if (!isReady) {
            onComplete(Result.failure(IllegalStateException("Flipper BLE RPC is not connected")))
            return
        }
        engine.readFile(path, onComplete)
    }

    fun listDirectory(path: String, onComplete: (Result<List<com.hunt.core.flipper.FlipperCli.StorageEntry>>) -> Unit) {
        if (!isReady) {
            onComplete(Result.failure(IllegalStateException("Flipper BLE RPC is not connected")))
            return
        }
        engine.listDirectory(path, onComplete)
    }

    /** Re-queries GATT Battery (0x180F) + Firmware Revision (0x180A) through the serialized GattOp queue. */
    fun refreshTelemetry() {
        val g = gatt ?: return
        if (!isReady || closing) return
        g.getService(SVC_BATTERY)?.getCharacteristic(CHR_BATTERY)?.let {
            enqueueOp(GattOp.ReadChar(it, "battery"))
        }
        g.getService(SVC_DIS)?.getCharacteristic(CHR_FIRMWARE)?.let {
            enqueueOp(GattOp.ReadChar(it, "firmware_version"))
        }
    }

    fun disconnect(reason: String = "BLE disconnected") {
        closing = true
        stopScan()
        cancelConnectTimeout()
        unregisterBondReceiver()
        engine.reset()
        closeGattInternal()
        listener.onDisconnected(reason)
    }

    private fun closeGattInternal() {
        synchronized(opLock) {
            opQueue.clear()
            opInFlight = null
            cancelOpWatchdogLocked()
        }
        rpcReady = false
        rpcWriteChar = null
        rpcIndicateChar = null
        rpcOverflowChar = null
        val g = gatt
        gatt = null
        runCatching { g?.disconnect() }
        runCatching { g?.close() }
    }

    // --- Bonding BroadcastReceiver ---

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val dev: BluetoothDevice = (if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }) ?: return
            val target = targetDevice ?: return
            if (dev.address != target.address) return

            val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            val prevState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE)
            when (bondState) {
                BluetoothDevice.BOND_BONDING -> {
                    awaitingBond = true
                    scheduleConnectTimeout()
                    log("Confirm the 6-digit pairing code on both the Flipper Zero and your phone…")
                }
                BluetoothDevice.BOND_BONDED -> {
                    log("Bluetooth paired with ${dev.name ?: dev.address}")
                    synchronized(discovered) {
                        val addr = dev.address.uppercase()
                        discovered[addr]?.let { discovered[addr] = it.copy(bonded = true) }
                    }
                    publishCandidates()
                    if (awaitingBond) {
                        awaitingBond = false
                        scheduleConnectTimeout()
                        val g = gatt
                        if (g != null) main.postDelayed({ enqueueRpcSetup(g) }, 150L)
                    }
                }
                BluetoothDevice.BOND_NONE -> {
                    if (prevState == BluetoothDevice.BOND_BONDING && !closing) {
                        awaitingBond = false
                        val msg = "Bluetooth pairing failed or cancelled — if re-pairing, Forget Flipper in Android Bluetooth settings first."
                        log(msg)
                        disconnect(msg)
                    }
                }
            }
        }
    }

    private fun registerBondReceiver() {
        if (bondReceiverRegistered) return
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            appCtx.registerReceiver(bondReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appCtx.registerReceiver(bondReceiver, filter)
        }
        bondReceiverRegistered = true
    }

    private fun unregisterBondReceiver() {
        if (!bondReceiverRegistered) return
        bondReceiverRegistered = false
        runCatching { appCtx.unregisterReceiver(bondReceiver) }
    }

    // --- Single-flight GATT operation queue ---

    private fun enqueueRpcChunk(chunk: ByteArray): Boolean {
        val ch = rpcWriteChar ?: return false
        if (gatt == null || closing) return false
        enqueueOp(GattOp.WriteChar(ch, chunk))
        return true
    }

    private fun enqueueOp(op: GattOp) {
        synchronized(opLock) {
            opQueue.add(op)
            if (opInFlight == null) pumpNextOpLocked()
        }
    }

    private fun completeCurrentOpAndPump() {
        synchronized(opLock) {
            cancelOpWatchdogLocked()
            opInFlight = null
            pumpNextOpLocked()
        }
    }

    private fun pumpNextOpLocked() {
        val g = gatt ?: run { opQueue.clear(); opInFlight = null; return }
        while (true) {
            val next = opQueue.poll() ?: run { opInFlight = null; return }
            if (next is GattOp.NotifyRpcReady) {
                if (!rpcReady && !closing) {
                    rpcReady = true
                    cancelConnectTimeout()
                    val dev = g.device
                    val name = devInfo["ble_name"] ?: dev.name ?: "Flipper Zero"
                    devInfo["mtu"] = "$negotiatedMtu (${FlipperBleProtocol.maxPayloadForMtu(negotiatedMtu)}B payload)"
                    listener.onDeviceInfo(LinkedHashMap(devInfo))
                    main.post { if (!closing && rpcReady) listener.onRpcReady(dev.address, name, negotiatedMtu) }
                }
                continue
            }

            opInFlight = next
            val started = executeOp(g, next)
            if (started) {
                scheduleOpWatchdogLocked(next)
                return
            } else {
                opInFlight = null
                if (next is GattOp.WriteDesc && next.rpcCritical) {
                    log("GATT descriptor write could not start for ${next.label}")
                }
                // Try the next queued op rather than wedging the queue.
            }
        }
    }

    private fun executeOp(g: BluetoothGatt, op: GattOp): Boolean = runCatching {
        when (op) {
            is GattOp.WriteDesc -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(op.desc, op.value) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    op.desc.value = op.value
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(op.desc)
                }
            }
            is GattOp.ReadChar -> g.readCharacteristic(op.char)
            is GattOp.WriteChar -> {
                val hasWrite = (op.char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                val writeType = if (hasWrite) {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(op.char, op.value, writeType) == BluetoothStatusCodes.SUCCESS
                } else {
                    op.char.writeType = writeType
                    @Suppress("DEPRECATION")
                    op.char.value = op.value
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(op.char)
                }
            }
            is GattOp.NotifyRpcReady -> true
        }
    }.getOrDefault(false)

    private fun scheduleOpWatchdogLocked(op: GattOp) {
        cancelOpWatchdogLocked()
        val task = Runnable {
            var timedOut = false
            synchronized(opLock) {
                if (opInFlight === op) {
                    opInFlight = null
                    timedOut = true
                    pumpNextOpLocked()
                }
            }
            if (timedOut) android.util.Log.w(TAG, "GATT op watchdog unstuck queue after timeout: $op")
        }
        opWatchdog = task
        main.postDelayed(task, 2_500L)
    }

    private fun cancelOpWatchdogLocked() {
        opWatchdog?.let { main.removeCallbacks(it) }
        opWatchdog = null
    }

    // --- RPC service & CCCD setup ---

    private fun enqueueRpcSetup(g: BluetoothGatt) {
        val indicate = rpcIndicateChar ?: return
        val overflow = rpcOverflowChar

        synchronized(opLock) {
            opQueue.clear()
            opInFlight = null
            cancelOpWatchdogLocked()
        }

        // 1. Enable GATT INDICATIONS on fe61 (Flipper -> phone RPC frames)
        g.setCharacteristicNotification(indicate, true)
        val indCccd = indicate.getDescriptor(CCCD_UUID)
        if (indCccd != null) {
            val indVal = if ((indicate.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            enqueueOp(GattOp.WriteDesc(indCccd, indVal, "fe61 RPC indicate", rpcCritical = true))
        }

        // 2. Enable GATT NOTIFICATIONS + initial read on fe63 (RX overflow / flow control)
        if (overflow != null) {
            g.setCharacteristicNotification(overflow, true)
            overflow.getDescriptor(CCCD_UUID)?.let { ovCccd ->
                enqueueOp(GattOp.WriteDesc(ovCccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE, "fe63 flow control", rpcCritical = false))
            }
            enqueueOp(GattOp.ReadChar(overflow, "fe63 initial buffer"))
        }

        // 3. Signal RPC ready as soon as fe61/fe63 are live so screen mirror starts without delay!
        enqueueOp(GattOp.NotifyRpcReady)

        // 4. Queue non-blocking Battery (0x180F) + Device Info (0x180A) reads to enrich the Device card.
        g.getService(SVC_BATTERY)?.getCharacteristic(CHR_BATTERY)?.let {
            enqueueOp(GattOp.ReadChar(it, "battery"))
        }
        g.getService(SVC_DIS)?.let { dis ->
            dis.getCharacteristic(CHR_FIRMWARE)?.let { enqueueOp(GattOp.ReadChar(it, "firmware_version")) }
            dis.getCharacteristic(CHR_SOFTWARE)?.let { enqueueOp(GattOp.ReadChar(it, "software_revision")) }
            dis.getCharacteristic(CHR_HARDWARE)?.let { enqueueOp(GattOp.ReadChar(it, "hardware_revision")) }
            dis.getCharacteristic(CHR_SERIAL)?.let { enqueueOp(GattOp.ReadChar(it, "serial_number")) }
        }
    }

    // --- BluetoothGattCallback ---

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (closing || g !== gatt) {
                runCatching { g.close() }
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                // High connection priority (11.25–15 ms interval) cuts fe61 indication RTT ~3-4x for smooth mirroring.
                runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                val mtuStarted = runCatching { g.requestMtu(FlipperBleProtocol.REQUESTED_MTU) }.getOrDefault(false)
                if (!mtuStarted) {
                    main.post { if (g === gatt && !closing) g.discoverServices() }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val dev = targetDevice
                val label = devInfo["ble_name"] ?: dev?.name ?: "Flipper Zero"
                // Retry once on transient Android BLE status 133 during initial connect.
                if (!rpcReady && !awaitingBond && status == 133 && connectAttempt < 2 && dev != null) {
                    connectAttempt++
                    runCatching { g.close() }
                    gatt = null
                    main.postDelayed({ if (!closing) openGattAttempt(dev, label) }, 350L)
                    return
                }
                cancelConnectTimeout()
                unregisterBondReceiver()
                engine.reset()
                closeGattInternal()
                val msg = if (status == BluetoothGatt.GATT_SUCCESS) "Flipper BLE disconnected"
                else "Flipper BLE disconnected (GATT status $status)"
                log(msg)
                listener.onDisconnected(msg)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (closing || g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                negotiatedMtu = mtu
                engine.onMtuChanged(mtu)
                log("BLE MTU $mtu (${FlipperBleProtocol.maxPayloadForMtu(mtu)} B payload)")
            }
            main.post {
                if (g === gatt && !closing) {
                    if (!runCatching { g.discoverServices() }.getOrDefault(false)) {
                        disconnect("BLE service discovery failed to start")
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (closing || g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                disconnect("BLE service discovery failed (status $status)")
                return
            }
            val svc = g.getService(SERIAL_SERVICE_UUID)
            if (svc == null) {
                val msg = "Flipper BLE Serial service (0xFE60) not found — ensure Bluetooth RPC is ON in Flipper Settings → Bluetooth."
                log(msg)
                disconnect(msg)
                return
            }
            val writeCh = svc.getCharacteristic(RPC_WRITE_UUID)
            val indCh = svc.getCharacteristic(RPC_INDICATE_UUID)
            val ovCh = svc.getCharacteristic(RPC_OVERFLOW_UUID)
            if (writeCh == null || indCh == null) {
                val msg = "Flipper RPC characteristics (fe61/fe62) missing on GATT service"
                log(msg)
                disconnect(msg)
                return
            }
            rpcWriteChar = writeCh
            rpcIndicateChar = indCh
            rpcOverflowChar = ovCh

            if (g.device.bondState == BluetoothDevice.BOND_BONDING) {
                awaitingBond = true
                scheduleConnectTimeout()
                log("Pairing in progress — confirm the 6-digit code on Flipper & phone…")
                return
            }
            enqueueRpcSetup(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (closing || g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                val bond = g.device.bondState
                if (bond != BluetoothDevice.BOND_BONDED) {
                    // Protected CCCD triggered or requires BLE bonding (6-digit passkey on Flipper screen).
                    synchronized(opLock) {
                        opQueue.clear()
                        opInFlight = null
                        cancelOpWatchdogLocked()
                    }
                    awaitingBond = true
                    scheduleConnectTimeout()
                    log("Pairing required — confirm the 6-digit code on Flipper & phone…")
                    if (bond == BluetoothDevice.BOND_NONE) {
                        runCatching { g.device.createBond() }
                    }
                    return
                }
                if (descriptor.characteristic?.uuid == RPC_INDICATE_UUID) {
                    val msg = "Flipper rejected encrypted RPC link (status $status) — if pairings were reset on Flipper, Forget it in Android Bluetooth settings and reconnect."
                    log(msg)
                    disconnect(msg)
                    return
                }
            }
            completeCurrentOpAndPump()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (closing || g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                android.util.Log.w(TAG, "Write status=$status on ${characteristic.uuid}")
            }
            completeCurrentOpAndPump()
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (closing || g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) handleCharRead(characteristic.uuid, value)
            completeCurrentOpAndPump()
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= 33 || closing || g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                @Suppress("DEPRECATION")
                val copy = characteristic.value?.copyOf()
                if (copy != null) handleCharRead(characteristic.uuid, copy)
            }
            completeCurrentOpAndPump()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (closing || g !== gatt) return
            handleCharNotification(characteristic.uuid, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33 || closing || g !== gatt) return
            @Suppress("DEPRECATION")
            val copy = characteristic.value?.copyOf() ?: return
            handleCharNotification(characteristic.uuid, copy)
        }
    }

    private fun handleCharRead(uuid: UUID, data: ByteArray) {
        when (uuid) {
            RPC_OVERFLOW_UUID -> engine.onOverflowBytes(data)
            CHR_BATTERY -> if (data.isNotEmpty()) {
                devInfo["battery"] = "${data[0].toInt() and 0xFF}%"
                listener.onDeviceInfo(LinkedHashMap(devInfo))
            }
            CHR_FIRMWARE -> storeDisString("firmware_version", data)
            CHR_SOFTWARE -> storeDisString("software_revision", data)
            CHR_HARDWARE -> storeDisString("hardware_revision", data)
            CHR_SERIAL -> storeDisString("serial_number", data)
        }
    }

    private fun storeDisString(key: String, data: ByteArray) {
        val s = data.decodeToString().filter { it >= ' ' }.trim()
        if (s.isNotEmpty()) {
            devInfo[key] = s
            listener.onDeviceInfo(LinkedHashMap(devInfo))
        }
    }

    private fun handleCharNotification(uuid: UUID, data: ByteArray) {
        if (data.isEmpty()) return
        when (uuid) {
            RPC_INDICATE_UUID -> engine.onIndicationBytes(data)
            RPC_OVERFLOW_UUID -> engine.onOverflowBytes(data)
        }
    }

    companion object {
        private const val TAG = "HuntFlipperBle"

        val SERIAL_SERVICE_UUID: UUID = UUID.fromString(FlipperBleProtocol.SERIAL_SERVICE_UUID)
        val RPC_INDICATE_UUID: UUID = UUID.fromString(FlipperBleProtocol.RPC_INDICATE_UUID)
        val RPC_WRITE_UUID: UUID = UUID.fromString(FlipperBleProtocol.RPC_WRITE_UUID)
        val RPC_OVERFLOW_UUID: UUID = UUID.fromString(FlipperBleProtocol.RPC_OVERFLOW_UUID)
        val CCCD_UUID: UUID = UUID.fromString(FlipperBleProtocol.CCCD_UUID)

        private val SVC_DIS: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        private val CHR_SERIAL: UUID = UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb")
        private val CHR_FIRMWARE: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
        private val CHR_HARDWARE: UUID = UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb")
        private val CHR_SOFTWARE: UUID = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb")
        private val SVC_BATTERY: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        private val CHR_BATTERY: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    }
}
