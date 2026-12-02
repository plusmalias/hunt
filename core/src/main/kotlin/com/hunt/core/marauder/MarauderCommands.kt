package com.hunt.core.marauder

/**
 * The full ESP32 Marauder command set (firmware v1.10.2, esp32_marauder/CommandLine.h), modelled so Hunt's ESP tab can
 * drive EVERY function from a GUI. For authorised lab testing: Marauder already sends these over its serial CLI, Hunt is the
 * control surface. Commands that TRANSMIT ([tx] = true) are gated behind the tab's "Arm TX" switch.
 *
 * Each [MarCmd] knows its CLI token, the args a GUI should collect, whether it needs a selection first (`select -a ...`),
 * and whether it keeps streaming until `stopscan`. Scans that already feed Hunt's engine are marked [feedsEngine].
 */
enum class MarArgKind { NONE, CHANNEL, HEX_COLOR, TEXT, INDEX, INDEX_LIST, SSID_COUNT, PASSWORD, FILENAME, DIRECTORY, DST_MAC, SRC_MAC }

data class MarArg(
    val flag: String,                 // "" = positional (e.g. attack subtype), else "-t", "-s", ...
    val kind: MarArgKind,
    val label: String,
    val optional: Boolean = true,
    val choices: List<String> = emptyList(),   // when the arg is a fixed menu (attack types, blespam types)
    val default: String = "",
)

/** Broad groups for the ESP tab's sections. */
enum class MarGroup(val title: String) {
    SCAN("Scan & sniff"),
    BLE("Bluetooth"),
    TARGET("Target list"),
    ATTACK("Attacks"),
    RECON("Network recon"),
    GPS("GPS & wardrive"),
    DEVICE("Device & files"),
}

data class MarCmd(
    val id: String,
    val token: String,                // the exact CLI word(s), e.g. "attack", "sniffbt"
    val title: String,
    val group: MarGroup,
    val blurb: String,
    val args: List<MarArg> = emptyList(),
    val tx: Boolean = false,          // transmits RF (attack / spam / spoof) → needs Arm
    val streaming: Boolean = false,   // runs until stopscan
    val needsSelection: Boolean = false,  // uses the AP/station/SSID selection (`select -a ...`)
    val feedsEngine: Boolean = false, // its output is parsed into Hunt sightings/alerts
    val campaign: Boolean = false,    // a multi-step "campaign" (orchestrated by the app, shown in its own section)
) {
    /** Builds the CLI line from chosen arg values (keyed by [MarArg.flag] or "" for positional). */
    fun line(values: Map<String, String> = emptyMap()): String {
        val sb = StringBuilder(token)
        for (a in args) {
            val v = values[a.flag].orEmpty().trim()
            if (v.isEmpty()) { if (!a.optional && a.default.isNotEmpty()) appendArg(sb, a, a.default); continue }
            appendArg(sb, a, v)
        }
        return sb.toString()
    }
    private fun appendArg(sb: StringBuilder, a: MarArg, v: String) {
        if (a.flag.isNotEmpty()) sb.append(' ').append(a.flag)
        sb.append(' ').append(v)
    }
}

object MarauderCommands {
    private fun ch() = MarArg("-s", MarArgKind.CHANNEL, "Channel (1–14)", default = "")

