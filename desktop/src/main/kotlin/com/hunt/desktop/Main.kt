package com.hunt.desktop

import java.awt.Desktop
import java.io.File
import java.net.URI
import java.nio.file.Paths
import java.util.Locale

/**
 * Hunt Desktop Companion entry point (macOS / Linux / Windows).
 *
 * Usage:
 *   hunt-desktop [options]
 *     --port <n>         Local web UI port (default 8765, bound strictly to 127.0.0.1)
 *     --headless         Do not open a browser window (ideal for overnight server / SSH runs)
 *     --overnight        Start overnight HackRF scan immediately on launch
 *     --mode <id>        Profile id: overnight_full, all_adsb, all_rf, drone, gov, works, dew, room, cell, adsb, ble
 *     --lat <deg>        Home station latitude (optional; enables Local CPR ADS-B & map anchor)
 *     --lon <deg>        Home station longitude
 *     --lna <0..40>      HackRF LNA gain in dB (8 dB steps, default 32)
 *     --vga <0..62>      HackRF VGA gain in dB (2 dB steps, default 30)
 *     --amp              Enable HackRF RX RF amplifier (+14 dB)
 *     --data-dir <dir>   Session & import storage directory (default ~/.hunt-desktop)
 *     --hackrf-bin <dir> Directory containing hackrf_sweep / hackrf_transfer / hackrf_info
 *     --open <path>      Pre-load a walk folder, map.db, .zip, .rec.gz or .srf into Capture Review
 *     --demo             Start immediately in Simulation Mode (no HackRF required)
 */
fun main(args: Array<String>) {
    var port = 8765
    var headless = false
    var autoStart = false
    var profile = OvernightProfile.OVERNIGHT_FULL
    var lat: Double? = null
    var lon: Double? = null
    var lna = 32
    var vga = 30
    var amp = false
    var demo = false
    var hackrfBin: String? = null
    var preloadPath: String? = null
    var parentPid: Long? = null
    var dataDir = Paths.get(System.getProperty("user.home", "."), ".hunt-desktop").toFile()

    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "-h", "--help" -> {
                printUsage()
                return
            }
            "--port" -> port = args.getOrNull(++i)?.toIntOrNull() ?: 8765
            "--headless", "--no-browser" -> headless = true
            "--overnight", "--start" -> autoStart = true
            "--mode", "--profile" -> profile = OvernightProfile.fromId(args.getOrNull(++i))
            "--lat" -> lat = args.getOrNull(++i)?.toDoubleOrNull()
            "--lon" -> lon = args.getOrNull(++i)?.toDoubleOrNull()
            "--lna" -> lna = args.getOrNull(++i)?.toIntOrNull() ?: 32
            "--vga" -> vga = args.getOrNull(++i)?.toIntOrNull() ?: 30
            "--amp" -> amp = true
            "--demo" -> { demo = true; autoStart = true }
            "--data-dir" -> args.getOrNull(++i)?.let { dataDir = File(it) }
            "--hackrf-bin" -> hackrfBin = args.getOrNull(++i)
            "--open" -> preloadPath = args.getOrNull(++i)
            "--parent-pid" -> parentPid = args.getOrNull(++i)?.toLongOrNull()
        }
        i++
    }

    dataDir.mkdirs()
    val annotations = UserAnnotations(dataDir)
    val controller = OvernightController(dataDir, hackrfBin, annotations)
    val listen = ListenController(dataDir, hackrfBin)
    val review = CaptureReviewStore(dataDir)

    preloadPath?.let { path ->
        runCatching { review.loadPath(path) }
            .onSuccess { ds -> println("[Hunt Desktop] Pre-loaded review capture: ${ds.name} (${ds.items.size} items, ${ds.events.size} events)") }
            .onFailure { err -> System.err.println("[Hunt Desktop] Could not pre-load $path: ${err.message}") }
    }

    val server = DesktopServer(controller, review, port, listen, annotations)
    server.start()

    Runtime.getRuntime().addShutdownHook(Thread({
        println("\n[Hunt Desktop] Shutting down — flushing overnight session & Morning Briefing…")
        listen.stop()
        controller.stop()
        server.stop()
    }, "hunt-desktop-shutdown"))

    // Machine-readable readiness line for native macOS / Linux / Windows app wrappers
    println("HUNT_DESKTOP_READY ${server.baseUrl}")
    System.out.flush()

    // Auto-load the most recent recorded overnight session (or Android import) in the background so
    // waking up and opening Hunt Desktop immediately shows last night's Morning Briefing & captures!
    if (preloadPath == null && !autoStart) {
        Thread({
            val latest = review.listSessions().firstOrNull { it.kind == "desktop" }
                ?: review.listSessions().firstOrNull()
            if (latest != null) {
                runCatching { review.loadPath(latest.path) }
                    .onSuccess { ds ->
                        println("[Hunt Desktop] Auto-loaded latest session: ${ds.name} (${ds.items.size} devices, ${ds.events.size} events, ${ds.aircraft.size} aircraft)")
                    }
            }
        }, "hunt-autoload").apply { isDaemon = true; start() }
    }

    // Watchdog: if launched inside a native desktop shell, exit cleanly if the window process dies
    parentPid?.let { ppid ->
        Thread({
            val handle = ProcessHandle.of(ppid).orElse(null)
            while (handle != null && handle.isAlive) {
                try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
            }
            System.exit(0)
        }, "hunt-parent-watch").apply {
            isDaemon = true
            start()
        }
    }

    val probe = controller.probe
    println("============================================================")
    println("  HUNT DESKTOP COMPANION  ·  macOS / Linux / Windows")
    println("  UI URL   : ${server.baseUrl}")
    println("  Data Dir : ${dataDir.absolutePath}")
    println("  HackRF   : ${probe.summary}")
    println("============================================================")

    if (autoStart) {
        val cfg = ScanConfig(
            profile = profile,
            lnaDb = lna,
            vgaDb = vga,
            amp = amp,
            homeLat = lat,
            homeLon = lon,
            recordSweeps = true,
            keepAwake = true,
            demoMode = demo,
        )
        val (ok, msg) = controller.start(cfg)
        println("[Hunt Desktop] Auto-start: $msg (ok=$ok)")
    }

    if (!headless) {
        openInBrowser(server.baseUrl)
    }

    // Keep foreground alive until SIGINT / SIGTERM
    try {
        Thread.currentThread().join()
    } catch (_: InterruptedException) {
        // Clean shutdown via hook
    }
}

