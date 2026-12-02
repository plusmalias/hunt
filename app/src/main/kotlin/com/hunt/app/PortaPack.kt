package com.hunt.app

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager

/**
 * PortaPack running Mayhem shows up as a USB serial (CDC-ACM) device, not as a HackRF.
 * Its serial shell has a `hackrf` command that leaves Mayhem and hands the radio to HackRF mode
 * (same as the HackRF item in the Mayhem menu); the board then re-enumerates as a HackRF One.
 *
 * Robust sequence (the first version sent the command 0.3 s after opening, often before the shell was ready):
 * set line coding + DTR/RTS, wake the shell and wait for its "ch>" prompt, send `hackrf`, then confirm by
 * watching the PortaPack disappear from USB. Every step is reported through [log].
 */
object PortaPack {
    const val PID_MAYHEM = 0x6018

    fun isMayhem(d: UsbDevice) = d.vendorId == HackRf.VID && d.productId == PID_MAYHEM

    private fun readUntil(conn: UsbDeviceConnection, ep: UsbEndpoint?, needle: String, timeoutMs: Long): String {
        if (ep == null) { Thread.sleep(timeoutMs.coerceAtMost(800)); return "" }
        val sb = StringBuilder()
        val buf = ByteArray(512)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val n = conn.bulkTransfer(ep, buf, buf.size, 200)
            if (n > 0) {
                sb.append(String(buf, 0, n, Charsets.ISO_8859_1))
                if (needle in sb) break
            }
        }
        return sb.toString()
    }

    /** An open Mayhem serial shell (CDC-ACM). Blocking I/O: use off the main thread. */
    class Shell(private val conn: UsbDeviceConnection, private val out: UsbEndpoint, private val inp: UsbEndpoint?) {
        fun send(line: String): Boolean {
            val b = (line + "\r\n").toByteArray()
            return conn.bulkTransfer(out, b, b.size, 1000) > 0
        }
        /** Drains input until [needle] or timeout (keeps the device's TX buffer from filling up). */
        fun read(needle: String, timeoutMs: Long): String = readUntil(conn, inp, needle, timeoutMs)
        fun close() { runCatching { conn.close() } }
    }

    /** Opens the shell and waits for its "ch>" prompt. Returns the shell or a reason it failed. */
    fun openShell(usb: UsbManager, d: UsbDevice, waitMs: Long = 1500): Pair<Shell?, String> {
        val conn = usb.openDevice(d) ?: return null to "could not open PortaPack"
        // Any failure part-way (USB error, device yanked) must not leak the open connection.
        return try { openShellOn(conn, d, waitMs) } catch (e: Exception) { runCatching { conn.close() }; null to "error ${e.message}" }
    }

    private fun openShellOn(conn: UsbDeviceConnection, d: UsbDevice, waitMs: Long): Pair<Shell?, String> {
        val ifaces = (0 until d.interfaceCount).map { d.getInterface(it) }
        val comm = ifaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
        val data = ifaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
        if (data == null || !conn.claimInterface(data, true)) { conn.close(); return null to "no serial interface (SD-card mode? press reset)" }
        comm?.let { conn.claimInterface(it, true) }
        val idx = comm?.id ?: 0
        val coding = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0x00, 0x00, 0x08)   // 115200 8N1
        conn.controlTransfer(0x21, 0x20, 0, idx, coding, coding.size, 500)
        conn.controlTransfer(0x21, 0x22, 0x03, idx, null, 0, 500)                      // DTR | RTS
        val eps = (0 until data.endpointCount).map { data.getEndpoint(it) }
        val out = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        if (out == null) { conn.close(); return null to "no serial OUT endpoint" }
        val inp = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        val sh = Shell(conn, out, inp)
        Thread.sleep(300)
        sh.send("")
        val prompt = sh.read("ch>", waitMs)
        return sh to (if ("ch>" in prompt) "shell ready" else "no prompt seen")
    }

    /** Sets the PortaPack clock (log timestamps were 1988) from the phone's local time. */
    fun setClock(sh: Shell): Boolean {
        val c = java.util.Calendar.getInstance()
        val ok = sh.send("rtcset ${c.get(java.util.Calendar.YEAR)} ${c.get(java.util.Calendar.MONTH) + 1} ${c.get(java.util.Calendar.DAY_OF_MONTH)} " +
            "${c.get(java.util.Calendar.HOUR_OF_DAY)} ${c.get(java.util.Calendar.MINUTE)} ${c.get(java.util.Calendar.SECOND)}")
        return ok && "ok" in sh.read("ok", 1000)
    }

    /** Feeds one GPS fix to Mayhem (Hunt Drive, Foxhunt, recorders listen for it). */
    fun sendGps(sh: Shell, lat: Double, lon: Double, altM: Int, speedKmh: Int, sats: Int): Boolean {
        val ok = sh.send(String.format(java.util.Locale.US, "gotgps %.6f %.6f %d %d %d", lat, lon, altM, speedKmh, sats))
        sh.read("ok", 400)
        return ok
    }

    /** Returns null on success (PortaPack left USB to restart as HackRF), or a reason. Blocking: call off the main thread. */
    fun switchToHackRfMode(usb: UsbManager, d: UsbDevice, log: (String) -> Unit): String? {
        for (attempt in 1..3) {
            val conn = usb.openDevice(d) ?: return "could not open PortaPack"
            try {
                val ifaces = (0 until d.interfaceCount).map { d.getInterface(it) }
                val comm = ifaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
                val data = ifaces.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
                    ?: return "no serial data interface (interfaces: ${ifaces.joinToString { it.interfaceClass.toString() }})"
                if (!conn.claimInterface(data, true)) return "could not claim serial interface"
                comm?.let { conn.claimInterface(it, true) }
                val idx = comm?.id ?: 0
                // SET_LINE_CODING 115200 8N1, then SET_CONTROL_LINE_STATE DTR|RTS: look like a real terminal.
                val coding = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0x00, 0x00, 0x08)
                conn.controlTransfer(0x21, 0x20, 0, idx, coding, coding.size, 500)
                conn.controlTransfer(0x21, 0x22, 0x03, idx, null, 0, 500)
                val eps = (0 until data.endpointCount).map { data.getEndpoint(it) }
                val out = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                    ?: return "no serial OUT endpoint"
                val inp = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                fun send(s: String) = conn.bulkTransfer(out, s.toByteArray(), s.length, 1000)
                Thread.sleep(300L * attempt)                       // give the shell time to start
                send("\r\n")
                val prompt = readUntil(conn, inp, "ch>", 1500L * attempt)
                log("PortaPack shell ${if ("ch>" in prompt) "ready" else "no prompt seen"} (attempt $attempt)")
                if (send("hackrf\r\n") <= 0) { log("PortaPack: command write failed"); continue }
                log("PortaPack: sent 'hackrf'")
            } finally {
                runCatching { conn.close() }
            }
            // Confirm: the Mayhem device must leave the bus within a few seconds.
            val end = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < end) {
                if (usb.deviceList.values.none { it.deviceName == d.deviceName }) { log("PortaPack restarting as HackRF…"); return null }
                Thread.sleep(200)
            }
            log("PortaPack still in Mayhem after attempt $attempt")
        }
        return "PortaPack didn't switch after 3 tries"
    }
}
