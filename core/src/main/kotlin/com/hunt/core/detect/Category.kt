package com.hunt.core.detect

/** The broad families on the Alerts tab. Every threat [Category] belongs to one. */
enum class Tile(val title: String, val short: String) {
    DRONES("Drones", "Drones"),
    TRACKERS("Trackers & followers", "Trackers"),
    CAMERAS("Cameras", "Cameras"),
    POLICE("Police & emergency", "Police"),
    RADIO("Two-way radio", "Radio"),
    CELL("Cell network", "Cell"),
    JAMMING("Jamming & interference", "Jamming"),
    HACKING("Hacking tools", "Hacking");

    companion object {
        /** Shown as tiles on the Alerts tab (jamming and hacking tools appear in its list when they happen). */
        val tiles = listOf(DRONES, TRACKERS, CAMERAS, POLICE, RADIO, CELL)
    }
}

/**
 * The app's one strict category list: each is a single specific type of thing. Map panels, dot colours, the saved-items
 * list and the Devices tab all read from here. [tile] is set for threats; everyday devices have none.
 */
enum class Category(val title: String, val short: String, val tile: Tile? = null) {
    DRONES("Drones", "Drones", Tile.DRONES),
    DRONE_LINKS("Drone control links", "Control", Tile.DRONES),
    TRACKERS("Trackers", "Trackers", Tile.TRACKERS),
    FOLLOWERS("Following you", "Followers", Tile.TRACKERS),
    FLEET("Fleet & GPS trackers", "Fleet", Tile.TRACKERS),
    CAMERAS("Cameras", "Cameras", Tile.CAMERAS),
    GLASSES("Camera glasses", "Glasses", Tile.CAMERAS),
    PLATE_READERS("Licence-plate cameras", "Plates", Tile.CAMERAS),
    POLICE("Police gear", "Police", Tile.POLICE),
    FIRE_RESCUE("Fire & rescue", "Fire", Tile.POLICE),
    AMBULANCE("Ambulance & EMS", "Ambo", Tile.POLICE),
    EMERGENCY("Emergency services", "Emergency", Tile.POLICE),
    MILITARY("Military & defence", "Military", Tile.POLICE),
    SURVEILLANCE_HUB("Surveillance & stations", "Surv hub", Tile.CAMERAS),
    AIRCRAFT_WATCH("Surveillance aircraft", "Air watch", Tile.POLICE),
    VHF("VHF radio", "VHF", Tile.RADIO),
    UHF_CB("UHF CB radio", "UHF CB", Tile.RADIO),
    FAKE_CELLS("Fake cell signs", "Fake cell", Tile.CELL),
    NEW_CELLS("New cell carriers", "New cell", Tile.CELL),
    UPLINKS("Phones transmitting", "Uplink", Tile.CELL),
    JAMMING("Jamming & interference", "Jamming", Tile.JAMMING),
    DIRECTED_ENERGY("Directed energy & radar", "DEW", Tile.JAMMING),
    HACKING("Hacking tools", "Hacking", Tile.HACKING),
    PHONES("Phones & tablets", "Phones"),
    COMPUTERS("Computers", "Computers"),
    AUDIO("Headphones & speakers", "Audio"),
    WEARABLES("Watches & fitness", "Watches"),
    MEDICAL("Health & medical", "Medical"),
    TV("TVs & streaming", "TV"),
    SMART_HOME("Smart home", "Home"),
    LOCKS("Locks & access", "Locks"),
    VEHICLES("Vehicles", "Vehicles"),
    MARINE("Marine & boating", "Marine"),
    AGRICULTURE("Agriculture & rural", "Ag & farm"),
    ENVIRONMENT("Weather & flood", "Weather"),
    INFRASTRUCTURE("Roads & industrial", "Infra"),
    ENERGY("Solar & energy", "Energy"),
    TOOLS("Tools & trade", "Tools"),
    RETAIL("Retail & POS", "POS"),
    INPUT("Keyboards & controllers", "Input"),
    BEACONS("Beacons", "Beacons"),
    NAMED("Other named devices", "Named"),
    ROUTERS("Routers & access points", "Routers"),
    HOTSPOTS("Phone hotspots", "Hotspots"),
    HIDDEN_NETS("Hidden networks", "Hidden"),
    TOWERS("Cell towers", "Towers"),
    AIRCRAFT("Aircraft (ADS-B)", "Aircraft"),
    UNNAMED("Unnamed", "Unnamed"),
    OTHER("Other", "Other");

    val threat: Boolean get() = tile != null

    companion object {
        val threats = entries.filter { it.threat }
        private val byTitle = entries.associateBy { it.title }

        /** Category of an engine finding / logged event kind. */
        fun of(kind: String): Category = when (kind) {
            "drone_link", "fpv_video", "drone_wifi", "user_label" -> DRONES
            "rc_2g4", "rc_900", "hopping" -> DRONE_LINKS
            "tracker_burst" -> TRACKERS
            "follower" -> FOLLOWERS
            "camera_analog", "camera_wifi", "camera_wifi_ap" -> CAMERAS
            "camera_glasses" -> GLASSES
            "alpr_camera" -> PLATE_READERS
            "surveillance_hub" -> SURVEILLANCE_HUB
            "police_ble", "gunshot_sensor", "surveillance_kit", "aircraft_police" -> POLICE
            "fire_ble" -> FIRE_RESCUE
            "ambulance_ble" -> AMBULANCE
            "military_ble", "aircraft_military" -> MILITARY
            "gov_radio", "safety_ble", "emergency_vehicle" -> EMERGENCY
            "aircraft_orbit" -> AIRCRAFT_WATCH
            "vhf_radio" -> VHF
            "uhf_cb" -> UHF_CB
            "cell_narrow", "cell_overload", "cell_sim", "cell_downgrade" -> FAKE_CELLS
            "cell_new" -> NEW_CELLS
            "cell_uplink" -> UPLINKS
            "rf_jammer", "rx_artefact" -> JAMMING
            "hpm_pulse", "radar_sweep", "rf_frontend_shock" -> DIRECTED_ENERGY
            "deauth_attack", "ssid_spam", "wifi_pineapple", "hacking_tool", "ble_spam" -> HACKING
            else -> OTHER
        }

        /** True when [group] is one of today's strict names (captures saved earlier may hold older, broader ones). */
        fun isGroup(group: String): Boolean = group in byTitle

        /** Category of a Bluetooth device group: a group's name is its category's title. */
        fun ofGroup(group: String): Category = byTitle[group] ?: UNNAMED
    }
}
