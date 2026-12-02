package com.hunt.core.ident

/**
 * One BLE advertisement, parsed from the raw scan-record bytes by [AdvParser].
 * The identification code in this package (AdvParser, BleFingerprinter, DeviceDb, NameHints, PayloadText,
 * WifiIes, WifiFingerprinter, VendorDb and the /devices tables) is shared neutral BLE advertisement model,
 * so both apps name devices the same way.
 */
data class BleAdvertisement(
    /** Company identifier → manufacturer-specific bytes (company ID already stripped). */
    val manufacturerData: Map<Int, ByteArray>,
    /** 16-bit service UUID → service data bytes. */
    val serviceData16: Map<Int, ByteArray>,
    /** Advertised 16-bit service UUIDs. */
    val serviceUuids16: Set<Int>,
    val address: String,
    val rssi: Int,
    val timestampMs: Long,
    /** GAP Appearance (AD type 0x19), if advertised. */
    val appearance: Int? = null,
    /** Advertised TX power level in dBm (AD type 0x0A), if advertised. */
    val txPowerDbm: Int? = null,
    /** AD flags (type 0x01): bit 2 clear = BR/EDR (classic) capable — phones, tablets, computers. */
    val flags: Int? = null,
    /** Local name carried in the payload itself (AD 0x08/0x09), if any. */
    val localName: String? = null,
    /** Every manufacturer-specific record in order (company, bytes) — a payload may hold several. */
    val manufacturerRecords: List<Pair<Int, ByteArray>> = emptyList(),
    /** Advertised 128-bit service UUIDs (canonical lowercase RFC 4122 strings). */
    val serviceUuids128: Set<String> = emptySet(),
    /** 128-bit service UUID (canonical lowercase) → service data bytes (AD 0x21). */
    val serviceData128: Map<String, ByteArray> = emptyMap(),
)
