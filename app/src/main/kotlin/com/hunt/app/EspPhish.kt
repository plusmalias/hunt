package com.hunt.app

import com.hunt.core.marauder.MarauderEvent
import kotlinx.coroutines.flow.MutableStateFlow

/** One login captured by the evil portal, for the Phishing dashboard. */
data class PhishCapture(val user: String, val pass: String, val portal: String, val timeMs: Long)

/**
 * State for the evil portal / phishing dashboard: which portal is live, how many devices connected, and the logins
 * captured. Fed from the parsed Marauder stream. For authorised testing of your own networks and devices only.
 */
object EspPhish {
    val portalSsid = MutableStateFlow<String?>(null)   // null = portal off; else the broadcast name
    val ready = MutableStateFlow(false)                // board reported "Evil Portal READY"
    val visitors = MutableStateFlow(0)                 // "Client connected to server" count
    val captures = MutableStateFlow<List<PhishCapture>>(emptyList())

    private val list = ArrayList<PhishCapture>()
    private val now: () -> Long = { System.currentTimeMillis() }

    /** Call when launching the portal so captures are tagged with the broadcast name. */
    @Synchronized fun startedPortal(ssid: String) {
        portalSsid.value = ssid; ready.value = false; visitors.value = 0
    }

    @Synchronized fun stoppedPortal() { portalSsid.value = null; ready.value = false }

    @Synchronized fun ingest(e: MarauderEvent) {
        when (e) {
            is MarauderEvent.Credential -> {
                list.add(PhishCapture(e.user, e.pass, portalSsid.value ?: "portal", now()))
                captures.value = list.toList()
            }
            is MarauderEvent.Text -> {
                val l = e.line
                if (l.contains("Evil Portal READY")) ready.value = true
                else if (l.contains("Client connected to server")) visitors.value = visitors.value + 1
            }
            else -> {}
        }
    }

    /** A login captured by the in-app phishing server (phone = attacker), tagged with the technique id. */
    @Synchronized fun webCapture(technique: String, user: String, pass: String) {
        list.add(PhishCapture(user, pass, technique, now()))
        captures.value = list.toList()
    }

    @Synchronized fun clearCaptures() { list.clear(); captures.value = emptyList() }
}
