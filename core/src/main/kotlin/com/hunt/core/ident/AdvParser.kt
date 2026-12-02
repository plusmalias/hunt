package com.hunt.core.ident

/**
 * Parses a raw BLE advertising-data byte stream (a sequence of
 * length/type/value AD structures, per the Bluetooth Core Spec, Supplement Part A) into
 * the neutral [BleAdvertisement]. Android exposes both pre-parsed accessors and the raw
 * `scanRecord.bytes`; parsing the raw bytes here keeps the logic testable from fixtures
 * and independent of Android's parser quirks.
 *
 * Multi-byte identifiers in AD data are little-endian.
 */
object AdvParser {

    // AD types we care about (Core Spec Supplement, Part A, §1).
    private const val AD_INCOMPLETE_16 = 0x02
    private const val AD_COMPLETE_16 = 0x03
    private const val AD_INCOMPLETE_128 = 0x06
    private const val AD_COMPLETE_128 = 0x07
    private const val AD_SERVICE_SOLICITATION_16 = 0x14
    private const val AD_SERVICE_SOLICITATION_128 = 0x15
    private const val AD_SERVICE_DATA_16 = 0x16
    private const val AD_SERVICE_DATA_128 = 0x21
    private const val AD_MANUFACTURER = 0xFF
    private const val AD_TX_POWER = 0x0A
    private const val AD_APPEARANCE = 0x19
    private const val AD_FLAGS = 0x01
    private const val AD_SHORT_NAME = 0x08
    private const val AD_COMPLETE_NAME = 0x09

    fun fromRawAdvBytes(bytes: ByteArray, address: String, rssi: Int, timestampMs: Long): BleAdvertisement {
        val manufacturer = HashMap<Int, ByteArray>()
        val serviceData = HashMap<Int, ByteArray>()
        val serviceUuids = HashSet<Int>()
        val serviceUuids128 = HashSet<String>()
        val serviceData128 = HashMap<String, ByteArray>()
        var appearance: Int? = null
        var txPower: Int? = null
        var flags: Int? = null
        var localName: String? = null
        val records = ArrayList<Pair<Int, ByteArray>>(2)

        var i = 0
        while (i < bytes.size) {
            val len = bytes[i].toInt() and 0xFF
            if (len == 0) break
            if (i + 1 >= bytes.size) break // need at least a type byte
            val type = bytes[i + 1].toInt() and 0xFF
            val dataStart = i + 2
            val dataEnd = (i + 1 + len).coerceAtMost(bytes.size)
            if (dataStart > dataEnd) break
            val data = bytes.copyOfRange(dataStart, dataEnd)
            when (type) {
                AD_MANUFACTURER -> if (data.size >= 2) {
                    val company = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
                    val body = data.copyOfRange(2, data.size)
                    records += company to body
                    // A second record of the same company (often in the scan response) is appended,
                    // not allowed to overwrite the first: TLV payloads (Apple) keep both messages.
                    manufacturer[company] = manufacturer[company]?.plus(body) ?: body
                }
                AD_FLAGS -> if (data.isNotEmpty()) flags = data[0].toInt() and 0xFF
                AD_COMPLETE_NAME -> localName = data.decodeToString().trimEnd('\u0000').ifBlank { null } ?: localName
                AD_SHORT_NAME -> if (localName == null) localName = data.decodeToString().trimEnd('\u0000').ifBlank { null }
                AD_SERVICE_DATA_16 -> if (data.size >= 2) {
                    val uuid = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
                    serviceData[uuid] = data.copyOfRange(2, data.size)
                    serviceUuids.add(uuid)
                }
                AD_SERVICE_DATA_128 -> if (data.size >= 16) {
                    val uuid = uuid128Le(data, 0)
                    serviceData128[uuid] = data.copyOfRange(16, data.size)
                    serviceUuids128.add(uuid)
                }
                AD_APPEARANCE -> if (data.size >= 2) {
                    appearance = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
                }
                AD_TX_POWER -> if (data.isNotEmpty()) txPower = data[0].toInt() // signed dBm
                AD_COMPLETE_16, AD_INCOMPLETE_16, AD_SERVICE_SOLICITATION_16 -> {
                    var j = 0
                    while (j + 1 < data.size) {
                        serviceUuids.add((data[j].toInt() and 0xFF) or ((data[j + 1].toInt() and 0xFF) shl 8))
                        j += 2
                    }
                }
                AD_COMPLETE_128, AD_INCOMPLETE_128, AD_SERVICE_SOLICITATION_128 -> {
                    var j = 0
                    while (j + 15 < data.size) {
                        serviceUuids128.add(uuid128Le(data, j))
                        j += 16
                    }
                }
            }
            i += len + 1
        }
        return BleAdvertisement(
            manufacturer, serviceData, serviceUuids, address, rssi, timestampMs,
            appearance, txPower, flags, localName, records, serviceUuids128, serviceData128,
        )
    }

    /** Formats a 16-byte little-endian BLE UUID at [offset] as canonical lowercase RFC 4122 text. */
    fun uuid128Le(data: ByteArray, offset: Int): String {
        val hex = CharArray(36)
        var pos = 0
        for (idx in 15 downTo 0) {
            val b = data[offset + idx].toInt() and 0xFF
            hex[pos++] = HEX_LOWER[b ushr 4]
            hex[pos++] = HEX_LOWER[b and 0x0F]
            if (idx == 12 || idx == 10 || idx == 8 || idx == 6) hex[pos++] = '-'
        }
        return String(hex)
    }

    private const val HEX_LOWER = "0123456789abcdef"

    /** Parse a hex string ("1cff4c00…", whitespace allowed) into bytes. */
    fun hex(s: String): ByteArray {
        val clean = s.filter { !it.isWhitespace() }
        require(clean.length % 2 == 0) { "odd hex length" }
        return ByteArray(clean.length / 2) {
            ((Character.digit(clean[it * 2], 16) shl 4) or Character.digit(clean[it * 2 + 1], 16)).toByte()
        }
    }
}
