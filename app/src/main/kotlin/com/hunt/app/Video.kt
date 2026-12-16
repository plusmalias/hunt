package com.hunt.app

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.hunt.core.video.ChannelScore
import com.hunt.core.video.CompositeDecoder
import com.hunt.core.video.Deinterlace
import com.hunt.core.video.FpvVideoRx
import com.hunt.core.video.Polarity
import com.hunt.core.video.StdMode
import com.hunt.core.video.VideoScan
import com.hunt.core.video.VideoStandard
import com.hunt.core.video.VideoTestSignal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Live analog FPV video (5.8 GHz PAL/NTSC, receive only): HackRF raw IQ → core [FpvVideoRx] → frames for the Video tab.
 *
 * Threads: the HackRF reader thread only copies USB blocks into a fixed pool (never waits on decoding); the
 * "video-decode" thread demodulates, decodes and publishes frames, and drops whole blocks when it falls behind.
 * USB % (bytes received vs 2·fs) and decode speed (× real time) are measured continuously and logged as HuntVideo.
 * Digital FPV (DJI / Walksnail / HDZero) is not composite video and gives no picture.
 */
object Video {
    data class Status(
        val active: Boolean = false,
        val testPattern: Boolean = false,
        val mhz: Double = 0.0,
        val channel: String = "",
        val rate: Int = 20_000_000,
        val locked: Boolean = false,
        val vsync: Boolean = false,
        val standard: String = "",
        val inverted: Boolean = false,
        val fps: Float = 0f,
        val syncPct: Int = 0,
        val powerDb: Float = -99f,
        val usbPct: Int = 0,
        val usbMBps: Float = 0f,
        val decodeX: Float = 0f,
        val droppedBlocks: Long = 0,
        val scanning: Boolean = false,
        val scanText: String = "",
        val scanTop: List<ChannelScore> = emptyList(),
        val capture: String = "",
        val note: String = "",
    )

    val status = MutableStateFlow(Status())
    /** Bumped for every published frame (the UI copies the newest one). */
    val frameSeq = MutableStateFlow(0L)
    /** Bumped to ask the UI to show the Video tab. */
    val goVideo = MutableStateFlow(0)

    // ---- requested configuration (UI writes, service / decode thread read)
    @Volatile var wantMhz = 0.0; private set
    @Volatile var rate = 20_000_000; private set
    @Volatile var stdMode = StdMode.AUTO
    @Volatile var polarity = Polarity.AUTO
    @Volatile var deinterlace = Deinterlace.BOB
    @Volatile var brightness = 0f
    @Volatile var contrast = 1f
    @Volatile var lna = 32; private set
    @Volatile var vga = 24; private set
    @Volatile var amp = true; private set
    @Volatile private var restartSeq = 0
    @Volatile private var scanReq = false
    @Volatile private var captureReqS = 0
    @Volatile private var testRunning = false

    val rates = listOf(20_000_000, 16_000_000, 12_500_000, 10_000_000)

    /** The HackRF should be in video mode. */
    val wanted: Boolean get() = wantMhz > 0.0
    /** Changes to this restart the radio (tuning, rate, gain, a new scan). */
    fun configKey(): String = "$wantMhz|$rate|$lna|$vga|$amp|$restartSeq"

    fun watch(mhz: Double) {
        stopTest()
        wantMhz = mhz.coerceIn(5_000.0, 6_000.0)
        Hub.clearOtherHackRfModes()
        Hub.service?.replanAsync()
    }
    fun watchFromAlert(mhz: Double) { watch(if (mhz in 5_000.0..6_000.0) mhz else 5_800.0); goVideo.value++ }
    fun stepMhz(d: Double) { if (wantMhz > 0) watch(wantMhz + d) }
    fun scan() {
        stopTest()
        scanReq = true; restartSeq++
        if (wantMhz <= 0.0) wantMhz = VideoScan.channels.first().second
        Hub.clearOtherHackRfModes()
        Hub.service?.replanAsync()
    }
    fun stop() {
        wantMhz = 0.0; scanReq = false
        stopTest()
        clearFrame()
        Hub.service?.replanAsync()
    }
    fun setRate(r: Int) { rate = r; restartSeq++; if (testRunning) { val c = testCtx; stopTest(); c?.let { startTest(it) } } else if (wanted) Hub.service?.replanAsync() }
    fun setGain(l: Int, v: Int, a: Boolean) { lna = l; vga = v; amp = a; if (wanted) Hub.service?.replanAsync() }
    /** Another HackRF mode (listen, sweep scope, BLE, ADS-B) was chosen: leave video. */
    fun offForOtherMode() { wantMhz = 0.0; scanReq = false }
    fun captureIq(seconds: Int = 2) { if (wanted) captureReqS = seconds else note("Start video on a channel first") }

