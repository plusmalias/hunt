package com.hunt.core.ident


/**
 * Infers a [DeviceKind] for a BLE advertiser from its payload, strongest evidence first:
 *
 *  1. Vendor payloads — Apple Continuity (company 0x004C), Microsoft CDP / Swift Pair
 *     (0x0006), Google Fast Pair (service data 0xFE2C), iBeacon / AltBeacon / Eddystone.
 *  2. The GAP Appearance value (AD 0x19; Bluetooth SIG Assigned Numbers §2.6).
 *  3. Standard GATT service UUIDs (heart rate, HID, LE Audio, …).
 *  4. The advertised device name (user-settable — weakest, may be spoofed).
 *  5. The manufacturer's registered company name (e.g. Garmin → wearable).
 *
 * Sources: Apple Continuity type/length layout per Martin et al., "Handoff All Your Privacy"
 * (PETS 2019) and the furiousMAC/continuity dissectors; Apple does not document Continuity,
 * so Apple models are best-effort. Microsoft CDP beacon layout per the [MS-CDP] open
 * specification (scenario 0x01, low 5 bits of byte 1 = device type). Fast Pair per Google's
 * Fast Pair spec (service data under 0xFE2C, 3-byte model ID while discoverable).
 */
object BleFingerprinter {

    private const val APPLE = 0x004C
    private const val MICROSOFT = 0x0006
    private const val SAMSUNG = 0x0075

    fun fingerprint(adv: BleAdvertisement, name: String?): Fingerprint {
        var fp = classify(adv, name ?: adv.localName)
        if (fp.brand == null) fp = fp.copy(brand = brandOf(adv))
        // Readable text hidden in the binary payload ("acme.BeaconID", a firmware tag) is evidence.
        val text = (adv.manufacturerData.values + adv.serviceData16.values).flatMap { PayloadText.find(it) }
            .filter { t -> fp.name?.contains(t) != true }.distinct().take(3)
        if (text.isNotEmpty()) fp = fp.copy(evidence = fp.evidence + " · text in payload: " + text.joinToString { "\"$it\"" })
        adv.serviceData16[0x180F]?.let(::decodeGattBattery)?.let { pct ->
            if ("$pct%" !in fp.evidence) fp = fp.copy(evidence = fp.evidence + " · battery $pct%")
        }
        if (fp.name == null && name == null) adv.localName?.let { fp = fp.copy(name = it) }
        if (fp.model == null && fp.kind == DeviceKind.UNKNOWN && fp.brand == null && adv.manufacturerData.isEmpty() &&
            adv.serviceData16.isEmpty() && adv.serviceUuids16.isEmpty() && adv.serviceUuids128.isEmpty() &&
            adv.appearance == null && name == null && adv.localName == null
        ) fp = fp.copy(model = "BLE device (no payload)", evidence = "advert carries only flags/TX power — nothing identifying")
        return fp
    }

    /** Flags with BR/EDR support (bit 2 clear) and LE discoverable: a dual-mode phone/tablet/computer radio. */
    private fun dualMode(adv: BleAdvertisement): Boolean = adv.flags?.let { (it and 0x04) == 0 && (it and 0x03) != 0 } ?: false

    private fun classify(adv: BleAdvertisement, name: String?): Fingerprint {
        adv.serviceData16[RemoteIdParser.BLE_SERVICE_UUID]?.let { data ->
            val info = RemoteIdParser.parseBleServiceData(data)
            return Fingerprint(
                DeviceKind.DRONE, "Drone (Remote ID)" + (info?.serial?.let { " · $it" } ?: ""),
                "ASTM F3411 Remote ID broadcast (service 0xFFFA)",
            )
        }
        adv.manufacturerData[APPLE]?.let { apple(it, adv) }?.let { return it.copy(brand = it.brand ?: "Apple") }
        val msHit = adv.manufacturerData[MICROSOFT]?.let { microsoft(it) }
        if (msHit != null && msHit.kind != DeviceKind.UNKNOWN) return msHit
        val samsungHit = samsung(adv)
        if (samsungHit != null && samsungHit.kind != DeviceKind.UNKNOWN && samsungHit.model != "Samsung Galaxy device") return samsungHit
        dji(adv, name)?.let { return it }
        vendorTelemetry(adv)?.let { return it }
        beacon(adv)?.let { return it }
        val fpHit = fastPair(adv)
        if (fpHit != null && fpHit.brand != null) return fpHit
        services128(adv.serviceUuids128 + adv.serviceData128.keys)?.let { return it }
        val appHit = adv.appearance?.let { appearance(it) }
        services(adv.serviceUuids16 + adv.serviceData16.keys)?.let { return it }
        val cm = companyModel(adv)
        // Threat-class company IDs (police, emergency, fleet, attack tools) always win over spoofable device names.
        if (cm != null && cm.kind in THREAT_COMPANY_KINDS) return cm
        // Specific name match (Orca BrandDb regex/prefix/token) beats generic appearance/company fallbacks.
        name?.let { brandDbName(it) }?.let { return it }
        // Generic GAP Appearance (except generic "Tag" 0x0200 which cheap speakers/peripherals misuse).
        if (appHit != null && appHit.kind != DeviceKind.TRACKER) return appHit
        name?.let { NameHints.ble(it) }?.let { return it }
        if (cm != null && cm.kind != DeviceKind.UNKNOWN) return cm
        if (samsungHit != null && samsungHit.kind != DeviceKind.UNKNOWN) return samsungHit
        if (fpHit != null) return fpHit
        if (appHit != null) return appHit
        if (cm != null) return cm
        brandDb(adv, null)?.let { return it }
        adv.manufacturerData.keys.firstNotNullOfOrNull { id ->
            VendorDb.company(id)?.let { NameHints.company(it) }
        }?.let { return it }
        memberServiceCompany(adv.serviceUuids16)?.let { company ->
            NameHints.company(company)?.let { return it.copy(brand = VendorDb.shortName(company)) }
        }
        if (samsungHit != null) return samsungHit
        if (msHit != null) return msHit
        google(adv)?.let { return it }
        return Fingerprint(DeviceKind.UNKNOWN, evidence = "no identifying payload")
    }

    /** Brand from the registered company ID, else the owner of an advertised member/128-bit service UUID. */
    private fun brandOf(adv: BleAdvertisement): String? =
        adv.manufacturerData.keys.firstNotNullOfOrNull { DeviceDb.sigCompany(it)?.brand ?: VendorDb.company(it) }
            ?: (adv.serviceUuids16 + adv.serviceData16.keys).firstNotNullOfOrNull { DeviceDb.sigService16(it)?.brand }
            ?: memberServiceCompany(adv.serviceUuids16 + adv.serviceData16.keys)?.let(VendorDb::shortName)
            ?: (adv.serviceUuids128 + adv.serviceData128.keys).firstNotNullOfOrNull { DeviceDb.uuid128(it)?.brand }

    private fun memberServiceCompany(uuids: Set<Int>): String? =
        uuids.firstNotNullOfOrNull { u -> DeviceDb.uuid16(u)?.takeIf { !it.isSigService }?.name }

    // ---- Samsung EasySetup (Galaxy Buds / Watch pairing adverts; community-documented) ----

    private val BUDS_PREFIX = byteArrayOf(0x42, 0x09, 0x81.toByte(), 0x02, 0x14, 0x15, 0x03, 0x21, 0x01, 0x09)
    private val WATCH_PREFIX = byteArrayOf(0x00, 0x01, 0x00, 0x02, 0x00, 0x01, 0x01, 0xFF.toByte(), 0x00, 0x00, 0x43)

    private fun samsung(adv: BleAdvertisement): Fingerprint? {
        val records = adv.manufacturerRecords.filter { it.first == SAMSUNG }.map { it.second }
            .ifEmpty { listOfNotNull(adv.manufacturerData[SAMSUNG]) }
        if (records.isEmpty()) return null
        samsungFrame(records.first())?.let { return it }
        // 0x01 0x12 frames carry the owner's device name, continued in a second 0x01 0x12 record
        // ("Jo's Ga" + "laxy A52s"). Community-observed layout: 17 header bytes, then name bytes.
        val first = records.first()
        if (first.size > 17 && (first[0].toInt() and 0xFF) == 0x01 && (first[1].toInt() and 0xFF) == 0x12) {
            val tail = records.drop(1).filter { it.size > 2 && (it[0].toInt() and 0xFF) == 0x01 && (it[1].toInt() and 0xFF) == 0x12 }
                .joinToString("") { printable(it.copyOfRange(2, it.size)) ?: "" }
            val head = printable(first.copyOfRange(17, first.size))
            val deviceName = ((head ?: "") + tail).trim().takeIf { it.length >= 3 }
            if (deviceName != null) {
                val hint = NameHints.ble(deviceName)
                return Fingerprint(
                    hint?.kind?.takeIf { it != DeviceKind.UNKNOWN } ?: DeviceKind.PHONE, "Samsung Galaxy device",
                    "Samsung 0x0075 name frame (01 12) carries the device name \"$deviceName\"", "Samsung", name = deviceName,
                )
            }
        }
        val type = if (first.size >= 2) "%02X %02X".format(first[0].toInt() and 0xFF, first[1].toInt() and 0xFF) else "?"
        if (first.size >= 4 && (first[0].toInt() and 0xFF) == 0x42 && (first[1].toInt() and 0xFF) == 0x04 &&
            (first[2].toInt() and 0xFF) == 0x01 && (first[3].toInt() and 0xFF) == 0x20
        ) {
            return Fingerprint(
                DeviceKind.TV_MEDIA, "Samsung Smart TV / Soundbar",
                "Samsung 0x0075 AV / TV frame (42 04 01 20)", "Samsung",
            )
        }
        if (first.size >= 2 && (first[0].toInt() and 0xFF) == 0x42 && (first[1].toInt() and 0xFF) == 0x01) {
            return Fingerprint(
                DeviceKind.SMART_HOME, "Samsung SmartThings device",
                "Samsung 0x0075 SmartThings frame (42 01)", "Samsung",
            )
        }
        return Fingerprint(
            if (dualMode(adv)) DeviceKind.PHONE else DeviceKind.UNKNOWN, "Samsung Galaxy device",
            "Samsung 0x0075 frame type $type (Galaxy / SmartThings; exact product not encoded)" +
                if (dualMode(adv)) " · dual-mode radio flags" else "",
            "Samsung",
        )
    }

    /** Whole byte range as text if every byte is printable ASCII/UTF-8 (trailing zero padding ignored). */
    private fun printable(b: ByteArray): String? {
        val end = b.indexOfLast { it.toInt() != 0 } + 1
        if (end == 0) return ""
        val body = b.copyOfRange(0, end)
        if (body.any { (it.toInt() and 0xFF) < 0x20 || (it.toInt() and 0xFF) == 0x7F }) return null
        return body.decodeToString()
    }

    private fun samsungFrame(d: ByteArray): Fingerprint? {
        if (d.size >= 14 && d.copyOfRange(0, BUDS_PREFIX.size).contentEquals(BUDS_PREFIX)) {
            val model = ((d[10].toInt() and 0xFF) shl 16) or ((d[11].toInt() and 0xFF) shl 8) or (d[13].toInt() and 0xFF)
            val m = DeviceDb.samsungBudsModel(model)
            return Fingerprint(DeviceKind.AUDIO, m?.name ?: "Galaxy Buds", "Samsung EasySetup buds model %06X".format(model), "Samsung")
        }
        if (d.size >= 12 && d.copyOfRange(0, WATCH_PREFIX.size).contentEquals(WATCH_PREFIX)) {
            val model = d[11].toInt() and 0xFF
            val m = DeviceDb.samsungWatchModel(model)
            return Fingerprint(DeviceKind.WEARABLE, m?.name ?: "Galaxy Watch", "Samsung EasySetup watch model %02X".format(model), "Samsung")
        }
        return null
    }

    // ---- Apple Continuity: a sequence of [type][length][payload] messages ----

    internal fun ipv4(p: ByteArray, at: Int): String? {
        if (p.size < at + 4) return null
        val o = (0 until 4).map { p[at + it].toInt() and 0xFF }
        return if (o.all { it == 0 }) null else o.joinToString(".")
    }

    /** Proximity-pairing battery nibbles (0–10 = ×10 %, 15 = unknown) + charging bits (p[5] bits 4..6); per OpenPods / furiousMAC. */
    internal fun podBattery(p: ByteArray): String? {
        if (p.size < 6) return null
        val chg = (p[5].toInt() ushr 4) and 0x0F
        fun pct(n: Int, charging: Boolean) = if (n in 0..10) "${n * 10}%${if (charging) "⚡" else ""}" else null
        val p1 = pct((p[4].toInt() ushr 4) and 0x0F, (chg and 0x01) != 0)
        val p2 = pct(p[4].toInt() and 0x0F, (chg and 0x02) != 0)
        val pods = listOfNotNull(p1, p2)
        val case = pct(p[5].toInt() and 0x0F, (chg and 0x04) != 0)
        if (pods.isEmpty() && case == null) return null
        return "battery " + listOfNotNull(pods.takeIf { it.isNotEmpty() }?.joinToString("/", prefix = "pods "), case?.let { "case $it" }).joinToString(", ")
    }

    /** Decodes Apple Continuity 0x07 Proximity Pairing model + optional battery/charging summary for AdvDecoder. */
    internal fun decodeAppleProximity(p: ByteArray): String? {
        val model = if (p.size >= 3) ((p[1].toInt() and 0xFF) shl 8) or (p[2].toInt() and 0xFF) else null
        val entry = model?.let { DeviceDb.appleAudioModel(it) }
        val name = entry?.name ?: model?.let { APPLE_AUDIO_MODELS[it] } ?: return null
        val kind = entry?.kind?.takeIf { it != DeviceKind.UNKNOWN } ?: DeviceKind.AUDIO
        val bat = if (p.size >= 25 && kind == DeviceKind.AUDIO) podBattery(p) else null
        return listOfNotNull(name, bat).joinToString(" · ")
    }

