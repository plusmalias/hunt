package com.hunt.desktop

import com.hunt.core.adsb.AdsbDecoder
import com.hunt.core.adsb.AdsbRx
import com.hunt.core.adsb.AdsbTracker
import com.hunt.core.adsb.Aircraft
import com.hunt.core.adsb.AircraftRole
import com.hunt.core.adsb.EmergencyStatus
import com.hunt.core.ble.BlePacket
import com.hunt.core.ble.BleRx
import com.hunt.core.detect.BleCadenceAnalyzer
import com.hunt.core.detect.Finding
import com.hunt.core.detect.SweepPlans
import com.hunt.core.detect.Tier
import com.hunt.core.engine.HuntEngine
import com.hunt.core.engine.Location
import com.hunt.core.engine.LogEntry
import com.hunt.core.engine.Mode
import com.hunt.core.engine.RadioSighting
import com.hunt.core.hackrf.Sweep
import com.hunt.core.hackrf.SweepAssembler
import com.hunt.core.ident.AdvParser
import com.hunt.core.ident.BleFingerprinter
import com.hunt.core.ident.DeviceKind
import com.hunt.core.ident.Makers
import com.hunt.core.ident.RemoteId
import com.hunt.core.ident.RuleDb
import com.hunt.core.ident.Vendors
import com.hunt.core.map.Layer
import com.hunt.core.map.MapAgg
import com.hunt.core.map.MapEvent
import com.hunt.core.map.MapItem
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** One live BLE device decoded by the HackRF 4 Msps receiver on desktop. */
data class DesktopBleDevice(
    val addr: String,
    val label: String,
    val kind: String,
    val group: String,
    val vendor: String?,
    val detail: String,
    val rssi: Int,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val hits: Int,
    val advSummary: String = "",
    val name: String? = null,
    val specific: Boolean = false,
    val mergedMacCount: Int = 1,
)

/** Live hardware & session status snapshot sent to the desktop UI. */
data class LiveStatusSnapshot(
    val running: Boolean,
    val demoMode: Boolean,
    val profile: OvernightProfile,
    val phase: String,
    val hardwareStatus: String,
    val probe: HackRfProbe,
    val keepAwakeActive: Boolean,
    val keepAwakeDetail: String,
    val sessionName: String?,
    val sessionDir: String?,
    val startedAtSec: Double?,
    val uptimeSec: Double,
    val sweepsTotal: Long,
    val sweepsPerMin: Double,
    val adsbFrames: Long,
    val blePackets: Long,
    val reconnects: Int,
    val recordingSweeps: Boolean,
    val lowSpace: Boolean,
    val config: ScanConfig,
)

/**
 * Unattended overnight & live desktop capture controller.
 *
 * Orchestrates ONE USB-attached HackRF One across every Android Hunt detector:
 * - Wideband `hackrf_sweep` -> `:core` `HuntEngine` (Drones, Police/Gov radio, VHF/UHF CB, Cell anomalies, Room cameras, DEW/Radar)
 * - Time-sliced / continuous 1090 MHz IQ (`hackrf_transfer -r -`) -> `:core` `AdsbRx` -> `AdsbTracker`
 * - Time-sliced / continuous 2.4 GHz BLE IQ (`hackrf_transfer -r -`) -> `:core` `BleRx` -> `AdvParser`/`Makers`/`BleFingerprinter`/`RemoteId` -> `HuntEngine`
 * - Automatic watchdog reconnect on USB hiccups + macOS/Linux sleep inhibition (`KeepAwake`)
 * - Optional Simulation / Demo Mode when testing without hardware attached (clearly marked `SIMULATION`).
 */
