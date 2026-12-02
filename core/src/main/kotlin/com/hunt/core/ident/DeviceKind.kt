package com.hunt.core.ident

/**
 * What kind of device a radio most likely is, for filtering and display. A kind is a
 * best-effort label inferred from advertised identifiers — never a claim about who owns the
 * device or what it is being used for. [label] is the user-facing filter/category name.
 */
enum class DeviceKind(val label: String) {
    TRACKER("Tracker"),
    DRONE("Drone"),
    LAW_ENFORCEMENT("Axon / law"),
    EMERGENCY("Ambulance / fire"),
    MILITARY("Military / defence"),
    SURVEILLANCE_HUB("Surveillance / station"),
    ATTACK_TOOL("Hacking tool"),
    CAMERA_IOT("Camera / IoT"),
    FLEET("GPS tracker / fleet"),
    VEHICLE("Vehicle"),
    MARINE("Marine / boating"),
    AGRICULTURE("Agriculture / rural"),
    ENVIRONMENT("Weather / flood / env"),
    INFRASTRUCTURE("Road / industrial"),
    PHONE("Phone / tablet"),
    COMPUTER("Computer"),
    AUDIO("Audio"),
    WEARABLE("Wearable"),
    TV_MEDIA("TV / media"),
    HEALTH("Health / medical"),
    INPUT("Keyboard / controller"),
    SMART_HOME("Smart home / IoT"),
    LOCK("Lock / access control"),
    ENERGY("Solar / energy"),
    TOOL("Tool / trade"),
    RETAIL_POS("Retail / POS"),
    BEACON("Beacon"),
    HOTSPOT("Phone hotspot"),
    NETWORK("Router / access point"),
    UNKNOWN("Unidentified"),
}

/**
 * A kind inference plus the human-readable evidence for it. [model] is a more specific
 * best-effort name ("AirPods Pro", "Windows laptop") when the payload carries one.
 */
data class Fingerprint(
    val kind: DeviceKind,
    val model: String? = null,
    val evidence: String,
    /** Vendor implied by the payload itself (e.g. Apple Continuity → Apple), when known. */
    val brand: String? = null,
    /** A device name carried inside the payload bytes (e.g. Samsung's name frame), when found. */
    val name: String? = null,
)
