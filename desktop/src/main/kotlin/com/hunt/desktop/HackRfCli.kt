package com.hunt.desktop

import com.hunt.core.hackrf.Slice
import java.io.File
import java.nio.file.Paths
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Discovered cross-platform HackRF CLI binaries + optional dynamic library directory. */
data class HackRfBinaries(
    val info: File?,
    val sweep: File?,
    val transfer: File?,
    val libDir: File?,
) {
    val sweepReady: Boolean get() = sweep != null && sweep.canExecute()
    val transferReady: Boolean get() = transfer != null && transfer.canExecute()
    val infoReady: Boolean get() = info != null && info.canExecute()
    val ready: Boolean get() = sweepReady && transferReady
    val binDir: String get() = (sweep ?: transfer ?: info)?.parentFile?.absolutePath ?: ""
}

/** Result of probing a USB-attached HackRF via `hackrf_info`. */
data class HackRfProbe(
    val connected: Boolean,
    val toolsFound: Boolean,
    val boardName: String = "",
    val serial: String = "",
    val firmware: String = "",
    val summary: String = "",
    val binDir: String = "",
)

/**
 * Cross-platform HackRF One receive-only CLI driver (macOS / Linux / Windows).
 *
 * Strictly receive-only: drives `hackrf_info`, `hackrf_sweep` (wideband spectrum sweeps),
 * and `hackrf_transfer -r -` (stdout 8-bit signed IQ streaming for 1090 MHz ADS-B & 2.4 GHz BLE).
 * Never invokes any transmit flags.
 */
object HackRfCli {
    private val osName = System.getProperty("os.name", "").lowercase(Locale.US)
    private val isWindows = "win" in osName
    private val isMac = "mac" in osName || "darwin" in osName
    private val dtf = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    /** Discover `hackrf_info`, `hackrf_sweep`, and `hackrf_transfer` across OS paths & user toolchain dirs. */
    fun discover(explicitBinDir: String? = null): HackRfBinaries {
        val home = System.getProperty("user.home", "")
        val candidates = LinkedHashSet<File>()
        explicitBinDir?.takeIf { it.isNotBlank() }?.let { candidates += File(it) }
        System.getenv("HACKRF_BIN")?.takeIf { it.isNotBlank() }?.let { candidates += File(it) }
        System.getenv("PATH")?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.forEach { candidates += File(it) }
        if (home.isNotBlank()) {
            candidates += Paths.get(home, ".local", "bin").toFile()
        }
        if (isWindows) {
            candidates += File("C:\\Program Files\\HackRF\\bin")
            candidates += File("C:\\Program Files\\PothosSDR\\bin")
            candidates += File("C:\\HackRF")
        } else {
            candidates += File("/opt/homebrew/bin")
            candidates += File("/usr/local/bin")
            candidates += File("/usr/bin")
            candidates += File("/opt/local/bin")
        }

        fun findExe(base: String): File? {
            val names = if (isWindows) listOf("$base.exe", base) else listOf(base)
            for (dir in candidates) {
                if (!dir.isDirectory) continue
                for (name in names) {
                    val f = File(dir, name)
                    if (f.isFile && (isWindows || f.canExecute())) return f
                }
            }
            return null
        }

        val info = findExe("hackrf_info")
        val sweep = findExe("hackrf_sweep")
        val transfer = findExe("hackrf_transfer")
        val anchor = sweep ?: transfer ?: info
        val libDir = anchor?.parentFile?.parentFile?.let { File(it, "lib") }?.takeIf { it.isDirectory }
        return HackRfBinaries(info, sweep, transfer, libDir)
    }

    /** Configure environment (DYLD_LIBRARY_PATH / LD_LIBRARY_PATH) for a HackRF child process. */
    fun applyEnv(pb: ProcessBuilder, bins: HackRfBinaries) {
        val lib = bins.libDir ?: return
        val env = pb.environment()
        if (isMac) {
            val cur = env["DYLD_LIBRARY_PATH"].orEmpty()
            env["DYLD_LIBRARY_PATH"] = if (cur.isBlank()) lib.absolutePath else "${lib.absolutePath}:$cur"
        } else if (!isWindows) {
            val cur = env["LD_LIBRARY_PATH"].orEmpty()
            env["LD_LIBRARY_PATH"] = if (cur.isBlank()) lib.absolutePath else "${lib.absolutePath}:$cur"
        }
    }