    private fun note(s: String) { status.update { it.copy(note = s) } }

    private fun applyConfig(d: CompositeDecoder) {
        if (d.stdMode != stdMode) d.stdMode = stdMode
        if (d.polarity != polarity) d.polarity = polarity
        d.deinterlace = deinterlace
        d.brightness = brightness
        d.contrast = contrast
    }

    // ------------------------------------------------------------------ frames

    private val frameLock = Any()
    private var pub = IntArray(0)
    private var pubW = 0
    private var pubH = 0

    private fun publish(px: IntArray, w: Int, h: Int) {
        synchronized(frameLock) {
            if (pub.size != w * h) pub = IntArray(w * h)
            System.arraycopy(px, 0, pub, 0, w * h); pubW = w; pubH = h
        }
        frameSeq.value = frameSeq.value + 1
    }

    private fun clearFrame() {
        synchronized(frameLock) { pubW = 0; pubH = 0 }
        frameSeq.value = frameSeq.value + 1
    }

    /** Copies the newest frame into [into] (reallocated when the size changed); null before the first frame. */
    fun copyFrame(into: Bitmap?): Bitmap? = synchronized(frameLock) {
        if (pubW == 0) return null
        val b = if (into != null && into.width == pubW && into.height == pubH) into
            else Bitmap.createBitmap(pubW, pubH, Bitmap.Config.ARGB_8888)
        b.setPixels(pub, 0, pubW, 0, 0, pubW, pubH)
        b
    }

