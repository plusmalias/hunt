package com.hunt.desktop

import java.io.File
import java.util.Locale

/**
 * Cross-platform sleep prevention for unattended overnight HackRF scans:
 * - macOS: spawns `caffeinate -di -w <jvmPid>` (prevents idle/display sleep and exits automatically if JVM stops)
 * - Linux: spawns `systemd-inhibit --what=idle:sleep ... sleep 86400` if available
 * - Windows: reports guidance / best-effort status (never throws or crashes)
 */
class KeepAwake {
    private val lock = Any()
    private var proc: Process? = null
    @Volatile var active: Boolean = false; private set
    @Volatile var detail: String = "Off"; private set

    fun enable(): Boolean = synchronized(lock) {
        if (active && proc?.isAlive == true) return true
        disable()
        val os = System.getProperty("os.name", "").lowercase(Locale.US)
        val pid = ProcessHandle.current().pid()
        return when {
            "mac" in os || "darwin" in os -> {
                val bin = listOf("/usr/bin/caffeinate", "caffeinate").firstOrNull { it == "caffeinate" || File(it).canExecute() }
                    ?: "caffeinate"
                runCatching {
                    // -d (display), -i (idle), -m (disk), -s (system sleep on AC power), -w (tie lifetime to JVM PID)
                    val p = ProcessBuilder(bin, "-dims", "-w", pid.toString())
                        .redirectErrorStream(true)
                        .start()
                    proc = p
                    active = true
                    detail = "macOS caffeinate -dims active (keep lid open on MacBooks)"
                    true
                }.getOrElse { e ->
                    active = false
                    detail = "caffeinate unavailable: ${e.message}"
                    false
                }
            }
            "linux" in os -> {
                val hasInhibit = listOf("/usr/bin/systemd-inhibit", "/bin/systemd-inhibit").any { File(it).canExecute() }
                if (!hasInhibit) {
                    active = false
                    detail = "Linux (systemd-inhibit not found; disable system sleep in power settings)"
                    false
                } else {
                    runCatching {
                        val p = ProcessBuilder(
                            "systemd-inhibit",
                            "--what=idle:sleep",
                            "--who=HuntDesktop",
                            "--why=Overnight HackRF capture",
                            "--mode=block",
                            "sleep",
                            "86400",
                        ).redirectErrorStream(true).start()
                        proc = p
                        active = true
                        detail = "Linux systemd-inhibit active (idle sleep blocked)"
                        true
                    }.getOrElse { e ->
                        active = false
                        detail = "systemd-inhibit failed: ${e.message}"
                        false
                    }
                }
            }
            "win" in os -> {
                active = false
                detail = "Windows: set Power & Sleep -> Never while plugged in for overnight runs"
                false
            }
            else -> {
                active = false
                detail = "Unsupported OS sleep inhibitor ($os)"
                false
            }
        }
    }

    fun disable() = synchronized(lock) {
        runCatching { proc?.destroyForcibly() }
        proc = null
        active = false
        detail = "Off"
    }
}