    /** Probe whether a HackRF One is connected over USB right now. */
    fun probe(bins: HackRfBinaries = discover()): HackRfProbe {
        val infoBin = bins.info
        if (infoBin == null || !bins.ready) {
            return HackRfProbe(
                connected = false,
                toolsFound = false,
                summary = "HackRF tools not found. Install hackrf (or set HACKRF_BIN) to enable live scanning.",
                binDir = bins.binDir,
            )
        }
        return runCatching {
            val pb = ProcessBuilder(infoBin.absolutePath).redirectErrorStream(true)
            applyEnv(pb, bins)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor(5, TimeUnit.SECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            parseProbeOutput(out, bins.binDir)
        }.getOrElse { e ->
            if (e is InterruptedException) Thread.currentThread().interrupt()
            val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            HackRfProbe(false, true, summary = "HackRF probe interrupted/unavailable ($reason)", binDir = bins.binDir)
        }
    }

    /** Parse `hackrf_info` stdout/stderr into a clean [HackRfProbe]. */
    fun parseProbeOutput(out: String, binDir: String = ""): HackRfProbe {
        if (out.contains("No HackRF boards found", ignoreCase = true) ||
            out.contains("HackRF not found", ignoreCase = true)
        ) {
            return HackRfProbe(
                connected = false,
                toolsFound = true,
                summary = "No HackRF connected (plug in HackRF One via USB)",
                binDir = binDir,
            )
        }
        val serial = Regex("Serial number:\\s*([0-9a-fA-F]+)").find(out)?.groupValues?.get(1)?.trim().orEmpty()
        val board = Regex("Board ID Number:\\s*\\d+\\s*\\(([^)]+)\\)").find(out)?.groupValues?.get(1)?.trim()
            ?: if (serial.isNotEmpty() || out.contains("Found HackRF", ignoreCase = true)) "HackRF One" else ""
        val fw = Regex("Firmware Version:\\s*([^\\r\\n]+)").find(out)?.groupValues?.get(1)?.trim().orEmpty()
        val found = out.contains("Found HackRF", ignoreCase = true) || serial.isNotEmpty()
        return if (found) {
            val shortSer = if (serial.length > 8) "…${serial.takeLast(8)}" else serial
            val summary = listOfNotNull(
                board.ifEmpty { "HackRF One" },
                shortSer.ifEmpty { null }?.let { "SN $it" },
                fw.ifEmpty { null }?.let { "FW ${it.substringBefore(' ')}" },
            ).joinToString(" · ")
            HackRfProbe(true, true, board.ifEmpty { "HackRF One" }, serial, fw, summary, binDir)
        } else {
            val firstLine = out.lines().firstOrNull { it.isNotBlank() }?.trim() ?: "HackRF probe returned no device"
            HackRfProbe(false, true, summary = firstLine, binDir = binDir)
        }
    }

    /**
     * Merge overlapping/adjacent MHz ranges and cap at libhackrf's 10-range limit
     * so `hackrf_sweep` runs without wasted retunes or argument errors.
     */
    fun mergeRanges(rangesMHz: List<Pair<Int, Int>>, maxRanges: Int = 10): List<Pair<Int, Int>> {
        if (rangesMHz.isEmpty()) return emptyList()
        val sorted = rangesMHz
            .map { (lo, hi) -> lo.coerceIn(1, 5999) to hi.coerceIn(2, 6000) }
            .filter { it.second > it.first }
            .sortedBy { it.first }
        val merged = ArrayList<Pair<Int, Int>>()
        for (r in sorted) {
            if (merged.isEmpty()) {
                merged += r
            } else {
                val last = merged.last()
                if (r.first <= last.second + 5) {
                    merged[merged.lastIndex] = last.first to maxOf(last.second, r.second)
                } else {
                    merged += r
                }
            }
        }
        // If still over libhackrf's 10-range cap, merge the smallest gap until <= maxRanges.
        while (merged.size > maxRanges) {
            var bestIdx = 0
            var bestGap = Int.MAX_VALUE
            for (i in 0 until merged.size - 1) {
                val gap = merged[i + 1].first - merged[i].second
                if (gap < bestGap) { bestGap = gap; bestIdx = i }
            }
            merged[bestIdx] = merged[bestIdx].first to merged[bestIdx + 1].second
            merged.removeAt(bestIdx + 1)
        }
        return merged
    }

    /** Build a receive-only `hackrf_sweep` argument list. */
    fun buildSweepCommand(
        bins: HackRfBinaries,
        rangesMHz: List<Pair<Int, Int>>,
        lnaDb: Int = 32,
        vgaDb: Int = 30,
        amp: Boolean = false,
        binWidthHz: Int = 78_125,
        numSweeps: Int? = null,
        serial: String? = null,
    ): List<String> {
        val exe = requireNotNull(bins.sweep) { "hackrf_sweep binary not found" }
        val args = ArrayList<String>(32)
        args += exe.absolutePath
        if (!serial.isNullOrBlank()) { args += "-d"; args += serial }
        val merged = mergeRanges(rangesMHz)
        for ((lo, hi) in merged) {
            args += "-f"
            args += "$lo:$hi"
        }
        args += "-w"; args += binWidthHz.coerceIn(2445, 5_000_000).toString()
        args += "-l"; args += ((lnaDb.coerceIn(0, 40) / 8) * 8).toString()
        args += "-g"; args += ((vgaDb.coerceIn(0, 62) / 2) * 2).toString()
        args += "-a"; args += if (amp) "1" else "0"
        args += "-P"; args += "estimate"
        if (numSweeps != null && numSweeps > 0) {
            args += "-N"; args += numSweeps.toString()
        }
        return args
    }

    /**
     * Build a STRICTLY RECEIVE-ONLY `hackrf_transfer -r -` command streaming signed 8-bit IQ to stdout.
     * Used for 1090 MHz ADS-B (2 Msps) and 2.4 GHz HackRF BLE (4 Msps). Never passes `-t`.
     */
    fun buildIqRxCommand(
        bins: HackRfBinaries,
        freqHz: Long,
        sampleRateHz: Long,
        basebandBwHz: Int,
        lnaDb: Int = 32,
        vgaDb: Int = 30,
        amp: Boolean = false,
        numSamples: Long? = null,
        serial: String? = null,
    ): List<String> {
        val exe = requireNotNull(bins.transfer) { "hackrf_transfer binary not found" }
        val args = ArrayList<String>(24)
        args += exe.absolutePath
        if (!serial.isNullOrBlank()) { args += "-d"; args += serial }
        args += "-r"; args += "-"
        args += "-f"; args += freqHz.toString()
        args += "-s"; args += sampleRateHz.toString()
        args += "-b"; args += basebandBwHz.toString()
        args += "-l"; args += ((lnaDb.coerceIn(0, 40) / 8) * 8).toString()
        args += "-g"; args += ((vgaDb.coerceIn(0, 62) / 2) * 2).toString()
        args += "-a"; args += if (amp) "1" else "0"
        if (numSamples != null && numSamples > 0) {
            args += "-n"; args += numSamples.toString()
        }
        return args
    }

    /**
     * Parse one CSV output line from `hackrf_sweep` into a [Slice].
     * Format: `date, time, hz_low, hz_high, hz_bin_width, num_samples, dB, dB, ...`
     * Also accepts Sentinel/Android `#<mode> date, time, ...` lines seamlessly.
     */
    fun parseSweepLine(
        rawLine: String,
        defaultMode: String,
        zone: ZoneId = ZoneId.systemDefault(),
        fallbackTimeSec: Double = System.currentTimeMillis() / 1000.0,
    ): Slice? {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return null
        val mode: String
        val body: String
        if (trimmed.startsWith("#")) {
            val sp = trimmed.indexOf(' ')
            if (sp < 0) return null
            mode = trimmed.substring(1, sp)
            body = trimmed.substring(sp + 1)
        } else {
            mode = defaultMode
            body = trimmed
        }
        val parts = body.split(',')
        if (parts.size < 7) return null
        val dateStr = parts[0].trim()
        val timeStr = parts[1].trim()
        // Quick structural check so stderr status text is ignored cleanly
        if (dateStr.length < 8 || dateStr[4] != '-') return null
        val whole = timeStr.substringBefore('.')
        val fracStr = timeStr.substringAfter('.', "0")
        val tSec = runCatching {
            val sec = LocalDateTime.parse("$dateStr $whole", dtf).atZone(zone).toEpochSecond()
            val frac = ("0.$fracStr").toDoubleOrNull() ?: 0.0
            sec + frac
        }.getOrElse { fallbackTimeSec }
        val lowHz = parts[2].trim().toDoubleOrNull()?.toLong() ?: return null
        val binHz = parts[4].trim().toDoubleOrNull() ?: return null
        if (binHz <= 0.0) return null
        val count = parts.size - 6
        val db = DoubleArray(count) { i -> parts[6 + i].trim().toDoubleOrNull() ?: -120.0 }
        return Slice(tSec, lowHz, binHz, db, mode)
    }
}
