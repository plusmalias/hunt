package com.hunt.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.hunt.core.ident.DeviceDb
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private fun hasBleConnectPerm(ctx: Context): Boolean =
    Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

private fun describeServiceUuid(uuid: UUID): String {
    val s = uuid.toString().lowercase()
    if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805f9b34fb")) {
        val u16 = s.substring(4, 8).toIntOrNull(16)
        if (u16 != null) {
            val known = DeviceDb.uuid16(u16)?.name ?: standardGattName(u16)
            return "0x%04X".format(u16) + (known?.let { " · $it" } ?: "")
        }
    }
    val known128 = DeviceDb.uuid128(s)?.name
    return if (known128 != null) "$s · $known128" else s
}

private fun standardGattName(u16: Int): String? = when (u16) {
    0x1800 -> "Generic Access"
    0x1801 -> "Generic Attribute"
    0x180A -> "Device Information"
    0x180F -> "Battery Service"
    0x180D -> "Heart Rate"
    0x1812 -> "Human Interface Device (HID)"
    0x181A -> "Environmental Sensing"
    0x1805 -> "Current Time"
    0x1802 -> "Immediate Alert"
    0x1803 -> "Link Loss"
    0x1804 -> "Tx Power"
    else -> null
}

/**
 * On-demand passive-until-tapped GATT Inspector.
 * Connects briefly to read standard Device Information (0x180A), Battery (0x180F),
 * Generic Access Name (0x1800), and enumerate GATT service UUIDs, then disconnects cleanly.
 */
object GattInspector {
    data class Result(
        val status: String,
        val done: Boolean = false,
        val error: String? = null,
        val deviceInfo: Map<String, String> = emptyMap(),
        val batteryPct: Int? = null,
        val services: List<String> = emptyList(),
    )

    private val SVC_GAP = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
    private val CHR_DEV_NAME = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")
    private val SVC_DIS = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    private val SVC_BAT = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    private val CHR_BAT = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

    private val DIS_CHARS = listOf(
        UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb") to "Manufacturer",
        UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb") to "Model",
        UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb") to "Serial",
        UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb") to "Firmware",
        UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb") to "Hardware",
        UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb") to "Software",
    )

    @SuppressLint("MissingPermission")
    fun inspect(ctx: Context, addr: String, onUpdate: (Result) -> Unit): () -> Unit {
        val main = Handler(Looper.getMainLooper())
        fun emit(r: Result) = main.post { onUpdate(r) }

        if (!hasBleConnectPerm(ctx)) {
            emit(Result("Bluetooth Connect permission required", done = true, error = "Grant Nearby Devices permission in Android Settings."))
            return {}
        }
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            emit(Result("Bluetooth is off", done = true, error = "Enable Bluetooth first."))
            return {}
        }
        val dev = runCatching { adapter.getRemoteDevice(addr) }.getOrNull()
        if (dev == null) {
            emit(Result("Invalid BLE address", done = true, error = "Cannot connect to $addr"))
            return {}
        }

        val finished = AtomicBoolean(false)
        var gattRef: BluetoothGatt? = null
        val info = LinkedHashMap<String, String>()
        var battery: Int? = null
        var services: List<String> = emptyList()
        val readQueue = ArrayDeque<Pair<String, BluetoothGattCharacteristic>>()

        fun closeGatt() {
            val g = gattRef
            gattRef = null
            runCatching { g?.disconnect() }
            runCatching { g?.close() }
        }

        lateinit var timeoutTask: Runnable

        fun finish(status: String, error: String? = null) {
            if (!finished.compareAndSet(false, true)) return
            main.removeCallbacks(timeoutTask)
            closeGatt()
            emit(Result(status, done = true, error = error, deviceInfo = info.toMap(), batteryPct = battery, services = services))
        }

        fun nextRead(gatt: BluetoothGatt) {
            while (readQueue.isNotEmpty()) {
                val (label, ch) = readQueue.removeFirst()
                val ok = runCatching { gatt.readCharacteristic(ch) }.getOrDefault(false)
                if (ok) {
                    emit(Result("Reading $label…", done = false, deviceInfo = info.toMap(), batteryPct = battery, services = services))
                    return
                }
            }
            finish("GATT inspection complete (${services.size} services)")
        }

        fun handleReadValue(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray?) {
            if (value != null && value.isNotEmpty()) {
                when (ch.uuid) {
                    CHR_BAT -> battery = value[0].toInt() and 0xFF
                    CHR_DEV_NAME -> {
                        val s = value.decodeToString().filter { it >= ' ' }.trim()
                        if (s.isNotEmpty()) info["GATT Name"] = s
                    }
                    else -> {
                        val label = DIS_CHARS.firstOrNull { it.first == ch.uuid }?.second
                        if (label != null) {
                            val s = value.decodeToString().filter { it >= ' ' }.trim()
                            if (s.isNotEmpty()) info[label] = s
                        }
                    }
                }
            }
            nextRead(gatt)
        }