private fun openInBrowser(url: String) {
    runCatching {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(URI(url))
            return
        }
    }
    val os = System.getProperty("os.name", "").lowercase(Locale.US)
    val cmd = when {
        "mac" in os || "darwin" in os -> listOf("open", url)
        "win" in os -> listOf("cmd", "/c", "start", "", url)
        else -> listOf("xdg-open", url)
    }
    runCatching { ProcessBuilder(cmd).start() }
}

private fun printUsage() {
    println(
        """
        Hunt Desktop Companion (macOS / Linux / Windows)
        Live overnight HackRF RF/ADS-B/BLE monitoring & Android capture review.

        Options:
          --port <port>       Localhost UI port (default 8765, binds 127.0.0.1 only)
          --headless          Do not auto-open a browser window
          --overnight         Start overnight capture immediately on launch
          --mode <profile>    overnight_full | all_adsb | all_rf | drone | gov | works | dew | room | cell | adsb | ble
          --lat <deg>         Station latitude (enables Local CPR ADS-B & map anchor)
          --lon <deg>         Station longitude
          --lna <0..40>       HackRF LNA gain dB (default 32)
          --vga <0..62>       HackRF VGA gain dB (default 30)
          --amp               Enable HackRF RX RF amp (+14 dB)
          --data-dir <path>   Data directory (default ~/.hunt-desktop)
          --hackrf-bin <dir>  Path to hackrf_sweep / hackrf_transfer / hackrf_info
          --open <path>       Pre-load a walk folder, map.db, .zip, .rec.gz, or .srf
          --demo              Launch with Simulation Mode active (no hardware required)
        """.trimIndent()
    )
}
