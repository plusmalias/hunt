package com.hunt.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.hunt.core.engine.RadioSighting
import com.hunt.core.ident.Makers
import com.hunt.core.ident.Vendors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** A Bluetooth Classic (BR/EDR) device seen by the inquiry scan. */
data class ClassicDev(
    val mac: String, val name: String?, val cls: String, val rssi: Int,
    val kind: String, val label: String, val lastMs: Long,
)

/**
 * Opt-in Bluetooth Classic (BR/EDR) inquiry scan. BLE scanning can't see Classic-only SPP gear —
 * breathalysers, label printers, older two-way radios and handhelds — so they are invisible to Hunt by
 * default. When enabled this periodically runs the adapter's inquiry and classifies each hit by name/OUI
 * through [Makers.classic] (same accurate-evidence demotion as BLE: a sensitive name match is a NOTICE,
 * never a false flash). Off unless the user turns it on — an inquiry blocks the radio ~12 s per sweep,
 * which degrades BLE scanning.
 */
object ClassicScanner {
    val devices = MutableStateFlow<List<ClassicDev>>(emptyList())
    var onSightings: ((List<RadioSighting>) -> Unit)? = null

    private val found = LinkedHashMap<String, ClassicDev>()
    private var scope: CoroutineScope? = null
    private var receiver: BroadcastReceiver? = null
    private var adapter: BluetoothAdapter? = null
    @Volatile private var running = false

    @Synchronized
    fun setEnabled(ctx: Context, on: Boolean) {
        if (on == running) return
        if (on) start(ctx) else stop(ctx)
    }

    @SuppressLint("MissingPermission")
    private fun start(ctx: Context) {
        val app = ctx.applicationContext
        adapter = app.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (adapter?.isEnabled != true) return
        running = true
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        @Suppress("DEPRECATION")
                        val dev = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                        val raw = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                        @Suppress("DEPRECATION")
                        val cls = i.getParcelableExtra<BluetoothClass>(BluetoothDevice.EXTRA_CLASS)
                        val name = runCatching { dev.name }.getOrNull() ?: i.getStringExtra(BluetoothDevice.EXTRA_NAME)
                        record(dev.address, name, cls, if (raw == Short.MIN_VALUE.toInt()) -100 else raw)
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> emit()
                }
            }
        }
        receiver = rx
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(rx, f, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") app.registerReceiver(rx, f)
        val sc = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = sc
        sc.launch {
            while (running) {
                runCatching {
                    if (adapter?.isDiscovering == true) adapter?.cancelDiscovery()
                    adapter?.startDiscovery()
                }
                delay(20_000)   // inquiry runs ~12 s; the pause lets BLE breathe before the next sweep
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stop(ctx: Context) {
        running = false
        scope?.cancel(); scope = null
        runCatching { adapter?.cancelDiscovery() }
        receiver?.let { r -> runCatching { ctx.applicationContext.unregisterReceiver(r) } }
        receiver = null
    }

    @Synchronized
    private fun record(mac: String, name: String?, cls: BluetoothClass?, rssi: Int) {
        val id = runCatching { Makers.classic(mac, name) }.getOrNull()
        val vendor = Vendors.ouiName(mac)
        val kind = id?.kind ?: "classic_bt"
        val label = id?.label ?: name ?: vendor?.let { "$it device" } ?: "Classic BT device"
        found[mac] = ClassicDev(mac, name, majorClass(cls), rssi, kind, label, System.currentTimeMillis())
        if (found.size > 400) {
            val it = found.keys.iterator(); if (it.hasNext()) { it.next(); it.remove() }
        }
    }

    @Synchronized
    private fun emit() {
        val cut = System.currentTimeMillis() - 90_000
        val live = found.values.filter { it.lastMs >= cut }.sortedByDescending { it.rssi }
        devices.value = live
        val sights = live.map { RadioSighting(it.mac, "btc", it.label, it.kind, it.rssi, "Classic BR/EDR · ${it.cls}") }
        if (sights.isNotEmpty()) runCatching { onSightings?.invoke(sights) }
    }

    private fun majorClass(c: BluetoothClass?): String = when (c?.majorDeviceClass) {
        BluetoothClass.Device.Major.PHONE -> "phone"
        BluetoothClass.Device.Major.COMPUTER -> "computer"
        BluetoothClass.Device.Major.AUDIO_VIDEO -> "audio/video"
        BluetoothClass.Device.Major.WEARABLE -> "wearable"
        BluetoothClass.Device.Major.HEALTH -> "health"
        BluetoothClass.Device.Major.IMAGING -> "imaging"
        BluetoothClass.Device.Major.PERIPHERAL -> "peripheral"
        BluetoothClass.Device.Major.NETWORKING -> "networking"
        BluetoothClass.Device.Major.TOY -> "toy"
        else -> "unknown"
    }
}