        timeoutTask = Runnable {
            if (services.isNotEmpty()) finish("Timed out after reading partial GATT info")
            else finish("Timed out (device may be non-connectable or out of range)", error = "No GATT response within 12 s")
        }
        main.postDelayed(timeoutTask, 12_000L)
        emit(Result("Connecting to $addr…"))

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (finished.get()) { closeGatt(); return }
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    emit(Result("Connected — discovering GATT services…"))
                    if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
                        finish("Service discovery failed", error = "discoverServices() returned false")
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (services.isNotEmpty()) finish("Disconnected after reading ${services.size} services")
                    else finish("Connection rejected (status $status)", error = "Device refused connection or is non-connectable")
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (finished.get()) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    finish("Service discovery failed (status $status)", error = "GATT status $status")
                    return
                }
                services = gatt.services.map { describeServiceUuid(it.uuid) }
                gatt.getService(SVC_GAP)?.getCharacteristic(CHR_DEV_NAME)?.let { readQueue.addLast("GATT Name" to it) }
                gatt.getService(SVC_DIS)?.let { dis ->
                    for ((u, name) in DIS_CHARS) dis.getCharacteristic(u)?.let { readQueue.addLast(name to it) }
                }
                gatt.getService(SVC_BAT)?.getCharacteristic(CHR_BAT)?.let { readQueue.addLast("Battery" to it) }
                emit(Result("Found ${services.size} GATT services — reading info…", services = services))
                nextRead(gatt)
            }

            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                if (finished.get()) return
                handleReadValue(gatt, characteristic, if (status == BluetoothGatt.GATT_SUCCESS) value else null)
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                if (Build.VERSION.SDK_INT >= 33 || finished.get()) return
                @Suppress("DEPRECATION")
                handleReadValue(gatt, characteristic, if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value else null)
            }
        }

        gattRef = runCatching { dev.connectGatt(ctx.applicationContext, false, cb, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        if (gattRef == null) {
            finish("Could not open GATT client", error = "connectGatt() returned null")
        }
        return { finish("Cancelled") }
    }
}

/**
 * Active on-demand tracker sound trigger (explicit user tap only — never runs automatically).
 * Implements the three open protocols verified from AirGuard (seemoo-lab):
 *  1. DULT (Google FMDN / Apple iOS 17.5+ / Chipolo / Pebblebee / Moto Tag)
 *  2. Apple Find My accessory sound service (0xFD44)
 *  3. Original Apple AirTag sound service (7DFC9000-...)
 */
object TrackerRinger {
    private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // 1. DULT (Detecting Unwanted Location Trackers)
    private val DULT_SVC = UUID.fromString("15190001-12f4-c226-88ed-2ac5579f2a85")
    private val DULT_CHR = UUID.fromString("8e0c0001-1d68-fb92-bf61-48377421680e")
    private val DULT_START = byteArrayOf(0x00, 0x03)
    private val DULT_STOP = byteArrayOf(0x01, 0x03)

    // 2. Apple Find My (0xFD44)
    private val FINDMY_CHR = UUID.fromString("4f860003-943b-49ef-bed4-2f730304427a")
    private val FINDMY_START = byteArrayOf(0x01, 0x00, 0x03)
    private val FINDMY_STOP = byteArrayOf(0x01, 0x01, 0x03)

    // 3. Original AirTag (1st gen)
    private val AIRTAG_SVC = UUID.fromString("7dfc9000-7d1c-4951-86aa-8d9728f8d66c")
    private val AIRTAG_CHR = UUID.fromString("7dfc9001-7d1c-4951-86aa-8d9728f8d66c")
    private val AIRTAG_START = byteArrayOf(0xAF.toByte())

    private enum class Proto { DULT, FINDMY, AIRTAG }

    fun supportsRing(d: BleDev): Boolean {
        if (d.kind == "tracker" || d.group == "Trackers") return true
        val adv = d.adv.uppercase()
        if ("FCB2" in adv || "FEAA" in adv || "FD44" in adv) return true
        val l = d.label.lowercase()
        return "airtag" in l || "find my" in l || "chipolo" in l || "pebblebee" in l || "moto tag" in l
    }

    @SuppressLint("MissingPermission")
    fun ring(ctx: Context, addr: String, onStatus: (status: String, done: Boolean, ok: Boolean) -> Unit): () -> Unit {
        val main = Handler(Looper.getMainLooper())
        fun emit(msg: String, done: Boolean = false, ok: Boolean = false) = main.post { onStatus(msg, done, ok) }

        if (!hasBleConnectPerm(ctx)) {
            emit("Grant Nearby Devices (Bluetooth Connect) permission to ring trackers.", done = true, ok = false)
            return {}
        }
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            emit("Bluetooth is off.", done = true, ok = false)
            return {}
        }
        val dev = runCatching { adapter.getRemoteDevice(addr) }.getOrNull() ?: run {
            emit("Invalid BLE address $addr", done = true, ok = false)
            return {}
        }

