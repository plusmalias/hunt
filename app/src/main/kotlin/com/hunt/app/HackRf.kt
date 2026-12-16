package com.hunt.app

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.hunt.core.engine.Plan
import com.hunt.core.hackrf.SweepAssembler
import com.hunt.core.hackrf.SweepBlockDecoder
import com.hunt.core.hackrf.Sweep

/**
 * Minimal HackRF One USB driver for sweep mode (the libhackrf calls hackrf_sweep uses), over Android USB host.
 * Receive only: no transmit request is ever sent.
 */
class HackRf(private val usb: UsbManager, val device: UsbDevice) {
    companion object {
        const val VID = 0x1d50
        const val PID_HACKRF_ONE = 0x6089
        private const val OUT = 0x40   // vendor | device | host-to-device
        private const val IN = 0xC0    // vendor | device | device-to-host
        private const val REQ_SET_TRANSCEIVER_MODE = 1
        private const val REQ_SAMPLE_RATE_SET = 6
        private const val REQ_BASEBAND_FILTER_SET = 7
        private const val REQ_BOARD_ID_READ = 14
        private const val REQ_VERSION_STRING_READ = 15
        private const val REQ_AMP_ENABLE = 17
        private const val REQ_SET_LNA_GAIN = 19
        private const val REQ_SET_VGA_GAIN = 20
        private const val REQ_INIT_SWEEP = 26
        private const val REQ_SET_FREQ = 16
        private const val MODE_OFF = 0
        private const val MODE_RECEIVE = 1
        private const val MODE_RX_SWEEP = 5
        private const val TUNE_STEP_MHZ = 20
        private const val OFFSET_HZ = 7_500_000
        private const val STYLE_INTERLEAVED = 1

        fun isHackRf(d: UsbDevice) = d.vendorId == VID && d.productId == PID_HACKRF_ONE
        private const val QUEUE_DEPTH = 8
        private const val QUEUE_BYTES = 262_144
    }

    private var conn: UsbDeviceConnection? = null
    private var iface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    @Volatile private var running = false
    // Bumped on every start/stop: a reader thread that outlived its sweep (join timed out) sees a newer
    // generation and exits instead of reading alongside the new one or reporting errors for it.
    @Volatile private var generation = 0
    @Volatile private var thread: Thread? = null
    var firmware: String = ""; private set

