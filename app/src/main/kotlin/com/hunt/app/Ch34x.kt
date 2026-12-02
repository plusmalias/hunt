package com.hunt.app

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.hunt.core.marauder.Ch34xBaud
import com.hunt.core.marauder.MarauderPort

/**
 * CH340/CH341 USB-serial driver (the chip on the ESP32 Marauder board) as a [MarauderPort], over Android USB host.
 * Init sequence matches the usb-serial-for-android Ch34xSerialDriver. 115200 8N1.
 *
 * CRITICAL: [open] leaves DTR and RTS DEASSERTED (handshake = 0) so attaching does NOT pull the ESP's EN/IO0 and
 * reboot it — the same reason the Mac probe used pyserial dtr=False, rts=False.
 */
class Ch34x(private val usb: UsbManager, val device: UsbDevice) : MarauderPort {
    companion object {
        val VIDS_PIDS = listOf(0x1A86 to 0x7523, 0x1A86 to 0x5523, 0x1A86 to 0x7522)   // CH340, CH341, CH340 variant
        fun isCh34x(d: UsbDevice) = VIDS_PIDS.any { d.vendorId == it.first && d.productId == it.second }

        private const val OUT = 0x40        // vendor | device | host-to-device
        private const val IN = 0xC0         // vendor | device | device-to-host
        private const val REQ_READ_REG = 0x95
        private const val REQ_WRITE_REG = 0x9A
        private const val REQ_SERIAL_INIT = 0xA1
        private const val REQ_MODEM_CTRL = 0xA4
        private const val LCR_8N1 = 0x00C3  // RX|TX enable | 8 data bits
        private const val BIT_DTR = 0x20
        private const val BIT_RTS = 0x40
    }

    private var conn: UsbDeviceConnection? = null
    private var iface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    @Volatile private var opened = false

    override val isOpen: Boolean get() = opened

    private fun ctrlOut(req: Int, value: Int, index: Int): Boolean =
        (conn?.controlTransfer(OUT, req, value, index, null, 0, 1000) ?: -1) >= 0
    private fun ctrlIn(req: Int, value: Int, index: Int): Int {
        val b = ByteArray(2)
        return conn?.controlTransfer(IN, req, value, index, b, b.size, 1000) ?: -1
    }

    fun open(): Boolean {
        val c = usb.openDevice(device) ?: return false
        val i = (0 until device.interfaceCount).map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC } ?: device.getInterface(0)
        if (!c.claimInterface(i, true)) { c.close(); return false }
        var inEp: UsbEndpoint? = null; var outEp: UsbEndpoint? = null
        for (e in (0 until i.endpointCount).map { i.getEndpoint(it) }) {
            if (e.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (e.direction == UsbConstants.USB_DIR_IN) inEp = e else outEp = e
        }
        if (inEp == null || outEp == null) { runCatching { c.releaseInterface(i) }; c.close(); return false }
        conn = c; iface = i; epIn = inEp; epOut = outEp
        android.util.Log.d(TAG, "endpoints in=0x%02X(max %d) out=0x%02X(max %d) ifClass=%d".format(
            inEp.address, inEp.maxPacketSize, outEp.address, outEp.maxPacketSize, i.interfaceClass))

        // --- CH34x init, exact usb-serial-for-android Ch34xSerialDriver order ---
        val v = ctrlIn(REQ_READ_REG, 0x0000, 0x0000)               // read version
        val a = ctrlOut(REQ_SERIAL_INIT, 0x0000, 0x0000)
        setBaudRate(115200)
        ctrlIn(REQ_READ_REG, 0x2518, 0x0000)
        val b = ctrlOut(REQ_WRITE_REG, 0x2518, LCR_8N1)            // line control: RX|TX enable, 8 data bits
        ctrlIn(REQ_READ_REG, 0x0706, 0x0000)
        val d = ctrlOut(REQ_SERIAL_INIT, 0x501f, 0xd90a)           // vendor magic (flow/FIFO)
        setBaudRate(115200)                                        // baud must be set after the magic write
        // DTR and RTS DEASSERTED → do not pull the ESP's EN/IO0 and reboot it on attach. Value is sent inverted.
        setHandshake(dtr = false, rts = false)
        android.util.Log.d(TAG, "init version=$v serialInit=$a lcr=$b magic=$d")
        opened = true
        return true
    }

    private val TAG = "HuntCH34x"
    @Volatile private var reads = 0

    private fun setBaudRate(baud: Int) {
        val r = Ch34xBaud.regsFor(baud)
        ctrlOut(REQ_WRITE_REG, 0x1312, r.reg1312)
        ctrlOut(REQ_WRITE_REG, 0x0f2c, r.reg0f2c)
    }

    /** CH34x modem control: bit SET = asserted; the request value is the inverted bitmask. */
    fun setHandshake(dtr: Boolean, rts: Boolean) {
        var bits = 0
        if (dtr) bits = bits or BIT_DTR
        if (rts) bits = bits or BIT_RTS
        ctrlOut(REQ_MODEM_CTRL, bits.inv() and 0xff, 0x0000)
    }

    /**
     * Pulse EN to reboot the ESP (RTS→EN, DTR→IO0 on the standard auto-reset circuit): hold RTS asserted (EN low)
     * with DTR deasserted (IO0 high = normal boot, not download mode), then release. Used to recover a hung board.
     */
    fun resetEsp() {
        setHandshake(dtr = false, rts = true)    // EN low — hold in reset
        try { Thread.sleep(150) } catch (_: InterruptedException) {}
        setHandshake(dtr = false, rts = false)   // EN high — run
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
        val c = conn; val i = iface
        runCatching { if (c != null && i != null) c.releaseInterface(i) }
        runCatching { c?.close() }
        conn = null; iface = null; epIn = null; epOut = null
    }
}
