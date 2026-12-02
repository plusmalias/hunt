package com.hunt.desktop

import com.hunt.core.engine.Mode

/**
 * Desktop capture profiles, matching every Android Hunt scope plus multi-sensor overnight cycling
 * so one HackRF One can guard every RF band, 1090 MHz aircraft, and 2.4 GHz BLE overnight.
 */
enum class OvernightProfile(
    val id: String,
    val title: String,
    val subtitle: String,
    val engineMode: Mode,
    val includesSweeps: Boolean,
    val includesAdsb: Boolean,
    val includesBle: Boolean,
    val includesPeriodicDew: Boolean = false,
) {
    OVERNIGHT_FULL(
        id = "overnight_full",
        title = "Overnight Full Guard (RF + ADS-B + BLE + DEW)",
        subtitle = "Cycles All RF (drones, police/gov, cell), 1090 MHz aircraft, long-range BLE trackers/gear, and periodic DEW/radar all night.",
        engineMode = Mode.ALL,
        includesSweeps = true,
        includesAdsb = true,
        includesBle = true,
        includesPeriodicDew = true,
    ),
    ALL_AND_ADSB(
        id = "all_adsb",
        title = "All RF + 1090 MHz Aircraft",
        subtitle = "Matches Android All mode: continuous drones, police/gov & cell sweeps + periodic 1090 MHz ADS-B slices.",
        engineMode = Mode.ALL,
        includesSweeps = true,
        includesAdsb = true,
        includesBle = false,
    ),
    ALL_RF(
        id = "all_rf",
        title = "All RF (Uninterrupted)",
        subtitle = "Continuous wideband sweep across drone, police/gov and cellular bands with maximum sweep rate.",
        engineMode = Mode.ALL,
        includesSweeps = true,
        includesAdsb = false,
        includesBle = false,
    ),
    DRONES(
        id = "drone",
        title = "Drones & FPV",
        subtitle = "900 MHz, 2.4 GHz & 5.8 GHz drone downlinks, FPV video, RC control + 400 MHz gov band.",
        engineMode = Mode.DRONE,
        includesSweeps = true,
        includesAdsb = false,
        includesBle = false,
    ),
    POLICE_GOV(
        id = "gov",
        title = "Police, Gov & VHF Radio",
        subtitle = "High-rate watch on 400–440 MHz government land mobile & 148–174 MHz VHF bands.",
        engineMode = Mode.GOV,
        includesSweeps = true,
        includesAdsb = false,
        includesBle = false,
    ),
    WORKS_CB(
        id = "works",
        title = "Works, Gov & UHF CB",
        subtitle = "Government radio, VHF, and 470–490 MHz Australian UHF CB channels.",
        engineMode = Mode.WORKS,
        includesSweeps = true,
        includesAdsb = false,
        includesBle = false,
    ),
    DEW_RADAR(
        id = "dew",
        title = "Directed Energy & Radar",
        subtitle = "L-band (1.2–1.4 GHz), S-band (2.7–3.5 GHz) & C-band (5.25–5.65 GHz) pulsed HPM & radar watch.",
        engineMode = Mode.DEW,
        includesSweeps = true,
        includesAdsb = false,
        includesBle = false,
    ),
    ROOM_CAMERAS(
        id = "room",
        title = "Room Sweep (Hidden Cameras)",
        subtitle = "1.2 / 2.4 / 5.8 GHz analog video & cellular uplink bursts for hidden cameras or bugs.",
        engineMode = Mode.ROOM,
        includesSweeps = true,
        includesAdsb = false,
        includesBle = false,
    ),
    CELL_BANDS(
        id = "cell",
        title = "Cellular & Fake Base Stations",
        subtitle = "Australian 700/850/900/1800/2100/2600 MHz cellular bands watching for anomalies & overloads.",
        engineMode = Mode.CELL,
        includesSweeps = true,
        includesAdsb = false,
        includesBle = false,
    ),
    ADSB_CONTINUOUS(
        id = "adsb",
        title = "Continuous 1090 MHz ADS-B Radar",
        subtitle = "Dedicated live Mode S Extended Squitter aircraft tracking, police/military tags & circling detection.",
        engineMode = Mode.ALL,
        includesSweeps = false,
        includesAdsb = true,
        includesBle = false,
    ),
    BLE_CONTINUOUS(
        id = "ble",
        title = "Continuous HackRF Long-Range BLE",
        subtitle = "Hops BLE advertising channels 37/38/39 at 4 Msps to catch distant trackers, police gear, cameras & Remote ID.",
        engineMode = Mode.ALL,
        includesSweeps = false,
        includesAdsb = false,
        includesBle = true,
    );

    companion object {
        fun fromId(raw: String?): OvernightProfile =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: OVERNIGHT_FULL
    }
}

/** Configuration for a live desktop / overnight scan run. */
data class ScanConfig(
    val profile: OvernightProfile = OvernightProfile.OVERNIGHT_FULL,
    val lnaDb: Int = 32,
    val vgaDb: Int = 30,
    val amp: Boolean = false,
    val homeLat: Double? = null,
    val homeLon: Double? = null,
    val recordSweeps: Boolean = true,
    val keepAwake: Boolean = true,
    val demoMode: Boolean = false,
    val serial: String? = null,
)