    /** Decodes Apple Continuity 0x0E Tethering Source (Instant Hotspot): battery %, cellular RAT, signal bars (0..4). */
    internal fun decodeAppleTethering(p: ByteArray): String? {
        if (p.size < 5) return null
        val parts = ArrayList<String>(3)
        val bat = p[2].toInt() and 0xFF
        if (bat in 1..100) parts += "$bat% bat"
        val cell = when (p[4].toInt() and 0xFF) {
            1 -> "1xRTT"; 2 -> "GPRS"; 3 -> "EDGE"; 4 -> "3G"; 5 -> "EV-DO"; 6 -> "4G LTE"; 7 -> "5G"
            else -> null
        }
        cell?.let { parts += it }
        if (p.size >= 6) {
            val bars = p[5].toInt() and 0xFF
            if (bars in 0..4) parts += "$bars/4 bars"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** Decodes Apple Continuity 0x10 Nearby Info capability flags (byte 1). */
    internal fun decodeAppleNearbyFlags(p: ByteArray): String? {
        if (p.size < 2) return null
        val f = p[1].toInt() and 0xFF
        val tags = buildList {
            if ((f and 0x80) != 0) add("Wi-Fi on")
            if ((f and 0x20) != 0) add("Watch paired")
            if ((f and 0x10) != 0) add("Auto-Unlock")
            if ((f and 0x04) != 0) add("Auth tag")
            if ((f and 0x02) != 0) add("AirDrop rx")
        }
        return tags.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private val APPLE_TYPE_NAMES = mapOf(
        0x01 to "overflow area", 0x02 to "iBeacon", 0x03 to "AirPrint", 0x05 to "AirDrop", 0x06 to "HomeKit",
        0x07 to "Proximity Pairing", 0x08 to "Hey Siri", 0x09 to "AirPlay Target", 0x0A to "AirPlay Source",
        0x0B to "Magic Switch", 0x0C to "Handoff", 0x0D to "Tethering Target", 0x0E to "Tethering Source",
        0x0F to "Nearby Action", 0x10 to "Nearby Info", 0x12 to "Find My",
    )

    /** Apple Continuity message names (furiousMAC/continuity), shared with [AdvDecoder]. */
    fun appleTypeName(type: Int): String = APPLE_TYPE_NAMES[type] ?: "type 0x%02X".format(type)

    /** TLV messages of an Apple Continuity payload, first occurrence of each type. */
    fun appleMessages(data: ByteArray): LinkedHashMap<Int, ByteArray> {
        val messages = LinkedHashMap<Int, ByteArray>()
        var i = 0
        while (i + 1 < data.size) {
            val type = data[i].toInt() and 0xFF
            val rawLen = data[i + 1].toInt() and 0xFF
            // HAP HomeKit type 0x06 packs SubType (bits 5..7 = 1) + Length (bits 0..4 = 17) into the length byte.
            val len = if (type == 0x06 && (rawLen ushr 5) == 1) (rawLen and 0x1F) else rawLen
            val end = (i + 2 + len).coerceAtMost(data.size)
            messages.putIfAbsent(type, data.copyOfRange(i + 2, end))
            i += 2 + len
        }
        return messages
    }

    private fun apple(data: ByteArray, adv: BleAdvertisement): Fingerprint? {
        val messages = appleMessages(data)
        messages[0x07]?.let { p ->
            val model = if (p.size >= 3) ((p[1].toInt() and 0xFF) shl 8) or (p[2].toInt() and 0xFF) else null
            val entry = model?.let { DeviceDb.appleAudioModel(it) }
            val name = entry?.name ?: model?.let { APPLE_AUDIO_MODELS[it] }
            val kind = entry?.kind?.takeIf { it != DeviceKind.UNKNOWN } ?: DeviceKind.AUDIO
            // Battery bytes only follow the full 25-byte form; the short form is encrypted.
            val battery = if (p.size >= 25 && name != null && kind == DeviceKind.AUDIO) podBattery(p) else null
            return Fingerprint(
                kind, name ?: "Apple/Beats audio",
                "Apple Continuity proximity pairing" + (model?.let { " model 0x%04X".format(it) } ?: "") +
                    (battery?.let { " · $it" } ?: ""),
            )
        }
        if (0x0B in messages) return Fingerprint(DeviceKind.WEARABLE, "Apple Watch", "Apple Continuity watch (magic switch)")
        messages[0x09]?.let { p ->
            // AirPlay target: flags, seed, then the receiver's IPv4 address.
            val ip = ipv4(p, 2)
            return Fingerprint(DeviceKind.TV_MEDIA, "AirPlay receiver", "Apple Continuity AirPlay target" + (ip?.let { " · local IP $it" } ?: ""))
        }
        messages[0x03]?.let { p ->
            // AirPrint: address type, resource path, security, TCP port (2), IPv4.
            val port = if (p.size >= 5) ((p[3].toInt() and 0xFF) shl 8) or (p[4].toInt() and 0xFF) else null
            val ip = ipv4(p, 5)
            return Fingerprint(
                DeviceKind.SMART_HOME, "AirPrint printer",
                "Apple Continuity AirPrint" + (ip?.let { " · printer at $it" + (port?.let { pt -> ":$pt" } ?: "") } ?: ""),
            )
        }
        if (0x02 in messages) return ibeacon(messages.getValue(0x02))
        messages[0x0E]?.let { p ->
            val info = decodeAppleTethering(p)
            return Fingerprint(
                DeviceKind.PHONE, "iPhone / iPad (hotspot)",
                "Apple Continuity tethering source" + (info?.let { " · $it" } ?: ""),
            )
        }
        messages[0x0F]?.takeIf { it.size >= 2 }?.let { p ->
            val action = p[1].toInt() and 0xFF
            DeviceDb.appleNearbyAction(action)?.let { m ->
                return Fingerprint(m.kind, "Apple device — ${m.name}", "Apple Continuity nearby action 0x%02X".format(action))
            }
        }
        messages[0x10]?.let { p ->
            val act = if (p.isNotEmpty()) appleNearbyActivity(p[0].toInt() and 0x0F) else null
            val flg = decodeAppleNearbyFlags(p)
            val extras = listOfNotNull(act, flg).joinToString(" · ")
            return Fingerprint(
                DeviceKind.PHONE, "iPhone / iPad / Mac",
                "Apple Continuity nearby info" + (if (extras.isNotEmpty()) " · $extras" else ""),
            )
        }
        val personal = listOf(0x0C to "handoff", 0x0F to "nearby action", 0x05 to "AirDrop", 0x0A to "AirPlay source", 0x0D to "tethering target")
            .firstOrNull { it.first in messages }
        if (personal != null) {
            return Fingerprint(DeviceKind.PHONE, "iPhone / iPad / Mac", "Apple Continuity ${personal.second}")
        }
        messages[0x06]?.let { p ->
            return decodeAppleHomeKit(p)
        }
        messages[0x12]?.let { p ->
            // Find My offline-finding broadcast (AirTag, or an Apple device / accessory on the Find My network).
            val state = if (p.size >= 25) "separated from its owner" else "owner nearby"
            val bat = if (p.isNotEmpty()) appleFindMyBattery(p[0].toInt() and 0xFF) else null
            return Fingerprint(
                DeviceKind.TRACKER, "Apple Find My broadcast ($state)",
                "Apple Continuity Find My message 0x12, ${p.size}-byte payload" + (bat?.let { " · battery $it" } ?: ""),
            )
        }
        if (messages.isEmpty()) return null
        val types = messages.keys.joinToString { t -> APPLE_TYPE_NAMES[t]?.let { "0x%02X (%s)".format(t, it) } ?: "type 0x%02X".format(t) }
        // Undocumented types (0x16, 0x1C, Hey Siri …): Apple for sure; the radio flags tell a
        // dual-mode iPhone/iPad/Mac apart from LE-only accessories.
        return if (dualMode(adv)) Fingerprint(
            DeviceKind.PHONE, "iPhone / iPad / Mac",
            "Apple Continuity $types · dual-mode radio flags 0x%02X (phone/tablet/computer class)".format(adv.flags),
        ) else Fingerprint(DeviceKind.UNKNOWN, "Apple device", "Apple Continuity $types")
    }

    /** Decodes Apple HAP BLE HomeKit advertisement (type 0x06): SF(1), DeviceID(6), ACID(2 LE). */
    internal fun decodeAppleHomeKit(p: ByteArray): Fingerprint {
        if (p.size >= 9) {
            val paired = (p[0].toInt() and 0x01) != 0
            val acid = (p[7].toInt() and 0xFF) or ((p[8].toInt() and 0xFF) shl 8)
            val state = if (paired) "paired" else "unpaired"
            val hit = HOMEKIT_CATEGORIES[acid]
            if (hit != null) {
                return Fingerprint(
                    hit.first, "HomeKit ${hit.second}",
                    "Apple HomeKit HAP category $acid (${hit.second}, $state)", "Apple",
                )
            }
            return Fingerprint(
                DeviceKind.SMART_HOME, "Apple HomeKit accessory",
                "Apple Continuity HomeKit frame (0x06 · category $acid, $state)", "Apple",
            )
        }
        return Fingerprint(DeviceKind.SMART_HOME, "Apple HomeKit accessory", "Apple Continuity HomeKit frame (0x06)", "Apple")
    }

    private val HOMEKIT_CATEGORIES = mapOf(
        2 to (DeviceKind.SMART_HOME to "Bridge"),
        3 to (DeviceKind.SMART_HOME to "Fan"),
        4 to (DeviceKind.LOCK to "Garage Door Opener"),
        5 to (DeviceKind.SMART_HOME to "Smart Lightbulb"),
        6 to (DeviceKind.LOCK to "Door Lock"),
        7 to (DeviceKind.SMART_HOME to "Smart Outlet"),
        8 to (DeviceKind.SMART_HOME to "Smart Switch"),
        9 to (DeviceKind.SMART_HOME to "Thermostat"),
        10 to (DeviceKind.SMART_HOME to "Sensor"),
        11 to (DeviceKind.SMART_HOME to "Security System"),
        12 to (DeviceKind.LOCK to "Smart Door"),
        13 to (DeviceKind.SMART_HOME to "Smart Window"),
        14 to (DeviceKind.SMART_HOME to "Window Covering"),
        15 to (DeviceKind.SMART_HOME to "Programmable Switch"),
        16 to (DeviceKind.NETWORK to "Range Extender"),
        17 to (DeviceKind.CAMERA_IOT to "IP Camera"),
        18 to (DeviceKind.CAMERA_IOT to "Video Doorbell"),
        19 to (DeviceKind.SMART_HOME to "Air Purifier"),
        20 to (DeviceKind.SMART_HOME to "Heater"),
        21 to (DeviceKind.SMART_HOME to "Air Conditioner"),
        22 to (DeviceKind.SMART_HOME to "Humidifier"),
        23 to (DeviceKind.SMART_HOME to "Dehumidifier"),
        26 to (DeviceKind.AUDIO to "Speaker"),
        28 to (DeviceKind.SMART_HOME to "Sprinkler"),
        29 to (DeviceKind.SMART_HOME to "Smart Faucet"),
        30 to (DeviceKind.SMART_HOME to "Shower System"),
        31 to (DeviceKind.TV_MEDIA to "Smart TV"),
        32 to (DeviceKind.INPUT to "Remote Controller"),
        33 to (DeviceKind.NETWORK to "Wi-Fi Router"),
        34 to (DeviceKind.AUDIO to "Audio Receiver"),
        35 to (DeviceKind.TV_MEDIA to "Set-Top Box"),
    )

    private fun ibeacon(p: ByteArray): Fingerprint {
        val major = if (p.size >= 18) ((p[16].toInt() and 0xFF) shl 8) or (p[17].toInt() and 0xFF) else null
        val minor = if (p.size >= 20) ((p[18].toInt() and 0xFF) shl 8) or (p[19].toInt() and 0xFF) else null
        val suffix = listOfNotNull(major?.let { "major $it" }, minor?.let { "minor $it" })
            .takeIf { it.isNotEmpty() }?.joinToString(" ", " · ") ?: ""
        if (p.size >= 16) {
            val uuidHex = Hex.upper(p.copyOfRange(0, 16))
            DeviceDb.iBeacon(uuidHex)?.let { m ->
                return Fingerprint(m.kind, m.name, "${m.name} iBeacon$suffix", m.brand)
            }
            if (uuidHex == TESLA_IBEACON_UUID) {
                return Fingerprint(DeviceKind.VEHICLE, "Tesla Phone-as-Key", "Tesla iBeacon Phone-as-Key frame$suffix", "Tesla")
            }
            if (uuidHex == ATRIUS_IBEACON_UUID) {
                return Fingerprint(DeviceKind.BEACON, "Atrius retail cart tag", "Atrius iBeacon UUID$suffix", "Atrius")
            }
        }
        return Fingerprint(DeviceKind.BEACON, "iBeacon", "Apple iBeacon frame$suffix")
    }

    private const val TESLA_IBEACON_UUID = "74278BDAB64445208F0C720EAF059935"
    private const val ATRIUS_IBEACON_UUID = "5993A94C7D974DF79ABFE493BFD5D000"

    // ---- DJI (0x08AA): distinguishes Osmo handheld cameras from drones ----

    private const val DJI = 0x08AA

    private val DJI_OSMO_MODELS = mapOf(
        0x0006 to "Osmo Action",
        0x0010 to "Osmo Action 2",
        0x0012 to "Osmo Action 3",
        0x0014 to "Osmo Action 4",
        0x0015 to "Osmo Action 5 Pro",
        0x0017 to "Osmo 360",
        0x0018 to "Osmo Action 6",
        0x0019 to "Osmo Nano",
        0x0020 to "Osmo Pocket 3",
        0x0021 to "Osmo Pocket 4",
        0x0022 to "Osmo Pocket 4 Pro",
    )

    internal fun djiOsmoModel(data: ByteArray): String? {
        if (data.size < 2) return null
        val id = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        return DJI_OSMO_MODELS[id]
    }

    private val DJI_NON_DRONE_NAME = Regex("""\b(osmo|ronin|rs\s?[234]|dji\s*mic|pocket\s?[234]|action\s?[23456])\b""", RegexOption.IGNORE_CASE)

    private fun dji(adv: BleAdvertisement, name: String?): Fingerprint? {
        val data = adv.manufacturerData[DJI] ?: return null
        val osmo = djiOsmoModel(data)
        if (osmo != null) {
            return Fingerprint(DeviceKind.CAMERA_IOT, "DJI $osmo", "DJI 0x08AA camera model ID", "DJI")
        }
        if (name != null && DJI_NON_DRONE_NAME.containsMatchIn(name)) {
            val isMic = name.contains("mic", ignoreCase = true)
            return Fingerprint(
                if (isMic) DeviceKind.AUDIO else DeviceKind.CAMERA_IOT,
                if (isMic) "DJI Mic" else "DJI Osmo / Ronin camera gear",
                "DJI 0x08AA non-drone product name",
                "DJI",
            )
        }
        return Fingerprint(DeviceKind.DRONE, "DJI drone / controller", "DJI company 0x08AA", "DJI")
    }

    private fun services128(uuids: Set<String>): Fingerprint? {
        for (u in uuids) {
            val m = DeviceDb.uuid128(u) ?: continue
            if (m.kind == DeviceKind.UNKNOWN) continue
            return Fingerprint(m.kind, m.name, "128-bit service ${u.take(8)}", m.brand)
        }
        return null
    }

    // ---- Apple Continuity activity & Find My battery helpers (from Orca / RFWatch) ----

    internal fun appleNearbyActivity(code: Int): String? = when (code) {
        0x03 -> "idle"
        0x05 -> "audio playing (locked)"
        0x07 -> "screen on / active"
        0x09 -> "video playing"
        0x0A -> "watch on wrist"
        0x0B -> "recently used"
        0x0D -> "driving"
        0x0E -> "on a call"
        else -> null
    }

    internal fun appleFindMyBattery(statusByte: Int): String = when ((statusByte ushr 6) and 0x03) {
        0 -> "full"
        1 -> "medium"
        2 -> "low"
        else -> "critically low"
    }

    // ---- Vendor sensor / telemetry payload decoders (ported from Orca ReconVendorDecode) ----

    private val XIAOMI_PRODUCTS = mapOf(
        0x0083 to "YM-K1501 Kettle", 0x0098 to "MiFlora HHCCJCY01", 0x00DB to "MMC-T201-1", 0x0113 to "YM-K1501EU Kettle",
        0x0153 to "Yeelight YLYK01YL", 0x015D to "RoPot HHCCPOT002", 0x01AA to "LYWSDCGQ", 0x02DF to "Formaldehyde JQJCY01YM",
        0x0347 to "ClearGrass CGG1", 0x0380 to "DSL-C08", 0x0387 to "MHO-C401", 0x0391 to "MMC-W505",
        0x03B6 to "Yeelight Dimmer", 0x03BC to "VegTrug GCLS002", 0x03BF to "YLYB01YL-BHFRC", 0x03D6 to "Qingping Contact CGH1",
        0x03DD to "MUE4094RT", 0x040A to "Mosquito Repellent WX08ZM", 0x045B to "LYWSD02 Clock", 0x045C to "V-SK152",
        0x0489 to "M1S-T500 Toothbrush", 0x04E1 to "XMMF01JQD", 0x04E6 to "YLYK01YL-VENFAN", 0x04E9 to "Smart Lock MJZNMSQ01YD",
        0x055B to "LYWSD03MMC", 0x0576 to "Qingping Alarm CGD1", 0x066F to "Qingping Lite CGDK2", 0x068E to "YLYK01YL-FANCL",
        0x069E to "Smart Lock ZNMS16LM", 0x069F to "Smart Lock ZNMS17LM", 0x06D3 to "MHO-C303", 0x0784 to "Smart Lock XMZNMS04LM",
        0x07BF to "YLAI003", 0x07F6 to "Night Light MJYD02YL", 0x0806 to "T700 Toothbrush", 0x0863 to "Flood Sensor SJWS01LM",
        0x098B to "Door Sensor MCCGQ02HL", 0x098C to "Smart Lock XMZNMST02YD", 0x0997 to "Smoke Detector JTYJGD03MI", 0x0A83 to "Qingping Motion CGPR1",
        0x0A8D to "Motion Sensor RTCGQ02LM", 0x0B48 to "ClearGrass CGG1", 0x0C3C to "Qingping Clock CGC1", 0x0DE7 to "SU001-T",
        0x0DFD to "K9B-3BTN", 0x0E39 to "Smart Lock XMZNMS08LM", 0x11C2 to "SV40", 0x1203 to "XMWSDJ04MMC",
        0x1568 to "K9B-1BTN", 0x1569 to "K9B-2BTN", 0x16E4 to "LYWSD02MMC", 0x1790 to "T700i Toothbrush",
        0x1889 to "MS1BB(MI)", 0x18E3 to "ZX1", 0x1949 to "XMWXKG01YL", 0x1C10 to "K9BB-1BTN",
        0x20DB to "MJZNZ018H", 0x2387 to "XMWXKG01LM", 0x2542 to "LYWSD02MMC", 0x2832 to "MJWSD05MMC",
        0x2AEB to "HS1BB(MI)", 0x3531 to "XMPIRO2SXS", 0x38BB to "PTX", 0x3A61 to "KS1",
        0x3BD5 to "MJTZC01YM", 0x3E17 to "KS1BP", 0x3F0F to "RS1BB", 0x3F4C to "PS1BB",
        0x4683 to "XMOSB01XS", 0x4F59 to "Qingping CGDK3", 0x50FB to "ES3", 0x55B5 to "MJWSD06MMC",
        0x5808 to "ClearGrass CGG3", 0x5BEA to "MJWSD06MMC", 0x5DB1 to "MBS17", 0x64C5 to "PTX-F1-Display",
    )

    internal fun decodeRuuviRawV2(body: ByteArray): String? {
        if (body.size < 7 || (body[0].toInt() and 0xFF) != 0x05) return null
        fun u16(a: Int) = ((body[a].toInt() and 0xFF) shl 8) or (body[a + 1].toInt() and 0xFF)
        fun i16(a: Int) = u16(a).toShort().toInt()
        val parts = ArrayList<String>(4)
        val tRaw = u16(1)
        if (tRaw != 0x8000) parts += "%.1f°C".format(java.util.Locale.US, i16(1) * 0.005)
        val hRaw = u16(3)
        if (hRaw != 0xFFFF) parts += "%.0f%%".format(java.util.Locale.US, hRaw * 0.0025)
        val pRaw = u16(5)
        if (pRaw != 0xFFFF) parts += "%.0f hPa".format(java.util.Locale.US, (pRaw + 50000) / 100.0)
        if (body.size >= 15) {
            val power = u16(13) ushr 5
            if (power != 0x7FF) parts += "${power + 1600} mV"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    internal fun decodeXiaomiMiBeacon(sd: ByteArray): String? {
        if (sd.size < 4) return null
        val pid = (sd[2].toInt() and 0xFF) or ((sd[3].toInt() and 0xFF) shl 8)
        return XIAOMI_PRODUCTS[pid]?.let { "Xiaomi $it" } ?: "Xiaomi MiBeacon 0x%04X".format(pid)
    }

    internal fun decodeAtcPvvx(sd: ByteArray): String? {
        if (sd.size == 13) {
            val tRaw = (((sd[6].toInt() and 0xFF) shl 8) or (sd[7].toInt() and 0xFF)).toShort().toInt()
            val hum = sd[8].toInt() and 0xFF
            val bat = sd[9].toInt() and 0xFF
            return "ATC thermometer · %.1f°C %d%% (%d%% bat)".format(java.util.Locale.US, tRaw * 0.1, hum, bat)
        }
        if (sd.size == 15) {
            val tRaw = (((sd[7].toInt() and 0xFF) shl 8) or (sd[6].toInt() and 0xFF)).toShort().toInt()
            val hRaw = ((sd[9].toInt() and 0xFF) shl 8) or (sd[8].toInt() and 0xFF)
            val bat = sd[12].toInt() and 0xFF
            return "ATC/PVVX · %.1f°C %.0f%% (%d%% bat)".format(java.util.Locale.US, tRaw * 0.01, hRaw * 0.01, bat)
        }
        return null
    }

    internal fun decodeBthomeV2(sd: ByteArray): String? {
        if (sd.isEmpty()) return null
        val flags = sd[0].toInt() and 0xFF
        val version = flags ushr 5
        val encrypted = (flags and 0x01) != 0
        if (version != 2) return null
        if (encrypted) return "encrypted"
        var i = 1
        val parts = ArrayList<String>(4)
        fun u16(): Int? {
            if (i + 1 >= sd.size) return null
            val v = (sd[i].toInt() and 0xFF) or ((sd[i + 1].toInt() and 0xFF) shl 8)
            i += 2
            return v
        }
        loop@ while (i < sd.size) {
            when (sd[i++].toInt() and 0xFF) {
                0x00 -> i += 1
                0x01 -> if (i < sd.size) { parts += "${sd[i].toInt() and 0xFF}% bat"; i += 1 } else break@loop
                0x02 -> u16()?.let { parts += "%.2f°C".format(java.util.Locale.US, it.toShort().toInt() * 0.01) } ?: break@loop
                0x03 -> u16()?.let { parts += "%.1f%%".format(java.util.Locale.US, it * 0.01) } ?: break@loop
                0x04 -> if (i + 2 < sd.size) {
                    val v = (sd[i].toInt() and 0xFF) or ((sd[i + 1].toInt() and 0xFF) shl 8) or ((sd[i + 2].toInt() and 0xFF) shl 16)
                    parts += "%.1f hPa".format(java.util.Locale.US, v * 0.01)
                    i += 3
                } else break@loop
                0x0C -> u16()?.let { parts += "%.3fV".format(java.util.Locale.US, it * 0.001) } ?: break@loop
                else -> break@loop
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /** Decodes SwitchBot 0xFD3D BLE service data byte 0 (model) + optional battery byte. */
    internal fun decodeSwitchBot(sd: ByteArray): Pair<DeviceKind, String>? {
        if (sd.isEmpty()) return null
        val code = sd[0].toInt() and 0x7F
        val bat = if (sd.size >= 3) (sd[2].toInt() and 0x7F).takeIf { it in 1..100 } else null
        val (kind, base) = when (code) {
            0x48 -> DeviceKind.SMART_HOME to "SwitchBot Bot"
            0x54, 0x74 -> DeviceKind.SMART_HOME to "SwitchBot Meter"
            0x69 -> DeviceKind.SMART_HOME to "SwitchBot Meter Plus"
            0x77 -> DeviceKind.SMART_HOME to "SwitchBot Outdoor Meter"
            0x63, 0x43 -> DeviceKind.SMART_HOME to "SwitchBot Curtain"
            0x7B -> DeviceKind.SMART_HOME to "SwitchBot Curtain 3"
            0x6F, 0x4F -> DeviceKind.LOCK to "SwitchBot Smart Lock"
            0x73 -> DeviceKind.SMART_HOME to "SwitchBot Motion Sensor"
            0x64 -> DeviceKind.SMART_HOME to "SwitchBot Contact Sensor"
            0x67, 0x6A -> DeviceKind.SMART_HOME to "SwitchBot Plug Mini"
            0x78 -> DeviceKind.SMART_HOME to "SwitchBot Blind Tilt"
            0x75 -> DeviceKind.SMART_HOME to "SwitchBot Color Bulb"
            0x72 -> DeviceKind.SMART_HOME to "SwitchBot Strip Light"
            0x65 -> DeviceKind.SMART_HOME to "SwitchBot Humidifier"
            else -> DeviceKind.SMART_HOME to "SwitchBot smart-home device"
        }
        return kind to (if (bat != null) "$base ($bat% bat)" else base)
    }

    /** Decodes Victron Energy 0x02E1 Instant Readout manufacturer data (byte 0 = 0x10, byte 4 = record type). */
    internal fun decodeVictron(body: ByteArray): String? {
        if (body.size < 5 || (body[0].toInt() and 0xFF) != 0x10) return null
        return when (body[4].toInt() and 0xFF) {
            0x01 -> "Victron SmartSolar MPPT"
            0x02 -> "Victron Battery Monitor / SmartShunt"
            0x03 -> "Victron Phoenix Inverter"
            0x04 -> "Victron Orion DC-DC Charger"
            0x05 -> "Victron SmartLithium Battery"
            0x06 -> "Victron Inverter RS"
            0x08 -> "Victron Blue Smart AC Charger"
            0x09 -> "Victron Smart BatteryProtect"
            0x0A -> "Victron Lynx Smart BMS"
            0x0B -> "Victron Multi RS Solar"
            0x0C -> "Victron VE.Bus Inverter / Charger"
            0x0D -> "Victron DC Energy Meter"
            0x0F -> "Victron Orion XS DC-DC Charger"
            else -> "Victron Instant Readout device"
        }
    }

    /** Decodes Govee H5075/H5101/H5102 hygrometer manufacturer data (company 0xEC88). */
    internal fun decodeGovee(body: ByteArray): String? {
        if (body.size < 5 || (body[0].toInt() and 0xFF) != 0x00) return null
        val raw = ((body[1].toInt() and 0xFF) shl 16) or ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
        val neg = (raw and 0x800000) != 0
        val v = raw and 0x7FFFFF
        val tempC = (v / 1000) / 10.0 * (if (neg) -1.0 else 1.0)
        val humPct = (v % 1000) / 10.0
        val bat = body[4].toInt() and 0xFF
        if (tempC !in -40.0..85.0 || humPct !in 0.0..100.0 || bat !in 0..100) return null
        return "%.1f°C %.1f%% (%d%% bat)".format(java.util.Locale.US, tempC, humPct, bat)
    }

    /** Decodes standard 16-byte aftermarket BLE TPMS tire pressure & temperature sensor frames (company 0x0100). */
    internal fun decodeTpms(body: ByteArray): String? {
        if (body.size < 16) return null
        val posByte = body[0].toInt() and 0xFF
        val wheel = when (posByte) {
            0x80 -> "FL"; 0x81 -> "FR"; 0x82 -> "RL"; 0x83 -> "RR"
            else -> null
        }
        val pa = (body[6].toInt() and 0xFF) or ((body[7].toInt() and 0xFF) shl 8) or
            ((body[8].toInt() and 0xFF) shl 16) or ((body[9].toInt() and 0xFF) shl 24)
        val tRaw = (body[10].toInt() and 0xFF) or ((body[11].toInt() and 0xFF) shl 8) or
            ((body[12].toInt() and 0xFF) shl 16) or ((body[13].toInt() and 0xFF) shl 24)
        val bat = body[14].toInt() and 0xFF
        val alarm = body[15].toInt() and 0xFF
        if (pa !in 50_000..900_000 || tRaw !in -4000..12500 || bat !in 0..100 || alarm > 1) return null
        val kpa = pa / 1000.0
        val psi = kpa * 0.1450377
        val tempC = tRaw / 100.0
        val leak = if (alarm != 0) " ⚠ LEAK" else ""
        return "TPMS${wheel?.let { " $it" } ?: ""} · %.1f PSI (%.0f kPa) %.1f°C (%d%% bat)%s".format(
            java.util.Locale.US, psi, kpa, tempC, bat, leak,
        )
    }

    /** Decodes standard GATT Battery Service Data (0x180F, 1-byte level 0..100%). */
    internal fun decodeGattBattery(sd: ByteArray): Int? =
        if (sd.size == 1 && (sd[0].toInt() and 0xFF) in 0..100) sd[0].toInt() and 0xFF else null

    /** Decodes Google Fast Pair (0xFE2C) non-discoverable battery notification TLV (0x33/0x34: L/R/Case). */
    internal fun decodeFastPairBattery(body: ByteArray): String? {
        if (body.size < 5) return null
        var i = 1
        while (i < body.size) {
            val hdr = body[i].toInt() and 0xFF
            val len = (hdr ushr 4) and 0x0F
            val type = hdr and 0x0F
            if (i + 1 + len > body.size) break
            // Type 0x3 (show UI) or 0x4 (hide UI) with len=3 encodes L, R, Case battery bytes (bit 7 = charging, 0..6 = %).
            if ((type == 0x3 || type == 0x4) && len == 3) {
                fun fmt(b: Int): String? {
                    val v = b and 0x7F
                    if (v !in 0..100) return null
                    return "$v%${if ((b and 0x80) != 0) "⚡" else ""}"
                }
                val l = fmt(body[i + 1].toInt() and 0xFF)
                val r = fmt(body[i + 2].toInt() and 0xFF)
                val c = fmt(body[i + 3].toInt() and 0xFF)
                val parts = listOfNotNull(l?.let { "L $it" }, r?.let { "R $it" }, c?.let { "Case $it" })
                if (parts.isNotEmpty()) return "battery " + parts.joinToString(", ")
            }
            i += 1 + len
        }
        return null
    }

    private fun vendorTelemetry(adv: BleAdvertisement): Fingerprint? {
        adv.manufacturerData[0x0499]?.let { body ->
            decodeRuuviRawV2(body)?.let { readings ->
                return Fingerprint(DeviceKind.SMART_HOME, "RuuviTag · $readings", "Ruuvi RAWv2 telemetry (company 0x0499)", "Ruuvi")
            }
        }
        adv.manufacturerData[0xEC88]?.let { body ->
            decodeGovee(body)?.let { readings ->
                return Fingerprint(DeviceKind.SMART_HOME, "Govee · $readings", "Govee hygrometer telemetry (company 0xEC88)", "Govee")
            }
        }
        adv.manufacturerData[0x0100]?.let { body ->
            decodeTpms(body)?.let { readings ->
                return Fingerprint(DeviceKind.VEHICLE, readings, "BLE TPMS tire sensor (company 0x0100)")
            }
        }
        adv.manufacturerData[0x02E1]?.let { body ->
            decodeVictron(body)?.let { model ->
                return Fingerprint(DeviceKind.ENERGY, model, "Victron Instant Readout (company 0x02E1)", "Victron")
            }
        }
        adv.serviceData16[0xFD3D]?.let { sd ->
            decodeSwitchBot(sd)?.let { (kind, model) ->
                return Fingerprint(kind, model, "SwitchBot service data (0xFD3D)", "SwitchBot")
            }
        }
        adv.serviceData16[0xFE95]?.let { sd ->
            decodeXiaomiMiBeacon(sd)?.let { model ->
                return Fingerprint(DeviceKind.SMART_HOME, model, "Xiaomi MiBeacon (service 0xFE95)", "Xiaomi")
            }
        }
        adv.serviceData16[0x181A]?.let { sd ->
            decodeAtcPvvx(sd)?.let { readings ->
                return Fingerprint(DeviceKind.SMART_HOME, readings, "ATC1441/PVVX sensor (service 0x181A)")
            }
        }
        adv.serviceData16[0xFCD2]?.let { sd ->
            decodeBthomeV2(sd)?.let { readings ->
                val label = if (readings == "encrypted") "BTHome v2 sensor (encrypted)" else "BTHome · $readings"
                return Fingerprint(DeviceKind.SMART_HOME, label, "BTHome v2 sensor (service 0xFCD2)")
            }
        }
        return null
    }

    private val THREAT_COMPANY_KINDS = setOf(
        DeviceKind.LAW_ENFORCEMENT, DeviceKind.EMERGENCY, DeviceKind.MILITARY, DeviceKind.SURVEILLANCE_HUB,
        DeviceKind.FLEET, DeviceKind.ATTACK_TOOL,
    )

    private fun brandDbName(name: String): Fingerprint? {
        val m = BrandDb.match(name = name) ?: return null
        if (m.kind == DeviceKind.UNKNOWN) return null
        val model = m.product?.let { p ->
            if (p.contains(m.brand, ignoreCase = true)) p else "${m.brand} $p"
        } ?: m.brand
        return Fingerprint(
            kind = m.kind,
            model = model,
            evidence = "Brand catalog: ${m.via.label} ${m.evidence}",
            brand = m.brand,
        )
    }

    private fun brandDb(adv: BleAdvertisement, name: String?): Fingerprint? {
        val vendor = adv.manufacturerData.keys.firstNotNullOfOrNull { VendorDb.company(it) }
            ?: memberServiceCompany(adv.serviceUuids16)
        val m = BrandDb.match(
            name = name,
            vendor = vendor,
            companyIds = adv.manufacturerData.keys,
            services16 = adv.serviceUuids16 + adv.serviceData16.keys,
            services128 = adv.serviceUuids128,
        ) ?: return null
        if (m.kind == DeviceKind.UNKNOWN && m.product == null) return null
        val model = m.product?.let { p ->
            if (p.contains(m.brand, ignoreCase = true)) p else "${m.brand} $p"
        } ?: m.brand
        return Fingerprint(
            kind = m.kind,
            model = model,
            evidence = "Brand catalog: ${m.via.label} ${m.evidence}",
            brand = m.brand,
        )
    }

    private val EDDYSTONE_SCHEMES = arrayOf("http://www.", "https://www.", "http://", "https://")
    private val EDDYSTONE_SUFFIXES = arrayOf(
        ".com/", ".org/", ".edu/", ".net/", ".info/", ".biz/", ".gov/",
        ".com", ".org", ".edu", ".net", ".info", ".biz", ".gov",
    )

    internal fun decodeEddystoneUrl(frame: ByteArray): String? {
        if (frame.size < 4 || (frame[0].toInt() and 0xFF) != 0x10) return null
        val scheme = EDDYSTONE_SCHEMES.getOrNull(frame[2].toInt() and 0xFF) ?: return null
        val sb = StringBuilder(scheme)
        for (i in 3 until frame.size) {
            val b = frame[i].toInt() and 0xFF
            if (b < EDDYSTONE_SUFFIXES.size) sb.append(EDDYSTONE_SUFFIXES[b])
            else if (b in 0x21..0x7E) sb.append(b.toChar())
        }
        return sb.toString()
    }

    internal fun decodeEddystoneTlm(frame: ByteArray): String? {
        if (frame.size < 14 || (frame[0].toInt() and 0xFF) != 0x20 || (frame[1].toInt() and 0xFF) != 0x00) return null
        val mv = ((frame[2].toInt() and 0xFF) shl 8) or (frame[3].toInt() and 0xFF)
        val tempRaw = (((frame[4].toInt() and 0xFF) shl 8) or (frame[5].toInt() and 0xFF)).toShort().toInt()
        val secs = ((((frame[10].toInt() and 0xFF).toLong() shl 24) or
            ((frame[11].toInt() and 0xFF).toLong() shl 16) or
            ((frame[12].toInt() and 0xFF).toLong() shl 8) or
            (frame[13].toInt() and 0xFF).toLong()) / 10L)
        val parts = ArrayList<String>(3)
        if (mv > 0) parts += "$mv mV"
        if (tempRaw != -32768) parts += "%.1f°C".format(java.util.Locale.US, tempRaw / 256.0)
        if (secs > 0) parts += "up ${secs / 86400}d ${(secs % 86400) / 3600}h"
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** Proximity-pairing model IDs (big-endian as they appear in the payload). Best-effort. */
    private val APPLE_AUDIO_MODELS = mapOf(
        0x0220 to "AirPods", 0x0F20 to "AirPods (2nd gen)", 0x1320 to "AirPods (3rd gen)",
        0x0E20 to "AirPods Pro", 0x1420 to "AirPods Pro (2nd gen)", 0x2420 to "AirPods Pro (2nd gen, USB-C)",
        0x0A20 to "AirPods Max", 0x0320 to "Powerbeats3", 0x0B20 to "Powerbeats Pro",
        0x0C20 to "Beats Solo Pro", 0x1120 to "Beats Studio Buds", 0x1020 to "Beats Flex",
        0x0520 to "BeatsX", 0x0620 to "Beats Solo3", 0x0920 to "Beats Studio3",
        0x1720 to "Beats Studio Pro", 0x1220 to "Beats Fit Pro", 0x1620 to "Beats Studio Buds+",
    )

    // ---- Microsoft ----

    private fun microsoft(data: ByteArray): Fingerprint? {
        if (data.isEmpty()) return null
        return when (data[0].toInt() and 0xFF) {
            0x01 -> { // Connected Devices Platform beacon
                if (data.size < 2) return null
                val type = data[1].toInt() and 0x1F
                val (kind, model) = CDP_TYPES[type] ?: return Fingerprint(
                    DeviceKind.COMPUTER, "Windows device", "Microsoft CDP beacon type $type", "Microsoft",
                )
                Fingerprint(kind, model, "Microsoft CDP beacon", "Microsoft")
            }
            // Swift Pair is broadcast by third-party headsets/mice/keyboards too — do not force brand = "Microsoft".
            0x03 -> Fingerprint(DeviceKind.UNKNOWN, "Swift Pair accessory (pairing mode)", "Microsoft Swift Pair")
            else -> null
        }
    }

    private val CDP_TYPES = mapOf(
        1 to (DeviceKind.TV_MEDIA to "Xbox"),
        6 to (DeviceKind.PHONE to "iPhone"),
        7 to (DeviceKind.PHONE to "iPad"),
        8 to (DeviceKind.PHONE to "Android device"),
        9 to (DeviceKind.COMPUTER to "Windows desktop"),
        11 to (DeviceKind.PHONE to "Windows phone"),
        12 to (DeviceKind.COMPUTER to "Linux device"),
        13 to (DeviceKind.SMART_HOME to "Windows IoT"),
        14 to (DeviceKind.COMPUTER to "Surface Hub"),
        15 to (DeviceKind.COMPUTER to "Windows laptop"),
        16 to (DeviceKind.PHONE to "Windows tablet"),
    )

    // ---- Beacons / Fast Pair / services ----

    private fun beacon(adv: BleAdvertisement): Fingerprint? {
        adv.manufacturerData.values.firstOrNull { it.size >= 2 && (it[0].toInt() and 0xFF) == 0xBE && (it[1].toInt() and 0xFF) == 0xAC }
            ?.let { d ->
                val tx = if (d.size >= 23) " · TX1m ${d[22].toInt()} dBm" else ""
                val idPrefix = if (d.size >= 22) " · ID ${Hex.upper(d.copyOfRange(2, 10))}…" else ""
                return Fingerprint(DeviceKind.BEACON, "AltBeacon", "AltBeacon frame$idPrefix$tx")
            }
        // iBeacon layout (02 15 + UUID/major/minor/TX) under a non-Apple company: generic beacon
        // modules, and cheap clones that write Apple's ID byte-swapped (0x4C00).
        adv.manufacturerData.entries.firstOrNull { (_, d) -> d.size >= 23 && (d[0].toInt() and 0xFF) == 0x02 && (d[1].toInt() and 0xFF) == 0x15 }
            ?.let { (company, d) ->
                val uuidHex = Hex.upper(d.copyOfRange(2, 18))
                val major = ((d[18].toInt() and 0xFF) shl 8) or (d[19].toInt() and 0xFF)
                val minor = ((d[20].toInt() and 0xFF) shl 8) or (d[21].toInt() and 0xFF)
                DeviceDb.iBeacon(uuidHex)?.let { m ->
                    return Fingerprint(m.kind, m.name, "${m.name} iBeacon (company 0x%04X) · major $major minor $minor".format(company), m.brand)
                }
                val maker = if (company == 0x4C00) null else VendorDb.company(company)
                return Fingerprint(
                    DeviceKind.BEACON,
                    if (company == 0x4C00) "iBeacon clone" else "iBeacon-format beacon",
                    (if (company == 0x4C00) "iBeacon frame with Apple's company ID byte-swapped (0x4C00) — non-Apple clone"
                    else "iBeacon frame under company 0x%04X".format(company) + (maker?.let { " ($it)" } ?: "")) +
                        " · major $major minor $minor",
                    maker,
                )
            }
        adv.serviceData16[0xFEAA]?.let { frame ->
            val f = frame.firstOrNull()?.toInt()?.and(0xFF) ?: return null
            val (label, extra) = when (f) {
                0x00 -> "Eddystone-UID" to null
                0x10 -> "Eddystone-URL" to decodeEddystoneUrl(frame)?.let { " · $it" }
                0x20 -> "Eddystone-TLM" to decodeEddystoneTlm(frame)?.let { " · $it" }
                0x30 -> "Eddystone-EID" to null
                else -> return null // 0x40/0x41 = Google Find My Device: the tracker parser owns that
            }
            return Fingerprint(DeviceKind.BEACON, label, "Eddystone frame 0x%02X".format(f) + (extra ?: ""))
        }
        if (0xFE9A in adv.serviceUuids16) return Fingerprint(DeviceKind.BEACON, "Estimote beacon", "service 0xFE9A")
        return null
    }

    private fun fastPair(adv: BleAdvertisement): Fingerprint? {
        val data = adv.serviceData16[0xFE2C] ?: return if (0xFE2C in adv.serviceUuids16)
            Fingerprint(DeviceKind.AUDIO, "Fast Pair accessory", "Google Fast Pair service") else null
        val modelId = if (data.size == 3)
            ((data[0].toInt() and 0xFF) shl 16) or ((data[1].toInt() and 0xFF) shl 8) or (data[2].toInt() and 0xFF)
        else null
        modelId?.let { DeviceDb.fastPairModel(it) }?.let { m ->
            return Fingerprint(m.kind, m.name, "Google Fast Pair model %06X".format(modelId), m.brand)
        }
        // Fast Pair is overwhelmingly earbuds/headphones/speakers; other kinds advertise an Appearance.
        val bat = decodeFastPairBattery(data)
        return Fingerprint(
            DeviceKind.AUDIO, "Fast Pair accessory" + (modelId?.let { " (model %06X)".format(it) } ?: ""),
            "Google Fast Pair service data" + (if (modelId != null) " — discoverable" else "") + (bat?.let { " · $it" } ?: ""),
        )
    }

    /**
     * Google member-service frames (0xFEF3, 0xFCF1, 0xFE9F) are sent by Android phones and Google
     * hardware alike; Google does not publish their layout, so only the owner is claimed.
     */
    private fun google(adv: BleAdvertisement): Fingerprint? {
        val uuid = GOOGLE_SERVICES.firstOrNull { it in adv.serviceUuids16 || it in adv.serviceData16 } ?: return null
        return Fingerprint(
            if (dualMode(adv)) DeviceKind.PHONE else DeviceKind.UNKNOWN, "Google / Android device",
            "Google service 0x%04X (Android / Google hardware; layout unpublished)".format(uuid) +
                if (dualMode(adv)) " · dual-mode radio flags" else "",
            "Google",
        )
    }

    private val GOOGLE_SERVICES = listOf(
        0xFEF3, 0xFEF4, 0xFCF1, 0xFE9F, 0xFED8,
        0xFC29, 0xFC3E, 0xFC56, 0xFC73, 0xFCB1, 0xFCCF, 0xFD36, 0xFD87, 0xFD8C, 0xFD96,
        0xFDE2, 0xFDF0, 0xFE19, 0xFE26, 0xFE27, 0xFE50, 0xFE55, 0xFE56,
    )

    /** Companies whose adverts identify a product line even without a decoded model. */
    private fun companyModel(adv: BleAdvertisement): Fingerprint? {
        val hpService = HP_SERVICES.firstOrNull { it in adv.serviceUuids16 || it in adv.serviceData16 }
        if (0x0065 in adv.manufacturerData || hpService != null) return Fingerprint(
            DeviceKind.SMART_HOME, "HP printer / PC",
            "HP company 0x0065" + (hpService?.let { " · HP service 0x%04X".format(it) } ?: "") + " (HP Smart setup beacon)", "HP",
        )
        adv.manufacturerData.keys.firstNotNullOfOrNull { COMPANY_MODELS[it] }?.let { (kind, model) ->
            val id = adv.manufacturerData.keys.first { it in COMPANY_MODELS }
            return Fingerprint(kind, model, "company 0x%04X".format(id) + (VendorDb.company(id)?.let { " ($it)" } ?: ""))
        }
        for (id in adv.manufacturerData.keys) {
            val m = DeviceDb.sigCompany(id) ?: continue
            return Fingerprint(
                m.kind, m.name,
                "company 0x%04X".format(id) + (VendorDb.company(id)?.let { " ($it)" } ?: ""),
                m.brand,
            )
        }
        return null
    }

    private val HP_SERVICES = listOf(0xFDF7, 0xFE78, 0xFCA4, 0xFC4C, 0xFCC3, 0xFDB4)

    private val COMPANY_MODELS = mapOf(
        // Smart home, HVAC & environmental sensors
        0x0499 to (DeviceKind.SMART_HOME to "Ruuvi sensor tag"),
        0x038F to (DeviceKind.SMART_HOME to "Xiaomi device"),
        0x0969 to (DeviceKind.SMART_HOME to "Woan / SwitchBot device"),
        0x07D0 to (DeviceKind.SMART_HOME to "Tuya smart-home device"),
        0x07D6 to (DeviceKind.SMART_HOME to "ecobee smart thermostat"),
        0x01B5 to (DeviceKind.SMART_HOME to "Google Nest device"),
        0x0600 to (DeviceKind.SMART_HOME to "iRobot vacuum"),
        0x0BA9 to (DeviceKind.SMART_HOME to "Shelly smart-home device"),
        0x0A12 to (DeviceKind.SMART_HOME to "Dyson appliance"),
        0x0155 to (DeviceKind.SMART_HOME to "Netatmo weather / thermostat"),
        0x00CE to (DeviceKind.SMART_HOME to "Eve Systems HomeKit accessory"),
        0x0334 to (DeviceKind.SMART_HOME to "Airthings air-quality monitor"),
        0x0C7C to (DeviceKind.SMART_HOME to "Mopeka tank level sensor"),
        0x0955 to (DeviceKind.SMART_HOME to "Breville appliance"),
        0x0E65 to (DeviceKind.SMART_HOME to "Daikin air conditioner"),
        0x0014 to (DeviceKind.SMART_HOME to "Mitsubishi Electric air conditioner"),
        0x02EA to (DeviceKind.SMART_HOME to "Fujitsu air conditioner"),
        0x0C81 to (DeviceKind.SMART_HOME to "Carrier air conditioner"),
        0x0D23 to (DeviceKind.SMART_HOME to "Gree air conditioner"),
        0x05C8 to (DeviceKind.SMART_HOME to "Somfy motorised blinds"),
        0x0BE6 to (DeviceKind.SMART_HOME to "Puratap water filter sensor"),
        0x0E12 to (DeviceKind.SMART_HOME to "Clever Logger temperature sensor"),
        0x104E to (DeviceKind.SMART_HOME to "LSC Control lighting controller"),
        // Household appliances, kitchen, HVAC, lighting, blinds, garden/pool, pet, baby & bedding
        0x0BC1 to (DeviceKind.SMART_HOME to "Miele smart appliance"),
        0x01CF to (DeviceKind.SMART_HOME to "BSH (Bosch / Siemens) appliance"),
        0x0705 to (DeviceKind.SMART_HOME to "Electrolux / Westinghouse appliance"),
        0x0DB2 to (DeviceKind.SMART_HOME to "Whirlpool / KitchenAid appliance"),
        0x0929 to (DeviceKind.SMART_HOME to "Haier / Fisher & Paykel appliance"),
        0x10D9 to (DeviceKind.SMART_HOME to "Liebherr smart fridge / freezer"),
        0x0C4F to (DeviceKind.SMART_HOME to "SharkNinja appliance / vacuum"),
        0x086E to (DeviceKind.SMART_HOME to "Vorwerk Thermomix / Kobold"),
        0x0225 to (DeviceKind.SMART_HOME to "Nespresso smart coffee machine"),
        0x0C25 to (DeviceKind.SMART_HOME to "JURA espresso machine"),
        0x0DF2 to (DeviceKind.SMART_HOME to "Weber smart BBQ / Connect"),
        0x037B to (DeviceKind.SMART_HOME to "MEATER wireless meat thermometer"),
        0x05D0 to (DeviceKind.SMART_HOME to "Anova sous-vide cooker"),
        0x03F1 to (DeviceKind.SMART_HOME to "Hestan Cue smart cookware"),
        0x0D50 to (DeviceKind.SMART_HOME to "Fotile kitchen rangehood / cooktop"),
        0x02B9 to (DeviceKind.SMART_HOME to "Rinnai hot water / aircon"),
        0x0C56 to (DeviceKind.SMART_HOME to "Rheem hot water system"),
        0x06A8 to (DeviceKind.SMART_HOME to "Midea smart aircon / appliance"),
        0x0B01 to (DeviceKind.SMART_HOME to "Resideo / Honeywell Home thermostat"),
        0x060A to (DeviceKind.SMART_HOME to "IQAir air purifier / monitor"),
        0x060E to (DeviceKind.SMART_HOME to "Blueair smart air purifier"),
        0x060F to (DeviceKind.SMART_HOME to "Signify / Philips Hue lighting"),
        0x080B to (DeviceKind.SMART_HOME to "Nanoleaf smart lighting"),
        0x0B27 to (DeviceKind.SMART_HOME to "Aqara / Lumi smart home device"),
        0x0820 to (DeviceKind.SMART_HOME to "Brilliant smart wall controller"),
        0x04DE to (DeviceKind.SMART_HOME to "Lutron smart dimmer / blinds"),
        0x05BC to (DeviceKind.SMART_HOME to "Leviton smart switch / outlet"),
        0x0819 to (DeviceKind.SMART_HOME to "Hunter Douglas smart blinds"),
        0x0FBB to (DeviceKind.SMART_HOME to "Rollease Acmeda smart blinds"),
        0x0F4E to (DeviceKind.SMART_HOME to "Dooya motorised blinds"),
        0x0596 to (DeviceKind.SMART_HOME to "My Smart Blinds"),
        0x06E7 to (DeviceKind.SMART_HOME to "VELUX smart roof window / blind"),
        0x050C to (DeviceKind.SMART_HOME to "OSRAM smart lighting"),
        0x052E to (DeviceKind.SMART_HOME to "LEDVANCE smart lighting"),
        0x08B4 to (DeviceKind.SMART_HOME to "Sengled smart light bulb"),
        0x03C3 to (DeviceKind.SMART_HOME to "Casambi BLE mesh lighting"),
        0x0527 to (DeviceKind.SMART_HOME to "JUNG smart wall switch"),
        0x0584 to (DeviceKind.SMART_HOME to "Gira smart wall switch"),
        0x04BA to (DeviceKind.SMART_HOME to "Crestron home automation"),
        0x01D9 to (DeviceKind.SMART_HOME to "Savant smart home controller"),
        0x0346 to (DeviceKind.SMART_HOME to "Acuity Brands smart lighting"),
        0x07A5 to (DeviceKind.SMART_HOME to "RAB smart lighting"),
        0x0539 to (DeviceKind.SMART_HOME to "OPPLE smart lighting"),
        0x0374 to (DeviceKind.SMART_HOME to "Holman AU smart garden tap / weather"),
        0x0D1B to (DeviceKind.SMART_HOME to "Rachio smart sprinkler"),
        0x0D95 to (DeviceKind.SMART_HOME to "Hunter Hydrawise irrigation"),
        0x0893 to (DeviceKind.SMART_HOME to "Maytronics Dolphin pool cleaner"),
        0x0CEA to (DeviceKind.SMART_HOME to "Hayward smart pool controller"),
        0x0C0A to (DeviceKind.SMART_HOME to "Whisker Litter-Robot"),
        0x01FE to (DeviceKind.SMART_HOME to "PetSafe smart pet feeder / door"),
        0x0236 to (DeviceKind.SMART_HOME to "PitPat pet activity collar"),
        0x1147 to (DeviceKind.SMART_HOME to "Purina Petivity smart pet monitor"),
        0x05DC to (DeviceKind.SMART_HOME to "Petronics robotic pet toy"),
        0x01CB to (DeviceKind.SMART_HOME to "Fetch My Pet smart collar"),
        0x0A69 to (DeviceKind.SMART_HOME to "Happiest Baby SNOO bassinet"),
        0x0434 to (DeviceKind.SMART_HOME to "Hatch Baby Rest sound machine"),
        0x1142 to (DeviceKind.SMART_HOME to "Eight Sleep Pod smart mattress"),
        0x10CF to (DeviceKind.SMART_HOME to "Tempur-Pedic smart bed"),
        0x00A4 to (DeviceKind.SMART_HOME to "LINAK adjustable bed / desk"),
        0x066B to (DeviceKind.SMART_HOME to "DewertOkin adjustable bed"),
        0x0A8F to (DeviceKind.SMART_HOME to "TOTO Washlet smart toilet"),
        0x0594 to (DeviceKind.SMART_HOME to "Kohler smart bathroom fixture"),
        0x038A to (DeviceKind.SMART_HOME to "Kohler Mira digital shower"),
        0x0DF5 to (DeviceKind.SMART_HOME to "Delta Faucet smart tap"),
        0x0792 to (DeviceKind.SMART_HOME to "Cricut smart craft cutter"),
        0x0755 to (DeviceKind.COMPUTER to "Brother printer / sewing machine"),
        0x0040 to (DeviceKind.COMPUTER to "Epson printer / projector"),
        0x01A9 to (DeviceKind.COMPUTER to "Canon printer / camera"),
        0x025D to (DeviceKind.COMPUTER to "Lexmark printer"),
        0x065F to (DeviceKind.COMPUTER to "Ricoh printer / copier"),
        0x05ED to (DeviceKind.COMPUTER to "Fuji Xerox printer"),
        0x0867 to (DeviceKind.COMPUTER to "Western Digital storage / NAS"),
        0x094F to (DeviceKind.NETWORK to "MikroTik router / AP"),
        0x001F to (DeviceKind.NETWORK to "AVM FRITZ!Box router"),
        0x0FA6 to (DeviceKind.COMPUTER to "Ugreen NAS / charging hub"),
        0x03A6 to (DeviceKind.HEALTH to "Medela smart breast pump"),
        0x0538 to (DeviceKind.HEALTH to "Medela smart breast pump"),
        0x01DD to (DeviceKind.HEALTH to "Philips Sonicare / personal care"),
        0x01A5 to (DeviceKind.WEARABLE to "iFIT / NordicTrack fitness"),
        0x0689 to (DeviceKind.WEARABLE to "Tacx smart bike trainer"),
        0x0A2A to (DeviceKind.AUDIO to "Yamaha AV / MusicCast speaker"),
        0x062F to (DeviceKind.AUDIO to "Onkyo AV receiver"),
        0x0150 to (DeviceKind.AUDIO to "Pioneer home audio"),
        0x07FA to (DeviceKind.AUDIO to "Klipsch home speaker / soundbar"),
        0x0258 to (DeviceKind.AUDIO to "Devialet wireless speaker"),
        0x014A to (DeviceKind.AUDIO to "Tivoli Audio home radio"),
        0x0E59 to (DeviceKind.TV_MEDIA to "Loewe smart TV"),
        0x0381 to (DeviceKind.TV_MEDIA to "Sharp TV / appliance"),
        0x003A to (DeviceKind.TV_MEDIA to "Panasonic TV / appliance"),
        0x0004 to (DeviceKind.TV_MEDIA to "Toshiba TV / appliance"),
        0x0BC6 to (DeviceKind.TV_MEDIA to "TCL smart TV / appliance"),
        // Locks & physical access control
        0x0878 to (DeviceKind.LOCK to "Chamberlain / Merlin myQ garage"),
        0x012E to (DeviceKind.LOCK to "ASSA ABLOY / Lockwood smart lock"),
        0x0124 to (DeviceKind.LOCK to "HID Global access control"),
        0x0BDE to (DeviceKind.LOCK to "Yale smart lock"),
        0x01D1 to (DeviceKind.LOCK to "August smart lock"),
        0x013B to (DeviceKind.LOCK to "Schlage / Allegion smart lock"),
        0x0199 to (DeviceKind.LOCK to "SALTO electronic lock"),
        0x014B to (DeviceKind.LOCK to "Master Lock Bluetooth padlock"),
        0x0196 to (DeviceKind.LOCK to "Paxton access control"),
        0x0C64 to (DeviceKind.LOCK to "dormakaba electronic lock"),
        0x0725 to (DeviceKind.LOCK to "Tedee smart lock"),
        0x05BA to (DeviceKind.LOCK to "igloohome smart lock"),
        0x015E to (DeviceKind.LOCK to "Kevo / UniKey smart lock"),
        0x0AB3 to (DeviceKind.LOCK to "Inner Range access control"),
        0x03C9 to (DeviceKind.LOCK to "Gallagher security access reader"),
        0x10A3 to (DeviceKind.LOCK to "BQT Solutions access reader"),
        0x0E62 to (DeviceKind.LOCK to "Goki smart lock"),
        0x0A5B to (DeviceKind.LOCK to "LEGIC access credential reader"),
        // Solar, 4WD battery, smart meters & EV chargers
        0x02E1 to (DeviceKind.ENERGY to "Victron solar / battery device"),
        0x0B2D to (DeviceKind.ENERGY to "REDARC 4WD / caravan power system"),
        0x051F to (DeviceKind.ENERGY to "BMPRO / Setec caravan power system"),
        0x0EC4 to (DeviceKind.ENERGY to "Pacific Marine Batteries BMS"),
        0x07F1 to (DeviceKind.ENERGY to "Zimi Powermesh smart switch"),
        0x0AA8 to (DeviceKind.ENERGY to "Zencontrol lighting controller"),
        0x02B6 to (DeviceKind.ENERGY to "Schneider Electric / Clipsal Wiser"),
        0x0586 to (DeviceKind.ENERGY to "Legrand / HPM electrical device"),
        0x0506 to (DeviceKind.ENERGY to "Hager electrical device"),
        0x0D93 to (DeviceKind.ENERGY to "Hager electrical device"),
        0x06BD to (DeviceKind.ENERGY to "ABB solar / EV / industrial"),
        0x082E to (DeviceKind.ENERGY to "ABB solar / EV / industrial"),
        0x08B7 to (DeviceKind.ENERGY to "ABB solar / EV / industrial"),
        0x022E to (DeviceKind.ENERGY to "Siemens energy / building controller"),
        0x097B to (DeviceKind.ENERGY to "CTEK battery / EV charger"),
        0x01F2 to (DeviceKind.ENERGY to "Itron utility smart meter"),
        0x0D32 to (DeviceKind.ENERGY to "Badger Meter smart water meter"),
        0x0C2E to (DeviceKind.ENERGY to "Easee EV charger"),
        0x0A7E to (DeviceKind.ENERGY to "Keba EV charger"),
        0x0C60 to (DeviceKind.ENERGY to "Keba EV charger"),
        0x0A79 to (DeviceKind.ENERGY to "Webasto EV charger / heater"),
        0x0B91 to (DeviceKind.ENERGY to "Alfen EV charger"),
        // Retail, EFTPOS & electronic shelf labels
        0x0AEB to (DeviceKind.RETAIL_POS to "Square / Block POS reader"),
        0x0200 to (DeviceKind.RETAIL_POS to "Verifone EFTPOS terminal"),
        0x01F1 to (DeviceKind.RETAIL_POS to "Zebra commercial scanner / printer"),
        0x0D07 to (DeviceKind.RETAIL_POS to "Datalogic barcode scanner"),
        0x0D08 to (DeviceKind.RETAIL_POS to "Datalogic barcode scanner"),
        0x01B0 to (DeviceKind.RETAIL_POS to "Star Micronics POS printer"),
        0x0A23 to (DeviceKind.RETAIL_POS to "BIXOLON POS printer"),
        0x0A89 to (DeviceKind.RETAIL_POS to "VusionGroup electronic shelf label"),
        0x0B6D to (DeviceKind.RETAIL_POS to "SoluM electronic shelf label"),
        0x0CBD to (DeviceKind.RETAIL_POS to "Pricer electronic shelf label"),
        0x0F9B to (DeviceKind.RETAIL_POS to "Hanshow electronic shelf label"),
        0x0500 to (DeviceKind.RETAIL_POS to "Wiliot IoT retail pixel"),
        0x0ADB to (DeviceKind.RETAIL_POS to "Reelables smart shipping label"),
        0x0E4F to (DeviceKind.RETAIL_POS to "eBet venue gaming terminal"),
        // Power tools, trade instruments & industrial
        0x0165 to (DeviceKind.TOOL to "Milwaukee ONE-KEY power tool"),
        0x02C3 to (DeviceKind.TOOL to "TTI / Ryobi / AEG power tool"),
        0x00FE to (DeviceKind.TOOL to "DeWalt / Stanley Black & Decker tool"),
        0x0643 to (DeviceKind.TOOL to "Makita power tool"),
        0x030C to (DeviceKind.TOOL to "Hilti construction tool"),
        0x1114 to (DeviceKind.TOOL to "Metabo power tool"),
        0x03DD to (DeviceKind.TOOL to "Stihl outdoor power equipment"),
        0x0426 to (DeviceKind.TOOL to "Husqvarna outdoor equipment"),
        0x07E2 to (DeviceKind.TOOL to "Kärcher cleaning equipment"),
        0x025E to (DeviceKind.TOOL to "Fluke test instrument"),
        0x0D84 to (DeviceKind.TOOL to "Testo HVAC / trade instrument"),
        0x0D09 to (DeviceKind.TOOL to "Leica Geosystems laser / survey"),
        0x03FD to (DeviceKind.TOOL to "Trimble survey / GNSS tool"),
        0x008B to (DeviceKind.TOOL to "Topcon survey / construction tool"),
        0x07DF to (DeviceKind.TOOL to "Snap-on diagnostic / torque tool"),
        0x01DE to (DeviceKind.TOOL to "Minelab metal detector"),
        0x0A71 to (DeviceKind.TOOL to "Senquip mining / industrial telemetry"),
        0x0B61 to (DeviceKind.TOOL to "Sentek agriculture sensor"),
        // Wearables & smart glasses
        0x0087 to (DeviceKind.WEARABLE to "Garmin wearable"),
        0x0157 to (DeviceKind.WEARABLE to "Huami / Amazfit wearable"),
        0x006B to (DeviceKind.WEARABLE to "Polar fitness wearable"),
        0x02B2 to (DeviceKind.WEARABLE to "Oura smart ring"),
        0x0D0F to (DeviceKind.WEARABLE to "Timebirds workout timer"),
        0x0D53 to (DeviceKind.CAMERA_IOT to "Ray-Ban / Oakley Meta glasses"),
        0x0FB2 to (DeviceKind.CAMERA_IOT to "PLAUD Note / NotePin AI recorder"),
        0x10F9 to (DeviceKind.WEARABLE to "Even Realities smart glasses"),
        0x112B to (DeviceKind.WEARABLE to "IXI Eyewear smart glasses"),
        0x03C2 to (DeviceKind.CAMERA_IOT to "Snap Spectacles glasses"),
        0x060C to (DeviceKind.WEARABLE to "Vuzix smart glasses"),
        // Drones
        0x09F3 to (DeviceKind.DRONE to "HoverAir autonomous camera drone"),
        // Audio
        0x012D to (DeviceKind.UNKNOWN to "Sony device"),
        0x009E to (DeviceKind.AUDIO to "Bose audio"),
        0x0057 to (DeviceKind.AUDIO to "Harman / JBL audio"),
        0x05A7 to (DeviceKind.AUDIO to "Sonos speaker"),
        0x0494 to (DeviceKind.AUDIO to "Sennheiser audio"),
        0x0A7D to (DeviceKind.AUDIO to "RØDE microphone / audio"),
        0x0533 to (DeviceKind.AUDIO to "Nura headphones"),
        0x043F to (DeviceKind.AUDIO to "Tentacle Sync pocket audio recorder"),
        0x0EBE to (DeviceKind.AUDIO to "Deity wireless mic / recorder"),
        0x0B38 to (DeviceKind.AUDIO to "Wisycom RF wireless bodypack mic"),
        0x0C77 to (DeviceKind.AUDIO to "TEAC / Tascam audio recorder"),
        // Input & maker boards
        0x01DA to (DeviceKind.INPUT to "Logitech peripheral"),
        0x0822 to (DeviceKind.UNKNOWN to "Adafruit maker board"),
        0x0E29 to (DeviceKind.ATTACK_TOOL to "Flipper Zero"),
        // Health & medical
        0x020E to (DeviceKind.HEALTH to "Omron health monitor"),
        0x02D5 to (DeviceKind.HEALTH to "Omron health monitor"),
        0x038D to (DeviceKind.HEALTH to "ResMed CPAP device"),
        0x059F to (DeviceKind.HEALTH to "Fisher & Paykel Healthcare medical"),
        0x01BB to (DeviceKind.HEALTH to "Cochlear implant processor"),
        0x0497 to (DeviceKind.HEALTH to "Cochlear implant processor"),
        0x09F2 to (DeviceKind.HEALTH to "Audeara hearing headphones"),
        0x05A2 to (DeviceKind.HEALTH to "Adherium Hailie inhaler sensor"),
        0x06D6 to (DeviceKind.HEALTH to "JCT Healthcare medical system"),
        0x0A81 to (DeviceKind.HEALTH to "Universal Biosensors medical meter"),
        0x00D0 to (DeviceKind.HEALTH to "Dexcom continuous glucose monitor"),
        0x03BB to (DeviceKind.HEALTH to "Abbott FreeStyle Libre CGM"),
        0x03C5 to (DeviceKind.HEALTH to "Abbott medical sensor"),
        0x01F9 to (DeviceKind.HEALTH to "Medtronic insulin pump / CGM"),
        0x0360 to (DeviceKind.HEALTH to "Insulet Omnipod insulin pump"),
        0x059D to (DeviceKind.HEALTH to "Tandem Diabetes insulin pump"),
        0x0089 to (DeviceKind.HEALTH to "GN Hearing / Jabra hearing aid"),
        0x0067 to (DeviceKind.HEALTH to "GN Hearing / ReSound hearing aid"),
        0x0282 to (DeviceKind.HEALTH to "Sonova / Phonak hearing aid"),
        0x0BA3 to (DeviceKind.HEALTH to "Sonova / Phonak hearing aid"),
        0x0107 to (DeviceKind.HEALTH to "Demant / Oticon hearing aid"),
        0x112E to (DeviceKind.HEALTH to "Demant / Oticon hearing aid"),
        0x01E0 to (DeviceKind.HEALTH to "WS Audiology / Signia hearing aid"),
        0x0295 to (DeviceKind.HEALTH to "Sivantos / Signia hearing aid"),
        0x001B to (DeviceKind.HEALTH to "Signia hearing aid"),
        0x00BA to (DeviceKind.HEALTH to "Starkey hearing aid"),
        0x0611 to (DeviceKind.HEALTH to "Beurer health monitor"),
        0x0243 to (DeviceKind.HEALTH to "Masimo pulse oximeter"),
        0x03FF to (DeviceKind.HEALTH to "Withings health monitor"),
        0x0170 to (DeviceKind.HEALTH to "Roche Accu-Chek glucose meter"),
        0x0069 to (DeviceKind.HEALTH to "A&D Medical blood-pressure monitor"),
        0x0F02 to (DeviceKind.HEALTH to "GE HealthCare medical monitor"),
        0x0C94 to (DeviceKind.HEALTH to "Baxter medical device"),
        0x0E2E to (DeviceKind.HEALTH to "Nihon Kohden patient monitor"),
        0x00DC to (DeviceKind.HEALTH to "Oral-B smart toothbrush"),
        // Cameras, dashcams, thermal & covert sensors
        0x02F2 to (DeviceKind.CAMERA_IOT to "GoPro action camera"),
        0x10D7 to (DeviceKind.CAMERA_IOT to "Insta360 camera"),
        0x0909 to (DeviceKind.CAMERA_IOT to "70mai dashcam"),
        0x0A65 to (DeviceKind.CAMERA_IOT to "Lytx DriveCam AI dashcam"),
        0x0862 to (DeviceKind.CAMERA_IOT to "SmartDrive fleet dashcam"),
        0x04EB to (DeviceKind.CAMERA_IOT to "DoorBird IP video intercom"),
        0x07B3 to (DeviceKind.CAMERA_IOT to "2N IP video intercom"),
        0x0C20 to (DeviceKind.CAMERA_IOT to "Comelit video door intercom"),
        0x05A1 to (DeviceKind.CAMERA_IOT to "Yi / Kami IP camera"),
        0x09EC to (DeviceKind.CAMERA_IOT to "Yukon / Pulsar thermal optics"),
        0x0B20 to (DeviceKind.CAMERA_IOT to "TKH Security CCTV camera"),
        0x0D5B to (DeviceKind.CAMERA_IOT to "Axis network camera"),
        0x075D to (DeviceKind.CAMERA_IOT to "Rhombus cloud / LPR camera"),
        0x0DE8 to (DeviceKind.CAMERA_IOT to "Vivint security camera / hub"),
        0x06B1 to (DeviceKind.CAMERA_IOT to "SimpliSafe alarm / camera"),
        0x06C1 to (DeviceKind.CAMERA_IOT to "Alarm.com security camera / panel"),
        0x0E9F to (DeviceKind.CAMERA_IOT to "Owlet baby monitor camera"),
        0x0F30 to (DeviceKind.CAMERA_IOT to "Opal smart webcam"),
        0x06EB to (DeviceKind.CAMERA_IOT to "Houston Radar traffic radar"),
        0x0C19 to (DeviceKind.CAMERA_IOT to "Arlo camera"),
        0x0E25 to (DeviceKind.CAMERA_IOT to "Hikvision camera / DVR"),
        0x0870 to (DeviceKind.CAMERA_IOT to "Wyze camera / smart home"),
        0x03D5 to (DeviceKind.CAMERA_IOT to "Wyzelink camera / IoT"),
        // Trackers & beacons
        0x067C to (DeviceKind.TRACKER to "Tile tracker"),
        0x08C3 to (DeviceKind.TRACKER to "Chipolo tracker"),
        0x036D to (DeviceKind.TRACKER to "AirBolt GPS / BLE tracker"),
        0x0A45 to (DeviceKind.TRACKER to "3SI Security covert GPS tracker"),
        0x10B1 to (DeviceKind.TRACKER to "Senops asset tracker"),
        0x00C7 to (DeviceKind.TRACKER to "Quuppa AoA people / asset tracker"),
        0x0757 to (DeviceKind.TRACKER to "ELA Innovation RTLS tracker"),
        0x0859 to (DeviceKind.TRACKER to "BlueUp RTLS / AoA beacon"),
        0x0A62 to (DeviceKind.TRACKER to "MokoSmart BLE tracking beacon"),
        0x0104 to (DeviceKind.TRACKER to "PLUS Location Systems RTLS tracker"),
        0x03A7 to (DeviceKind.TRACKER to "AeroScout enterprise RTLS tag"),
        0x1074 to (DeviceKind.TRACKER to "CenTrak room-level RTLS tag"),
        0x0928 to (DeviceKind.TRACKER to "AiRISTA Flow RTLS tag"),
        0x09AE to (DeviceKind.TRACKER to "Pozyx UWB / BLE RTLS tracker"),
        0x0B16 to (DeviceKind.TRACKER to "Guard RFID security tracker"),
        0x0E1B to (DeviceKind.TRACKER to "Time Location Systems RTLS tag"),
        0x015D to (DeviceKind.BEACON to "Estimote beacon"),
        0x01FD to (DeviceKind.BEACON to "Kontakt.io beacon"),
        0x008C to (DeviceKind.BEACON to "Gimbal proximity beacon"),
        0x0118 to (DeviceKind.BEACON to "Radius Networks beacon"),
        0x0542 to (DeviceKind.BEACON to "Juniper Mist BLE location array"),
        0x06BA to (DeviceKind.BEACON to "Beaconzone BLE beacon"),
        0x06A0 to (DeviceKind.BEACON to "OBIQ Location BLE beacon"),
        0x0C9C to (DeviceKind.BEACON to "Sunstone-RTLS UWB tracker"),
        0x0639 to (DeviceKind.BEACON to "Minew BLE beacon / tag"),
        0x0F7E to (DeviceKind.BEACON to "Holyiot BLE beacon / tag"),
        0x0A2D to (DeviceKind.UNKNOWN to "Feasycom Bluetooth serial module"),
        // Vehicles, marine, bikes & TPMS
        0x022B to (DeviceKind.VEHICLE to "Tesla vehicle"),
        0x0723 to (DeviceKind.VEHICLE to "Ford vehicle"),
        0x0977 to (DeviceKind.VEHICLE to "Toyota / Lexus vehicle"),
        0x05EB to (DeviceKind.VEHICLE to "BMW vehicle"),
        0x011F to (DeviceKind.VEHICLE to "Volkswagen vehicle"),
        0x010E to (DeviceKind.VEHICLE to "Audi vehicle"),
        0x017C to (DeviceKind.VEHICLE to "Mercedes-Benz vehicle"),
        0x0915 to (DeviceKind.VEHICLE to "Honda / Acura vehicle"),
        0x0826 to (DeviceKind.VEHICLE to "Hyundai / Genesis vehicle"),
        0x0BA6 to (DeviceKind.VEHICLE to "Nissan / Infiniti vehicle"),
        0x0A10 to (DeviceKind.VEHICLE to "Subaru vehicle"),
        0x0120 to (DeviceKind.VEHICLE to "Porsche vehicle"),
        0x0941 to (DeviceKind.VEHICLE to "Rivian vehicle"),
        0x0C34 to (DeviceKind.VEHICLE to "BYD vehicle"),
        0x020B to (DeviceKind.VEHICLE to "Jaguar Land Rover vehicle"),
        0x0068 to (DeviceKind.VEHICLE to "GM vehicle"),
        0x0D3B to (DeviceKind.VEHICLE to "Lone Star Marine controller"),
        0x0DE0 to (DeviceKind.VEHICLE to "Knog bike light / Scout alarm"),
        0x0601 to (DeviceKind.VEHICLE to "Schrader TPMS tire sensor"),
        0x0B99 to (DeviceKind.VEHICLE to "Goodyear TPMS tire sensor"),
        0x0E32 to (DeviceKind.VEHICLE to "Pacific TPMS tire sensor"),
        0x0127 to (DeviceKind.VEHICLE to "FOBO TPMS tire sensor"),
        0x0BA2 to (DeviceKind.VEHICLE to "TireCheck TPMS tire sensor"),
        // Fleet & public safety
        0x089A to (DeviceKind.FLEET to "Teltonika vehicle GPS tracker"),
        0x0B6B to (DeviceKind.FLEET to "Samsara fleet tracker"),
        0x0275 to (DeviceKind.FLEET to "Geotab fleet tracker"),
        0x0E61 to (DeviceKind.FLEET to "Queclink vehicle GPS tracker"),
        0x0E5F to (DeviceKind.FLEET to "Ruptela vehicle GPS tracker"),
        0x0FC3 to (DeviceKind.FLEET to "Jimi IoT / Concox GPS tracker"),
        0x0FC1 to (DeviceKind.FLEET to "Air Automotive vehicle GPS tracker"),
        0x0128 to (DeviceKind.FLEET to "GPSI Group AU GPS fleet tracker"),
        0x1152 to (DeviceKind.FLEET to "Sfera Telematics vehicle GPS tracker"),
        0x0576 to (DeviceKind.FLEET to "Globalstar / SPOT satellite tracker"),
        0x036E to (DeviceKind.FLEET to "Motive (KeepTruckin) vehicle tracker"),
        0x06DB to (DeviceKind.FLEET to "Automatic Labs OBD-II tracker"),
        0x0BD3 to (DeviceKind.FLEET to "Procon vehicle telematics"),
        0x0019 to (DeviceKind.MILITARY to "Rohde & Schwarz RF monitoring gear"),
        0x0BBE to (DeviceKind.MILITARY to "Saab defense / sensor system"),
        // Military, defence, government & weapon / ballistic optics
        0x025F to (DeviceKind.LAW_ENFORCEMENT to "Yardarm firearm holster telemetry sensor"),
        0x0B17 to (DeviceKind.EMERGENCY to "SIG SAUER BDX firearm optic / rangefinder"),
        0x0AF0 to (DeviceKind.EMERGENCY to "Leupold ballistic optic / rangefinder"),
        0x04CA to (DeviceKind.EMERGENCY to "Steiner-Optik tactical scope / laser optic"),
        0x0308 to (DeviceKind.EMERGENCY to "SureFire tactical weapon light / switch"),
        0x0761 to (DeviceKind.EMERGENCY to "MantisX rail-mounted firearm sensor"),
        0x0F45 to (DeviceKind.EMERGENCY to "Tactica Defense firearm holster / gear"),
        0x00EA to (DeviceKind.EMERGENCY to "Kestrel ballistics weather meter"),
        0x0D46 to (DeviceKind.MILITARY to "Thales Simulation & Training defence gear"),
        0x0ACF to (DeviceKind.MILITARY to "CACI Technologies military / intel RF gear"),
        0x0B47 to (DeviceKind.MILITARY to "Gentex / Ops-Core tactical helmet comms"),
        0x0A51 to (DeviceKind.EMERGENCY to "CSIRO Australian federal research sensor"),
        0x0591 to (DeviceKind.FLEET to "Viasat satellite / vehicle telematics"),
        0x064F to (DeviceKind.FLEET to "Digital Matter GPS / fleet tracker"),
        0x0638 to (DeviceKind.FLEET to "LX Solutions IoT tracker"),
        0x0566 to (DeviceKind.FLEET to "CORE Transport cargo tracker"),
        0x034D to (DeviceKind.LAW_ENFORCEMENT to "Axon / TASER equipment"),
        0x04EC to (DeviceKind.LAW_ENFORCEMENT to "Motorola Solutions radio / camera"),
        0x088F to (DeviceKind.EMERGENCY to "Tait two-way radio"),
        0x104F to (DeviceKind.EMERGENCY to "Safety Lighting Research lightbar"),
        0x0EFA to (DeviceKind.MILITARY to "Sensear tactical comms headset"),
        0x0CCC to (DeviceKind.MILITARY to "Kord Defence tactical controller"),
        0x0A5F to (DeviceKind.EMERGENCY to "Stryker ambulance equipment"),
        0x01CA to (DeviceKind.EMERGENCY to "Laerdal Medical EMS equipment"),
        0x01A4 to (DeviceKind.EMERGENCY to "MSA SCBA / gas detector"),
        0x04BC to (DeviceKind.EMERGENCY to "Dräger SCBA / gas detector"),
        0x0AE9 to (DeviceKind.CAMERA_IOT to "FLIR thermal camera"),
        // Expanded SIG-verified everyday & specialist brands across all categories
        0x0CCB to (DeviceKind.PHONE to "Nothing phone / Ear audio"),
        0x072F to (DeviceKind.PHONE to "OnePlus phone / accessory"),
        0x079A to (DeviceKind.PHONE to "OPPO phone / accessory"),
        0x0837 to (DeviceKind.PHONE to "vivo phone / accessory"),
        0x08A4 to (DeviceKind.PHONE to "Realme phone / accessory"),
        0x027D to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0x09C6 to (DeviceKind.PHONE to "Honor phone / wearable"),
        0x10CA to (DeviceKind.PHONE to "Fairphone smartphone"),
        0x02C5 to (DeviceKind.COMPUTER to "Lenovo PC / tablet"),
        0x041E to (DeviceKind.COMPUTER to "Dell PC / monitor"),
        0x0E41 to (DeviceKind.COMPUTER to "ASUS PC / ROG device"),
        0x10D1 to (DeviceKind.COMPUTER to "Acer PC / accessory"),
        0x0446 to (DeviceKind.NETWORK to "NETGEAR router / mesh AP"),
        0x0BEE to (DeviceKind.NETWORK to "Linksys router / mesh AP"),
        0x021B to (DeviceKind.NETWORK to "Cisco network device"),
        0x0CAC to (DeviceKind.AUDIO to "Shokz bone-conduction headphones"),
        0x0CC2 to (DeviceKind.AUDIO to "Anker / Soundcore audio & power"),
        0x0103 to (DeviceKind.AUDIO to "Bang & Olufsen audio"),
        0x07C9 to (DeviceKind.AUDIO to "Skullcandy headphones / earbuds"),
        0x065A to (DeviceKind.AUDIO to "Marshall headphones / speaker"),
        0x0618 to (DeviceKind.AUDIO to "Audio-Technica headphones / mic"),
        0x07E0 to (DeviceKind.AUDIO to "Edifier headphones / speaker"),
        0x00CC to (DeviceKind.AUDIO to "Beats audio"),
        0x04AD to (DeviceKind.AUDIO to "Shure microphone / audio"),
        0x00D9 to (DeviceKind.AUDIO to "Turtle Beach gaming headset"),
        0x009F to (DeviceKind.WEARABLE to "Suunto sports watch"),
        0x01FC to (DeviceKind.WEARABLE to "Wahoo fitness / bike computer"),
        0x0E7B to (DeviceKind.WEARABLE to "Circular smart ring"),
        0x0768 to (DeviceKind.WEARABLE to "Peloton fitness equipment"),
        0x0364 to (DeviceKind.WEARABLE to "Favero Assioma cycling power meter"),
        0x0A82 to (DeviceKind.INPUT to "Corsair gaming peripheral"),
        0x0111 to (DeviceKind.INPUT to "SteelSeries gaming peripheral"),
        0x068E to (DeviceKind.INPUT to "Razer gaming peripheral"),
        0x055D to (DeviceKind.INPUT to "Valve Steam Deck / controller"),
        0x0553 to (DeviceKind.INPUT to "Nintendo Switch / controller"),
        0x057F to (DeviceKind.INPUT to "SCUF gaming controller"),
        0x07A2 to (DeviceKind.TV_MEDIA to "Roku streaming player / TV"),
        0x0058 to (DeviceKind.TV_MEDIA to "Vizio smart TV / soundbar"),
        0x00C4 to (DeviceKind.TV_MEDIA to "LG smart TV / ThinQ device"),
        0x0B11 to (DeviceKind.SMART_HOME to "ThermoWorks smart thermometer"),
        0x02A6 to (DeviceKind.SMART_HOME to "Bosch smart home / power tool"),
        0x10AA to (DeviceKind.ENERGY to "Sigenergy solar / home battery"),
        0x0F75 to (DeviceKind.HEALTH to "Senseonics Eversense CGM"),
        0x0CDC to (DeviceKind.HEALTH to "Ypsomed insulin pump"),
        0x0356 to (DeviceKind.LOCK to "Kwikset / Spectrum Brands smart lock"),
        0x0721 to (DeviceKind.RETAIL_POS to "Clover POS terminal"),
        0x0695 to (DeviceKind.TOOL to "HiKOKI / Koki power tool"),
        0x04DF to (DeviceKind.TOOL to "Emerson / RIDGID trade tool"),
        0x0F4A to (DeviceKind.VEHICLE to "Mitsubishi Motors vehicle"),
        0x10BC to (DeviceKind.VEHICLE to "Harley-Davidson motorcycle"),
        0x0CA1 to (DeviceKind.VEHICLE to "Yamaha motorcycle / audio"),
        0x1047 to (DeviceKind.VEHICLE to "Yamaha e-bike system"),
        0x0F1F to (DeviceKind.VEHICLE to "Segway / Ninebot e-scooter"),
        0x044A to (DeviceKind.VEHICLE to "Shimano Di2 / STEPS e-bike"),
        0x0933 to (DeviceKind.VEHICLE to "SRAM AXS cycling drivetrain"),
        0x0F68 to (DeviceKind.VEHICLE to "Navico / Lowrance / Simrad marine"),
        0x056F to (DeviceKind.TRACKER to "BikeFinder GPS bike tracker"),
        0x0475 to (DeviceKind.EMERGENCY to "Icom two-way / marine radio"),
    )

    private fun services(uuids: Set<Int>): Fingerprint? {
        for ((uuid, hit) in SERVICE_HINTS) if (uuid in uuids) return Fingerprint(hit.first, hit.second, "service 0x%04X".format(uuid))
        for (uuid in uuids) {
            val m = DeviceDb.sigService16(uuid) ?: continue
            if (m.kind != DeviceKind.UNKNOWN) return Fingerprint(m.kind, m.name, "service 0x%04X".format(uuid), m.brand)
        }
        return null
    }

    private val SERVICE_HINTS = listOf(
        // Attack / research tools
        0x3080 to (DeviceKind.ATTACK_TOOL to "Flipper Zero"),
        0x3081 to (DeviceKind.ATTACK_TOOL to "Flipper Zero"),
        0x3082 to (DeviceKind.ATTACK_TOOL to "Flipper Zero"),
        0x3083 to (DeviceKind.ATTACK_TOOL to "Flipper Zero"),
        // Trackers & unwanted-tracking
        0xFCB2 to (DeviceKind.TRACKER to "Unwanted-tracking (DULT) tag"),
        0xFD44 to (DeviceKind.TRACKER to "Apple Find My accessory"),
        0xFD5A to (DeviceKind.TRACKER to "Samsung SmartTag"),
        0xFD59 to (DeviceKind.TRACKER to "Samsung SmartTag"),
        0xFEED to (DeviceKind.TRACKER to "Tile tracker"),
        0xFEEC to (DeviceKind.TRACKER to "Tile tracker"),
        0xFD84 to (DeviceKind.TRACKER to "Tile tracker"),
        0xFE33 to (DeviceKind.TRACKER to "Chipolo tracker"),
        0xFE65 to (DeviceKind.TRACKER to "Chipolo tracker"),
        0xFA25 to (DeviceKind.TRACKER to "Pebblebee tracker"),
        0xFC27 to (DeviceKind.TRACKER to "Fi / Barking Labs GPS tracker"),
        0xFD03 to (DeviceKind.TRACKER to "Quuppa AoA tracking tag"),
        0xFEC4 to (DeviceKind.TRACKER to "PLUS Location Systems RTLS tag"),
        0xFCE6 to (DeviceKind.TRACKER to "Guard RFID security tracker"),
        0xFC5B to (DeviceKind.TRACKER to "Time Location Systems RTLS tag"),
        0xFC6D to (DeviceKind.FLEET to "Motive (KeepTruckin) vehicle tracker"),
        0xFC70 to (DeviceKind.FLEET to "Motive (KeepTruckin) vehicle tracker"),
        0xFDC5 to (DeviceKind.FLEET to "Automatic Labs OBD-II tracker"),
        0xFEFC to (DeviceKind.BEACON to "Gimbal proximity beacon"),
        0xFEFD to (DeviceKind.BEACON to "Gimbal proximity beacon"),
        0xFE6A to (DeviceKind.BEACON to "Kontakt.io proximity beacon"),
        0xFC58 to (DeviceKind.BEACON to "Minew BLE beacon / tag"),
        0xFDAC to (DeviceKind.AUDIO to "Tentacle Sync pocket audio recorder"),
        // Public safety, cameras & fleet
        0xFC81 to (DeviceKind.LAW_ENFORCEMENT to "Axon equipment"),
        0xFE6B to (DeviceKind.LAW_ENFORCEMENT to "Axon / TASER equipment"),
        0xFE6C to (DeviceKind.LAW_ENFORCEMENT to "Axon / TASER equipment"),
        0xFD8E to (DeviceKind.LAW_ENFORCEMENT to "Motorola Solutions radio / camera"),
        0xFE04 to (DeviceKind.LAW_ENFORCEMENT to "Motorola Solutions radio / camera"),
        0xFE22 to (DeviceKind.EMERGENCY to "ZOLL defibrillator / monitor"),
        0xFE23 to (DeviceKind.EMERGENCY to "ZOLL defibrillator / monitor"),
        0xFC6E to (DeviceKind.EMERGENCY to "Stryker ambulance equipment"),
        0xFCD0 to (DeviceKind.EMERGENCY to "Laerdal Medical EMS equipment"),
        0xFCDA to (DeviceKind.EMERGENCY to "Dräger SCBA / gas detector"),
        0xFCF9 to (DeviceKind.EMERGENCY to "Leupold ballistic optic / rangefinder"),
        0xFCFA to (DeviceKind.EMERGENCY to "Leupold ballistic optic / rangefinder"),
        0xFC2C to (DeviceKind.CAMERA_IOT to "Verkada camera"),
        0xFD3A to (DeviceKind.CAMERA_IOT to "Verkada camera"),
        0xFD3B to (DeviceKind.CAMERA_IOT to "Verkada camera"),
        0xFDA9 to (DeviceKind.CAMERA_IOT to "Rhombus cloud / LPR camera"),
        0xFCE7 to (DeviceKind.CAMERA_IOT to "TKH Security CCTV camera"),
        0xFD7B to (DeviceKind.CAMERA_IOT to "Wyze camera / smart home"),
        0xFEA5 to (DeviceKind.CAMERA_IOT to "GoPro action camera"),
        0xFEA6 to (DeviceKind.CAMERA_IOT to "GoPro action camera"),
        0xFC2D to (DeviceKind.CAMERA_IOT to "Insta360 camera"),
        0xFC2E to (DeviceKind.CAMERA_IOT to "Insta360 camera"),
        0xFC2F to (DeviceKind.CAMERA_IOT to "Insta360 camera"),
        0xFC30 to (DeviceKind.CAMERA_IOT to "Insta360 camera"),
        0xFD4D to (DeviceKind.CAMERA_IOT to "70mai dashcam"),
        0xFD4E to (DeviceKind.CAMERA_IOT to "70mai dashcam"),
        0xFC86 to (DeviceKind.FLEET to "Samsara fleet tracker"),
        0xFC87 to (DeviceKind.FLEET to "Samsara fleet tracker"),
        0xFCE4 to (DeviceKind.FLEET to "Samsara fleet tracker"),
        0xFCE5 to (DeviceKind.FLEET to "Samsara fleet tracker"),
        0xFE9B to (DeviceKind.FLEET to "Samsara fleet tracker"),
        0xFDD4 to (DeviceKind.FLEET to "LX Solutions IoT tracker"),
        0xFE05 to (DeviceKind.FLEET to "CORE Transport cargo tracker"),
        // SDO standards (Matter, FIDO2, UWB, Digital Car Key, Aliro)
        0xFFF6 to (DeviceKind.SMART_HOME to "Matter smart-home device"),
        0xFFF2 to (DeviceKind.LOCK to "Aliro smart lock"),
        0xFFF5 to (DeviceKind.VEHICLE to "Digital car key (CCC)"),
        0xFFF3 to (DeviceKind.TRACKER to "FiRa UWB ranging device"),
        0xFFF4 to (DeviceKind.TRACKER to "FiRa UWB ranging device"),
        0xFFF9 to (DeviceKind.INPUT to "FIDO2 security key"),
        0xFFFD to (DeviceKind.INPUT to "U2F security key"),
        // Locks & physical access control
        0xFCBF to (DeviceKind.LOCK to "ASSA ABLOY smart lock"),
        0xFE24 to (DeviceKind.LOCK to "August / Yale smart lock"),
        0xFCF4 to (DeviceKind.LOCK to "Schlage / Allegion smart lock"),
        0xFE88 to (DeviceKind.LOCK to "SALTO electronic lock"),
        0xFC53 to (DeviceKind.LOCK to "LEGIC access reader"),
        0xFD17 to (DeviceKind.LOCK to "LEGIC access reader"),
        0xFD18 to (DeviceKind.LOCK to "LEGIC access reader"),
        0xFC5A to (DeviceKind.LOCK to "Last Lock smart commercial lock"),
        0xFC5E to (DeviceKind.LOCK to "Kubu smart door lock"),
        0xFCAA to (DeviceKind.LOCK to "Spintly BLE access reader"),
        0xFCBA to (DeviceKind.LOCK to "BlueID mobile access controller"),
        // Solar, 4WD battery, smart meters & EV chargers
        0xFCD7 to (DeviceKind.ENERGY to "PowerPal AU smart energy monitor"),
        0xFE0E to (DeviceKind.ENERGY to "BMPRO / Setec caravan power"),
        0xFD99 to (DeviceKind.ENERGY to "ABB energy / industrial device"),
        0xFE64 to (DeviceKind.ENERGY to "Siemens energy / building controller"),
        0xFC99 to (DeviceKind.ENERGY to "Badger Meter smart water meter"),
        0xFC60 to (DeviceKind.ENERGY to "Ohme EV charger"),
        // Retail, POS & electronic shelf labels
        0x1857 to (DeviceKind.RETAIL_POS to "Electronic shelf label"),
        0xFC44 to (DeviceKind.RETAIL_POS to "Square / Block POS reader"),
        0xFC8C to (DeviceKind.RETAIL_POS to "VusionGroup electronic shelf label"),
        0xFD66 to (DeviceKind.RETAIL_POS to "Zebra commercial scanner / printer"),
        0xFE79 to (DeviceKind.RETAIL_POS to "Zebra commercial scanner / printer"),
        0xFC90 to (DeviceKind.RETAIL_POS to "Wiliot IoT retail pixel"),
        0xFCC6 to (DeviceKind.RETAIL_POS to "Wiliot IoT retail pixel"),
        0xFDAF to (DeviceKind.RETAIL_POS to "Wiliot IoT retail pixel"),
        0xFC3D to (DeviceKind.RETAIL_POS to "Reelables smart shipping label"),
        // Power tools, trade & industrial
        0xFC3F to (DeviceKind.TOOL to "Milwaukee ONE-KEY power tool"),
        0xFDF5 to (DeviceKind.TOOL to "Milwaukee ONE-KEY power tool"),
        0xFC35 to (DeviceKind.TOOL to "Metabo power tool"),
        0xFE43 to (DeviceKind.TOOL to "Stihl outdoor power equipment"),
        0xFD7F to (DeviceKind.TOOL to "Husqvarna outdoor equipment"),
        0xFD85 to (DeviceKind.TOOL to "Husqvarna outdoor equipment"),
        0xFC7B to (DeviceKind.TOOL to "Testo HVAC / trade instrument"),
        0xFC20 to (DeviceKind.TOOL to "PreStartGo fleet / mining tag"),
        // Smart home, HVAC & sensors
        0xFCD2 to (DeviceKind.SMART_HOME to "BTHome sensor"),
        0xFE95 to (DeviceKind.SMART_HOME to "Xiaomi MiBeacon sensor"),
        0xFEAF to (DeviceKind.SMART_HOME to "Google Nest device"),
        0xFEB0 to (DeviceKind.SMART_HOME to "Google Nest device"),
        0xFD50 to (DeviceKind.SMART_HOME to "Tuya smart-home device"),
        0xFE03 to (DeviceKind.SMART_HOME to "Amazon / Alexa device"),
        0xFC34 to (DeviceKind.SMART_HOME to "Mitsubishi Electric HVAC"),
        0xFC45 to (DeviceKind.SMART_HOME to "Mitsubishi Electric HVAC"),
        0xFD24 to (DeviceKind.SMART_HOME to "Midea smart appliance / HVAC"),
        0xFD25 to (DeviceKind.SMART_HOME to "Midea smart appliance / HVAC"),
        0xFD54 to (DeviceKind.SMART_HOME to "Haier / Fisher & Paykel appliance"),
        0xFC76 to (DeviceKind.SMART_HOME to "Weber smart BBQ thermometer"),
        0xFCBB to (DeviceKind.SMART_HOME to "SharkNinja appliance / robot vacuum"),
        0xFC84 to (DeviceKind.SMART_HOME to "Fotile kitchen rangehood / cooktop"),
        0xFD8A to (DeviceKind.SMART_HOME to "Signify / Philips Hue smart light"),
        0xFE0F to (DeviceKind.SMART_HOME to "Philips Hue smart light"),
        0xFE4B to (DeviceKind.SMART_HOME to "Signify / Philips Hue smart light"),
        0xFCB9 to (DeviceKind.SMART_HOME to "Aqara / Lumi smart home sensor"),
        0xFDC0 to (DeviceKind.SMART_HOME to "Hunter Douglas smart blinds"),
        0xFDC1 to (DeviceKind.SMART_HOME to "Hunter Douglas smart blinds"),
        0xFDFF to (DeviceKind.SMART_HOME to "OSRAM smart lighting"),
        0xFE4D to (DeviceKind.SMART_HOME to "Casambi BLE mesh lighting"),
        0xFDC9 to (DeviceKind.SMART_HOME to "Busch-Jaeger smart wall switch"),
        0xFEA8 to (DeviceKind.SMART_HOME to "Savant smart home controller"),
        0xFEA9 to (DeviceKind.SMART_HOME to "Savant smart home controller"),
        0xFE4F to (DeviceKind.SMART_HOME to "Molekule smart air purifier"),
        0xFCA5 to (DeviceKind.SMART_HOME to "Hayward smart pool controller"),
        0xFC1F to (DeviceKind.SMART_HOME to "Eight Sleep Pod smart mattress"),
        0xFCCB to (DeviceKind.SMART_HOME to "TOTO Washlet smart toilet"),
        0xFE07 to (DeviceKind.AUDIO to "Sonos wireless home speaker"),
        0xFE0C to (DeviceKind.HEALTH to "Oral-B smart toothbrush"),
        0xFE0D to (DeviceKind.HEALTH to "Oral-B smart toothbrush"),
        0xFC82 to (DeviceKind.WEARABLE to "Zwift smart indoor bike trainer"),
        0xFC52 to (DeviceKind.TV_MEDIA to "LG TV / ThinQ appliance"),
        0xFC79 to (DeviceKind.TV_MEDIA to "LG TV / ThinQ appliance"),
        0xFD31 to (DeviceKind.TV_MEDIA to "LG TV / ThinQ appliance"),
        0xFD15 to (DeviceKind.TV_MEDIA to "Panasonic TV / appliance"),
        0xFD49 to (DeviceKind.TV_MEDIA to "Panasonic TV / appliance"),
        0xFCBD to (DeviceKind.TV_MEDIA to "Toshiba TV / appliance"),
        // Vehicles, marine & TPMS
        0x1860 to (DeviceKind.VEHICLE to "TPMS tire pressure sensor"),
        0xFE96 to (DeviceKind.VEHICLE to "Tesla vehicle"),
        0xFE97 to (DeviceKind.VEHICLE to "Tesla vehicle"),
        0xFC55 to (DeviceKind.VEHICLE to "BYD vehicle"),
        0xFC31 to (DeviceKind.VEHICLE to "Ford vehicle"),
        0xFCB0 to (DeviceKind.VEHICLE to "Ford vehicle"),
        0xFD93 to (DeviceKind.VEHICLE to "BMW vehicle"),
        0xFE30 to (DeviceKind.VEHICLE to "Volkswagen vehicle"),
        0xFE31 to (DeviceKind.VEHICLE to "Volkswagen vehicle"),
        0xFE4C to (DeviceKind.VEHICLE to "Volkswagen vehicle"),
        0xFC63 to (DeviceKind.VEHICLE to "Volvo vehicle"),
        0xFC64 to (DeviceKind.VEHICLE to "Volvo vehicle"),
        0xFD57 to (DeviceKind.VEHICLE to "Volvo vehicle"),
        0xFD58 to (DeviceKind.VEHICLE to "Volvo vehicle"),
        0xFE48 to (DeviceKind.VEHICLE to "GM Phone-as-Key"),
        0xFC92 to (DeviceKind.VEHICLE to "Furuno marine radar / chartplotter"),
        // Standard GATT & consumer profiles
        0x1812 to (DeviceKind.INPUT to "HID device"),
        0xFE61 to (DeviceKind.INPUT to "Logitech peripheral"),
        // Health & medical
        0x180D to (DeviceKind.HEALTH to "Heart-rate sensor"),
        0x1810 to (DeviceKind.HEALTH to "Blood-pressure monitor"),
        0x1808 to (DeviceKind.HEALTH to "Glucose meter"),
        0x1809 to (DeviceKind.HEALTH to "Thermometer"),
        0x181D to (DeviceKind.HEALTH to "Weight scale"),
        0x1822 to (DeviceKind.HEALTH to "Pulse oximeter"),
        0x183A to (DeviceKind.HEALTH to "Insulin delivery"),
        0xFD56 to (DeviceKind.HEALTH to "ResMed CPAP device"),
        0xFCD3 to (DeviceKind.HEALTH to "Fisher & Paykel Healthcare medical"),
        0xFDFE to (DeviceKind.HEALTH to "Adherium Hailie inhaler sensor"),
        0xFEBC to (DeviceKind.HEALTH to "Dexcom continuous glucose monitor"),
        0xFD86 to (DeviceKind.HEALTH to "Abbott medical sensor"),
        0xFDE3 to (DeviceKind.HEALTH to "Abbott FreeStyle Libre CGM"),
        0xFE72 to (DeviceKind.HEALTH to "Abbott medical sensor"),
        0xFE73 to (DeviceKind.HEALTH to "Abbott medical sensor"),
        0xFCA8 to (DeviceKind.HEALTH to "Medtronic insulin pump / CGM"),
        0xFCA9 to (DeviceKind.HEALTH to "Medtronic insulin pump / CGM"),
        0xFE81 to (DeviceKind.HEALTH to "Medtronic insulin pump / CGM"),
        0xFE82 to (DeviceKind.HEALTH to "Medtronic insulin pump / CGM"),
        0xFD75 to (DeviceKind.HEALTH to "Insulet Omnipod insulin pump"),
        0xFD76 to (DeviceKind.HEALTH to "Insulet Omnipod insulin pump"),
        0xFDFA to (DeviceKind.HEALTH to "Tandem insulin pump"),
        0xFDFB to (DeviceKind.HEALTH to "Tandem insulin pump"),
        0xFCB4 to (DeviceKind.HEALTH to "Omron health monitor"),
        0xFCB5 to (DeviceKind.HEALTH to "Omron health monitor"),
        0xFCB6 to (DeviceKind.HEALTH to "Omron health monitor"),
        0xFCC4 to (DeviceKind.HEALTH to "Omron health monitor"),
        0xFCC5 to (DeviceKind.HEALTH to "Omron health monitor"),
        0xFCD4 to (DeviceKind.HEALTH to "Omron health monitor"),
        0xFE4A to (DeviceKind.HEALTH to "Omron health monitor"),
        0xFCFE to (DeviceKind.HEALTH to "Sonova / Phonak hearing aid"),
        0xFD20 to (DeviceKind.HEALTH to "GN Hearing / ReSound hearing aid"),
        0xFD71 to (DeviceKind.HEALTH to "GN Hearing / ReSound hearing aid"),
        0xFEFE to (DeviceKind.HEALTH to "GN Hearing / Jabra hearing aid"),
        0xFD77 to (DeviceKind.HEALTH to "Withings health monitor"),
        0xFD78 to (DeviceKind.HEALTH to "Withings health monitor"),
        0xFD79 to (DeviceKind.HEALTH to "Withings health monitor"),
        0xFD7A to (DeviceKind.HEALTH to "Withings health monitor"),
        0x1816 to (DeviceKind.HEALTH to "Cycling sensor"),
        0x1814 to (DeviceKind.HEALTH to "Running sensor"),
        0x1826 to (DeviceKind.HEALTH to "Fitness machine"),
        // Wearables
        0xFD62 to (DeviceKind.WEARABLE to "Fitbit wearable"),
        0xFD63 to (DeviceKind.WEARABLE to "Fitbit wearable"),
        0xFE1F to (DeviceKind.WEARABLE to "Garmin wearable"),
        0xFEEE to (DeviceKind.WEARABLE to "Polar wearable"),
        0xFEEF to (DeviceKind.WEARABLE to "Polar wearable"),
        // Audio
        0x184E to (DeviceKind.AUDIO to "LE Audio device"),
        0x1850 to (DeviceKind.AUDIO to "LE Audio device"),
        0x1844 to (DeviceKind.AUDIO to "Audio device (volume control)"),
        0xFC6A to (DeviceKind.AUDIO to "Sonos speaker"),
        0xFC6B to (DeviceKind.AUDIO to "Sonos speaker"),
        0xFEBE to (DeviceKind.AUDIO to "Bose audio"),
        0xFE21 to (DeviceKind.AUDIO to "Bose audio"),
        0xFC8F to (DeviceKind.AUDIO to "Bose audio"),
        0xFDD2 to (DeviceKind.AUDIO to "Bose audio"),
        0xFC39 to (DeviceKind.AUDIO to "Harman / JBL audio"),
        0xFC69 to (DeviceKind.AUDIO to "Harman / JBL audio"),
        0xFC7E to (DeviceKind.AUDIO to "Harman / JBL audio"),
        0xFDDF to (DeviceKind.AUDIO to "Harman / JBL audio"),
        0xFCE1 to (DeviceKind.AUDIO to "Sony audio"),
        0xFD2A to (DeviceKind.AUDIO to "Sony audio"),
        0xFD82 to (DeviceKind.AUDIO to "Sony audio"),
        0xFDCE to (DeviceKind.AUDIO to "Sennheiser audio"),
        0xFD04 to (DeviceKind.AUDIO to "Shure microphone / audio"),
        // TV & media
        0xFEA0 to (DeviceKind.TV_MEDIA to "Google Cast receiver"),
        0xFEB9 to (DeviceKind.TV_MEDIA to "LG webOS TV"),
        0xFD6F to (DeviceKind.PHONE to "Phone (exposure notifications)"),
        // Expanded SIG-verified member service UUIDs across all categories
        0xFD70 to (DeviceKind.PHONE to "OPPO phone / accessory"),
        0xFC7C to (DeviceKind.PHONE to "Motorola Mobility phone / Moto Tag"),
        0xFE86 to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFE35 to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFE36 to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFDEE to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFD21 to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFD22 to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFD9A to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFD9B to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFD9C to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFDD0 to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFDD1 to (DeviceKind.PHONE to "Huawei phone / wearable"),
        0xFCF7 to (DeviceKind.PHONE to "Honor phone / wearable"),
        0xFCF8 to (DeviceKind.PHONE to "Honor phone / wearable"),
        0xFEAB to (DeviceKind.PHONE to "Nokia phone / accessory"),
        0xFEAC to (DeviceKind.PHONE to "Nokia phone / accessory"),
        0xFEAD to (DeviceKind.PHONE to "Nokia phone / accessory"),
        0xFEAE to (DeviceKind.PHONE to "Nokia phone / accessory"),
        0xFC9D to (DeviceKind.COMPUTER to "Lenovo PC / tablet"),
        0xFC9E to (DeviceKind.COMPUTER to "Dell PC / monitor"),
        0xFC4A to (DeviceKind.AUDIO to "Shokz bone-conduction headphones"),
        0xFCCD to (DeviceKind.AUDIO to "Marshall headphones / speaker"),
        0xFDB0 to (DeviceKind.WEARABLE to "Oura smart ring"),
        0xFDB1 to (DeviceKind.WEARABLE to "Oura smart ring"),
        0xFD65 to (DeviceKind.INPUT to "Razer gaming peripheral"),
        0xFD72 to (DeviceKind.INPUT to "Logitech peripheral"),
        0xFE02 to (DeviceKind.SMART_HOME to "Bosch smart home / power tool"),
        0xFDE8 to (DeviceKind.SMART_HOME to "Bosch smart home / power tool"),
        0xFC46 to (DeviceKind.SMART_HOME to "Xiaomi smart-home device"),
        0xFC66 to (DeviceKind.SMART_HOME to "Xiaomi smart-home device"),
        0xFC75 to (DeviceKind.SMART_HOME to "Xiaomi smart-home device"),
        0xFCC0 to (DeviceKind.SMART_HOME to "Xiaomi smart-home device"),
        0xFD2D to (DeviceKind.SMART_HOME to "Xiaomi smart-home device"),
        0xFDAA to (DeviceKind.SMART_HOME to "Xiaomi smart-home device"),
        0xFDAB to (DeviceKind.SMART_HOME to "Xiaomi smart-home device"),
        0xFCDC to (DeviceKind.SMART_HOME to "Amazon / Echo smart device"),
        0xFD41 to (DeviceKind.SMART_HOME to "Amazon Lab126 smart device"),
        0xFE00 to (DeviceKind.SMART_HOME to "Amazon / Echo smart device"),
        0xFE15 to (DeviceKind.SMART_HOME to "Amazon / Echo smart device"),
        0xFC83 to (DeviceKind.HEALTH to "iHealth medical monitor"),
        0xFEA4 to (DeviceKind.LOCK to "Paxton access control"),
        0xFD5E to (DeviceKind.LOCK to "Tapkey mobile access lock"),
        0xFD23 to (DeviceKind.LOCK to "DOM electronic lock"),
        0xFC37 to (DeviceKind.LOCK to "TANlock electronic rack lock"),
        0xFEBD to (DeviceKind.RETAIL_POS to "Clover POS terminal"),
        0xFDBD to (DeviceKind.RETAIL_POS to "Clover POS terminal"),
        0xFD6B to (DeviceKind.RETAIL_POS to "rapitag smart retail security tag"),
        0xFE20 to (DeviceKind.TOOL to "Emerson / RIDGID trade tool"),
        0xFDBC to (DeviceKind.TOOL to "Emerson / RIDGID trade tool"),
        0xFD6A to (DeviceKind.TOOL to "Emerson / RIDGID trade tool"),
        0xFE51 to (DeviceKind.VEHICLE to "SRAM AXS cycling drivetrain"),
        0xFD37 to (DeviceKind.VEHICLE to "TireCheck TPMS tire sensor"),
        0xFE47 to (DeviceKind.VEHICLE to "General Motors vehicle"),
        0xFC25 to (DeviceKind.FLEET to "Trackonomy cargo / parcel tracker"),
    )

    // ---- GAP Appearance: category = value >> 6 ----

    private fun appearance(value: Int): Fingerprint? {
        val category = value ushr 6
        val hit = APPEARANCE[category] ?: return null
        val sub = DeviceDb.appearance(value)?.subcategory
        return Fingerprint(hit.first, if (sub != null) "${hit.second} · $sub" else hit.second, "GAP appearance 0x%04X".format(value))
    }

    private val APPEARANCE = mapOf(
        1 to (DeviceKind.PHONE to "Phone"), 2 to (DeviceKind.COMPUTER to "Computer"),
        3 to (DeviceKind.WEARABLE to "Watch"), 4 to (DeviceKind.SMART_HOME to "Clock"),
        5 to (DeviceKind.TV_MEDIA to "Display"), 6 to (DeviceKind.INPUT to "Remote control"),
        7 to (DeviceKind.WEARABLE to "Eyeglasses"), 8 to (DeviceKind.TRACKER to "Tag"),
        9 to (DeviceKind.TRACKER to "Keyring tag"), 10 to (DeviceKind.TV_MEDIA to "Media player"),
        11 to (DeviceKind.RETAIL_POS to "Barcode scanner"), 12 to (DeviceKind.HEALTH to "Thermometer"),
        13 to (DeviceKind.HEALTH to "Heart-rate sensor"), 14 to (DeviceKind.HEALTH to "Blood-pressure monitor"),
        15 to (DeviceKind.INPUT to "Keyboard / mouse / gamepad"), 16 to (DeviceKind.HEALTH to "Glucose meter"),
        17 to (DeviceKind.HEALTH to "Running sensor"), 18 to (DeviceKind.HEALTH to "Cycling sensor"),
        19 to (DeviceKind.SMART_HOME to "Control device"), 20 to (DeviceKind.NETWORK to "Network device"),
        21 to (DeviceKind.SMART_HOME to "Sensor"), 22 to (DeviceKind.SMART_HOME to "Light fixture"),
        23 to (DeviceKind.SMART_HOME to "Fan"), 24 to (DeviceKind.SMART_HOME to "HVAC"),
        25 to (DeviceKind.SMART_HOME to "Air conditioner"), 26 to (DeviceKind.SMART_HOME to "Humidifier"),
        27 to (DeviceKind.SMART_HOME to "Heater"), 28 to (DeviceKind.LOCK to "Access control / lock"),
        29 to (DeviceKind.SMART_HOME to "Motorised device"), 30 to (DeviceKind.ENERGY to "Power / energy device"),
        31 to (DeviceKind.SMART_HOME to "Light source"), 32 to (DeviceKind.SMART_HOME to "Window covering"),
        33 to (DeviceKind.AUDIO to "Audio sink"), 34 to (DeviceKind.AUDIO to "Audio source"),
        35 to (DeviceKind.VEHICLE to "Motorised vehicle"), 36 to (DeviceKind.SMART_HOME to "Domestic appliance"),
        37 to (DeviceKind.AUDIO to "Wearable audio"), 38 to (DeviceKind.VEHICLE to "Aircraft / drone"),
        39 to (DeviceKind.TV_MEDIA to "AV equipment"), 40 to (DeviceKind.TV_MEDIA to "Display equipment"),
        41 to (DeviceKind.HEALTH to "Hearing aid"), 42 to (DeviceKind.INPUT to "Gaming controller"),
        43 to (DeviceKind.TV_MEDIA to "Signage"), 49 to (DeviceKind.HEALTH to "Pulse oximeter"),
        50 to (DeviceKind.HEALTH to "Weight scale"), 51 to (DeviceKind.VEHICLE to "Personal mobility"),
        52 to (DeviceKind.HEALTH to "Continuous glucose monitor"), 53 to (DeviceKind.HEALTH to "Insulin pump"),
        54 to (DeviceKind.HEALTH to "Medication delivery"), 55 to (DeviceKind.HEALTH to "Spirometer"),
        81 to (DeviceKind.HEALTH to "Outdoor sports activity"),
        82 to (DeviceKind.TOOL to "Industrial measurement device"),
        83 to (DeviceKind.TOOL to "Industrial tool"),
        84 to (DeviceKind.SMART_HOME to "Smart cookware"),
    )
}
