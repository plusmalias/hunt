package com.hunt.core.ident

import com.hunt.core.detect.Bands
import com.hunt.core.detect.FingerprintDb
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** IEEE OUI + Bluetooth SIG company-ID names (bundled lists, loaded once in the background). */
object Vendors {
    @Volatile private var oui: Map<String, String> = emptyMap()
    @Volatile private var cid: Map<Int, String> = emptyMap()

    /** Loads the bundled lists (Android: app assets; desktop: classpath /vendors/...). Safe to call more than once. */
    fun loadFrom(companyIds: () -> InputStream, ouiList: () -> InputStream) {
        if (oui.isNotEmpty()) return
        runCatching {
            val nextCid = HashMap<Int, String>(4200)
            companyIds().bufferedReader().useLines { lines ->
                for (l in lines) {
                    if (l.length <= 4) continue
                    val id = l.substring(0, 4).toIntOrNull(16) ?: continue
                    nextCid[id] = l.substring(4).trim()
                }
            }
            val nextOui = HashMap<String, String>(42000)
            ouiList().bufferedReader().useLines { lines ->
                for (l in lines) {
                    if (l.length <= 6) continue
                    nextOui[l.substring(0, 6).uppercase()] = l.substring(6).trim()
                }
            }
            cid = nextCid
            oui = nextOui
        }
        runCatching { FingerprintDb.bundled.size }   // warm the fingerprint database off the main thread
        runCatching { BrandDb.size }                 // warm Orca's brand catalog off the main thread
        runCatching { DeviceDb.uuid128Count }        // warm Fast Pair / UUID16 / UUID128 / Samsung tables
        runCatching { DeviceDb.sigCompanyCount; DeviceDb.sigService16Count; DeviceDb.iBeaconCount }
        runCatching { RuleDb.rules.size }            // warm RFWatch rule packs off the main thread
    }

    /** Desktop / JVM: the lists as classpath resources /vendors/company_ids.txt and /vendors/oui.txt. */
    fun loadClasspath() = loadFrom(
        { Vendors::class.java.getResourceAsStream("/vendors/company_ids.txt") ?: error("no company_ids.txt") },
        { Vendors::class.java.getResourceAsStream("/vendors/oui.txt") ?: error("no oui.txt") })

    val loaded: Boolean get() = oui.isNotEmpty()

    /** True when a Wi-Fi BSSID is globally administered (IEEE 802.3 U/L bit 1 clear — Wi-Fi does NOT use BLE RPAs). */
    fun isPublicWifi(mac: String): Boolean {
        val b0 = mac.take(2).toIntOrNull(16) ?: return false
        return (b0 and 0x02) == 0
    }

    /** True when a BLE address could be a real (public / static) maker address, not a rotating private one. */
    fun maybePublic(mac: String): Boolean {
        val b0 = mac.take(2).toIntOrNull(16) ?: return false
        return (b0 and 0x02) == 0 && (b0 and 0xC0) != 0x40      // not locally administered, not resolvable-private
    }

    fun ouiName(mac: String?): String? = mac?.replace(":", "")?.uppercase()?.take(6)?.let { oui[it] }
    fun company(id: Int): String? = cid[id]
}

/**
 * Device identification, backed by Hunt's fingerprint database (core FingerprintDb: ~1000 entries validated against
 * the Bluetooth SIG and IEEE registers) plus per-brand tracker state rules from AirGuard (seemoo-lab, GPL-3.0).
 * Only ALERT-grade matches can raise alerts; NOTICE matches are shown and logged; SUPPORT/INFO only describe.
 */
object Makers {
    private val db get() = FingerprintDb.bundled

    /** Engine kind for an ALERT-grade category (phone-radio sightings). */
    private fun kindFor(cat: String, source: String) = when (cat) {
        "police" -> "police"
        "fire_rescue" -> "fire_rescue"
        "ambulance" -> "ambulance"
        "military" -> "military"
        "surveillance_hub" -> "surveillance_hub"
        "public_safety", "two_way_radio" -> "public_safety"
        "emergency_vehicle" -> "emergency_vehicle"
        "camera_glasses" -> "camera_glasses"
        "camera", "hidden_camera" -> "camera"
        "drone" -> if (source == "wifi") "drone_wifi" else "drone_ble"
        "alpr_camera" -> "alpr"
        "gunshot_sensor" -> "gunshot"
        else -> "notice"
    }