    val all: List<MarCmd> = listOf(
        // ---- Scan & sniff (receive) ----
        MarCmd("scanap", "scanap", "Scan access points", MarGroup.SCAN,
            "List Wi-Fi access points around you.", streaming = true, feedsEngine = true),
        MarCmd("scansta", "scansta", "Scan stations", MarGroup.SCAN,
            "List client devices talking to the scanned APs (scan APs first).", streaming = true, feedsEngine = true),
        MarCmd("scanall", "scanall", "Scan APs + stations", MarGroup.SCAN,
            "Beacons and the clients linked to them in one pass.", streaming = true, feedsEngine = true),
        MarCmd("sniffbeacon", "sniffbeacon", "Sniff beacons", MarGroup.SCAN,
            "Every beacon frame, including hidden-SSID and spammed networks.", streaming = true, feedsEngine = true),
        MarCmd("sniffprobe", "sniffprobe", "Sniff probe requests", MarGroup.SCAN,
            "Clients searching for networks — reveals devices and the SSIDs they remember.", streaming = true, feedsEngine = true),
        MarCmd("sniffdeauth", "sniffdeauth", "Sniff deauth", MarGroup.SCAN,
            "Deauthentication / disassociation frames — someone running a deauth attack.", streaming = true, feedsEngine = true),
        MarCmd("sniffpinescan", "sniffpinescan", "Detect Wi-Fi Pineapple", MarGroup.SCAN,
            "Flags APs that look like a Wi-Fi Pineapple / Karma rig.", streaming = true, feedsEngine = true),
        MarCmd("sniffmultissid", "sniffmultissid", "Detect SSID spam / Karma", MarGroup.SCAN,
            "One radio broadcasting many SSIDs (Karma, evil portal, beacon spam).", streaming = true, feedsEngine = true),
        MarCmd("sniffpwn", "sniffpwn", "Detect Pwnagotchi", MarGroup.SCAN,
            "Pwnagotchi handshake-collector beacons.", streaming = true, feedsEngine = true),
        MarCmd("sniffpmkid", "sniffpmkid", "Sniff PMKID", MarGroup.SCAN,
            "Capture PMKID / EAPOL for offline WPA cracking.",
            args = listOf(MarArg("-c", MarArgKind.CHANNEL, "Channel"),
                MarArg("-d", MarArgKind.NONE, "Also deauth to force it"),
                MarArg("-l", MarArgKind.NONE, "Loop channels")), tx = true, streaming = true),
        MarCmd("sniffsae", "sniffsae", "Sniff WPA3 SAE", MarGroup.SCAN,
            "WPA3 SAE commit frames.", streaming = true),
        MarCmd("sniffraw", "sniffraw", "Sniff raw", MarGroup.SCAN,
            "Raw 802.11 frame counter / RSSI monitor.", streaming = true),
        MarCmd("sniffesp", "sniffesp", "Sniff ESP devices", MarGroup.SCAN,
            "Frames that look like ESP32/ESP8266 gadgets.", streaming = true),
        MarCmd("sigmon", "sigmon", "Signal monitor", MarGroup.SCAN,
            "Per-channel signal strength meter.", streaming = true),
        MarCmd("packetcount", "packetcount", "Packet count", MarGroup.SCAN,
            "Packets per second per channel — find the busy channel.", streaming = true),

        // ---- Bluetooth ----
        MarCmd("sniffbt", "sniffbt", "Sniff Bluetooth", MarGroup.BLE,
            "All BLE devices nearby (optionally only AirTags / Flippers / Flock).",
            args = listOf(MarArg("-t", MarArgKind.TEXT, "Only type", choices = listOf("airtag", "flipper", "flock"))),
            streaming = true, feedsEngine = true),
        MarCmd("btwardrive", "btwardrive", "Bluetooth wardrive", MarGroup.BLE,
            "Log BLE devices with GPS as you move.", streaming = true, feedsEngine = true),
        MarCmd("sniffskim", "sniffskim", "Detect card skimmers", MarGroup.BLE,
            "BLE names used by petrol-pump / ATM card skimmers (HC-05 etc).", streaming = true, feedsEngine = true),
        MarCmd("blespam", "blespam", "BLE advertise spam", MarGroup.BLE,
            "Flood BLE pairing pop-ups (Apple/Google/Samsung/Windows/Flipper).",
            args = listOf(MarArg("-t", MarArgKind.TEXT, "Type", optional = false, default = "apple",
                choices = listOf("apple", "google", "samsung", "windows", "flipper", "all"))), tx = true, streaming = true),

        // ---- Target list (selection for attacks) ----
        MarCmd("list_ap", "list -a", "List scanned APs", MarGroup.TARGET, "Show the AP list with indexes."),
        MarCmd("list_sta", "list -c", "List stations", MarGroup.TARGET, "Show the client/station list with indexes."),
        MarCmd("list_ssid", "list -s", "List SSIDs", MarGroup.TARGET, "Show the SSID list (for beacon spam)."),
        MarCmd("select_ap", "select -a", "Select APs", MarGroup.TARGET, "Pick AP indexes to target.",
            args = listOf(MarArg("", MarArgKind.INDEX_LIST, "Indexes (comma sep, or all)", optional = false))),
        MarCmd("select_sta", "select -c", "Select stations", MarGroup.TARGET, "Pick station indexes to target.",
            args = listOf(MarArg("", MarArgKind.INDEX_LIST, "Indexes (comma sep, or all)", optional = false))),
        MarCmd("select_ssid", "select -s", "Select SSIDs", MarGroup.TARGET, "Pick SSID indexes.",
            args = listOf(MarArg("", MarArgKind.INDEX_LIST, "Indexes (comma sep, or all)", optional = false))),
        MarCmd("ssid_add", "ssid -a", "Add SSIDs", MarGroup.TARGET, "Add a named or random SSIDs to the spam list.",
            args = listOf(MarArg("-n", MarArgKind.TEXT, "Name"), MarArg("-g", MarArgKind.SSID_COUNT, "Random count"))),
        MarCmd("ssid_rm", "ssid -r", "Remove SSID", MarGroup.TARGET, "Remove an SSID by index.",
            args = listOf(MarArg("", MarArgKind.INDEX, "Index", optional = false))),
        MarCmd("clearlist_ap", "clearlist -a", "Clear AP list", MarGroup.TARGET, "Empty the AP list."),
        MarCmd("clearlist_sta", "clearlist -c", "Clear station list", MarGroup.TARGET, "Empty the station list."),
        MarCmd("clearlist_ssid", "clearlist -s", "Clear SSID list", MarGroup.TARGET, "Empty the SSID list."),
        MarCmd("save_ap", "save -a", "Save APs", MarGroup.TARGET, "Save the AP list to SD."),
        MarCmd("load_ap", "load -a", "Load APs", MarGroup.TARGET, "Load a saved AP list from SD."),
        MarCmd("save_ssid", "save -s", "Save SSIDs", MarGroup.TARGET, "Save the SSID list to SD."),
        MarCmd("load_ssid", "load -s", "Load SSIDs", MarGroup.TARGET, "Load a saved SSID list from SD."),

        // ---- Attacks (transmit) ----
        MarCmd("attack_deauth", "attack -t deauth", "Deauth attack", MarGroup.ATTACK,
            "Kick clients off the selected AP(s) with deauth frames.",
            args = listOf(MarArg("-c", MarArgKind.NONE, "Also send to broadcast"),
                MarArg("-s", MarArgKind.SRC_MAC, "Source MAC"), MarArg("-d", MarArgKind.DST_MAC, "Dest MAC")),
            tx = true, streaming = true, needsSelection = true),
        MarCmd("attack_beacon", "attack -t beacon", "Beacon spam", MarGroup.ATTACK,
            "Flood fake APs from the SSID list (-l list / -r random / -a AP-list).",
            args = listOf(MarArg("", MarArgKind.TEXT, "Mode", default = "-l", choices = listOf("-l", "-r", "-a"))),
            tx = true, streaming = true, needsSelection = true),
        MarCmd("attack_probe", "attack -t probe", "Probe flood", MarGroup.ATTACK,
            "Spam probe requests for the selected SSIDs.", tx = true, streaming = true, needsSelection = true),
        MarCmd("attack_rickroll", "attack -t rickroll", "Rickroll beacons", MarGroup.ATTACK,
            "Broadcast APs whose names are the lyrics.", tx = true, streaming = true),
        MarCmd("attack_badmsg", "attack -t badmsg", "Bad-msg attack", MarGroup.ATTACK,
            "Malformed frames against the selected AP(s).",
            args = listOf(MarArg("-c", MarArgKind.NONE, "Broadcast")), tx = true, streaming = true, needsSelection = true),
        MarCmd("attack_sae", "attack -t sae", "WPA3 SAE flood", MarGroup.ATTACK,
            "SAE commit flood against the selected AP(s).", tx = true, streaming = true, needsSelection = true),
        MarCmd("attack_sleep", "attack -t sleep", "Sleep attack", MarGroup.ATTACK,
            "Force power-save on the selected AP(s).",
            args = listOf(MarArg("-c", MarArgKind.NONE, "Broadcast")), tx = true, streaming = true, needsSelection = true),
        MarCmd("karma", "karma", "Karma", MarGroup.ATTACK,
            "Answer a sniffed probe and become that network. Run Sniff probe requests first, then pick a probe.",
            args = listOf(MarArg("-p", MarArgKind.INDEX, "Probe index", optional = false)), tx = true, streaming = true),
        MarCmd("evilportal", "evilportal -c start", "Evil portal", MarGroup.ATTACK,
            "Captive-portal AP that serves a login page and logs what's typed. Broadcasts under a Wi-Fi name you choose.",
            args = listOf(MarArg("-w", MarArgKind.FILENAME, "HTML file (on SD)")), tx = true, streaming = true),
        MarCmd("evilportal_sethtml", "evilportal -c sethtml", "Set portal HTML", MarGroup.ATTACK,
            "Load an SD HTML file as the portal page, without starting the AP.",
            args = listOf(MarArg("", MarArgKind.FILENAME, "HTML file (on SD)", optional = false))),
        MarCmd("spoofat", "spoofat -t", "Spoof AP", MarGroup.ATTACK,
            "Broadcast a twin of the selected network (same name). Pick a named AP on TARGETS.",
            args = listOf(MarArg("", MarArgKind.INDEX, "AP index", optional = false)), tx = true, streaming = true),
        MarCmd("deauth_spoof", "attack -t deauth", "Deauth → Spoof (evil twin)", MarGroup.ATTACK,
            "Kick clients off the selected AP for a few seconds, then clone it so they reconnect to your copy.",
            tx = true, streaming = true, needsSelection = true, campaign = true),

        // ---- Advanced campaigns (app-orchestrated chains on top of the real commands) ----
        MarCmd("evil_twin_portal", "", "Evil Twin + Portal", MarGroup.ATTACK,
            "Deauth the selected AP, then stand up a same-name OPEN twin serving a captive portal — knocked-off clients reconnect to you and land on the login page.",
            tx = true, streaming = true, campaign = true),
        MarCmd("auto_karma", "", "Auto-Karma (PineAP-style)", MarGroup.ATTACK,
            "Keeps sniffing probe requests and answering the strongest named one in a loop, so it impersonates whatever networks nearby devices keep asking for.",
            tx = true, streaming = true, campaign = true),
        MarCmd("beacon_swarm", "", "SSID Pool Swarm", MarGroup.ATTACK,
            "Floods a pool of commonly-trusted network names (open hotspots, carrier auto-join, default routers) as fake APs — the Pineapple 'SSID pool' bait.",
            tx = true, streaming = true, campaign = true),
        MarCmd("handshake_harvest", "sniffpmkid -d -l", "Handshake harvest", MarGroup.ATTACK,
            "Deauth + channel-hop to force and capture WPA handshakes / PMKID for offline cracking study.",
            tx = true, streaming = true, campaign = true),
        MarCmd("deauth_all", "", "Deauth sweep (all APs)", MarGroup.ATTACK,
            "Select every scanned AP and deauth them all — a whole-area disruption test.",
            tx = true, streaming = true, campaign = true),
        MarCmd("deauth_station", "", "Deauth station (targeted)", MarGroup.ATTACK,
            "Deauth one selected client device, kicking just that station off its AP. Pick a station on TARGETS.",
            tx = true, streaming = true, campaign = true),

        // ---- Network recon (joined to a network) ----
        MarCmd("join", "join -a", "Join network", MarGroup.RECON,
            "Associate to a selected AP (for scans that need an IP).",
            args = listOf(MarArg("", MarArgKind.INDEX, "AP index", optional = false),
                MarArg("-p", MarArgKind.PASSWORD, "Password"))),
        MarCmd("pingscan", "pingscan", "Ping scan", MarGroup.RECON, "Find live hosts on the joined network.", streaming = true),
        MarCmd("arpscan", "arpscan", "ARP scan", MarGroup.RECON, "Map hosts by ARP on the joined network.",
            args = listOf(MarArg("-f", MarArgKind.NONE, "Keep scanning (full)")), streaming = true),
        MarCmd("portscan", "portscan -a", "Port scan", MarGroup.RECON,
            "Scan a host's ports, or a named service across hosts.",
            args = listOf(MarArg("-t", MarArgKind.INDEX, "Host index"),
                MarArg("-s", MarArgKind.TEXT, "Service", choices = listOf("ssh", "telnet", "dns", "http", "smtp", "https", "rdp"))),
            streaming = true),
        MarCmd("mactrack", "mactrack", "MAC tracker", MarGroup.RECON, "Track a specific MAC's signal.", streaming = true),

        // ---- GPS & wardrive ----
        MarCmd("wardrive", "wardrive", "Wi-Fi wardrive", MarGroup.GPS,
            "Log Wi-Fi APs with GPS as you move (Wigle CSV on SD).", streaming = true, feedsEngine = true),
        MarCmd("wardrive_sta", "wardrive -s", "Station wardrive", MarGroup.GPS,
            "Log client stations with GPS as you move (Wigle CSV on SD).", streaming = true, feedsEngine = true),
        MarCmd("wardrive_flock", "wardrive -f", "Flock wardrive", MarGroup.GPS,
            "Log Flock Safety cameras with GPS as you move.", streaming = true, feedsEngine = true),
        MarCmd("gpsdata", "gpsdata", "GPS data", MarGroup.GPS, "Live GPS fix / satellites / coordinates.", streaming = true),
        MarCmd("nmea", "nmea", "NMEA stream", MarGroup.GPS, "Raw NMEA sentences from the GPS.", streaming = true),
        MarCmd("gpstracker", "gpstracker -c start", "GPS track log", MarGroup.GPS, "Log a GPS track to SD."),
        MarCmd("gpspoi", "gpspoi -s", "Mark GPS point", MarGroup.GPS, "Save the current spot as a point of interest."),

        // ---- Device & files ----
        MarCmd("info", "info", "Board info", MarGroup.DEVICE, "Firmware, version, MACs, SD, battery."),
        MarCmd("info_ap", "info -a", "AP details", MarGroup.DEVICE, "Full details for a selected AP index.",
            args = listOf(MarArg("", MarArgKind.INDEX, "AP index", optional = false))),
        MarCmd("channel", "channel", "Set / show channel", MarGroup.DEVICE, "Read or set the Wi-Fi channel.",
            args = listOf(MarArg("-s", MarArgKind.CHANNEL, "Channel to set"))),
        MarCmd("settings", "settings", "Settings", MarGroup.DEVICE, "Show or change a firmware setting.",
            args = listOf(MarArg("-s", MarArgKind.TEXT, "name enable/disable"), MarArg("-r", MarArgKind.NONE, "Reset all"))),
        MarCmd("led", "led -s", "Set LED", MarGroup.DEVICE, "Set the RGB LED colour (hex) or rainbow.",
            args = listOf(MarArg("", MarArgKind.HEX_COLOR, "Hex colour, e.g. FF0000", optional = false))),
        MarCmd("ls", "ls", "List SD files", MarGroup.DEVICE, "List a directory on the SD card.",
            args = listOf(MarArg("", MarArgKind.DIRECTORY, "Directory", default = "/"))),
        MarCmd("randapmac", "randapmac", "Random AP MAC", MarGroup.DEVICE, "Randomise the AP MAC."),
        MarCmd("randstamac", "randstamac", "Random STA MAC", MarGroup.DEVICE, "Randomise the station MAC."),
        MarCmd("cloneapmac", "cloneapmac -a", "Clone AP MAC", MarGroup.DEVICE, "Use a selected AP's MAC.",
            args = listOf(MarArg("", MarArgKind.INDEX, "AP index"))),
        MarCmd("clonestamac", "clonestamac -s", "Clone station MAC", MarGroup.DEVICE, "Use a selected station's MAC.",
            args = listOf(MarArg("", MarArgKind.INDEX, "Station index"))),
        MarCmd("update_sd", "update -s", "Update from SD", MarGroup.DEVICE, "Flash firmware from update.bin on SD."),
        MarCmd("reboot", "reboot", "Reboot board", MarGroup.DEVICE, "Restart the ESP32."),
    )