        val finished = AtomicBoolean(false)
        var gattRef: BluetoothGatt? = null
        var proto: Proto? = null
        var soundTriggered = false
        var pendingChar: BluetoothGattCharacteristic? = null
        var pendingPayload: ByteArray? = null
        var stopRunnable: Runnable? = null

        fun closeGatt() {
            stopRunnable?.let { main.removeCallbacks(it) }; stopRunnable = null
            val g = gattRef
            gattRef = null
            runCatching { g?.disconnect() }
            runCatching { g?.close() }
        }

        lateinit var timeoutTask: Runnable

        fun finish(msg: String, ok: Boolean) {
            if (!finished.compareAndSet(false, true)) return
            main.removeCallbacks(timeoutTask)
            closeGatt()
            emit(msg, done = true, ok = ok)
        }

        fun writeRaw(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(ch, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                ch.value = value
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(ch)
            }
        }

        fun writeWithCccd(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            gatt.setCharacteristicNotification(ch, true)
            val cccd = ch.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                val enable = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0)
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                pendingChar = ch
                pendingPayload = value
                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeDescriptor(cccd, enable)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = enable
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(cccd)
                }
            } else {
                writeRaw(gatt, ch, value)
            }
        }

        fun scheduleStop(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, stopBytes: ByteArray, label: String) {
            soundTriggered = true
            emit("Playing sound via $label (listen nearby)…", done = false, ok = true)
            stopRunnable = Runnable {
                if (finished.get()) return@Runnable
                runCatching { writeRaw(gatt, ch, stopBytes) }
                main.postDelayed({ finish("Sound triggered via $label.", ok = true) }, 700L)
            }.also { main.postDelayed(it, 5_000L) }
        }

        timeoutTask = Runnable {
            if (soundTriggered) finish("Sound command sent.", ok = true)
            else finish("Timed out trying to ring tracker (may be near owner or out of range).", ok = false)
        }
        main.postDelayed(timeoutTask, 14_000L)
        emit("Connecting to tracker $addr…")

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (finished.get()) { closeGatt(); return }
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    emit("Connected — checking tracker sound services…")
                    if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
                        finish("Service discovery failed.", ok = false)
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (soundTriggered) finish("Tracker finished playing sound.", ok = true)
                    else finish("Tracker disconnected (status $status) — may be paired near its owner.", ok = false)
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (finished.get()) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    finish("GATT service discovery failed ($status).", ok = false)
                    return
                }
                // Priority 1: DULT (Google FMDN / Apple iOS 17.5+ / Chipolo / Pebblebee / Moto Tag)
                gatt.getService(DULT_SVC)?.getCharacteristic(DULT_CHR)?.let { ch ->
                    proto = Proto.DULT
                    emit("Found DULT sound service — sending start command…")
                    writeWithCccd(gatt, ch, DULT_START)
                    return
                }
                // Priority 2: Apple Find My (0xFD44)
                gatt.services.firstOrNull { it.uuid.toString().lowercase().contains("fd44") }
                    ?.getCharacteristic(FINDMY_CHR)?.let { ch ->
                        proto = Proto.FINDMY
                        emit("Found Find My sound service — sending start command…")
                        writeWithCccd(gatt, ch, FINDMY_START)
                        return
                    }
                // Priority 3: AirTag 1st gen
                gatt.getService(AIRTAG_SVC)?.getCharacteristic(AIRTAG_CHR)?.let { ch ->
                    proto = Proto.AIRTAG
                    soundTriggered = true
                    emit("Playing sound on AirTag (listen nearby)…", done = false, ok = true)
                    writeRaw(gatt, ch, AIRTAG_START)
                    return
                }
                finish("No ring service exposed (tag may be near its owner or an unsupported brand like Tile).", ok = false)
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (finished.get()) return
                val ch = pendingChar ?: return
                val payload = pendingPayload ?: return
                pendingChar = null; pendingPayload = null
                writeRaw(gatt, ch, payload)
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                if (finished.get()) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    if (!soundTriggered) finish("Tracker rejected sound command (status $status — likely near its owner).", ok = false)
                    return
                }
                if (!soundTriggered) {
                    when (proto) {
                        Proto.DULT -> scheduleStop(gatt, ch, DULT_STOP, "DULT / Find My Device")
                        Proto.FINDMY -> scheduleStop(gatt, ch, FINDMY_STOP, "Apple Find My")
                        Proto.AIRTAG -> { soundTriggered = true; emit("Playing sound on AirTag…", done = false, ok = true) }
                        null -> {}
                    }
                }
            }
        }

        gattRef = runCatching { dev.connectGatt(ctx.applicationContext, false, cb, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        if (gattRef == null) finish("Could not open BLE connection.", ok = false)
        return { finish("Cancelled", ok = soundTriggered) }
    }
}
