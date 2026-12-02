package com.hunt.core.marauder

/**
 * Guided engagement playbooks for the ESP tab's WORKFLOW view. Each is an ordered set of steps that teaches a
 * complete red- or blue-team flow on the board. [PlaybookStep.action] names a thing the app can run for that step
 * (a command id, a campaign id, or a "tab:<name>" hint); null means a manual "do this, then tap Next" step.
 *
 * For authorised lab study — the value is seeing a whole engagement as a sequence, not just isolated buttons.
 */
data class PlaybookStep(val title: String, val detail: String, val action: String? = null, val tx: Boolean = false)
data class Playbook(val id: String, val title: String, val goal: String, val blue: Boolean, val steps: List<PlaybookStep>)

object EspPlaybooks {
    val all: List<Playbook> = listOf(
        Playbook("recon", "Wi-Fi recon", "Map the airspace: who's here, on what channel, how protected.", blue = false, steps = listOf(
            PlaybookStep("Scan APs + stations", "Run a full scan. Results fill the TARGETS tab and the OVERVIEW channel chart.", "scanall"),
            PlaybookStep("Review targets", "Open TARGETS: note open networks, WPS, and which APs have clients — those are the soft targets.", "tab:targets"),
            PlaybookStep("Read the room", "On OVERVIEW, check the busiest channel and the open/WPS counts.", "tab:overview"),
            PlaybookStep("Save the evidence", "Export the AP/station lists so you have a record of the baseline.", "export"))),

        Playbook("evil_twin", "Evil Twin phish", "Clone a network and capture a login on the portal.", blue = false, steps = listOf(
            PlaybookStep("Scan", "Full scan so the AP list is current.", "scanall"),
            PlaybookStep("Pick one AP", "On TARGETS, select exactly one named AP to clone.", "tab:targets"),
            PlaybookStep("Arm TX", "Turn on Arm TX on the ATTACK tab — this is the only transmit gate.", "tab:attack"),
            PlaybookStep("Run Evil Twin + Portal", "Deauths the real AP, then stands up the open twin + captive portal.", "evil_twin_portal", tx = true),
            PlaybookStep("Watch captures", "Open PHISH: logins submitted on the portal land here live.", "tab:phish"),
            PlaybookStep("Export", "Save the captured logins and a run report.", "export"))),

        Playbook("karma", "Karma harvest", "Impersonate the networks nearby devices are looking for.", blue = false, steps = listOf(
            PlaybookStep("Sniff probes", "See what SSIDs nearby devices remember and ask for.", "sniffprobe"),
            PlaybookStep("Arm TX", "Enable Arm TX.", "tab:attack"),
            PlaybookStep("Auto-Karma", "Loop: answer the strongest named probe, over and over (PineAP-style).", "auto_karma", tx = true),
            PlaybookStep("Review", "Watch TARGETS / console for devices that take the bait.", "tab:targets"))),

        Playbook("handshake", "Handshake capture", "Force and collect WPA handshakes for offline-cracking study.", blue = false, steps = listOf(
            PlaybookStep("Scan", "Full scan.", "scanall"),
            PlaybookStep("Arm TX", "Enable Arm TX.", "tab:attack"),
            PlaybookStep("Harvest", "Deauth + channel-hop to force and capture PMKID/handshakes.", "handshake_harvest", tx = true),
            PlaybookStep("Note", "The board writes the .pcap to its own SD; export the session report here for your notes.", "export"))),

        Playbook("blue", "Blue-team watch", "Catch an attack from the defender's side.", blue = true, steps = listOf(
            PlaybookStep("Start watching", "On DEFEND, tap Start — it cycles the passive detectors (receive-only).", "tab:defend"),
            PlaybookStep("Run an attack", "From another device, or the ATTACK tab, run a deauth or evil portal.", "tab:attack", tx = true),
            PlaybookStep("See it caught", "Back on DEFEND, the deauth burst / duplicate SSID shows as a threat — tap ⓘ for the defence.", "tab:defend"),
            PlaybookStep("Export", "Save the threat list as your incident record.", "export"))),

        Playbook("bt", "Bluetooth sweep", "Find trackers, Flippers and BLE gear in range.", blue = true, steps = listOf(
            PlaybookStep("Sniff Bluetooth", "List nearby BLE devices (AirTags, Flippers, Flock cameras).", "sniffbt"),
            PlaybookStep("Review", "Open BLE: anything following you or out of place is worth noting.", "tab:ble"),
            PlaybookStep("Export", "Save the session report.", "export"))),
    )

    val byId = all.associateBy { it.id }
}