class OvernightController(
    val dataDir: File,
    private val explicitHackRfBin: String? = null,
    val annotations: UserAnnotations = UserAnnotations(dataDir),
) {
    companion object {
        private const val HACKRF_DBFS_TO_DBM = 38.0
        private const val OVERNIGHT_SWEEP_COUNT = 20          // ~15–20 s of wideband sweeps per slice
        private const val OVERNIGHT_DEW_SWEEP_COUNT = 8       // ~6 s periodic L/S/C-band DEW check
        private const val OVERNIGHT_ADSB_SECONDS = 4L         // 4 s of 1090 MHz ADS-B per cycle
        private const val OVERNIGHT_BLE_SECONDS = 4L          // 4 s of 2.4 GHz BLE per cycle
        private const val CONTINUOUS_BLE_HOP_SECONDS = 3L     // channel hop cadence in dedicated BLE mode
        private val BLE_CHANNELS = intArrayOf(37, 38, 39)
    }

    private val stateLock = Any()
    private val runningFlag = AtomicBoolean(false)
    @Volatile private var activeProc: Process? = null
    @Volatile private var workerThread: Thread? = null

    @Volatile var config: ScanConfig = ScanConfig(); private set
    @Volatile var phase: String = "Idle"; private set
    @Volatile var hardwareStatus: String = "Ready"; private set
    @Volatile var probe: HackRfProbe = HackRfProbe(false, false, summary = "Not probed yet"); private set
    @Volatile var startedAtSec: Double? = null; private set
    @Volatile var endedAtSec: Double? = null; private set
    @Volatile var reconnects: Int = 0; private set
    @Volatile var sleepGaps: Int = 0; private set
    @Volatile var sleepMissedSec: Double = 0.0; private set

    private var engine = HuntEngine(learnSeconds = 30.0)
    private var adsbRx = AdsbRx()
    private var adsbTracker = AdsbTracker()
    private var bleRx = BleRx(sps = 4, ifOffsetHz = BleRx.IF_OFFSET_HZ)
    private val bleMerger = com.hunt.core.ident.BleAdvertMerger()
    private var cadence = BleCadenceAnalyzer()
    private val keepAwake = KeepAwake()
    @Volatile private var recorder: OvernightRecorder? = null

    private val bleDevices = ConcurrentHashMap<String, DesktopBleDevice>()
    private val bleDedup = LiveBleDeduplicator()
    private val mapItems = ConcurrentHashMap<String, MapItem>()
    /** Retains every ADS-B aircraft seen across the entire overnight session (never expires after 180 s). */
    private val sessionAircraft = ConcurrentHashMap<String, Aircraft>()
    private val loggedEvents = CopyOnWriteArrayList<MapEvent>()
    private val lastLoggedEventT = ConcurrentHashMap<String, Double>()
    private val connLog = CopyOnWriteArrayList<String>()
    private val sweepsCounter = AtomicLong(0L)
    private val adsbFramesCounter = AtomicLong(0L)
    private val blePacketsCounter = AtomicLong(0L)
    @Volatile private var lastSweep: Sweep? = null
    private val configFile = File(dataDir, "config.json")

    init {
        runCatching { Vendors.loadClasspath() }
        loadSavedConfig()
        probeHardware()
    }

    /** Load persisted station coordinates & radio preferences from ~/.hunt-desktop/config.json. */
    private fun loadSavedConfig() {
        if (!configFile.isFile) return
        runCatching {
            val txt = configFile.readText()
            config = ScanConfig(
                profile = OvernightProfile.fromId(JsonUtil.getString(txt, "profile")),
                lnaDb = JsonUtil.getInt(txt, "lna_db") ?: 32,
                vgaDb = JsonUtil.getInt(txt, "vga_db") ?: 30,
                amp = JsonUtil.getBool(txt, "amp") ?: false,
                homeLat = JsonUtil.getDouble(txt, "home_lat"),
                homeLon = JsonUtil.getDouble(txt, "home_lon"),
                recordSweeps = JsonUtil.getBool(txt, "record_sweeps") ?: true,
                keepAwake = JsonUtil.getBool(txt, "keep_awake") ?: true,
            )
        }
    }

    /** Persist station coordinates & radio preferences across app restarts. */
    fun saveConfig(newCfg: ScanConfig) {
        config = newCfg
        runCatching {
            dataDir.mkdirs()
            val json = JsonUtil.obj(
                "profile" to newCfg.profile.id,
                "lna_db" to newCfg.lnaDb,
                "vga_db" to newCfg.vgaDb,
                "amp" to newCfg.amp,
                "home_lat" to newCfg.homeLat,
                "home_lon" to newCfg.homeLon,
                "record_sweeps" to newCfg.recordSweeps,
                "keep_awake" to newCfg.keepAwake,
            )
            configFile.writeText(json + "\n")
        }
    }

    fun probeHardware(): HackRfProbe {
        val bins = HackRfCli.discover(explicitHackRfBin)
        val p = HackRfCli.probe(bins)
        probe = p
        if (!runningFlag.get()) {
            hardwareStatus = p.summary
        }
        return p
    }

    fun isRunning(): Boolean = runningFlag.get()

    fun connectionLog(): List<String> = connLog.toList()

    private val logTimeFmt = java.time.format.DateTimeFormatter.ofPattern("h:mm:ss a", Locale.US)

    private fun logLine(msg: String) {
        val ts = java.time.LocalTime.now().format(logTimeFmt)
        connLog += "[$ts] $msg"
        while (connLog.size > 120) connLog.removeAt(0)
    }

    /** Sync "Mark as Mine" device IDs into the live HuntEngine so your own gear never alerts. */
    fun syncMine(ids: Set<String>) {
        synchronized(engine.mine) {
            engine.mine.clear()
            engine.mine.addAll(ids)
        }
    }

    /** Start a live overnight (or focused scope) capture session. Returns (started, message). */
    fun start(newConfig: ScanConfig): Pair<Boolean, String> = synchronized(stateLock) {
        if (runningFlag.get()) return false to "A scan is already running — stop it first."
        val bins = HackRfCli.discover(explicitHackRfBin)
        if (!newConfig.demoMode && !bins.ready) {
            val msg = "HackRF binaries not found (hackrf_sweep / hackrf_transfer). Install hackrf or enable Simulation Mode."
            hardwareStatus = msg
            return false to msg
        }

        saveConfig(newConfig.copy(demoMode = false))
        config = newConfig
        val nowS = System.currentTimeMillis() / 1000.0
        startedAtSec = nowS
        endedAtSec = null
        reconnects = 0
        sleepGaps = 0
        sleepMissedSec = 0.0
        sweepsCounter.set(0L)
        adsbFramesCounter.set(0L)
        blePacketsCounter.set(0L)
        lastSweep = null
        bleDevices.clear()
        bleDedup.clear()
        mapItems.clear()
        sessionAircraft.clear()
        loggedEvents.clear()
        lastLoggedEventT.clear()
        connLog.clear()

        // Fresh engine & decoders for this overnight session
        engine = HuntEngine(learnSeconds = if (newConfig.demoMode) 4.0 else 30.0)
        syncMine(annotations.mine())
        engine.setMode(newConfig.profile.engineMode, nowS)
        if (newConfig.homeLat != null && newConfig.homeLon != null) {
            engine.location = Location(newConfig.homeLat, newConfig.homeLon, 10.0)
        }
        adsbRx = AdsbRx()
        adsbTracker = AdsbTracker()
        bleRx = BleRx(sps = 4, ifOffsetHz = BleRx.IF_OFFSET_HZ)
        bleMerger.clear()
        cadence = BleCadenceAnalyzer()

        val sessDir = OvernightRecorder.newSessionDir(dataDir)
        val rec = OvernightRecorder(sessDir, newConfig, nowS)
        recorder = rec

        engine.onLog = { entry ->
            val f = entry.finding
            if (!isDuplicateLiveEvent(entry.t, f)) {
                rec.event(entry)
                loggedEvents += MapEvent(
                    t = entry.t,
                    kind = f.kind,
                    tier = f.tier.name,
                    title = f.title,
                    freqMHz = f.freqMHz,
                    strengthDb = f.strengthDb,
                    lat = entry.lat ?: newConfig.homeLat ?: 0.0,
                    lon = entry.lon ?: newConfig.homeLon ?: 0.0,
                    detail = f.detail,
                    mostLikely = f.assessment?.mostLikely ?: "",
                    likelihood = f.assessment?.likelihood ?: "",
                    device = f.deviceId,
                )
                while (loggedEvents.size > 4000) loggedEvents.removeAt(0)
            }
        }

        if (newConfig.keepAwake) {
            keepAwake.enable()
        } else {
            keepAwake.disable()
        }

        runningFlag.set(true)
        phase = if (newConfig.demoMode) "Simulation Active" else "Starting HackRF…"
        hardwareStatus = if (newConfig.demoMode) "SIMULATION MODE (no hardware required)" else "Connecting to HackRF…"
        logLine("Started ${newConfig.profile.title} -> ${sessDir.name}")

        val thread = Thread({
            try {
                if (newConfig.demoMode) {
                    runDemoLoop(newConfig, rec)
                } else {
                    runHardwareLoop(newConfig, bins, rec)
                }
            } catch (e: InterruptedException) {
                logLine("Scan interrupted cleanly")
            } catch (e: Exception) {
                logLine("Scan error: ${e.message}")
                hardwareStatus = "Stopped: ${e.message}"
            } finally {
                runningFlag.set(false)
                // Clear worker thread interrupt flag before flushing/probing so hackrf_info never fails with InterruptedException(null)
                Thread.interrupted()
                destroyActiveProc()
                keepAwake.disable()
                val endS = System.currentTimeMillis() / 1000.0
                endedAtSec = endS
                val report = buildLiveReport(endS)
                runCatching { rec.writeMorningBriefing(report.toMarkdown()) }
                runCatching {
                    rec.close(
                        endedAtSec = endS,
                        sweepsTotal = sweepsCounter.get(),
                        adsbFrames = adsbFramesCounter.get(),
                        blePackets = blePacketsCounter.get(),
                    )
                }
                phase = "Idle"
                if (!newConfig.demoMode) {
                    probeHardware()
                } else {
                    hardwareStatus = "Simulation stopped"
                }
                logLine("Session saved to ${sessDir.name}")
            }
        }, "hunt-desktop-scanner").apply {
            isDaemon = true
            start()
        }
        workerThread = thread
        true to "Started ${newConfig.profile.title} (session ${sessDir.name})"
    }

    fun stop(): String {
        val wasRunning = runningFlag.getAndSet(false)
        destroyActiveProc()
        workerThread?.interrupt()
        runCatching { workerThread?.join(3000) }
        workerThread = null
        keepAwake.disable()
        return if (wasRunning) "Stopped capture and wrote Morning Briefing." else "No active capture."
    }

    private fun destroyActiveProc() {
        val p = activeProc
        activeProc = null
        if (p != null && p.isAlive) {
            runCatching { p.destroy() }
            runCatching { if (!p.waitFor(800, TimeUnit.MILLISECONDS)) p.destroyForcibly() }
        }
    }

    /** Main unattended overnight hardware capture loop with automatic USB watchdog & reconnect. */
    private fun runHardwareLoop(cfg: ScanConfig, bins: HackRfBinaries, rec: OvernightRecorder) {
        var cycle = 0
        var bleChanIdx = 0
        var lastMetaWriteMs = System.currentTimeMillis()
        var lastLoopWallMs = System.currentTimeMillis()

        while (runningFlag.get() && !Thread.currentThread().isInterrupted) {
            val cycleNowMs = System.currentTimeMillis()
            val gapSec = (cycleNowMs - lastLoopWallMs) / 1000.0
            if (cycle > 0 && gapSec >= 180.0) {
                sleepGaps++
                sleepMissedSec += gapSec
                logLine("⚠ Computer slept for ${OvernightReport.formatDuration(gapSec)} — keep MacBook lid open on AC power so macOS doesn't enter Clamshell Sleep")
            }
            lastLoopWallMs = cycleNowMs

            val p = HackRfCli.probe(bins)
            probe = p
            if (!p.connected) {
                phase = "Waiting for HackRF"
                hardwareStatus = p.summary
                logLine("HackRF not detected — retrying in 3 s")
                sleepQuietly(3000)
                continue
            }
            hardwareStatus = p.summary
            var sliceHadError = false

            val prof = cfg.profile
            val multiSlice = listOf(prof.includesSweeps, prof.includesAdsb, prof.includesBle).count { it } > 1

            // 1. Wideband / Scoped RF Sweep slice
            if (runningFlag.get() && prof.includesSweeps) {
                val nowS = System.currentTimeMillis() / 1000.0
                engine.setMode(prof.engineMode, nowS)
                val plan = engine.desiredPlan(nowS)
                phase = "RF Sweep (${plan.name})"
                val numSweeps = if (multiSlice) OVERNIGHT_SWEEP_COUNT else null
                val ok = runSweepSlice(bins, cfg, plan.name, plan.rangesMHz, numSweeps, rec)
                if (!ok) sliceHadError = true
            }

            // 2. 1090 MHz ADS-B aircraft slice (or continuous)
            if (runningFlag.get() && !sliceHadError && prof.includesAdsb) {
                phase = "1090 MHz ADS-B Radar"
                val samples = if (multiSlice) AdsbRx.SAMPLE_RATE_HZ * OVERNIGHT_ADSB_SECONDS else null
                val ok = runAdsbSlice(bins, cfg, samples, rec)
                if (!ok) sliceHadError = true
            }

            // 3. 2.4 GHz HackRF Long-Range BLE slice (or continuous 3-channel hopper)
            if (runningFlag.get() && !sliceHadError && prof.includesBle) {
                val ch = BLE_CHANNELS[bleChanIdx % BLE_CHANNELS.size]
                bleChanIdx++
                phase = "HackRF BLE ch$ch"
                val secs = if (multiSlice) OVERNIGHT_BLE_SECONDS else CONTINUOUS_BLE_HOP_SECONDS
                val ok = runBleSlice(bins, cfg, ch, 4_000_000L * secs, rec)
                if (!ok) sliceHadError = true
            }

            // 4. Periodic Directed Energy & Radar check in Overnight Full Guard (every 4th cycle)
            if (runningFlag.get() && !sliceHadError && prof.includesPeriodicDew && cycle % 4 == 3) {
                val nowS = System.currentTimeMillis() / 1000.0
                engine.setMode(Mode.DEW, nowS)
                phase = "DEW & Radar Watch (L/S/C)"
                val ok = runSweepSlice(bins, cfg, "dew", SweepPlans.dew, OVERNIGHT_DEW_SWEEP_COUNT, rec)
                if (!ok) sliceHadError = true
            }

            // Periodic checkpoint metadata + Morning Briefing every 60 s so overnight crashes never lose summaries
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastMetaWriteMs >= 60_000L) {
                lastMetaWriteMs = nowMs
                rec.writeMetadata(null, sweepsCounter.get(), adsbFramesCounter.get(), blePacketsCounter.get())
                rec.writeMorningBriefing(buildLiveReport(nowMs / 1000.0).toMarkdown())
            }

            if (sliceHadError && runningFlag.get()) {
                reconnects++
                phase = "Reconnecting HackRF (#$reconnects)"
                logLine("USB slice ended unexpectedly — watchdog reconnecting in 3 s (#$reconnects)")
                sleepQuietly(3000)
            }
            cycle++
        }
    }

    private fun runSweepSlice(
        bins: HackRfBinaries,
        cfg: ScanConfig,
        planName: String,
        rangesMHz: List<Pair<Int, Int>>,
        numSweeps: Int?,
        rec: OvernightRecorder,
    ): Boolean {
        val cmd = HackRfCli.buildSweepCommand(
            bins = bins,
            rangesMHz = rangesMHz,
            lnaDb = cfg.lnaDb,
            vgaDb = cfg.vgaDb,
            amp = cfg.amp,
            numSweeps = numSweeps,
            serial = cfg.serial,
        )
        val pb = ProcessBuilder(cmd).redirectErrorStream(false)
        HackRfCli.applyEnv(pb, bins)
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            logLine("Failed to launch hackrf_sweep: ${e.message}")
            return false
        }
        activeProc = proc
        val stderrBuf = StringBuilder()
        val errThread = Thread({
            runCatching {
                proc.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { l -> if (stderrBuf.length < 1024) stderrBuf.append(l).append('\n') }
                }
            }
        }, "hackrf-sweep-err").apply { isDaemon = true; start() }

        val asm = SweepAssembler()
        var sweepsInSlice = 0
        try {
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                while (runningFlag.get()) {
                    val line = reader.readLine() ?: break
                    val slice = HackRfCli.parseSweepLine(line, planName) ?: continue
                    asm.feed(slice)?.let { sw ->
                        sweepsInSlice++
                        handleSweep(sw, rec)
                    }
                }
            }
            asm.flush()?.let { sw ->
                sweepsInSlice++
                handleSweep(sw, rec)
            }
        } catch (_: Exception) {
            // Stream closed on stop
        } finally {
            proc.waitFor(2, TimeUnit.SECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            if (activeProc === proc) activeProc = null
            runCatching { errThread.join(500) }
        }
        val errTxt = stderrBuf.toString()
        if (errTxt.contains("HackRF not found", true) || errTxt.contains("failed", true) && sweepsInSlice == 0) {
            logLine("hackrf_sweep issue: ${errTxt.lines().firstOrNull { it.isNotBlank() } ?: "exit ${proc.exitValue()}"}")
            return false
        }
        return true
    }

    private fun runAdsbSlice(
        bins: HackRfBinaries,
        cfg: ScanConfig,
        numSamples: Long?,
        rec: OvernightRecorder,
    ): Boolean {
        val cmd = HackRfCli.buildIqRxCommand(
            bins = bins,
            freqHz = AdsbRx.FREQ_HZ,
            sampleRateHz = AdsbRx.SAMPLE_RATE_HZ,
            basebandBwHz = AdsbRx.FILTER_HZ,
            lnaDb = cfg.lnaDb,
            vgaDb = cfg.vgaDb,
            amp = cfg.amp,
            numSamples = numSamples,
            serial = cfg.serial,
        )
        adsbRx.reset()
        return streamIqProcess(bins, cmd) { buf, n ->
            val nowS = System.currentTimeMillis() / 1000.0
            val refLoc = if (cfg.homeLat != null && cfg.homeLon != null) Location(cfg.homeLat, cfg.homeLon, 15.0) else null
            adsbRx.feed(buf, n) { msg ->
                adsbFramesCounter.incrementAndGet()
                val (ac, finding) = adsbTracker.observe(msg, nowS, refLoc)
                if (finding != null) engine.ingestFinding(finding, nowS)
                recordAircraft(nowS, ac, rec)
            }
        }
    }

    private fun runBleSlice(
        bins: HackRfBinaries,
        cfg: ScanConfig,
        channel: Int,
        numSamples: Long,
        rec: OvernightRecorder,
    ): Boolean {
        val cmd = HackRfCli.buildIqRxCommand(
            bins = bins,
            freqHz = BleRx.tuneFreqHz(channel),
            sampleRateHz = 4_000_000L,
            basebandBwHz = BleRx.IF_FILTER_HZ,
            lnaDb = cfg.lnaDb,
            vgaDb = cfg.vgaDb,
            amp = cfg.amp,
            numSamples = numSamples,
            serial = cfg.serial,
        )
        bleRx.channel = channel
        val batch = ArrayList<RadioSighting>()
        var lastFeedMs = System.currentTimeMillis()
        val ok = streamIqProcess(bins, cmd) { buf, n ->
            bleRx.feed(buf, n) { pkt ->
                blePacketsCounter.incrementAndGet()
                ingestBlePacket(pkt, cfg, rec)?.let { batch += it }
            }
            val nowMs = System.currentTimeMillis()
            if (batch.isNotEmpty() && nowMs - lastFeedMs >= 1500L) {
                lastFeedMs = nowMs
                engine.onPhoneRadios(nowMs / 1000.0, batch.toList())
                batch.clear()
            }
        }
        if (batch.isNotEmpty()) {
            engine.onPhoneRadios(System.currentTimeMillis() / 1000.0, batch.toList())
        }
        return ok
    }

    private fun streamIqProcess(
        bins: HackRfBinaries,
        cmd: List<String>,
        onChunk: (ByteArray, Int) -> Unit,
    ): Boolean {
        val pb = ProcessBuilder(cmd).redirectErrorStream(false)
        HackRfCli.applyEnv(pb, bins)
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            logLine("Failed to launch hackrf_transfer: ${e.message}")
            return false
        }
        activeProc = proc
        val stderrBuf = StringBuilder()
        val errThread = Thread({
            runCatching {
                proc.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { l -> if (stderrBuf.length < 1024) stderrBuf.append(l).append('\n') }
                }
            }
        }, "hackrf-iq-err").apply { isDaemon = true; start() }

        var totalBytes = 0L
        val buf = ByteArray(65_536)
        try {
            val ins = proc.inputStream
            while (runningFlag.get()) {
                val n = ins.read(buf)
                if (n <= 0) break
                totalBytes += n
                onChunk(buf, n)
            }
        } catch (_: Exception) {
            // Closed cleanly on stop
        } finally {
            proc.waitFor(2, TimeUnit.SECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            if (activeProc === proc) activeProc = null
            runCatching { errThread.join(500) }
        }
        if (totalBytes == 0L && runningFlag.get()) {
            val errTxt = stderrBuf.toString().lines().firstOrNull { it.isNotBlank() } ?: "0 IQ bytes"
            logLine("hackrf_transfer issue: $errTxt")
            return false
        }
        return true
    }

    private fun handleSweep(sw: Sweep, rec: OvernightRecorder) {
        lastSweep = sw
        sweepsCounter.incrementAndGet()
        engine.onSweep(sw)
        rec.sweep(sw)
    }

    private fun recordAircraft(nowS: Double, ac: Aircraft, rec: OvernightRecorder) {
        rec.aircraft(nowS, ac)
        // Always retain every aircraft seen during the overnight session (even unpositioned or > 3 min ago!)
        sessionAircraft.compute(ac.icao) { _, prev ->
            if (prev == null) ac
            else ac.copy(
                callsign = ac.callsign.ifEmpty { prev.callsign },
                country = ac.country.ifEmpty { prev.country },
                role = if (ac.role != AircraftRole.GENERAL) ac.role else prev.role,
                lat = ac.lat ?: prev.lat,
                lon = ac.lon ?: prev.lon,
                altitudeFt = ac.altitudeFt ?: prev.altitudeFt,
                speedKt = ac.speedKt ?: prev.speedKt,
                headingDeg = ac.headingDeg ?: prev.headingDeg,
                verticalRateFpm = ac.verticalRateFpm ?: prev.verticalRateFpm,
                emergency = if (ac.emergency != EmergencyStatus.NONE) ac.emergency else prev.emergency,
                levelDbfs = maxOf(ac.levelDbfs, prev.levelDbfs),
                messages = maxOf(ac.messages, prev.messages),
                firstSeen = minOf(ac.firstSeen.takeIf { it > 0.0 } ?: nowS, prev.firstSeen.takeIf { it > 0.0 } ?: nowS),
                lastSeen = maxOf(ac.lastSeen, prev.lastSeen),
                circling = ac.circling || prev.circling,
                trail = if (ac.trail.size >= prev.trail.size) ac.trail else prev.trail,
            )
        }
        val aLat = ac.lat ?: return
        val aLon = ac.lon ?: return
        val kind = when {
            ac.role == AircraftRole.POLICE -> "aircraft_police"
            ac.circling || ac.emergency != EmergencyStatus.NONE -> "aircraft_orbit"
            ac.role == AircraftRole.MILITARY -> "aircraft_mil"
            ac.role == AircraftRole.ROTORCRAFT -> "aircraft_heli"
            else -> "aircraft"
        }
        val label = if (ac.callsign.isNotEmpty()) "${ac.callsign} (${ac.icao})" else "Aircraft ${ac.icao}"
        val detail = listOfNotNull(
            ac.role.label,
            ac.country.ifEmpty { null },
            ac.telemetryLine().ifEmpty { null },
        ).joinToString(" · ")
        val flag = when {
            ac.emergency != EmergencyStatus.NONE -> "Emergency: ${ac.emergency.label}"
            ac.circling -> "Circling overhead"
            else -> null
        }
        val key = MapAgg.key(Layer.AIRCRAFT, ac.icao)
        mapItems[key] = MapAgg.merge(
            mapItems[key], Layer.AIRCRAFT, ac.icao, label, kind, ac.country.ifEmpty { null },
            detail, ac.levelDbfs.toInt().coerceIn(-120, 0), aLat, aLon, nowS,
            flag = flag, group = ac.role.label, goodFix = true, exactLat = aLat, exactLon = aLon, accM = 15.0,
        )
    }

    /**
     * Suppresses duplicate live-capture log entries without ever hiding genuine recurring threats:
     * - `cell_new`: LTE/5G carriers jitter ±2–4 MHz across sweeps (e.g. 2658/2660/2662 MHz) and re-fire every 5 min;
     *   grouped into 15 MHz carrier buckets with a 15-minute cooldown.
     * - `rx_artefact`: HackRF sweep-image ghost comb warning; 15-minute cooldown per title.
     * - `LOUD` / `NOTIFY` threats: only suppress exact back-to-back duplicates within 30 seconds.
     */
    internal fun isDuplicateLiveEvent(t: Double, f: Finding): Boolean {
        val (key, cooldownS) = when {
            f.kind == "cell_new" -> {
                val bucket = if (f.freqMHz > 0.0) Math.round(f.freqMHz / 15.0) else 0L
                "cell_new|$bucket" to 900.0
            }
            f.kind == "rx_artefact" -> "rx_artefact|${f.title}" to 900.0
            f.tier == Tier.QUIET -> "${f.kind}|${f.deviceId.ifEmpty { f.title }}" to 300.0
            else -> "${f.kind}|${f.deviceId.ifEmpty { f.title }}|${Math.round(f.freqMHz)}" to 30.0
        }
        val prevT = lastLoggedEventT[key]
        if (prevT != null && t - prevT < cooldownS) return true
        lastLoggedEventT[key] = t
        return false
    }

    private fun ingestBlePacket(p: BlePacket, cfg: ScanConfig, rec: OvernightRecorder): RadioSighting? {
        val nowMs = System.currentTimeMillis()
        val nowS = nowMs / 1000.0
        val rssi = (p.levelDbfs - HACKRF_DBFS_TO_DBM).toInt().coerceIn(-120, -10)
        val merged = bleMerger.merge(p.address, p.advData, rssi, nowMs)
        val adv = merged.adv
        val pub = !p.randomAddress
        val rawPrev = bleDevices[p.address]
        // Keep a name learnt from an earlier advert on this MAC (devices alternate named & bare packets)
        val name = adv.localName ?: rawPrev?.name

        // Cadence analyzer ALWAYS runs on raw MACs first so BLE pairing-flood & Axon bursts still alert LOUD!
        runCatching {
            for (f in cadence.observe(p.address, nowMs, rssi, adv, name, pub)) {
                engine.ingestFinding(f, nowS)
            }
        }

        // ASTM F3411 Drone Remote ID over BLE (0xFFFA) — never coalesced
        adv.serviceData16[0xFFFA]?.let { sd ->
            val rid = RemoteId.parse(sd)
            val lbl = rid?.title ?: "Drone Remote ID"
            val det = rid?.detail ?: ""
            bleDevices[p.address] = DesktopBleDevice(
                addr = p.address, label = lbl, kind = "remote_id", group = "Drones",
                vendor = null, detail = det, rssi = maxOf(rssi, rawPrev?.rssi ?: rssi),
                firstSeenMs = rawPrev?.firstSeenMs ?: nowMs, lastSeenMs = nowMs, hits = (rawPrev?.hits ?: 0) + 1,
                advSummary = "s:FFFA (HackRF ch${p.channel})", name = name, specific = true,
            )
            rec.radio(nowS, "ble", p.address, "remote_id", rssi, lbl)
            val dLat = rid?.lat ?: cfg.homeLat ?: 0.0
            val dLon = rid?.lon ?: cfg.homeLon ?: 0.0
            val k = MapAgg.key(Layer.BLE, p.address)
            mapItems[k] = MapAgg.merge(
                mapItems[k], Layer.BLE, p.address, lbl, "remote_id", null, det, rssi,
                dLat, dLon, nowS, group = "Drones",
                goodFix = (dLat != 0.0 || dLon != 0.0),
                exactLat = rid?.lat ?: 0.0, exactLon = rid?.lon ?: 0.0,
            )
            return RadioSighting(p.address, "ble", lbl, "remote_id", rssi, det)
        }

        val cids = Makers.companyIds(adv)
        val svcs = Makers.services16(adv)
        val vendor = (if (pub) Vendors.ouiName(p.address) else null) ?: cids.firstNotNullOfOrNull { Vendors.company(it) }
        val matchedRule = runCatching { RuleDb.matchBle(p.address, pub, cids, svcs, name) }.getOrNull()
        val rawId = Makers.ble(adv, p.address, name, pub)
        val id = if ((rawId == null || rawId.kind == "other") && matchedRule != null && !matchedRule.why.startsWith("name contains")) {
            when {
                matchedRule.rule.category == RuleDb.LAW && matchedRule.rule.threat == "PRIORITY" ->
                    Makers.BleId("police", matchedRule.rule.label, "Matched ${matchedRule.why}")
                matchedRule.rule.category == RuleDb.LAW || (matchedRule.rule.category == RuleDb.EMS && matchedRule.rule.threat != "INFO") ->
                    Makers.BleId("public_safety", matchedRule.rule.label, "Matched ${matchedRule.why}")
                else -> rawId
            }
        } else rawId

        val fp = runCatching { BleFingerprinter.fingerprint(adv, name) }.getOrNull()
        val shownName = name ?: fp?.name
        val model = fp?.model?.let { m -> fp.brand?.takeIf { b -> !m.contains(b, ignoreCase = true) }?.let { "$it $m" } ?: m }
        var specific = true
        val rawLabel = when {
            id != null && id.kind != "other" -> id.label + (shownName?.let { " “$it”" } ?: "")
            shownName != null -> shownName + (model?.let { " · $it" } ?: "")
            model != null -> model
            fp != null && fp.kind != DeviceKind.UNKNOWN -> listOfNotNull(fp.brand ?: vendor, fp.kind.label).joinToString(" ")
            id != null -> id.label
            else -> {
                specific = false
                (fp?.brand ?: vendor)?.let { "$it device" } ?: Makers.identity(adv) ?: "Unknown BLE device"
            }
        }
        val rawKind = id?.kind ?: "other"
        val rawGroup = MapAgg.bleGroupFor(rawKind, rawLabel)
        val rawDetail = id?.detail?.ifEmpty { null } ?: fp?.evidence ?: ""
        val advIdsFp = listOfNotNull(
            cids.takeIf { it.isNotEmpty() }?.joinToString(",", "c:") { "%04X".format(it) },
            svcs.takeIf { it.isNotEmpty() }?.joinToString(",", "s:") { "%04X".format(it) },
        ).joinToString(" ")
        val advSum = listOfNotNull(
            advIdsFp.ifEmpty { null },
            "HackRF ch${p.channel}",
        ).joinToString(" ")

        // Preserve learned labels across bare adverts & coalesce rotating generic random MACs (RPAs)
        val res = bleDedup.resolve(
            rawAddr = p.address,
            randomAddress = p.randomAddress,
            rssi = rssi,
            rawName = shownName,
            rawLabel = rawLabel,
            rawKind = rawKind,
            rawGroup = rawGroup,
            rawVendor = vendor ?: fp?.brand,
            rawDetail = rawDetail,
            advIdsFingerprint = advIdsFp,
            advSummary = advSum,
            specific = specific,
        )
        val canPrev = bleDevices[res.canonicalAddr]
        bleDevices[res.canonicalAddr] = DesktopBleDevice(
            addr = res.canonicalAddr, label = res.label, kind = res.kind, group = res.group,
            vendor = res.vendor, detail = res.detail, rssi = maxOf(rssi, canPrev?.rssi ?: rssi),
            firstSeenMs = canPrev?.firstSeenMs ?: nowMs, lastSeenMs = nowMs, hits = (canPrev?.hits ?: 0) + 1,
            advSummary = res.advSummary, name = res.name, specific = res.specific, mergedMacCount = res.mergedMacCount,
        )
        rec.radio(nowS, "ble", res.canonicalAddr, res.kind, rssi, res.label)
        // ALWAYS retain decoded BLE devices in mapItems (even stationary without Home Lat/Lon) so
        // Morning Briefing, hourly counts, and the Devices tab show every overnight Bluetooth capture!
        val stLat = cfg.homeLat ?: 0.0
        val stLon = cfg.homeLon ?: 0.0
        val k = MapAgg.key(Layer.BLE, res.canonicalAddr)
        mapItems[k] = MapAgg.merge(
            mapItems[k], Layer.BLE, res.canonicalAddr, res.label, res.kind, res.vendor, res.detail, rssi,
            stLat, stLon, nowS, group = res.group, adv = res.advSummary,
            goodFix = (stLat != 0.0 || stLon != 0.0),
        )
        // Stationary overnight tracker alert: separated / unwanted-tracking BLE tags must surface in Morning Briefing & Events!
        if (res.kind == "tracker" && res.canonicalAddr !in annotations.mine()) {
            val tier = if (rssi >= -62) Tier.LOUD else Tier.NOTIFY
            val finding = Finding(
                key = "ble-tracker-${res.canonicalAddr}",
                kind = "tracker_ble",
                title = "${res.label} nearby",
                detail = "${res.detail.ifBlank { "Separated / unwanted-tracking BLE beacon" }} · $rssi dBm · MAC ${res.canonicalAddr}",
                tier = tier,
                confidence = 0.82,
                freqMHz = 2402.0,
                strengthDb = rssi.toDouble(),
                t = nowS,
                lat = stLat.takeIf { it != 0.0 },
                lon = stLon.takeIf { it != 0.0 },
                fingerprintId = "ble:${res.canonicalAddr}",
                protocol = "Bluetooth LE",
                deviceId = res.canonicalAddr,
                threatFactors = mutableListOf("+Separated / unwanted-tracking BLE beacon (${res.label})"),
            )
            engine.ingestFinding(finding, nowS)
        }
        return RadioSighting(res.canonicalAddr, "ble", res.label, res.kind, rssi, res.detail)
    }

    /**
     * Built-in realistic Overnight Simulation Mode (explicitly badged SIMULATION) so users can explore
     * the live waterfall, aircraft radar, BLE detections, and Morning Briefing without plugging in a HackRF yet.
     */
    private fun runDemoLoop(cfg: ScanConfig, rec: OvernightRecorder) {
        val rng = Random(42)
        val baseLat = cfg.homeLat ?: -33.8688
        val baseLon = cfg.homeLon ?: 151.2093
        val freqs = DoubleArray(420) { i ->
            when {
                i < 80 -> (400.0 + i * 0.5) * 1e6
                i < 220 -> (2400.0 + (i - 80) * 0.7) * 1e6
                else -> (5640.0 + (i - 220) * 1.5) * 1e6
            }
        }
        var tick = 0
        while (runningFlag.get() && !Thread.currentThread().isInterrupted) {
            val nowS = System.currentTimeMillis() / 1000.0
            phase = when (tick % 12) {
                in 0..7 -> "SIMULATION · RF Sweep (all)"
                8, 9 -> "SIMULATION · 1090 MHz ADS-B"
                else -> "SIMULATION · HackRF BLE ch${BLE_CHANNELS[tick % 3]}"
            }
            val power = DoubleArray(freqs.size) { i ->
                var db = -86.0 + rng.nextDouble(-2.5, 2.5)
                // Ambient Wi-Fi around 2437 MHz
                val mhz = freqs[i] / 1e6
                if (mhz in 2427.0..2447.0) db += 12.0 + rng.nextDouble(-1.5, 1.5)
                // Simulated transient 415 MHz gov radio burst after baseline learns
                if (tick in 18..28 && mhz in 415.0..415.6) db += 26.0
                // Simulated 5785 MHz FPV drone sweep
                if (tick in 35..50 && mhz in 5780.0..5790.0) db += 24.0
                db
            }
            handleSweep(Sweep(nowS, freqs, power, 500_000.0, "all"), rec)

            // Inject simulated ADS-B aircraft (one commercial airliner + one circling police helicopter)
            if (tick % 4 == 0) {
                val angle = (tick * 0.14) % (2.0 * Math.PI)
                val polyLat = baseLat + 0.014 * sin(angle)
                val polyLon = baseLon + 0.016 * cos(angle)
                val hdg = ((Math.toDegrees(angle) + 90.0) % 360.0)
                val ac1 = Aircraft(
                    icao = "7C4F10", callsign = "POLAIR3", country = "Australia", role = AircraftRole.POLICE,
                    lat = polyLat, lon = polyLon, altitudeFt = 1450, speedKt = 88, headingDeg = hdg,
                    levelDbfs = -26.0, messages = tick / 4 + 1, firstSeen = startedAtSec ?: nowS, lastSeen = nowS,
                    circling = tick >= 20,
                )
                recordAircraft(nowS, ac1, rec)
                val ac2 = Aircraft(
                    icao = "7C6A22", callsign = "QFA412", country = "Australia", role = AircraftRole.COMMERCIAL,
                    lat = baseLat + 0.04 - tick * 0.0005, lon = baseLon - 0.05 + tick * 0.0009,
                    altitudeFt = 28400, speedKt = 435, headingDeg = 122.0,
                    levelDbfs = -34.0, messages = tick / 4 + 1, firstSeen = startedAtSec ?: nowS, lastSeen = nowS,
                )
                recordAircraft(nowS, ac2, rec)
                adsbFramesCounter.addAndGet(3)
                if (tick == 20) {
                    val f = Finding(
                        key = "demo-adsb-polair", kind = "aircraft_orbit",
                        title = "Circling police aircraft overhead: POLAIR3",
                        detail = "Simulated 1090 MHz ADS-B orbit · 1,450 ft · 88 kt · ICAO 7C4F10.",
                        tier = Tier.LOUD, confidence = 0.92, freqMHz = 1090.0, strengthDb = -26.0, t = nowS,
                        lat = polyLat, lon = polyLon, protocol = "ADS-B 1090 MHz", deviceId = "7C4F10",
                    )
                    engine.ingestFinding(f, nowS)
                }
            }

            // Inject simulated BLE tracker / police bodycam pass
            if (tick == 14) {
                blePacketsCounter.addAndGet(5)
                val d = DesktopBleDevice(
                    addr = "DE:AD:00:11:22:33", label = "AirTag (away from its owner)", kind = "tracker",
                    group = "Trackers", vendor = "Apple", detail = "Simulated separated tracker advert",
                    rssi = -64, firstSeenMs = System.currentTimeMillis(), lastSeenMs = System.currentTimeMillis(), hits = 4,
                    advSummary = "c:004C (SIM)",
                )
                bleDevices[d.addr] = d
                rec.radio(nowS, "ble", d.addr, d.kind, d.rssi, d.label)
                val k = MapAgg.key(Layer.BLE, d.addr)
                mapItems[k] = MapAgg.merge(mapItems[k], Layer.BLE, d.addr, d.label, d.kind, d.vendor, d.detail, d.rssi, baseLat + 0.0004, baseLon - 0.0003, nowS, group = d.group)
            }
            if (tick == 26) {
                blePacketsCounter.addAndGet(7)
                engine.onPhoneRadios(nowS, listOf(RadioSighting("DE:AD:00:44:55:66", "ble", "Axon Body 4 (SIM)", "police", -68, "Simulated HackRF BLE advert")))
                val d = DesktopBleDevice(
                    addr = "DE:AD:00:44:55:66", label = "Axon Body 4 (SIM)", kind = "police",
                    group = "Police gear", vendor = "Axon", detail = "Simulated BLE sighting",
                    rssi = -68, firstSeenMs = System.currentTimeMillis(), lastSeenMs = System.currentTimeMillis(), hits = 7,
                    advSummary = "s:FE65 (SIM)",
                )
                bleDevices[d.addr] = d
                rec.radio(nowS, "ble", d.addr, d.kind, d.rssi, d.label)
                val k = MapAgg.key(Layer.BLE, d.addr)
                mapItems[k] = MapAgg.merge(mapItems[k], Layer.BLE, d.addr, d.label, d.kind, d.vendor, d.detail, d.rssi, baseLat - 0.0005, baseLon + 0.0006, nowS, group = d.group)
            }

            tick++
            sleepQuietly(1000)
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun statusSnapshot(): LiveStatusSnapshot {
        val nowS = System.currentTimeMillis() / 1000.0
        val start = startedAtSec
        val up = if (runningFlag.get() && start != null) (nowS - start).coerceAtLeast(0.0) else 0.0
        val sw = sweepsCounter.get()
        val rate = if (up > 2.0) sw * 60.0 / up else 0.0
        return LiveStatusSnapshot(
            running = runningFlag.get(),
            demoMode = config.demoMode,
            profile = config.profile,
            phase = phase,
            hardwareStatus = hardwareStatus,
            probe = probe,
            keepAwakeActive = keepAwake.active,
            keepAwakeDetail = keepAwake.detail,
            sessionName = recorder?.dir?.name,
            sessionDir = recorder?.dir?.absolutePath,
            startedAtSec = start,
            uptimeSec = up,
            sweepsTotal = sw,
            sweepsPerMin = rate,
            adsbFrames = adsbFramesCounter.get(),
            blePackets = blePacketsCounter.get(),
            reconnects = reconnects,
            recordingSweeps = recorder?.sweepRecordingEnabled ?: config.recordSweeps,
            lowSpace = recorder?.lowSpace ?: false,
            config = config,
        )
    }

    fun liveItems(): List<MapItem> = mapItems.values.toList()
    fun liveEvents(): List<MapEvent> = loggedEvents.toList()
    fun liveBleDevices(): List<DesktopBleDevice> = bleDevices.values.sortedByDescending { it.lastSeenMs }

    fun liveAircraft(nowS: Double = System.currentTimeMillis() / 1000.0): List<Aircraft> {
        val liveNow = adsbTracker.snapshot(nowS).associateBy { it.icao }
        if (sessionAircraft.isEmpty()) return liveNow.values.toList()
        val merged = LinkedHashMap<String, Aircraft>(sessionAircraft)
        for ((k, v) in liveNow) merged[k] = v
        return merged.values.sortedByDescending { it.lastSeen }
    }

    /** Public helper for unit tests & simulation to verify stationary BLE ingestion directly. */
    internal fun ingestBlePacketForTest(p: BlePacket, cfg: ScanConfig, rec: OvernightRecorder) =
        ingestBlePacket(p, cfg, rec)

    /** Public helper for unit tests to verify overnight aircraft retention directly. */
    internal fun recordAircraftForTest(nowS: Double, ac: Aircraft, rec: OvernightRecorder) =
        recordAircraft(nowS, ac, rec)

    fun buildLiveReport(nowS: Double = System.currentTimeMillis() / 1000.0): OvernightReport =
        OvernightReport.build(
            sessionName = recorder?.dir?.name ?: "Live Session",
            events = liveEvents(),
            items = liveItems(),
            aircraft = liveAircraft(nowS),
            startedT = startedAtSec,
            endedT = if (runningFlag.get()) nowS else (endedAtSec ?: loggedEvents.lastOrNull()?.t ?: startedAtSec),
            sweepsTotal = sweepsCounter.get(),
            sleepGaps = sleepGaps,
            sleepMissedSec = sleepMissedSec,
        )

    /** Serialize a compact 1 Hz live telemetry JSON payload for SSE / polling. */
    fun livePayloadJson(): String {
        val nowS = System.currentTimeMillis() / 1000.0
        val st = engine.snapshot(nowS)
        val status = statusSnapshot()
        val sw = lastSweep
        // Downsample live spectrum to at most 480 points so canvas rendering is buttery smooth at 60 FPS
        val specFreqs = ArrayList<Double>()
        val specPower = ArrayList<Double>()
        if (sw != null && sw.freqs.isNotEmpty()) {
            val step = maxOf(1, sw.freqs.size / 480)
            var i = 0
            while (i < sw.freqs.size) {
                var pk = sw.power[i]
                val end = minOf(sw.freqs.size, i + step)
                for (k in i + 1 until end) if (sw.power[k] > pk) pk = sw.power[k]
                specFreqs += Math.rint(sw.freqs[i] / 1e4) / 100.0 // MHz to 2 decimals
                specPower += Math.rint(pk * 10.0) / 10.0
                i = end
            }
        }
        val aircraft = liveAircraft(nowS)
        val report = buildLiveReport(nowS)

        return JsonUtil.obj(
            "status" to JsonUtil.Raw(statusToJson(status)),
            "engine_status" to st.status,
            "learning" to st.learning,
            "radio_live" to st.radioLive,
            "spectrum" to JsonUtil.Raw(
                JsonUtil.obj(
                    "mode" to (sw?.mode ?: ""),
                    "t" to (sw?.t ?: 0.0),
                    "freqs_mhz" to specFreqs,
                    "power_db" to specPower,
                )
            ),
            "active" to st.active.map { f ->
                JsonUtil.Raw(
                    JsonUtil.obj(
                        "key" to f.key,
                        "kind" to f.kind,
                        "tier" to f.tier.name,
                        "title" to f.title,
                        "detail" to f.detail,
                        "freq_mhz" to f.freqMHz,
                        "strength_db" to f.strengthDb,
                        "t" to f.t,
                        "threat_score" to f.threatScore,
                        "protocol" to f.protocol,
                        "device" to f.deviceId,
                        "fingerprint" to f.fingerprintId,
                        "most_likely" to (f.assessment?.mostLikely ?: ""),
                        "likelihood" to (f.assessment?.likelihood ?: ""),
                        "also_possible" to (f.assessment?.alsoPossible ?: emptyList()),
                        "evidence_for" to (f.assessment?.evidenceFor ?: emptyList()),
                        "evidence_against" to (f.assessment?.evidenceAgainst ?: emptyList()),
                        "how_to_confirm" to (f.assessment?.howToConfirm ?: emptyList()),
                    )
                )
            },
            "events" to loggedEvents.takeLast(120).reversed().map { e ->
                JsonUtil.Raw(
                    JsonUtil.obj(
                        "t" to e.t,
                        "kind" to e.kind,
                        "tier" to e.tier,
                        "title" to e.title,
                        "freq_mhz" to e.freqMHz,
                        "strength_db" to e.strengthDb,
                        "lat" to e.lat,
                        "lon" to e.lon,
                        "detail" to e.detail,
                        "device" to e.device,
                    )
                )
            },
            "aircraft" to aircraft.map { a ->
                JsonUtil.Raw(
                    JsonUtil.obj(
                        "icao" to a.icao,
                        "callsign" to a.callsign,
                        "country" to a.country,
                        "role" to a.role.name,
                        "role_label" to a.role.label,
                        "watch" to (a.role.watchWorthy || a.circling || a.emergency != EmergencyStatus.NONE),
                        "lat" to a.lat,
                        "lon" to a.lon,
                        "alt_ft" to a.altitudeFt,
                        "speed_kt" to a.speedKt,
                        "heading_deg" to a.headingDeg,
                        "vrate_fpm" to a.verticalRateFpm,
                        "squawk" to a.squawk,
                        "emergency" to a.emergency.name,
                        "circling" to a.circling,
                        "level_dbfs" to a.levelDbfs,
                        "messages" to a.messages,
                        "first_seen" to a.firstSeen,
                        "last_seen" to a.lastSeen,
                        "telemetry" to a.telemetryLine(),
                        "trail" to a.trail.map { tp -> JsonUtil.Raw(JsonUtil.arr(listOf(tp.lat, tp.lon))) },
                    )
                )
            },
            "ble" to liveBleDevices().take(250).map { d ->
                JsonUtil.Raw(
                    JsonUtil.obj(
                        "addr" to d.addr,
                        "label" to d.label,
                        "kind" to d.kind,
                        "group" to d.group,
                        "vendor" to d.vendor,
                        "detail" to d.detail,
                        "rssi" to d.rssi,
                        "hits" to d.hits,
                        "last_seen_ms" to d.lastSeenMs,
                        "adv" to d.advSummary,
                    )
                )
            },
            "report" to JsonUtil.Raw(report.toJson()),
            "conn_log" to connLog.takeLast(20),
        )
    }

    fun statusToJson(s: LiveStatusSnapshot): String = JsonUtil.obj(
        "running" to s.running,
        "demo_mode" to s.demoMode,
        "profile" to s.profile.id,
        "profile_title" to s.profile.title,
        "phase" to s.phase,
        "hardware_status" to s.hardwareStatus,
        "hackrf_connected" to s.probe.connected,
        "hackrf_tools_found" to s.probe.toolsFound,
        "hackrf_board" to s.probe.boardName,
        "hackrf_serial" to s.probe.serial,
        "hackrf_firmware" to s.probe.firmware,
        "hackrf_bin_dir" to s.probe.binDir,
        "keep_awake_active" to s.keepAwakeActive,
        "keep_awake_detail" to s.keepAwakeDetail,
        "session_name" to s.sessionName,
        "session_dir" to s.sessionDir,
        "started_t" to s.startedAtSec,
        "uptime_sec" to s.uptimeSec,
        "sweeps_total" to s.sweepsTotal,
        "sweeps_per_min" to s.sweepsPerMin,
        "adsb_frames" to s.adsbFrames,
        "ble_packets" to s.blePackets,
        "reconnects" to s.reconnects,
        "recording_sweeps" to s.recordingSweeps,
        "low_space" to s.lowSpace,
        "lna_db" to s.config.lnaDb,
        "vga_db" to s.config.vgaDb,
        "amp" to s.config.amp,
        "home_lat" to s.config.homeLat,
        "home_lon" to s.config.homeLon,
    )
}
