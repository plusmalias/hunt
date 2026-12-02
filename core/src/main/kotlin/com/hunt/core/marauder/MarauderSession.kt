package com.hunt.core.marauder

/**
 * Transport-agnostic driver for a Marauder board. The platform supplies a [MarauderPort] (Android CH340 driver,
 * or desktop jSerialComm); this class speaks the CLI: it reads lines, parses them ([MarauderParser]), tracks board
 * state, and sends commands from [MarauderCommands]. No coroutines so it unit-tests on the JVM; the platform runs
 * [pump] on its own thread.
 *
 * CRITICAL: opening the serial port resets the ESP via the CH340 auto-reset lines unless DTR and RTS are held LOW.
 * The port implementation MUST deassert both on open; this class then waits for "CLI Ready" before sending.
 */
interface MarauderPort {
    /** True once the OS port is open with DTR and RTS deasserted (so the board is NOT held in reset). */
    val isOpen: Boolean
    fun write(bytes: ByteArray)
    /** Up to [max] bytes available now, or an empty array; must not block longer than ~200 ms. */
    fun read(max: Int = 4096): ByteArray
    fun close()
}

enum class MarPhase { OFFLINE, BOOTING, READY, RUNNING }

data class MarauderStatus(
    val phase: MarPhase = MarPhase.OFFLINE,
    val firmware: String? = null,
    val version: String? = null,
    val hardware: String? = null,
    val staMac: String? = null,
    val runningCmd: String? = null,    // id of the streaming command in flight, else null
    val armed: Boolean = false,        // TX attacks allowed (set by the GUI's Arm switch)
    val apCount: Int = 0,
    val staCount: Int = 0,
    val lastLine: String = "",
    /** null = unknown, false = board reported no GPS module (use phone GPS), true = board sent a valid GPS fix. */
    val hasGps: Boolean? = null,
)