    data class WifiId(val kind: String, val label: String, val grade: FingerprintDb.Grade, val evidence: String)

    fun wifi(ssid: String, bssid: String?): WifiId? {
        val pub = bssid != null && Vendors.isPublicWifi(bssid)
        val m = db.best(db.matchWifi(if (pub) bssid else null, ssid)) ?: return null
        if (m.fp.grade == FingerprintDb.Grade.SUPPORT || m.fp.grade == FingerprintDb.Grade.INFO) return null
        val kind = if (m.fp.grade == FingerprintDb.Grade.ALERT) kindFor(m.fp.category, "wifi") else "notice"
        return WifiId(kind, m.fp.label, m.fp.grade, m.evidence)
    }

    data class BleId(val kind: String, val label: String, val detail: String = "", val grade: FingerprintDb.Grade? = null)

    /*
     * Everything below reads a parsed advert (AdvParser over the raw bytes), not Android's ScanRecord, so the same
     * checks run on phone-heard adverts and on adverts the HackRF decodes itself.
     */

    /** 16-bit service UUIDs advertised (service list + service-data keys). */
    fun services16(rec: BleAdvertisement): List<Int> = LinkedHashSet<Int>().apply { addAll(rec.serviceUuids16); addAll(rec.serviceData16.keys) }.toList()

    private fun sd(rec: BleAdvertisement, u16: Int): ByteArray? = rec.serviceData16[u16]

    private fun hasSvc(rec: BleAdvertisement, u16: Int): Boolean =
        u16 in rec.serviceUuids16 || u16 in rec.serviceData16

    private val AXON_BWC_TAG = "BWCDEVICE".toByteArray(Charsets.US_ASCII)
    private val AXON_METRO_TAG = "METROPOLISDEVICE".toByteArray(Charsets.US_ASCII)

    private fun containsBytes(hay: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || hay.size < needle.size) return false
        outer@ for (i in 0..(hay.size - needle.size)) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    /**
     * Modern Axon Body 3/4 and Axon Signal / Fleet hubs rotate BLE MACs, hiding the 00:25:DF OUI,
     * while embedding MAC-independent ASCII tags ("BWCDEVICE", "METROPOLISDEVICE") in BLE payloads.
     */
    private fun axonPayloadTag(rec: BleAdvertisement): BleId? {
        for (p in rec.serviceData16.values) {
            if (containsBytes(p, AXON_BWC_TAG))
                return BleId("police", "Axon Body Camera (BWC)", "Matched Axon BLE payload tag BWCDEVICE", FingerprintDb.Grade.ALERT)
            if (containsBytes(p, AXON_METRO_TAG))
                return BleId("police", "Axon Fleet / Signal Hub", "Matched Axon BLE payload tag METROPOLISDEVICE", FingerprintDb.Grade.ALERT)
        }
        for (p in rec.serviceData128.values) {
            if (containsBytes(p, AXON_BWC_TAG))
                return BleId("police", "Axon Body Camera (BWC)", "Matched Axon BLE payload tag BWCDEVICE", FingerprintDb.Grade.ALERT)
            if (containsBytes(p, AXON_METRO_TAG))
                return BleId("police", "Axon Fleet / Signal Hub", "Matched Axon BLE payload tag METROPOLISDEVICE", FingerprintDb.Grade.ALERT)
        }
        for (p in rec.manufacturerData.values) {
            if (containsBytes(p, AXON_BWC_TAG))
                return BleId("police", "Axon Body Camera (BWC)", "Matched Axon BLE payload tag BWCDEVICE", FingerprintDb.Grade.ALERT)
            if (containsBytes(p, AXON_METRO_TAG))
                return BleId("police", "Axon Fleet / Signal Hub", "Matched Axon BLE payload tag METROPOLISDEVICE", FingerprintDb.Grade.ALERT)
        }
        return null
    }

