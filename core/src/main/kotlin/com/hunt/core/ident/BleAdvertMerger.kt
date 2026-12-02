package com.hunt.core.ident

import java.io.ByteArrayOutputStream

/**
 * Merges split BLE advertising packets (e.g. HackRF [ADV_IND] + [SCAN_RSP]) seen for the same
 * address within [windowMs] into one combined AD payload + [BleAdvertisement].
 *
 * Phone BLE controllers combine ADV_IND and SCAN_RSP before delivering a ScanResult, whereas
 * passive SDR reception (HackRF [BleRx]) delivers each over-the-air PDU separately. Without
 * merging, a SCAN_RSP carrying only a Local Name or 128-bit UUID loses the Company ID / 16-bit
 * Service UUID from ADV_IND (and vice versa), breaking fingerprinting and the Advert Inspector.
 */
class BleAdvertMerger(
    private val windowMs: Long = 30_000L,
    private val maxEntries: Int = 1024,
) {
    data class MergedAdvert(val adv: BleAdvertisement, val rawBytes: ByteArray)

    private class Entry(
        var lastSeenMs: Long,
        /** Keyed by AD structure key so distinct CIDs / services / names combine cleanly without duplicates. */
        val structs: LinkedHashMap<String, ByteArray> = LinkedHashMap(),
    )

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun merge(address: String, rawBytes: ByteArray, rssi: Int, nowMs: Long): MergedAdvert {
        val key = address.uppercase()
        var entry = entries[key]
        if (entry == null || nowMs - entry.lastSeenMs > windowMs) {
            entry = Entry(nowMs)
            entries[key] = entry
        } else {
            entry.lastSeenMs = nowMs
        }

        // Parse AD structures from this packet and merge by semantic key.
        var i = 0
        while (i < rawBytes.size) {
            val len = rawBytes[i].toInt() and 0xFF
            if (len == 0 || i + 1 >= rawBytes.size) break
            val end = (i + 1 + len).coerceAtMost(rawBytes.size)
            val type = rawBytes[i + 1].toInt() and 0xFF
            val struct = rawBytes.copyOfRange(i, end)
            val structKey = adKey(type, struct)
            // Keep complete local name (0x09) over short name (0x08).
            if (type == 0x08 && "09" in entry.structs) {
                // Don't overwrite a complete local name with a shorter name.
            } else {
                if (type == 0x09) entry.structs.remove("08")
                entry.structs[structKey] = struct
            }
            i += len + 1
        }

        if (entries.size > maxEntries) {
            val cutoff = nowMs - windowMs
            val it = entries.entries.iterator()
            while (it.hasNext() && entries.size > maxEntries) {
                val e = it.next()
                if (e.key != key && (e.value.lastSeenMs < cutoff || entries.size > maxEntries)) it.remove()
            }
        }

        val combined = if (entry.structs.isEmpty()) rawBytes else {
            val baos = ByteArrayOutputStream(64)
            for (s in entry.structs.values) baos.write(s)
            baos.toByteArray()
        }
        return MergedAdvert(AdvParser.fromRawAdvBytes(combined, address, rssi, nowMs), combined)
    }

    @Synchronized
    fun clear() = entries.clear()

    private fun adKey(type: Int, struct: ByteArray): String = when (type) {
        0xFF -> if (struct.size >= 4) {
            val cid = (struct[2].toInt() and 0xFF) or ((struct[3].toInt() and 0xFF) shl 8)
            "FF:%04X".format(cid)
        } else "FF"
        0x16 -> if (struct.size >= 4) {
            val u16 = (struct[2].toInt() and 0xFF) or ((struct[3].toInt() and 0xFF) shl 8)
            "16:%04X".format(u16)
        } else "16"
        0x21 -> if (struct.size >= 18) {
            "21:${AdvParser.uuid128Le(struct, 2)}"
        } else "21"
        0x02, 0x03, 0x14 -> "S16:%02X:%s".format(type, Hex.upper(struct))
        0x06, 0x07, 0x15 -> "S128:%02X:%s".format(type, Hex.upper(struct))
        else -> "%02X".format(type)
    }
}
