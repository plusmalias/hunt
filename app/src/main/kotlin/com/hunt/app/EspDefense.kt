package com.hunt.app

import com.hunt.core.marauder.DefenseMonitor
import com.hunt.core.marauder.MarauderCommands
import com.hunt.core.marauder.MarauderEvent
import com.hunt.core.marauder.Threat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The DEFEND tab's engine. A [DefenseMonitor] keeps a live threat table; this manager drives it by cycling the
 * board's PASSIVE detectors through the one radio an ESP32 has — deauth sniff, beacon (for evil-twin), Pineapple,
 * SSID-spam, Pwnagotchi and Bluetooth tracker sniff — dwelling on each for a few seconds so a single board can watch
 * for all of them. Everything here is receive-only: no Arm, no transmit. For authorised lab testing: run an attack on the
 * ATTACK tab (or from another device) and watch it get caught here.
 */
object EspDefense {
    val threats = MutableStateFlow<List<Threat>>(emptyList())
    val watching = MutableStateFlow(false)
    /** Human label of the detector in flight while watching (for the tab header). */
    val currentDetector = MutableStateFlow<String?>(null)

    private val monitor = DefenseMonitor()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var job: Job? = null

    /** Drop rows not heard in this long, so the board doesn't look "under attack" forever after one burst. */
    private const val STALE_MS = 90_000L
    private const val DWELL_MS = 7_000L

    /** Detectors to rotate through, in order. All receive-only. */
    private val ROTATION = listOf("sniffdeauth", "sniffbeacon", "sniffpinescan", "sniffmultissid", "sniffpwn", "sniffbt")

    /** Called for every parsed board event (wired in Esp.connect alongside the engine bridge). */
    fun ingest(e: MarauderEvent) {
        monitor.ingest(e)
        threats.value = monitor.threats(STALE_MS)
    }

    fun startWatch() {
        if (watching.value) return
        watching.value = true
        job = scope.launch {
            try {
                while (isActive && watching.value) {
                    for (id in ROTATION) {
                        if (!isActive || !watching.value) break
                        val cmd = MarauderCommands.byId[id] ?: continue
                        currentDetector.value = cmd.title
                        Esp.run(cmd)
                        delay(DWELL_MS)
                        Esp.stopScan()
                        threats.value = monitor.threats(STALE_MS)   // refresh (drops stale rows even with no new events)
                        delay(350)
                    }
                }
            } finally {
                currentDetector.value = null
            }
        }
    }

    fun stopWatch() {
        watching.value = false
        job?.cancel(); job = null
        currentDetector.value = null
        Esp.stopScan()
    }

    fun clear() { monitor.clear(); threats.value = emptyList() }

    /** Full reset on disconnect. */
    fun reset() { stopWatch(); clear() }
}