    /** Walks Apple Continuity TLV sub-messages (`[type][len][payload]`), tolerating compact test frames. */
    private fun walkAppleContinuity(d: ByteArray, fn: (type: Int, declaredLen: Int, off: Int, avail: Int) -> Unit) {
        var i = 0
        while (i < d.size) {
            val type = d[i].toInt() and 0xFF
            if (i + 1 >= d.size) {
                fn(type, 0, i + 1, 0)
                break
            }
            val len = d[i + 1].toInt() and 0xFF
            val off = i + 2
            val avail = d.size - off
            fn(type, len, off, avail)
            if (len == 0 || off + len > d.size) break
            i = off + len
        }
    }

    /**
     * Item trackers with per-brand "away from owner" state (AirGuard + RFWatch TrackerParser). Near-owner Apple gear
     * returns kind "apple" (never a tracker/follower alert: its owner is with you).
     */
    private fun tracker(rec: BleAdvertisement, mac: String): BleId? {
        var findMy: BleId? = null
        rec.manufacturerData[0x004C]?.let { d ->
            walkAppleContinuity(d) { type, len, off, avail ->
                if (findMy == null && type == 0x12 && avail >= 1) {
                    val separated = len == 0x19
                    val status = d[off].toInt() and 0xFF
                    val devType = (status shr 4) and 0x03
                    val bat = BleFingerprinter.appleFindMyBattery(status)
                    val what = when (devType) { 1 -> "AirTag"; 2 -> "Find My tracker"; 3 -> "AirPods"; else -> "Apple device" }
                    val kind = if (!separated) "apple" else if (devType == 1 || devType == 2) "tracker" else "apple"
                    val baseDetail = if (separated) "Separated from its owner — this is how an unknown tracker looks." else "Near its owner"
                    findMy = BleId(kind, if (separated) "$what (away from its owner)" else what, "$baseDetail · Battery $bat")
                }
            }
        }
        findMy?.let { return it }
        if (hasSvc(rec, 0xFCB2)) return BleId("tracker", "Tracker in unwanted-tracking mode", "Advertising the DULT ‘separated’ service (0xFCB2).")
        if (hasSvc(rec, 0xFD44)) return BleId("tracker", "Apple Find My accessory", "Advertising Find My network service (0xFD44).")
        sd(rec, 0xFD5A)?.let { b ->
            if (b.isNotEmpty() && (b[0].toInt() and 0xF8) == 0x10) {
                val st = b[0].toInt() and 0x07
                return if (st == 3 || st == 2) BleId("tracker", "Samsung SmartTag (away from its owner)", "SmartTag offline state $st")
                else BleId("notice", "Samsung SmartTag", "Near its owner")
            }
        }
        if (hasSvc(rec, 0xFD59)) return BleId("notice", "Samsung SmartTag (unregistered)", "Advertising unregistered SmartTag service (0xFD59).")
        sd(rec, 0xFEAA)?.let { b ->
            if (b.isNotEmpty() && (b[0].toInt() and 0xFE) == 0x40)
                return if ((b[0].toInt() and 0x01) == 1) BleId("tracker", "Google Find My tag (away from owner > 4 h)", "Find My Device network frame 0x41")
                else BleId("notice", "Google Find My tag", "Seen by its owner in the last 4 h")
        }
        sd(rec, 0xFE33)?.let { b ->
            val fw = mac.take(2).uppercase()
            if (b.size >= 2 && fw <= "D8" && (b[1].toInt() and 0x01) == 1) return BleId("tracker", "Chipolo (away from its owner)", "Chipolo offline bit")
            return BleId("notice", "Chipolo tracker", "Chipolo can’t always say whether its owner is near")
        }
        if (hasSvc(rec, 0xFE33) || hasSvc(rec, 0xFE65))
            return BleId("notice", "Chipolo tracker", "Chipolo service UUID (0xFE33/0xFE65)")
        if (hasSvc(rec, 0xFEED) || hasSvc(rec, 0xFEEC) || hasSvc(rec, 0xFD84))
            return BleId("notice", "Tile tracker", "Tile doesn’t advertise whether its owner is near")
        if (hasSvc(rec, 0xFA25)) return BleId("notice", "Pebblebee tracker")
        return null
    }

