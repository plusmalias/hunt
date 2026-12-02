package com.hunt.core.marauder

/**
 * Curated SSID name pools for the Pineapple-style "beacon swarm" campaign: the board broadcasts a batch of network
 * names that phones and laptops commonly remember and auto-join. Loaded into Marauder's SSID list, then beaconed with
 * `attack -t beacon -l`. A device that trusts any of these names shows it in range (and, for truly open auto-join
 * SSIDs, may associate — the lever a Karma / evil-twin attack pulls).
 *
 * These are public, generic hotspot and default-router names, not any individual's network. For authorised lab use.
 */
object SsidPool {
    data class Pool(val id: String, val title: String, val note: String, val names: List<String>)

    val all: List<Pool> = listOf(
        Pool("open", "Common open hotspots",
            "Generic open-network names devices auto-join without a password — the classic Karma bait.",
            listOf("Free WiFi", "Free Public WiFi", "Public WiFi", "Guest", "Guest WiFi", "WiFi", "Internet",
                "Hotspot", "Airport Free WiFi", "Hotel Guest WiFi", "Coffee Shop WiFi", "City Free WiFi")),
        Pool("carrier", "Carrier & roaming auto-join",
            "Provider and roaming hotspot SSIDs that handsets are configured to join automatically (incl. eduroam for campuses).",
            listOf("xfinitywifi", "attwifi", "Telstra Air", "Optus WiFi", "BTWiFi", "BTWiFi-with-FON",
                "eduroam", "Boingo Hotspot", "Spectrum WiFi", "TWCWiFi", "Google Starbucks", "_Free Airport WiFi")),
        Pool("router", "Default router names",
            "Factory-default AP names — many homes never change them, so devices remember them widely.",
            listOf("NETGEAR", "linksys", "dlink", "TP-LINK_2.4G", "Tenda_WiFi", "ASUS", "Belkin.54g",
                "HomeHub", "Telstra Gateway", "VodafoneConnect", "SKY", "Hitron")),
        Pool("venue", "Venue & public services",
            "Names people expect at venues and public spaces, raising the chance one is already trusted.",
            listOf("Library WiFi", "Hospital Guest", "Campus WiFi", "Conference WiFi", "Mall WiFi",
                "Transit WiFi", "Stadium WiFi", "Gym WiFi", "Hotel WiFi", "Event WiFi", "Lounge WiFi", "Visitor")),
    )

    val byId = all.associateBy { it.id }
    /** Everything, de-duplicated — for a maximal swarm. */
    val everything: List<String> = all.flatMap { it.names }.distinct()
}
