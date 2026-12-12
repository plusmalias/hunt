package com.hunt.app

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.hunt.core.marauder.MarauderPort

/**
 * USB CDC-ACM driver for the Flipper Zero Virtual COM Port, exposed as a [MarauderPort] so the pure-Kotlin
 * `FlipperSession` can speak the CLI over it. Works across official/Unleashed/RogueMaster/Momentum/ARF — they
 * all present the same STM32 CDC VCP.
 *
 * Unlike the CH340 ([Ch34x]), the Flipper CLI session only comes alive when **DTR is ASSERTED**
 * (SET_CONTROL_LINE_STATE). If the port opens but reads stay silent, DTR is the first thing to check.
 *
 * NOT YET DEVICE-VERIFIED — no Flipper was connected at build time. The CDC descriptor walk + control transfers
 * follow the standard ACM spec; validate endpoint/interface selection on real hardware (see HANDOFF).
 */
class FlipperCdc(private val usb: UsbManager, val device: UsbDevice) : MarauderPort {
    companion object {
        const val VID = 0x0483            // STMicroelectronics
        const val PID = 0x5740            // STM32 Virtual COM Port (Flipper + many other STM32 boards)

        /** Generic STM32 VCP id is shared, so also require a "Flipper" product/manufacturer string. */
        fun isFlipper(d: UsbDevice): Boolean {
            if (d.vendorId != VID || d.productId != PID) return false
            val name = ((d.manufacturerName ?: "") + " " + (d.productName ?: "")).lowercase()
            return name.isBlank() || name.contains("flipper")   // blank strings (no READ perm yet) → allow, re-check post-grant
        }

        private const val CDC_COMM = 0x02         // USB_CLASS_COMM
        private const val CDC_DATA = 0x0A         // USB_CLASS_CDC_DATA
        // SET_CONTROL_LINE_STATE: host-to-device | class | interface
        private const val RT_CLASS_OUT = 0x21
        private const val SET_LINE_CODING = 0x20
        private const val SET_CONTROL_LINE_STATE = 0x22
        private const val DTR = 0x1
        private const val RTS = 0x2
    }

    private var conn: UsbDeviceConnection? = null
    private var commIf: UsbInterface? = null
    private var dataIf: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    @Volatile private var opened = false
    private val TAG = "HuntFlipperCdc"

    override val isOpen: Boolean get() = opened

    fun open(): Boolean {
        val c = usb.openDevice(device) ?: return false
        // Walk interfaces: first CDC-Comm (for line-state control), first CDC-Data (bulk endpoints).
        var comm: UsbInterface? = null
        var data: UsbInterface? = null
        for (idx in 0 until device.interfaceCount) {
            val i = device.getInterface(idx)
            when (i.interfaceClass) {
                CDC_COMM -> if (comm == null) comm = i
                CDC_DATA -> if (data == null) data = i
            }
        }
        // Fallback: some descriptors report the data iface under vendor class.
        if (data == null) {
            for (idx in 0 until device.interfaceCount) {
                val i = device.getInterface(idx)
                val hasBulk = (0 until i.endpointCount).any { i.getEndpoint(it).type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                if (hasBulk) { data = i; break }
            }
        }
        val d = data
        if (d == null) { c.close(); return false }
        // Claim both interfaces (kernel cdc_acm may hold them → force).
        comm?.let { c.claimInterface(it, true) }
        if (!c.claimInterface(d, true)) { c.close(); return false }

        var inEp: UsbEndpoint? = null; var outEp: UsbEndpoint? = null
        for (e in (0 until d.endpointCount).map { d.getEndpoint(it) }) {
            if (e.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (e.direction == UsbConstants.USB_DIR_IN) inEp = e else outEp = e
        }
        if (inEp == null || outEp == null) {
            comm?.let { runCatching { c.releaseInterface(it) } }
            runCatching { c.releaseInterface(d) }; c.close(); return false
        }

        conn = c; commIf = comm; dataIf = d; epIn = inEp; epOut = outEp
        val ctrlIndex = comm?.id ?: 0
        // 115200 8N1 (Flipper ignores baud on a virtual port, but set it for well-behaved stacks).
        val lineCoding = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0x00, 0x00, 0x08)   // 115200, 1 stop, no parity, 8 data
        c.controlTransfer(RT_CLASS_OUT, SET_LINE_CODING, 0, ctrlIndex, lineCoding, lineCoding.size, 1000)
        // ASSERT DTR (+RTS) — this is what wakes the Flipper CLI session.
        c.controlTransfer(RT_CLASS_OUT, SET_CONTROL_LINE_STATE, DTR or RTS, ctrlIndex, null, 0, 1000)
        android.util.Log.d(TAG, "opened in=0x%02X out=0x%02X comm=%s".format(inEp.address, outEp.address, comm?.id))
        opened = true
        return true
    }

    override fun write(bytes: ByteArray) {
        val c = conn ?: return; val ep = epOut ?: return
        var off = 0
        while (off < bytes.size) {
            val n = c.bulkTransfer(ep, bytes.copyOfRange(off, bytes.size), bytes.size - off, 500)
            if (n <= 0) break
            off += n
        }
    }

    private val rxBuf = ByteArray(4096)
    override fun read(max: Int): ByteArray {
        val c = conn ?: return ByteArray(0); val ep = epIn ?: return ByteArray(0)
        val n = c.bulkTransfer(ep, rxBuf, minOf(max, rxBuf.size), 200)
        return if (n > 0) rxBuf.copyOf(n) else ByteArray(0)
    }

    override fun close() {
        opened = false
        val c = conn
        runCatching { commIf?.let { c?.releaseInterface(it) } }
        runCatching { dataIf?.let { c?.releaseInterface(it) } }
        runCatching { c?.close() }
        conn = null; commIf = null; dataIf = null; epIn = null; epOut = null
    }
}
