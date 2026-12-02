package com.hunt.desktop

import com.hunt.core.dsp.ChannelRx
import com.hunt.core.dsp.ClassificationResult
import com.hunt.core.dsp.SignalClassifier
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine

/** Immutable status snapshot for the Desktop Listen / Signal Classifier / Track console. */
data class ListenStatus(
    val active: Boolean,
    val freqMHz: Double,
    val am: Boolean,
    val channelHz: Double,
    val squelchDb: Double,
    val levelDb: Double,
    val squelchOpen: Boolean,
    val audioReady: Boolean,
    val message: String,
    val classification: ClassificationResult?,
    val strengthHistory: List<Pair<Double, Double>>,
    val iqRecordingFile: String?,
)

/**
 * Port of Android Hunt's live **Listen (NFM/AM)** demodulator + **SignalClassifier ("Looks Like")**
 * + **SigMF IQ Capture** onto Desktop using `:core` [ChannelRx], `:core` [SignalClassifier],
 * `hackrf_transfer -r -` (strictly receive-only!), and JDK 17's built-in `javax.sound.sampled`.
 */
class ListenController(
    private val dataDir: File,
    private val explicitHackRfBin: String? = null,
) {
    private val lock = Any()
    private val running = AtomicBoolean(false)
    @Volatile private var proc: Process? = null
    @Volatile private var worker: Thread? = null

    @Volatile var freqMHz: Double = 477.400; private set
    @Volatile var am: Boolean = false; private set
    @Volatile var channelHz: Double = 12_500.0; private set
    @Volatile var squelchDb: Double = -42.0
    @Volatile var levelDb: Double = -95.0; private set
    @Volatile var squelchOpen: Boolean = false; private set
    @Volatile var audioReady: Boolean = false; private set
    @Volatile var message: String = "Idle — tune any frequency (1–6000 MHz) to listen or classify"; private set
    @Volatile var lastClassification: ClassificationResult? = null; private set
    @Volatile var iqRecordingFile: String? = null; private set

    private val historyLock = Any()
    private val history = ArrayDeque<Pair<Double, Double>>()
    private val iqLock = Any()
    private var iqSnapshotBuf = ByteArray(0)
    private var iqSnapshotLen = 0
    @Volatile private var pendingIqSave: File? = null

    fun isActive(): Boolean = running.get()

    /** Start live NFM/AM audio demodulation on [targetFreqMHz] via receive-only `hackrf_transfer -r -`. */
    fun start(
        targetFreqMHz: Double,
        amMode: Boolean = false,
        bwHz: Double = 12_500.0,
        squelch: Double = -42.0,
        lnaDb: Int = 32,
        vgaDb: Int = 30,
        amp: Boolean = false,
        serial: String? = null,
    ): Pair<Boolean, String> = synchronized(lock) {
        stop()
        val clampedMHz = targetFreqMHz.coerceIn(1.0, 5999.0)
        val bins = HackRfCli.discover(explicitHackRfBin)
        if (!bins.transferReady) {
            message = "hackrf_transfer binary not found — install hackrf tools to listen live."
            return false to message
        }
        val probe = HackRfCli.probe(bins)
        if (!probe.connected) {
            message = probe.summary
            return false to message
        }

        freqMHz = clampedMHz
        am = amMode
        channelHz = bwHz.coerceIn(6_250.0, 25_000.0)
        squelchDb = squelch.coerceIn(-90.0, -5.0)
        lastClassification = null
        synchronized(historyLock) { history.clear() }
        synchronized(iqLock) { iqSnapshotBuf = ByteArray(ChannelRx.FS); iqSnapshotLen = 0 }

        running.set(true)
        message = "Listening on ${"%.4f".format(Locale.US, clampedMHz)} MHz (${if (amMode) "AM" else "NFM"})"

        val t = Thread({
            runListenLoop(bins, clampedMHz, amMode, channelHz, lnaDb, vgaDb, amp, serial)
        }, "hunt-desktop-listen").apply {
            isDaemon = true
            start()
        }
        worker = t
        true to message
    }

    fun stop(): String {
        val was = running.getAndSet(false)
        val p = proc
        proc = null
        if (p != null && p.isAlive) {
            runCatching { p.destroy() }
            runCatching { if (!p.waitFor(700, TimeUnit.MILLISECONDS)) p.destroyForcibly() }
        }
        worker?.interrupt()
        runCatching { worker?.join(1500) }
        worker = null
        squelchOpen = false
        audioReady = false
        if (was) message = "Stopped listening"
        return message
    }

    /** Run `:core` [SignalClassifier.classifyHackRfIq] on the latest captured IQ buffer (or grab a fresh 0.5 s burst!). */
    fun classifyNow(
        targetFreqMHz: Double = freqMHz,
        stepHz: Double = channelHz,
        lnaDb: Int = 32,
        vgaDb: Int = 30,
        amp: Boolean = false,
        serial: String? = null,
    ): Pair<Boolean, ClassificationResult?> {
        // 1. If already listening on this frequency and we have >= 256 KB IQ buffered, classify immediately!
        val buffered: ByteArray? = synchronized(iqLock) {
            if (running.get() && kotlin.math.abs(targetFreqMHz - freqMHz) < 0.005 && iqSnapshotLen >= 262_144) {
                iqSnapshotBuf.copyOf(iqSnapshotLen)
            } else null
        }
        if (buffered != null) {
            val res = SignalClassifier.classifyHackRfIq(buffered, buffered.size, stepHz)
            lastClassification = res
            return true to res
        }

        // 2. Otherwise grab a short 0.5 s receive-only IQ burst (`-n 1000000` samples at 2 Msps) and classify it!
        val bins = HackRfCli.discover(explicitHackRfBin)
        if (!bins.transferReady) return false to null
        val tuneHz = Math.round(targetFreqMHz * 1e6) - ChannelRx.OFFSET_HZ
        val cmd = HackRfCli.buildIqRxCommand(
            bins = bins,
            freqHz = tuneHz.coerceAtLeast(1_000_000L),
            sampleRateHz = ChannelRx.FS.toLong(),
            basebandBwHz = 1_750_000,
            lnaDb = lnaDb,
            vgaDb = vgaDb,
            amp = amp,
            numSamples = (ChannelRx.FS / 2).toLong(),
            serial = serial,
        )
        return runCatching {
            val pb = ProcessBuilder(cmd).redirectErrorStream(false)
            HackRfCli.applyEnv(pb, bins)
            val p = pb.start()
            val bytes = p.inputStream.readBytes()
            p.waitFor(4, TimeUnit.SECONDS)
            if (p.isAlive) p.destroyForcibly()
            if (bytes.size < 65_536) return false to null
            val res = SignalClassifier.classifyHackRfIq(bytes, bytes.size, stepHz)
            lastClassification = res
            true to res
        }.getOrElse { false to null }
    }

    /** Save the latest buffered IQ snapshot + SigMF `.sigmf-meta` file into `~/.hunt-desktop/iq/`. */
    fun saveIqSnapshot(): Pair<Boolean, String> {
        val bytes = synchronized(iqLock) {
            if (iqSnapshotLen < 65_536) null else iqSnapshotBuf.copyOf(iqSnapshotLen)
        } ?: return false to "Start Listen first so IQ samples are buffered."
        val iqDir = File(dataDir, "iq").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val baseName = "hunt-${"%.4f".format(Locale.US, freqMHz)}MHz-$stamp"
        val dataFile = File(iqDir, "$baseName.sigmf-data")
        val metaFile = File(iqDir, "$baseName.sigmf-meta")
        dataFile.writeBytes(bytes)
        val tuneHz = Math.round(freqMHz * 1e6) - ChannelRx.OFFSET_HZ
        val meta = """
            {
              "global": {
                "core:datatype": "ci8",
                "core:sample_rate": ${ChannelRx.FS},
                "core:version": "1.0.0",
                "core:description": "Hunt Desktop IQ capture around ${"%.4f".format(Locale.US, freqMHz)} MHz (tuned offset -${ChannelRx.OFFSET_HZ} Hz)"
              },
              "captures": [
                { "core:sample_start": 0, "core:frequency": $tuneHz }
              ],
              "annotations": []
            }
        """.trimIndent() + "\n"
        metaFile.writeText(meta)
        iqRecordingFile = dataFile.absolutePath
        return true to "Saved ${bytes.size / 1024} KB SigMF IQ -> ${dataFile.name}"
    }

    private fun runListenLoop(
        bins: HackRfBinaries,
        mhz: Double,
        amMode: Boolean,
        bwHz: Double,
        lnaDb: Int,
        vgaDb: Int,
        amp: Boolean,
        serial: String?,
    ) {
        val tuneHz = (Math.round(mhz * 1e6) - ChannelRx.OFFSET_HZ).coerceAtLeast(1_000_000L)
        val cmd = HackRfCli.buildIqRxCommand(
            bins = bins,
            freqHz = tuneHz,
            sampleRateHz = ChannelRx.FS.toLong(),
            basebandBwHz = 1_750_000,
            lnaDb = lnaDb,
            vgaDb = vgaDb,
            amp = amp,
            numSamples = null,
            serial = serial,
        )
        val rx = ChannelRx(amMode, bwHz)
        val pcmShorts = ShortArray(ChannelRx.maxAudio(65_536) + 32)
        val pcmBytes = ByteArray(pcmShorts.size * 2)

        // Open native desktop speaker output (25 kHz 16-bit signed little-endian mono)
        var line: SourceDataLine? = null
        runCatching {
            val fmt = AudioFormat(ChannelRx.AUDIO_HZ.toFloat(), 16, 1, true, false)
            val info = DataLine.Info(SourceDataLine::class.java, fmt)
            if (AudioSystem.isLineSupported(info)) {
                line = (AudioSystem.getLine(info) as SourceDataLine).apply {
                    open(fmt, 16_384)
                    start()
                }
                audioReady = true
            }
        }.onFailure { audioReady = false }

        val pb = ProcessBuilder(cmd).redirectErrorStream(false)
        HackRfCli.applyEnv(pb, bins)
        val p = try {
            pb.start()
        } catch (e: Exception) {
            message = "Listen failed: ${e.message}"
            running.set(false)
            runCatching { line?.close() }
            return
        }
        proc = p
        val iqBuf = ByteArray(65_536)
        var lastHistMs = 0L
        var lastAutoClassifyMs = System.currentTimeMillis()
        try {
            val ins = p.inputStream
            while (running.get()) {
                val n = ins.read(iqBuf)
                if (n <= 0) break

                // Keep a rolling 0.5 s IQ buffer for instant "Looks Like" classification & SigMF save
                synchronized(iqLock) {
                    val space = iqSnapshotBuf.size - iqSnapshotLen
                    if (space >= n) {
                        System.arraycopy(iqBuf, 0, iqSnapshotBuf, iqSnapshotLen, n)
                        iqSnapshotLen += n
                    } else {
                        val copy = minOf(n, iqSnapshotBuf.size)
                        val shift = iqSnapshotBuf.size - copy
                        if (shift > 0) System.arraycopy(iqSnapshotBuf, iqSnapshotBuf.size - shift, iqSnapshotBuf, 0, shift)
                        System.arraycopy(iqBuf, n - copy, iqSnapshotBuf, shift, copy)
                        iqSnapshotLen = iqSnapshotBuf.size
                    }
                }

                val lvl = rx.levelDb
                levelDb = lvl
                val open = lvl >= squelchDb
                squelchOpen = open
                val samples = rx.feed(iqBuf, n, pcmShorts, mute = !open)
                if (samples > 0 && line != null) {
                    var b = 0
                    for (i in 0 until samples) {
                        val v = pcmShorts[i].toInt()
                        pcmBytes[b++] = (v and 0xFF).toByte()
                        pcmBytes[b++] = ((v ushr 8) and 0xFF).toByte()
                    }
                    line?.write(pcmBytes, 0, b)
                }

                val nowMs = System.currentTimeMillis()
                if (nowMs - lastHistMs >= 250L) {
                    lastHistMs = nowMs
                    synchronized(historyLock) {
                        history.addLast((nowMs / 1000.0) to lvl)
                        while (history.size > 240) history.removeFirst()
                    }
                }
                if (open && nowMs - lastAutoClassifyMs >= 4500L && iqSnapshotLen >= 262_144) {
                    lastAutoClassifyMs = nowMs
                    val snap = synchronized(iqLock) { iqSnapshotBuf.copyOf(iqSnapshotLen) }
                    runCatching { lastClassification = SignalClassifier.classifyHackRfIq(snap, snap.size, bwHz) }
                }
            }
        } catch (_: Exception) {
            // Stopped cleanly
        } finally {
            running.set(false)
            if (p.isAlive) p.destroyForcibly()
            if (proc === p) proc = null
            runCatching { line?.stop(); line?.close() }
            audioReady = false
            squelchOpen = false
        }
    }

    fun snapshot(): ListenStatus {
        val hist = synchronized(historyLock) { history.toList() }
        return ListenStatus(
            active = running.get(),
            freqMHz = freqMHz,
            am = am,
            channelHz = channelHz,
            squelchDb = squelchDb,
            levelDb = levelDb,
            squelchOpen = squelchOpen,
            audioReady = audioReady,
            message = message,
            classification = lastClassification,
            strengthHistory = hist,
            iqRecordingFile = iqRecordingFile,
        )
    }

    fun statusJson(): String {
        val s = snapshot()
        val cls = s.classification
        return JsonUtil.obj(
            "active" to s.active,
            "freq_mhz" to s.freqMHz,
            "am" to s.am,
            "channel_hz" to s.channelHz,
            "squelch_db" to s.squelchDb,
            "level_db" to Math.rint(s.levelDb * 10.0) / 10.0,
            "squelch_open" to s.squelchOpen,
            "audio_ready" to s.audioReady,
            "message" to s.message,
            "iq_file" to s.iqRecordingFile,
            "history" to s.strengthHistory.map { (t, db) -> JsonUtil.Raw(JsonUtil.arr(listOf(t, Math.rint(db * 10.0) / 10.0))) },
            "classification" to cls?.let { c ->
                JsonUtil.Raw(
                    JsonUtil.obj(
                        "class" to c.signalClass.name,
                        "display" to c.signalClass.displayName,
                        "label" to c.label,
                        "confidence" to Math.rint(c.confidence * 100.0) / 100.0,
                        "symbol_rate" to c.symbolRate,
                        "snr_db" to Math.rint(c.snrDb * 10.0) / 10.0,
                        "freq_dev_hz" to Math.rint(c.freqDevHz),
                        "am_index" to Math.rint(c.amModulationIndex * 100.0) / 100.0,
                        "detail" to c.detail,
                    )
                )
            },
        )
    }
}