class MarauderSession(
    private val port: MarauderPort,
    /** Receives every parsed event (for the engine bridge and the live console). */
    private val onEvent: (MarauderEvent) -> Unit = {},
    private val onStatus: (MarauderStatus) -> Unit = {},
    private val onRaw: (String) -> Unit = {},    // raw text lines for the console view
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val parser = MarauderParser()
    private val buf = StringBuilder()
    @Volatile var status = MarauderStatus(); private set
    @Volatile private var running = false
    /** Wall-clock ms of the last time the board sent us any bytes (0 = never). For the silence watchdog. */
    @Volatile var lastRxMs = 0L; private set

    fun start() { running = true }
    fun stop() { running = false; runCatching { send("stopscan") }; runCatching { port.close() } }

    /** The GUI's Arm switch. Must be true before any TX command is accepted. */
    fun setArmed(on: Boolean) { update { it.copy(armed = on) } }

    /**
     * Sends a catalogued command, filling args. Refuses TX commands unless armed and returns null then.
     * Returns the exact CLI line sent, for the console.
     */
    fun run(cmd: MarCmd, values: Map<String, String> = emptyMap()): String? {
        if (cmd.tx && !status.armed) return null
        parser.mode = cmd.token
        val line = cmd.line(values)
        send(line)
        if (cmd.streaming) update { it.copy(phase = MarPhase.RUNNING, runningCmd = cmd.id) }
        return line
    }

    /** Stops any streaming scan/attack. */
    fun stopScan() { send("stopscan"); update { it.copy(runningCmd = null, phase = if (it.phase == MarPhase.RUNNING) MarPhase.READY else it.phase) } }

    /** Sends a raw CLI line (power-user console). Still blocked for TX verbs when not armed. */
    fun sendRaw(line: String): Boolean {
        val tx = MarauderCommands.txVerbs.any { line.trimStart().startsWith(it) }
        if (tx && !status.armed) return false
        parser.mode = line
        send(line)
        return true
    }

    private fun send(line: String) {
        if (!port.isOpen) return
        port.write((line + "\n").toByteArray(Charsets.US_ASCII))
        onRaw("> $line")
    }

    /** Call repeatedly from the platform's read loop. Parses whatever bytes arrived. */
    fun pump() {
        if (!running) return
        val bytes = runCatching { port.read() }.getOrNull() ?: return
        if (bytes.isEmpty()) {
            // Idle after opening: just wait and read. Do NOT poke the board — sending during its boot can disrupt it.
            if (status.phase == MarPhase.OFFLINE && port.isOpen) update { it.copy(phase = MarPhase.BOOTING) }
            return
        }
        lastRxMs = nowMs()
        buf.append(String(bytes, Charsets.US_ASCII))
        var nl = buf.indexOf("\n")
        while (nl >= 0) {
            val line = buf.substring(0, nl).trimEnd('\r')
            buf.delete(0, nl + 1)
            for (e in parser.parse(line)) handle(e)
            nl = buf.indexOf("\n")
        }
        if (buf.length > 8192) buf.delete(0, buf.length - 2048)   // runaway guard
    }

    private fun handle(e: MarauderEvent) {
        when (e) {
            is MarauderEvent.Booted -> update { it.copy(phase = MarPhase.BOOTING, runningCmd = null) }
            is MarauderEvent.Ready -> update { it.copy(phase = MarPhase.READY) }
            is MarauderEvent.Info -> update {
                it.copy(phase = if (it.phase < MarPhase.READY) MarPhase.READY else it.phase,
                    firmware = e.firmware, version = e.version, hardware = e.hardware, staMac = e.staMac)
            }
            is MarauderEvent.Ap -> update { it.copy(phase = ready(it.phase), apCount = it.apCount + 1) }
            is MarauderEvent.Station -> update { it.copy(staCount = it.staCount + 1) }
            is MarauderEvent.Text -> update {
                // Any CLI line (banner, "CLI Ready", a scan's status) means the board is up and talking.
                it.copy(phase = ready(it.phase), lastLine = e.line)
            }
            is MarauderEvent.Ble -> update { it.copy(phase = ready(it.phase)) }
            is MarauderEvent.GpsFix -> update { it.copy(phase = ready(it.phase), hasGps = true) }
            is MarauderEvent.GpsMissing -> update { it.copy(hasGps = false) }
            else -> {}
        }
        // Show everything the board says: structured hits get a tidy line, raw output (sigmon, packetcount,
        // pmkid, sae, raw, skimmer, status) is passed through verbatim so sniffs aren't silent.
        if (e is MarauderEvent.Text) { if (e.line.isNotBlank()) onRaw(e.line) } else onRaw(describe(e))
        onEvent(e)
    }

    private fun describe(e: MarauderEvent): String = when (e) {
        is MarauderEvent.Ap -> "AP  ${e.rssi}dBm ch${e.channel} ${e.bssid} ${e.ssid.ifEmpty { "(hidden)" }}"
        is MarauderEvent.Station -> "STA ${e.station} → ${e.ap}"
        is MarauderEvent.Probe -> "PROBE ${e.rssi}dBm ${e.client} → ${e.ssid.ifEmpty { "(any)" }}"
        is MarauderEvent.Deauth -> "DEAUTH ${e.src} → ${e.dst} ch${e.channel}"
        is MarauderEvent.Ble -> "BLE ${e.rssi}dBm ${e.name ?: e.mac}"
        is MarauderEvent.Flipper -> "FLIPPER ${e.rssi}dBm ${e.mac} ${e.name}"
        is MarauderEvent.AirTag -> "AIRTAG ${e.rssi}dBm ${e.mac}"
        is MarauderEvent.PineAp -> "PINEAPPLE ${e.mac} ${e.detection} ${e.ssid}"
        is MarauderEvent.MultiSsid -> "SSID-SPAM ${e.mac} ${e.ssidCount} names"
        is MarauderEvent.Pwnagotchi -> "PWNAGOTCHI ${e.name}"
        is MarauderEvent.Credential -> "CAPTURED  u: ${e.user}  p: ${e.pass}"
        is MarauderEvent.Info -> "INFO ${e.firmware} ${e.version} ${e.hardware}"
        else -> e.toString()
    }

    /** Promote to READY unless we're mid-run; never downgrade RUNNING. */
    private fun ready(p: MarPhase) = if (p == MarPhase.RUNNING) p else MarPhase.READY

    private inline fun update(f: (MarauderStatus) -> MarauderStatus) {
        status = f(status); onStatus(status)
    }
}

private operator fun MarPhase.compareTo(o: MarPhase) = ordinal - o.ordinal