    /** Saves the current frame as a PNG in Downloads; returns the file name or an error line. */
    fun snapshot(ctx: Context): String {
        val bmp = copyFrame(null) ?: return "No picture yet"
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val st = status.value
        val name = "Hunt-FPV-$ts-${st.channel.ifEmpty { "%.0f".format(st.mhz) }}.png".replace("/", "-")
        return runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "image/png")
                }
                val uri = ctx.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Downloads not available")
                ctx.contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                "Saved Downloads/$name"
            } else {
                val f = java.io.File(ctx.getExternalFilesDir("video"), name)
                f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                "Saved ${f.absolutePath}"
            }
        }.getOrElse { "Snapshot failed: ${it.message}" }.also { note(it) }
    }

    // ------------------------------------------------------------------ HackRF pipeline

    private class Block(val buf: ByteArray) { var n = 0 }
    private const val POOL = 24
    /** USB transfer + pool block size: 1 MB (~26 ms at 20 Msps) — 256 KB reads lost ~10% of samples between calls on the Pixel. */
    private const val BLOCK = 1 shl 20
    @Volatile private var gen = 0
    private var decodeThread: Thread? = null
    @Volatile private var usbBytes = 0L
    @Volatile private var dropped = 0L
    private val filters = intArrayOf(1_750_000, 2_500_000, 3_500_000, 5_000_000, 5_500_000, 6_000_000, 7_000_000, 8_000_000,
        9_000_000, 10_000_000, 12_000_000, 14_000_000, 15_000_000, 20_000_000, 24_000_000, 28_000_000)
    /** Widest HackRF baseband filter that does not exceed the sample rate (FM video is ~16-18 MHz wide). */
    private fun filterFor(fs: Int) = filters.last { it <= fs }

    /** Called from HuntService.replan (under the service lock) to (re)start video receive on [h]. */
    fun start(h: HackRf, ctx: Context, onData: () -> Unit, onError: (String) -> Unit) {
        stopDecode()
        h.stop()
        val fs = rate
        val mhz = wantMhz
        val doScan = scanReq
        scanReq = false
        val rx = FpvVideoRx(fs, NativeFmDemod.create(fs))
        applyConfig(rx.decoder)
        rx.decoder.onFrame = { px, w, hh -> publish(px, w, hh) }
        val free = ArrayBlockingQueue<Block>(POOL)
        val full = ArrayBlockingQueue<Block>(POOL)
        repeat(POOL) { free.add(Block(ByteArray(BLOCK))) }
        val g = ++gen
        usbBytes = 0; dropped = 0
        val name = VideoScan.nameFor(mhz) ?: ""
        status.update { it.copy(active = true, testPattern = false, mhz = mhz, channel = name, rate = fs, locked = false,
            vsync = false, scanning = doScan, scanText = if (doScan) "Scanning…" else "", note = "") }
        Log.i(TAG, "start ${"%.1f".format(mhz)} MHz $name fs=$fs filter=${filterFor(fs)} lna=$lna vga=$vga amp=$amp scan=$doScan")
        decodeThread = Thread({ decodeLoop(g, rx, free, full, ctx, fs, mhz) }, "video-decode").apply { isDaemon = true; start() }

        // Scan state lives on the reader thread (retunes happen there, as Listen and BLE hopping do).
        val chans = VideoScan.channels
        var scanning = doScan
        var idx = 0
        var skip = BLOCK.toLong()
        val scanBuf = if (doScan) ByteArray((fs * 2L * 0.04).toInt() and 1.inv()) else ByteArray(0)
        var have = 0
        val results = ArrayList<ChannelScore>()
        val firstHz = Math.round((if (doScan) chans[0].second else mhz) * 1e6)

        h.startRx(firstHz, fs.toLong(), filterFor(fs), lna, vga, amp,
            onIq = { buf, n ->
                onData()
                usbBytes += n
                if (scanning) {
                    if (skip > 0) { skip -= n; return@startRx }
                    val k = minOf(n, scanBuf.size - have)
                    System.arraycopy(buf, 0, scanBuf, have, k); have += k
                    if (have == scanBuf.size) {
                        val (cn, cm) = chans[idx]
                        results += VideoScan.score(scanBuf, have, fs, cn, cm, NativeFmDemod.create(fs))
                        idx++; have = 0; skip = BLOCK.toLong()
                        if (idx < chans.size) {
                            h.setFreq(Math.round(chans[idx].second * 1e6))
                            status.update { it.copy(scanText = "Scanning ${chans[idx].first} ${"%.0f".format(chans[idx].second)} MHz ($idx/${chans.size})") }
                        } else {
                            scanning = false
                            val withVideo = results.filter { it.hasVideo }.sortedByDescending { it.score }
                            val best = withVideo.firstOrNull() ?: results.maxByOrNull { it.powerDb }!!
                            val top = (withVideo + results.sortedByDescending { it.score }).distinct().take(5)
                            val text = if (withVideo.isNotEmpty()) "Video on ${best.name} ${"%.0f".format(best.mhz)} MHz"
                                else "No analog video found — strongest ${best.name} ${"%.0f".format(best.mhz)} MHz (${"%.0f".format(best.powerDb)} dB)"
                            Log.i(TAG, "scan done: $text · " + top.joinToString { "${it.name}:${(it.syncFrac * 100).toInt()}%/${"%.0f".format(it.powerDb)}dB" })
                            status.update { it.copy(scanning = false, scanText = text, scanTop = top) }
                            wantMhz = best.mhz
                            restartSeq++                  // always restart on the winner (even when it equals the start channel)
                        }
                    }
                    return@startRx
                }
                val b = free.poll()
                if (b == null) { dropped++; return@startRx }
                System.arraycopy(buf, 0, b.buf, 0, n); b.n = n
                full.offer(b)
            },
            onError = { msg -> stopDecode(); onError(msg) },
            onRecover = { msg -> Log.w(TAG, msg) },
            transferBytes = BLOCK, queued = true)
    }

    private fun decodeLoop(g: Int, rx: FpvVideoRx, free: ArrayBlockingQueue<Block>, full: ArrayBlockingQueue<Block>, ctx: Context, fs: Int, mhz: Double) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        var statAt = SystemClock.elapsedRealtime()
        var usb0 = 0L
        var procNs = 0L
        var dataBytes = 0L
        var fields0 = 0L
        var cap: java.io.OutputStream? = null
        var capLeft = 0L
        var capFile: java.io.File? = null
        try {
            while (gen == g) {
                val b = full.poll(200, TimeUnit.MILLISECONDS)
                if (b != null) {
                    applyConfig(rx.decoder)
                    if (captureReqS > 0 && cap == null) {
                        val sec = captureReqS; captureReqS = 0
                        runCatching {
                            val dir = ctx.getExternalFilesDir("video") ?: error("no storage")
                            if (dir.usableSpace < sec * fs * 2L + 200_000_000L) error("not enough storage")
                            val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                            val hz = Math.round(mhz * 1e6)
                            val base = "fpv-$ts-${hz}Hz-${fs}sps"
                            java.io.File(dir, "$base.sigmf-meta").writeText(
                                "{\"global\":{\"core:datatype\":\"ci8\",\"core:sample_rate\":$fs,\"core:version\":\"1.0.0\",\"core:hw\":\"HackRF One (Hunt)\"," +
                                    "\"core:description\":\"Analog FPV video capture, LNA $lna VGA $vga amp $amp\"}," +
                                    "\"captures\":[{\"core:sample_start\":0,\"core:frequency\":$hz,\"core:datetime\":\"${java.time.Instant.now()}\"}],\"annotations\":[]}\n")
                            capFile = java.io.File(dir, "$base.sigmf-data")
                            cap = java.io.BufferedOutputStream(capFile!!.outputStream(), 1 shl 20)
                            capLeft = sec.toLong() * fs * 2
                            status.update { it.copy(capture = "Recording $sec s of IQ…") }
                        }.onFailure { e -> status.update { it.copy(capture = "Capture failed: ${e.message}") } }
                    }
                    cap?.let { o ->
                        val k = minOf(b.n.toLong(), capLeft).toInt()
                        runCatching { o.write(b.buf, 0, k) }.onFailure { capLeft = 0 }
                        capLeft -= k
                        if (capLeft <= 0) {
                            runCatching { o.close() }
                            cap = null
                            val f = capFile
                            status.update { it.copy(capture = "Saved ${f?.name} (${(f?.length() ?: 0) / 1_000_000} MB) · Android/data/${ctx.packageName}/files/video") }
                            Log.i(TAG, "IQ capture saved ${f?.absolutePath}")
                        }
                    }
                    val t0 = System.nanoTime()
                    rx.feed(b.buf, b.n)
                    procNs += System.nanoTime() - t0
                    dataBytes += b.n
                    free.offer(b)
                }
                val now = SystemClock.elapsedRealtime()
                if (now - statAt >= 1000) {
                    val dt = (now - statAt) / 1000.0
                    val ub = usbBytes
                    val usbRate = (ub - usb0) / dt
                    val d = rx.decoder
                    val decX = if (procNs > 0) ((dataBytes / (2.0 * fs)) / (procNs / 1e9)).toFloat() else 0f
                    val fps = ((d.fields - fields0) / dt).toFloat()
                    status.update { s -> s.copy(
                        locked = d.locked, vsync = d.vsyncLocked, standard = if (d.locked) d.standard.label else "",
                        inverted = d.inverted, fps = fps, syncPct = (d.syncQuality * 100).toInt(), powerDb = rx.demod.powerDb,
                        usbPct = (usbRate / (2.0 * fs) * 100).toInt(), usbMBps = (usbRate / 1e6).toFloat(),
                        decodeX = if (s.scanning) s.decodeX else decX, droppedBlocks = dropped,
                    ) }
                    Log.i(TAG, "fs=${fs / 1e6}M usb=${"%.1f".format(usbRate / 1e6)}MB/s (${(usbRate / (2.0 * fs) * 100).toInt()}%) " +
                        "decode x${"%.2f".format(decX)} drops=$dropped locked=${d.locked} vsync=${d.vsyncLocked} std=${d.standard} " +
                        "inv=${d.inverted} fields/s=${"%.1f".format(fps)} sync=${(d.syncQuality * 100).toInt()}% pwr=${"%.1f".format(rx.demod.powerDb)}dB")
                    statAt = now; usb0 = ub; procNs = 0; dataBytes = 0; fields0 = d.fields
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.e(TAG, "decode thread failed", e)
            status.update { it.copy(note = "Decoder error: ${e.javaClass.simpleName}") }
        } finally {
            runCatching { cap?.close() }
        }
    }

    /** Stops the decode thread (the caller stops / closes the HackRF). Safe to call repeatedly. */
    fun stopDecode() {
        gen++
        val t = decodeThread
        decodeThread = null
        if (t != null && Thread.currentThread() !== t) runCatching { t.join(1000) }
        if (!testRunning) status.update { it.copy(active = false, locked = false, vsync = false, scanning = false, fps = 0f, usbPct = 0, usbMBps = 0f) }
    }

    // ------------------------------------------------------------------ test pattern (no radio)

    @Volatile private var testCtx: Context? = null
    @Volatile private var testGen = 0
    private var testThread: Thread? = null

    /**
     * Runs the decoder on a synthetic FM-modulated test transmission at the selected rate, paced to real time:
     * checks the whole render path and measures this phone's decode speed without a HackRF.
     */
    fun startTest(ctx: Context) {
        if (wanted) { wantMhz = 0.0; Hub.service?.replanAsync() }
        stopTest()
        testCtx = ctx.applicationContext
        val fs = rate
        val std = if (stdMode == StdMode.NTSC) VideoStandard.NTSC else VideoStandard.PAL
        testRunning = true
        val g = ++testGen
        status.value = Status(active = true, testPattern = true, rate = fs, channel = "TEST", note = "Generating ${std.label} test signal…")
        testThread = Thread({
            try {
                val frames = 6
                val iq = VideoTestSignal(std, fs, snrDb = 30.0).generate(frames / (std.fieldHz / 2) + 0.002)
                val rx = FpvVideoRx(fs, NativeFmDemod.create(fs))
                applyConfig(rx.decoder)
                rx.decoder.onFrame = { px, w, hh -> publish(px, w, hh) }
                val chunk = ByteArray(BLOCK)
                var off = 0
                var procNs = 0L
                var bytes = 0L
                var fields0 = 0L
                var statAt = SystemClock.elapsedRealtime()
                val t0 = SystemClock.elapsedRealtimeNanos()
                var fed = 0L
                status.update { it.copy(note = "") }
                while (testGen == g) {
                    val len = minOf(BLOCK, iq.size - off)
                    System.arraycopy(iq, off, chunk, 0, len)
                    off += len; if (off >= iq.size) off = 0
                    applyConfig(rx.decoder)
                    val a = System.nanoTime(); rx.feed(chunk, len); procNs += System.nanoTime() - a
                    bytes += len; fed += len
                    val dueNs = t0 + (fed / (2.0 * fs) * 1e9).toLong()     // pace to real time
                    val wait = (dueNs - SystemClock.elapsedRealtimeNanos()) / 1_000_000
                    if (wait > 0) Thread.sleep(wait)
                    val now = SystemClock.elapsedRealtime()
                    if (now - statAt >= 1000) {
                        val dt = (now - statAt) / 1000.0
                        val d = rx.decoder
                        val decX = ((bytes / (2.0 * fs)) / (procNs / 1e9)).toFloat()
                        status.update { it.copy(locked = d.locked, vsync = d.vsyncLocked, standard = d.standard.label,
                            inverted = d.inverted, fps = ((d.fields - fields0) / dt).toFloat(), syncPct = (d.syncQuality * 100).toInt(),
                            powerDb = rx.demod.powerDb, decodeX = decX) }
                        Log.i(TAG, "test pattern fs=${fs / 1e6}M demod ${rx.demodNs / 1_000_000}ms decoder ${rx.decodeNs / 1_000_000}ms per ${"%.2f".format(bytes / (2.0 * fs))}s decode x${"%.2f".format(decX)} locked=${d.locked} std=${d.standard} fields/s=${"%.1f".format((d.fields - fields0) / dt)}")
                        statAt = now; procNs = 0; bytes = 0; fields0 = d.fields; rx.demodNs = 0; rx.decodeNs = 0
                    }
                }
            } catch (_: InterruptedException) {
            } catch (e: Throwable) {
                Log.e(TAG, "test pattern failed", e)
                status.update { it.copy(note = "Test failed: ${e.javaClass.simpleName}: ${e.message}") }
            }
        }, "video-test").apply { isDaemon = true; priority = Thread.MAX_PRIORITY; start() }
    }

    fun stopTest() {
        if (!testRunning) return
        testRunning = false
        testGen++
        testThread?.let { runCatching { it.join(1000) } }
        testThread = null
        clearFrame()
        status.update { it.copy(active = false, testPattern = false, locked = false, fps = 0f) }
    }

    private const val TAG = "HuntVideo"
}