    /**
     * CLI sequence to launch an evil portal that actually broadcasts and serves a page on a board with no SD card.
     *
     * - ESSID: the firmware takes the broadcast Wi-Fi name from `/ap.config.txt`, else the SSID list, else the AP
     *   list — with none it prints "Could not configure Access Point" and no AP comes up. We seed the SSID list
     *   with [apName] (the always-available source).
     * - Page: [htmlInline] is pushed over serial with `sethtmlstr` (no SD needed). If instead an SD file [htmlFile]
     *   is given, the board loads it with `-w`. With neither, it uses whatever page was last set.
     */
    fun evilPortalStart(apName: String, htmlInline: String = "", htmlFile: String = ""): List<String> {
        val out = ArrayList<String>(3)
        val n = apName.trim()
        val inline = htmlInline.trim()
        val f = htmlFile.trim()
        if (n.isNotEmpty()) out += "ssid -a -n $n"
        if (inline.isNotEmpty()) out += "evilportal -c sethtmlstr $inline"
        out += if (f.isNotEmpty()) "evilportal -c start -w $f" else "evilportal -c start"
        return out
    }

    val byId = all.associateBy { it.id }
    fun group(g: MarGroup) = all.filter { it.group == g }
    val txCommands = all.filter { it.tx }
    /** First CLI words that transmit — used to gate the raw console when not armed. */
    val txVerbs = listOf("attack", "blespam", "karma", "evilportal", "spoofat")
    /** Scans whose serial output Hunt parses into sightings / attack alerts. */
    val engineScans = all.filter { it.feedsEngine }
}