    /** Full identification for one advertisement. */
    fun ble(rec: BleAdvertisement, mac: String, name: String?, pub: Boolean): BleId? {
        tracker(rec, mac)?.let { return it }
        axonPayloadTag(rec)?.let { return it }
        val m = db.best(db.matchBle(mac, pub, companyIds(rec), services16(rec), name, rec.serviceUuids128)) ?: return null
        return when (m.fp.grade) {
            FingerprintDb.Grade.ALERT -> {
                val kind = kindFor(m.fp.category, "ble")
                // Accurate-evidence rule: a broadcast name or a public-MAC OUI collides with civilian gear
                // (a device named "FLEX2" is a Fitbit, not an Axon camera; recycled vendor MACs are everywhere).
                // Such weak evidence must not raise a police / EMS / military / surveillance alarm — it is shown
                // as a NOTICE instead. Only hardware evidence (company ID, service UUID, payload tag) keeps the ALERT.
                if (kind in SENSITIVE_ALERT_KINDS && isWeakBleEvidence(m.evidence))
                    BleId("notice", m.fp.label, "Weak match (${m.evidence}) — shown, not alerted", FingerprintDb.Grade.NOTICE)
                else
                    BleId(kind, m.fp.label, "Matched ${m.evidence}", m.fp.grade)
            }
            FingerprintDb.Grade.NOTICE -> BleId("notice", m.fp.label, "Matched ${m.evidence}", m.fp.grade)
            else -> BleId("other", m.fp.label, "", m.fp.grade)
        }
    }

    /**
     * Classify a Bluetooth Classic (BR/EDR) device — the inquiry scan only yields a name + public MAC, no
     * adverts — through the same name/OUI rules and the same accurate-evidence demotion as [ble], so a
     * sensitive match on a name/OUI alone is shown as a NOTICE rather than flashed.
     */
    fun classic(mac: String, name: String?): BleId? {
        val m = db.best(db.matchBle(mac, true, emptyList(), emptyList(), name)) ?: return null
        return when (m.fp.grade) {
            FingerprintDb.Grade.ALERT -> {
                val kind = kindFor(m.fp.category, "ble")
                if (kind in SENSITIVE_ALERT_KINDS && isWeakBleEvidence(m.evidence))
                    BleId("notice", m.fp.label, "Weak match (${m.evidence}) — shown, not alerted", FingerprintDb.Grade.NOTICE)
                else
                    BleId(kind, m.fp.label, "Matched ${m.evidence}", m.fp.grade)
            }
            FingerprintDb.Grade.NOTICE -> BleId("notice", m.fp.label, "Matched ${m.evidence}", m.fp.grade)
            else -> BleId("other", m.fp.label, "", m.fp.grade)
        }
    }

    /** Evidence that collides with civilian devices: a broadcast name or a (public-MAC) vendor OUI. */
    private fun isWeakBleEvidence(ev: String): Boolean =
        ev.startsWith("name ") || ev.startsWith("MAC prefix") || ev.startsWith("network name")

    /** Alerting kinds where a civilian name/OUI collision would cry wolf about authorities or surveillance. */
    private val SENSITIVE_ALERT_KINDS = setOf(
        "police", "fire_rescue", "ambulance", "military", "surveillance_hub",
        "public_safety", "emergency_vehicle", "alpr", "gunshot",
    )

