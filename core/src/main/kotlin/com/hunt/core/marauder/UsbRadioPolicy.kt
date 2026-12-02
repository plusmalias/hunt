package com.hunt.core.marauder

/** User preference for which USB-OTG radio Hunt activates (strictly one active at a time). */
enum class UsbRadioChoice(val label: String) {
    AUTO("Auto"),
    HACKRF("HackRF"),
    ESP32("ESP32"),
}

/** The single currently active USB-OTG radio. */
enum class ActiveRadio { NONE, HACKRF, ESP32 }

/** What the ESP32 passively captures for Map / Wardrive when it is the active USB radio. */
enum class EspCaptureMode(val label: String, val cmdId: String?, val blurb: String) {
    WIFI("Wi-Fi", "scanall", "Continuous 2.4 GHz APs + stations (unthrottled)"),
    BEACONS("Beacons", "sniffbeacon", "All 2.4 GHz beacons including hidden SSIDs"),
    BLE("BLE", "sniffbt", "ESP32 Bluetooth scan alongside phone"),
    OFF("Manual", null, "Idle until you start a scan on the ESP tab"),
}

/**
 * Pure arbitration policy guaranteeing HackRF and ESP32 are both supported, strictly ONE at a time:
 * - Explicit [UsbRadioChoice.HACKRF] / [UsbRadioChoice.ESP32] locks to that radio only.
 * - [UsbRadioChoice.AUTO] activates whichever is plugged in, holds steady if a second device joins a hub,
 *   and fails over cleanly when the active one disconnects.
 */
object UsbRadioPolicy {
    fun resolve(
        choice: UsbRadioChoice,
        hackrfAttached: Boolean,
        espAttached: Boolean,
        current: ActiveRadio,
    ): ActiveRadio = when (choice) {
        UsbRadioChoice.HACKRF -> if (hackrfAttached) ActiveRadio.HACKRF else ActiveRadio.NONE
        UsbRadioChoice.ESP32 -> if (espAttached) ActiveRadio.ESP32 else ActiveRadio.NONE
        UsbRadioChoice.AUTO -> when {
            current == ActiveRadio.HACKRF && hackrfAttached -> ActiveRadio.HACKRF
            current == ActiveRadio.ESP32 && espAttached -> ActiveRadio.ESP32
            hackrfAttached -> ActiveRadio.HACKRF
            espAttached -> ActiveRadio.ESP32
            else -> ActiveRadio.NONE
        }
    }
}