    fun open(): Boolean {
        val c = usb.openDevice(device) ?: return false
        if (device.interfaceCount < 1) { c.close(); return false }
        val i = device.getInterface(0)
        if (!c.claimInterface(i, true)) { c.close(); return false }
        val ep = (0 until i.endpointCount).map { i.getEndpoint(it) }
            .firstOrNull { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        if (ep == null) {                                  // half-enumerated / unexpected firmware: fail cleanly
            runCatching { c.releaseInterface(i) }; c.close(); return false
        }
        conn = c; iface = i
        epIn = ep
        firmware = runCatching {
            val b = ByteArray(255)
            val n = c.controlTransfer(IN, REQ_VERSION_STRING_READ, 0, 0, b, b.size, 500)
            if (n > 0) String(b, 0, n).trim { it <= ' ' } else ""
        }.getOrDefault("")
        return true
    }

    private fun out(req: Int, value: Int, index: Int, data: ByteArray? = null): Boolean =
        (conn?.controlTransfer(OUT, req, value, index, data, data?.size ?: 0, 1000) ?: -1) >= 0

    private fun inByte(req: Int, value: Int): Boolean {
        val b = ByteArray(1)
        // libhackrf: gain goes in wIndex, wValue = 0
        return (conn?.controlTransfer(IN, req, 0, value, b, 1, 1000) ?: -1) >= 1 && b[0].toInt() != 0
    }

    private fun le32(v: Long, b: ByteArray, o: Int) { for (k in 0 until 4) b[o + k] = ((v ushr (8 * k)) and 0xFF).toByte() }

    fun setGains(lna: Int, vga: Int, amp: Boolean) {
        inByte(REQ_SET_LNA_GAIN, (lna / 8) * 8)
        inByte(REQ_SET_VGA_GAIN, (vga / 2) * 2)
        out(REQ_AMP_ENABLE, if (amp) 1 else 0, 0)
    }

    /** Configure and start a sweep over [plan]; each completed sweep is delivered on the reader thread. */
    private fun stillAttached() = usb.deviceList.values.any { it.deviceName == device.deviceName }

    fun startSweep(plan: Plan, lna: Int, vga: Int, amp: Boolean, onSweep: (Sweep) -> Unit, onError: (String) -> Unit,
                   onRecover: (String) -> Unit = {}, adsbSliceMs: Long = 0L, adsbEveryMs: Long = 12_000L,
                   onAdsbIq: ((ByteArray, Int) -> Unit)? = null) {
        stop()
        val c = conn ?: return onError("HackRF not open")
        fun configureSweep(): Boolean {
            val rate = ByteArray(8); le32(20_000_000L, rate, 0); le32(1L, rate, 4)
            out(REQ_SAMPLE_RATE_SET, 0, 0, rate)
            val bw = 15_000_000
            out(REQ_BASEBAND_FILTER_SET, bw and 0xFFFF, bw ushr 16)
            setGains(lna, vga, amp)
            return true
        }
        configureSweep()
        // Frequency list in MHz, each range rounded up to whole 20 MHz tuning steps (like hackrf_sweep).
        val ranges = plan.rangesMHz.sortedBy { it.first }
        val data = ByteArray(9 + ranges.size * 4)
        le32((TUNE_STEP_MHZ * 1_000_000).toLong(), data, 0)
        le32(OFFSET_HZ.toLong(), data, 4)
        data[8] = STYLE_INTERLEAVED.toByte()
        ranges.forEachIndexed { i, (lo, hi) ->
            val steps = 1 + (hi - lo - 1) / TUNE_STEP_MHZ
            val top = lo + steps * TUNE_STEP_MHZ
            data[9 + i * 4] = (lo and 0xFF).toByte(); data[10 + i * 4] = (lo shr 8).toByte()
            data[11 + i * 4] = (top and 0xFF).toByte(); data[12 + i * 4] = (top shr 8).toByte()
        }
        val numBytes = SweepBlockDecoder.BYTES_PER_BLOCK
        if (!out(REQ_INIT_SWEEP, numBytes and 0xFFFF, numBytes ushr 16, data)) return onError("HackRF refused the sweep setup")
        if (!out(REQ_SET_TRANSCEIVER_MODE, MODE_RX_SWEEP, 0)) return onError("HackRF refused sweep mode")
        val ep = epIn ?: return onError("HackRF not open")
        val gen = ++generation
        running = true
        fun live() = running && generation == gen
        val planRanges = plan.rangesMHz
        val wantAdsb = adsbSliceMs > 0L && onAdsbIq != null
        // Blocking bulk reads. (Queued UsbRequests crashed natively in usb_request_wait when a sweep was
        // restarted: cancelled requests were freed while the kernel could still hand them back.)
        thread = Thread({
            val decoder = SweepBlockDecoder()
            val asm = SweepAssembler()
            val chunk = if (android.os.Build.VERSION.SDK_INT >= 28) numBytes * 16 else numBytes   // 256 KB like hackrf_sweep
            val buf = ByteArray(chunk + numBytes)
            val iqBuf = if (wantAdsb) ByteArray(131_072) else ByteArray(0)
            var have = 0
            var fails = 0
            var rearms = 0
            var lastProcErr = 0L
            var sweepStartMs = System.currentTimeMillis()
            fun drainUsb() {
                if (iqBuf.isEmpty()) return
                repeat(4) { if (c.bulkTransfer(ep, iqBuf, 0, iqBuf.size, 15) <= 0) return }
            }
            try {
                while (live()) {
                    // Time-sliced 1090 MHz ADS-B aircraft receive window inside All capture mode (same USB thread: zero join races).
                    if (wantAdsb && System.currentTimeMillis() - sweepStartMs >= adsbEveryMs) {
                        out(REQ_SET_TRANSCEIVER_MODE, MODE_OFF, 0)
                        drainUsb()
                        val adsbRate = ByteArray(8)
                        le32(com.hunt.core.adsb.AdsbRx.SAMPLE_RATE_HZ, adsbRate, 0)
                        le32(1L, adsbRate, 4)
                        out(REQ_SAMPLE_RATE_SET, 0, 0, adsbRate)
                        val adsbBw = com.hunt.core.adsb.AdsbRx.FILTER_HZ
                        out(REQ_BASEBAND_FILTER_SET, adsbBw and 0xFFFF, adsbBw ushr 16)
                        setGains(lna, vga, amp)
                        val tuned = setFreq(com.hunt.core.adsb.AdsbRx.FREQ_HZ) &&
                            out(REQ_SET_TRANSCEIVER_MODE, MODE_RECEIVE, 0)
                        if (tuned) {
                            val sliceEnd = System.currentTimeMillis() + adsbSliceMs
                            var usbLost = false
                            while (live() && System.currentTimeMillis() < sliceEnd) {
                                val r = c.bulkTransfer(ep, iqBuf, 0, iqBuf.size, 250)
                                if (!live()) break
                                if (r <= 0) {
                                    if (!stillAttached()) { if (live()) onError("HackRF USB link lost (power or cable)"); usbLost = true; break }
                                    continue
                                }
                                try {
                                    onAdsbIq!!(iqBuf, r)
                                } catch (e: Exception) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastProcErr > 10_000) {
                                        lastProcErr = now
                                        onRecover("ADS-B error (radio kept running): ${e.javaClass.simpleName}: ${e.message}")
                                    }
                                }
                            }
                            if (usbLost || !live()) break
                        }
                        // Return seamlessly to wideband sweep on the same thread
                        out(REQ_SET_TRANSCEIVER_MODE, MODE_OFF, 0)
                        drainUsb()
                        asm.clear()
                        configureSweep()
                        out(REQ_INIT_SWEEP, numBytes and 0xFFFF, numBytes ushr 16, data)
                        out(REQ_SET_TRANSCEIVER_MODE, MODE_RX_SWEEP, 0)
                        have = 0
                        fails = 0
                        sweepStartMs = System.currentTimeMillis()
                        continue
                    }

                    val n = c.bulkTransfer(ep, buf, have, chunk, 500)
                    if (!live()) break
                    if (n <= 0) {
                        if (!stillAttached()) { if (live()) onError("HackRF USB link lost (power or cable)"); break }
                        if (++fails >= 6) {                     // ~3 s with no data but still attached: re-arm in place
                            if (++rearms > 3) { if (live()) onError("HackRF stopped streaming (re-armed 3×) — check power/cable"); break }
                            onRecover("stream stalled — re-arming sweep (attempt $rearms)")
                            out(REQ_SET_TRANSCEIVER_MODE, MODE_OFF, 0)
                            asm.clear()
                            out(REQ_INIT_SWEEP, numBytes and 0xFFFF, numBytes ushr 16, data)
                            out(REQ_SET_TRANSCEIVER_MODE, MODE_RX_SWEEP, 0)
                            fails = 0; have = 0
                        }
                        continue
                    }
                    if (fails > 0 || rearms > 0) { fails = 0; if (rearms > 0) { onRecover("stream recovered"); rearms = 0 } }
                    have += n
                    val t = System.currentTimeMillis() / 1000.0
                    var off = 0
                    while (have - off >= numBytes) {
                        // Lost alignment, or a stray 0x7F 0x7F inside I/Q data: find the next real header.
                        if (!SweepBlockDecoder.isPlausibleHeader(buf, off, planRanges)) {
                            var k = off + 1
                            while (k < have - 1 && !SweepBlockDecoder.isPlausibleHeader(buf, k, planRanges)) k++
                            off = k; continue
                        }
                        val slices = decoder.decode(buf, off, t, plan.name)
                        off += numBytes
                        // A processing bug (engine / recorder) must not be mistaken for a USB failure and drop the
                        // radio: report it (at most every 10 s) and keep streaming.
                        try {
                            for (sl in slices) asm.feed(sl)?.let(onSweep)
                        } catch (e: Exception) {
                            val now = System.currentTimeMillis()
                            if (now - lastProcErr > 10_000) { lastProcErr = now; onRecover("processing error (radio kept running): ${e.javaClass.simpleName}: ${e.message}") }
                        }
                    }
                    if (off > 0) { System.arraycopy(buf, off, buf, 0, have - off); have -= off }
                }
            } catch (e: Exception) {
                if (live()) onError("USB read failed: ${e.message}")
            }
        }, "hackrf-sweep").apply { isDaemon = true; start() }
    }

    /** Retune while receiving (hackrf_set_freq). */
    fun setFreq(hz: Long): Boolean {
        val d = ByteArray(8); le32(hz / 1_000_000, d, 0); le32(hz % 1_000_000, d, 4)
        return out(REQ_SET_FREQ, 0, 0, d)
    }

    /**
     * Plain IQ receive (hackrf_transfer -r): [rateHz] complex samples/s of interleaved signed 8-bit I/Q, delivered in
     * chunks on the reader thread. Used for Bluetooth decoding (4 Msps on one advertising channel).
     */
    fun startRx(freqHz: Long, rateHz: Long, filterHz: Int, lna: Int, vga: Int, amp: Boolean,
                onIq: (ByteArray, Int) -> Unit, onError: (String) -> Unit, onRecover: (String) -> Unit = {},
                transferBytes: Int = 262_144, queued: Boolean = false) {
        stop()
        val c = conn ?: return onError("HackRF not open")
        val rate = ByteArray(8); le32(rateHz, rate, 0); le32(1L, rate, 4)
        out(REQ_SAMPLE_RATE_SET, 0, 0, rate)
        out(REQ_BASEBAND_FILTER_SET, filterHz and 0xFFFF, filterHz ushr 16)
        setGains(lna, vga, amp)
        if (!setFreq(freqHz)) return onError("HackRF refused the frequency")
        if (!out(REQ_SET_TRANSCEIVER_MODE, MODE_RECEIVE, 0)) return onError("HackRF refused receive mode")
        val ep = epIn ?: return onError("HackRF not open")
        val gen = ++generation
        running = true
        fun live() = running && generation == gen
        // Queued native receive (several transfers always in flight): no gaps for the HackRF FIFO to overflow in.
        if (queued && UsbRxNative.available) {
            val h = runCatching { UsbRxNative.nStart(c.fileDescriptor, ep.address, QUEUE_DEPTH, QUEUE_BYTES) }.getOrDefault(0L)
            if (h != 0L) {
                synchronized(nativeLock) { nativeRx = h }
                thread = Thread({
                    val buf = ByteArray(QUEUE_BYTES)
                    var lastProcErr = 0L
                    try {
                        while (true) {
                            val n = UsbRxNative.nRead(h, buf)
                            if (n < 0) {
                                if (n != -1 && live()) onError(if (!stillAttached()) "HackRF USB link lost (power or cable)" else "USB read failed ($n)")
                                break
                            }
                            if (n == 0 || !live()) continue          // empty URB, or draining after stop()
                            try { onIq(buf, n) } catch (e: Exception) {
                                val now = System.currentTimeMillis()
                                if (now - lastProcErr > 10_000) { lastProcErr = now; onRecover("processing error (radio kept running): ${e.javaClass.simpleName}: ${e.message}") }
                            }
                        }
                    } finally {
                        synchronized(nativeLock) { if (nativeRx == h) nativeRx = 0L }
                        UsbRxNative.nFree(h)
                    }
                }, "hackrf-rx-q").apply { isDaemon = true; start() }
                return
            }
            onRecover("queued USB receive unavailable — using blocking reads")
        }
        thread = Thread({
            // Larger transfers = fewer gaps between blocking reads (each gap loses samples at high rates, e.g. 20 Msps video).
            val buf = ByteArray(transferBytes)
            var fails = 0
            var lastProcErr = 0L
            try {
                while (live()) {
                    val n = c.bulkTransfer(ep, buf, 0, buf.size, 500)
                    if (!live()) break
                    if (n <= 0) {
                        if (!stillAttached()) { if (live()) onError("HackRF USB link lost (power or cable)"); break }
                        if (++fails >= 6) {                     // ~3 s without data: re-arm receive mode
                            onRecover("receive stalled — re-arming")
                            out(REQ_SET_TRANSCEIVER_MODE, MODE_OFF, 0); out(REQ_SET_TRANSCEIVER_MODE, MODE_RECEIVE, 0)
                            fails = 0
                        }
                        continue
                    }
                    fails = 0
                    try { onIq(buf, n) } catch (e: Exception) {
                        val now = System.currentTimeMillis()
                        if (now - lastProcErr > 10_000) { lastProcErr = now; onRecover("processing error (radio kept running): ${e.javaClass.simpleName}: ${e.message}") }
                    }
                }
            } catch (e: Exception) {
                if (live()) onError("USB read failed: ${e.message}")
            }
        }, "hackrf-rx").apply { isDaemon = true; start() }
    }

    private val nativeLock = Any()
    private var nativeRx = 0L

    fun stop() {
        running = false
        generation++
        synchronized(nativeLock) { if (nativeRx != 0L) UsbRxNative.nCancel(nativeRx) }   // reader drains, frees, exits
        val t = thread
        if (t != null && Thread.currentThread() !== t) t.join(1500)   // never join ourselves (error path)
        thread = null
        runCatching { out(REQ_SET_TRANSCEIVER_MODE, MODE_OFF, 0) }
    }

    fun close() {
        stop()
        runCatching { iface?.let { conn?.releaseInterface(it) } }
        runCatching { conn?.close() }
        conn = null
    }
}