    /**
     * Phone / tablet / computer hint from adverts that only those devices send (Room Sweep uses it to explain uplink
     * bursts). Apple Continuity: 0x10 Nearby Info, 0x0C Handoff, 0x05 AirDrop, 0x0D/0x0E hotspot, 0x0F Nearby Action.
     * Microsoft CDP beacon (0x0006, scenario 1): device type in the low 5 bits. Android phones mostly don't advertise,
     * so a missing hint is NOT evidence of anything.
     */
    fun phoneHint(rec: BleAdvertisement): String? {
        var appleHint: String? = null
        rec.manufacturerData[0x004C]?.let { d ->
            walkAppleContinuity(d) { type, _, _, _ ->
                when (type) {
                    0x0D, 0x0E -> appleHint = "iPhone (hotspot)"
                    0x10, 0x0C, 0x05, 0x0F -> if (appleHint == null) appleHint = "iPhone/iPad/Mac"
                }
            }
        }
        if (appleHint != null) return appleHint
        rec.manufacturerData[0x0006]?.let { d ->
            if (d.size >= 2 && d[0].toInt() == 0x01) when (d[1].toInt() and 0x1F) {
                6, 7 -> return "iPhone/iPad (Windows link)"
                8, 11 -> return "Android/Windows phone"
                9, 15, 16 -> return "Windows PC"
            }
        }
        return null
    }

    /** Identity label for everyday devices (SIG member/SDO/128-bit service or company owner). */
    fun identity(rec: BleAdvertisement): String? =
        db.matchBle(null, false, companyIds(rec), services16(rec), null, rec.serviceUuids128).firstOrNull()?.fp?.label

    fun companyIds(rec: BleAdvertisement): List<Int> = rec.manufacturerRecords.map { it.first }.ifEmpty { rec.manufacturerData.keys.toList() }.distinct()
}

/** Broadcast Drone Remote ID (ASTM F3411, French Drone ID, DJI DroneID) over BLE (0xFFFA) or Wi-Fi beacon vendor IE. */
object RemoteId {
    data class Rid(
        val title: String,
        val detail: String,
        val serial: String?,
        val lat: Double? = null,
        val lon: Double? = null,
        val pilotLat: Double? = null,
        val pilotLon: Double? = null,
        val info: RemoteIdInfo? = null,
    ) {
        /** Merge rotating Remote ID adverts (Basic ID + Location + Self-ID + System + Operator ID) into one live record. */
        fun merge(newer: Rid): Rid {
            val mergedInfo = when {
                info != null && newer.info != null -> info.merge(newer.info)
                else -> newer.info ?: info
            }
            if (mergedInfo != null) return fromInfo(mergedInfo)
            return Rid(
                title = if (newer.serial != null) newer.title else title,
                detail = newer.detail.ifEmpty { detail },
                serial = newer.serial ?: serial,
                lat = newer.lat ?: lat,
                lon = newer.lon ?: lon,
                pilotLat = newer.pilotLat ?: pilotLat,
                pilotLon = newer.pilotLon ?: pilotLon,
                info = null,
            )
        }
    }

    fun fromInfo(info: RemoteIdInfo): Rid {
        val mfr = info.djiProductType ?: info.serial?.let { s ->
            Bands.cta2063Manufacturers.entries.firstOrNull { s.uppercase().startsWith(it.key) }?.value
        }
        val prefix = when {
            info.isEmergency -> "⚠ EMERGENCY ${info.protocol}"
            info.protocol != "ASTM F3411" -> info.protocol
            else -> "Remote ID"
        }
        val title = prefix + (mfr?.let { " — $it" } ?: "") + (info.serial?.let { " ($it)" } ?: "")
        val detail = info.summary()
        return Rid(
            title = title,
            detail = detail,
            serial = info.serial,
            lat = info.lat,
            lon = info.lon,
            pilotLat = info.operatorLat ?: info.homeLat,
            pilotLon = info.operatorLon ?: info.homeLon,
            info = info,
        )
    }

    fun parse(sd: ByteArray): Rid? = RemoteIdParser.parseBleServiceData(sd)?.let(::fromInfo)

    /** Wi-Fi beacon vendor-specific IE (id 221): ASTM F3411 (FA:0B:BC), French Drone ID (6A:5C:35), or DJI DroneID (26:37:12). */
    fun fromWifiIe(ieBytes: ByteArray): Rid? = RemoteIdParser.parseWifiVendorElement(ieBytes)?.let(::fromInfo)
}
