package com.hunt.core.ident

import java.util.Locale
import kotlin.math.pow

/**
 * Turns a raw advertising payload into one labelled line per AD structure: what the bytes
 * are (Bluetooth Core Spec Supplement Part A types), who registered the company / service ID
 * (Bluetooth SIG assigned numbers), and what the vendor frame says when it is a known one.
 * Also provides BLE address privacy classification, calibrated TX-power distance estimation,
 * and RPA-resilient structural radio fingerprinting.
 */
object AdvDecoder {

    data class AdLine(val hex: String, val text: String)

    /** Structural radio signature invariant across BLE Resolvable Private Address (RPA) rotations. */
    data class StructuralFp(val id: String, val summary: String)

    fun describe(bytes: ByteArray, rssi: Int? = null): List<AdLine> {
        val out = ArrayList<AdLine>()
        var i = 0
        while (i < bytes.size) {
            val len = bytes[i].toInt() and 0xFF
            if (len == 0 || i + 1 >= bytes.size) break
            val end = (i + 1 + len).coerceAtMost(bytes.size)
            val type = bytes[i + 1].toInt() and 0xFF
            val data = bytes.copyOfRange(i + 2, end)
            out += AdLine(Hex.upper(bytes.copyOfRange(i, end)), label(type, data, rssi))
            i += len + 1
        }
        return out
    }

    /**
     * Classifies a BLE address per Bluetooth Core Spec Vol 6 Part B §1.3.2:
     *  - Public IEEE MAC (OUI-registered)
     *  - Static Random (top 2 bits = 11, persists across adverts until reboot)
     *  - Resolvable Private Address / RPA (top 2 bits = 01, rotates every ~15 min)
     *  - Non-Resolvable Private Address / NRPA (top 2 bits = 00, ephemeral)
     */
    fun classifyAddress(addr: String, txAddRandom: Boolean? = null): String {
        val firstHex = addr.trim().take(2)
        val b0 = firstHex.toIntOrNull(16) ?: return "Unknown MAC"
        if (txAddRandom == false) {
            val oui = Vendors.ouiName(addr)
            return if (oui != null) "Public IEEE MAC ($oui)" else "Public IEEE MAC"
        }
        if (txAddRandom == null && (b0 and 0x02) == 0 && Vendors.ouiName(addr) != null) {
            return "Public IEEE MAC (${Vendors.ouiName(addr)})"
        }
        return when ((b0 ushr 6) and 0x03) {
            0b11 -> "Static Random (persists until reboot)"
            0b01 -> "Resolvable Private — RPA (rotates ~15 min)"
            0b00 -> "Non-Resolvable Private — NRPA (ephemeral)"
            else -> "Locally administered / reserved MAC"
        }
    }

    /**
     * Extracts calibrated reference RSSI at 1 metre (dBm) when the advert provides one:
     *  1. Apple or third-party iBeacon (byte 20 / byte 22: factory-calibrated RSSI @ 1 m)
     *  2. AltBeacon (byte 22: calibrated RSSI @ 1 m)
     *  3. Eddystone UID/URL/EID (byte 1: calibrated RSSI @ 0 m -> minus 41 dB @ 1 m)
     *  4. Standard AD 0x0A TX Power Level (txPower - 41 dB free-space 1 m loss at 2.4 GHz)
     */
    fun calibratedTxPower1m(adv: BleAdvertisement): Int? {
        adv.manufacturerData[0x004C]?.let { body ->
            BleFingerprinter.appleMessages(body)[0x02]?.let { p ->
                if (p.size >= 21) {
                    val tx1m = p[20].toInt() // signed byte
                    if (tx1m in -95..-25) return tx1m
                }
            }
        }
        for (body in adv.manufacturerData.values) {
            if (body.size >= 23 && (body[0].toInt() and 0xFF) == 0x02 && (body[1].toInt() and 0xFF) == 0x15) {
                val tx1m = body[22].toInt()
                if (tx1m in -95..-25) return tx1m
            }
            if (body.size >= 23 && (body[0].toInt() and 0xFF) == 0xBE && (body[1].toInt() and 0xFF) == 0xAC) {
                val tx1m = body[22].toInt()
                if (tx1m in -95..-25) return tx1m
            }
        }
        adv.serviceData16[0xFEAA]?.let { sd ->
            val frame = sd.firstOrNull()?.toInt()?.and(0xFF)
            if (sd.size >= 2 && (frame == 0x00 || frame == 0x10 || frame == 0x30)) {
                val tx0m = sd[1].toInt()
                val tx1m = tx0m - 41
                if (tx1m in -95..-25) return tx1m
            }
        }
        adv.txPowerDbm?.let { tx ->
            if (tx in -40..20) return (tx - 41).coerceIn(-90, -30)
        }
        return null
    }

    /** Log-distance path-loss estimate (metres) from RSSI and calibrated 1 m RSSI. */
    fun estimateDistanceM(rssi: Int, txPower1m: Int, pathLossN: Double = 2.4): Double =
        10.0.pow((txPower1m - rssi.coerceIn(-120, -15)) / (10.0 * pathLossN)).coerceIn(0.2, 150.0)

    fun formatDistance(distM: Double): String = when {
        distM < 1.0 -> "<1 m"
        distM < 10.0 -> "~%.1f m".format(Locale.US, distM)
        else -> "~%d m".format(Locale.US, distM.toInt())
    }

    /**
     * Computes a compact structural radio fingerprint from invariant BLE AD metadata (company IDs,
     * Apple Continuity sub-types, 16/128-bit services, flags, appearance, TX power). Devices using
     * rotating RPAs keep the exact same structural fingerprint across MAC rotations.
     */
    fun structuralFingerprint(adv: BleAdvertisement): StructuralFp {
        val cidSig = adv.manufacturerData.keys.sorted().joinToString(",") { cid ->
            if (cid == 0x004C) {
                val sub = BleFingerprinter.appleMessages(adv.manufacturerData.getValue(cid)).keys.sorted()
                    .joinToString("+") { "%02X".format(it) }
                if (sub.isNotEmpty()) "004C[$sub]" else "004C"
            } else "%04X".format(cid)
        }
        val svc16Sig = (adv.serviceUuids16 + adv.serviceData16.keys).sorted().joinToString(",") { "%04X".format(it) }
        val svc128Sig = (adv.serviceUuids128 + adv.serviceData128.keys).sorted().joinToString(",") { it.take(8) }
        val canonical = buildList {
            adv.flags?.let { add("f=%02X".format(it)) }
            adv.txPowerDbm?.let { add("tx=%+d".format(it)) }
            adv.appearance?.let { add("app=%04X".format(it)) }
            if (cidSig.isNotEmpty()) add("cid=$cidSig")
            if (svc16Sig.isNotEmpty()) add("s16=$svc16Sig")
            if (svc128Sig.isNotEmpty()) add("s128=$svc128Sig")
        }.joinToString(" ")
        var hash = 0x811C9DC5.toInt()
        for (ch in canonical) {
            hash = hash xor (ch.code and 0xFF)
            hash *= 0x01000193
        }
        val id = "FP-%08X".format(hash)
        return StructuralFp(id, canonical.ifEmpty { "empty-ad" })
    }

    private fun u16(d: ByteArray, at: Int) = (d[at].toInt() and 0xFF) or ((d[at + 1].toInt() and 0xFF) shl 8)

    private fun uuidName(u: Int): String {
        val n = DeviceDb.uuid16(u)?.name
        return "0x%04X".format(u) + (n?.let { " $it" } ?: "")
    }

    private fun label(type: Int, d: ByteArray, rssi: Int?): String = when (type) {
        0x01 -> {
            val f = d.firstOrNull()?.toInt()?.and(0xFF) ?: 0
            val parts = buildList {
                if (f and 0x01 != 0) add("LE Limited Discoverable")
                if (f and 0x02 != 0) add("LE General Discoverable")
                add(if (f and 0x04 != 0) "LE-only (no BR/EDR)" else "BR/EDR capable — phone / tablet / computer class radio")
            }
            "Flags 0x%02X — %s".format(f, parts.joinToString(" · "))
        }
        0x02, 0x03, 0x14 -> {
            val what = when (type) { 0x02 -> "Incomplete 16-bit services"; 0x03 -> "16-bit services"; else -> "Solicited 16-bit services" }
            "$what: " + (0 until d.size / 2).joinToString { uuidName(u16(d, it * 2)) }
        }
        0x06, 0x07, 0x15 -> {
            val what = when (type) {
                0x06 -> "Incomplete 128-bit services"
                0x07 -> "128-bit services"
                else -> "Solicited 128-bit services"
            }
            val items = (0 until d.size / 16).map { idx ->
                val u = AdvParser.uuid128Le(d, idx * 16)
                val known = DeviceDb.uuid128(u)?.name
                if (known != null) "$u ($known)" else u
            }
            if (items.isEmpty()) "$what (vendor-specific)" else "$what: ${items.joinToString()}"
        }
        0x21 -> if (d.size < 16) "128-bit service data (empty)" else {
            val u = AdvParser.uuid128Le(d, 0)
            val known = DeviceDb.uuid128(u)?.name
            val bodyLen = d.size - 16
            "Service data · $u" + (known?.let { " ($it)" } ?: "") + " · $bodyLen bytes"
        }
        0x08, 0x09 -> (if (type == 0x08) "Short name" else "Name") + " \"${d.decodeToString().trimEnd('\u0000')}\""
        0x0A -> {
            val tx = d.firstOrNull()?.toInt() ?: 0
            val est = if (rssi != null && tx in -40..20) {
                val dM = estimateDistanceM(rssi, (tx - 41).coerceIn(-90, -30))
                " (${formatDistance(dM)} est. from $rssi dBm)"
            } else " (lets distance be estimated from RSSI)"
            "TX power $tx dBm$est"
        }
        0x16 -> if (d.size < 2) "Service data (empty)" else {
            val u = u16(d, 0)
            val body = d.copyOfRange(2, d.size)
            "Service data · ${uuidName(u)} · ${body.size} bytes" + serviceNote(u, body, rssi)
        }
        0x19 -> if (d.size < 2) "Appearance" else {
            val v = u16(d, 0)
            val a = DeviceDb.appearance(v)
            "Appearance 0x%04X".format(v) + (a?.let { " — ${it.category}" + (it.subcategory?.let { s -> " · $s" } ?: "") } ?: "")
        }
        0xFF -> if (d.size < 2) "Manufacturer data (empty)" else {
            val company = u16(d, 0)
            val body = d.copyOfRange(2, d.size)
            val who = VendorDb.company(company) ?: if (company == 0x4C00) "Apple ID byte-swapped (clone)" else "unregistered company"
            "Manufacturer data · $who (0x%04X) · ${body.size} bytes".format(company) + vendorNote(company, body, rssi)
        }
        else -> "AD type 0x%02X · ${d.size} bytes".format(type)
    }

    private fun serviceNote(uuid: Int, body: ByteArray, rssi: Int?): String = when (uuid) {
        0xFE2C -> if (body.size == 3) " — Google Fast Pair model %06X".format(
            ((body[0].toInt() and 0xFF) shl 16) or ((body[1].toInt() and 0xFF) shl 8) or (body[2].toInt() and 0xFF),
        ) + (DeviceDb.fastPairModel(((body[0].toInt() and 0xFF) shl 16) or ((body[1].toInt() and 0xFF) shl 8) or (body[2].toInt() and 0xFF))?.let { " (${it.name})" } ?: "")
        else {
            val bat = BleFingerprinter.decodeFastPairBattery(body)
            if (bat != null) " — Google Fast Pair ($bat)" else " — Google Fast Pair (not discoverable)"
        }
        0xFEAA -> when (body.firstOrNull()?.toInt()?.and(0xFF)) {
            0x00 -> {
                val tx = if (body.size >= 2) body[1].toInt() - 41 else null
                val est = if (tx != null && rssi != null && tx in -95..-25) " · ${formatDistance(estimateDistanceM(rssi, tx))}" else ""
                " — Eddystone-UID$est"
            }
            0x10 -> " — Eddystone-URL" + (BleFingerprinter.decodeEddystoneUrl(body)?.let { " ($it)" } ?: "")
            0x20 -> " — Eddystone-TLM" + (BleFingerprinter.decodeEddystoneTlm(body)?.let { " ($it)" } ?: "")
            0x30 -> " — Eddystone-EID"
            0x40, 0x41 -> " — Google Find My Device network tracker frame"
            else -> ""
        }
        0x180F -> BleFingerprinter.decodeGattBattery(body)?.let { " — Battery $it%" } ?: " — Battery Service"
        0xFFFA -> {
            val rid = RemoteId.parse(body)
            val detail = rid?.detail?.takeIf { it.isNotEmpty() }
            if (detail != null) " — ASTM Remote ID (${rid.title}: $detail)"
            else if (rid != null) " — ASTM Remote ID (${rid.title})"
            else " — ASTM Remote ID (drone)"
        }
        0xFCB2 -> " — DULT unwanted-tracking alert service"
        0xFD5A, 0xFD59 -> " — Samsung SmartTag"
        0xFD44 -> " — Apple Find My network accessory"
        0xFEED, 0xFEEC, 0xFD84 -> " — Tile tracker"
        0xFE33, 0xFE65 -> " — Chipolo tracker"
        0xFA25 -> " — Pebblebee tracker"
        0xFCD2 -> " — BTHome v2 sensor" + (BleFingerprinter.decodeBthomeV2(body)?.let { " ($it)" } ?: "")
        0x181A -> BleFingerprinter.decodeAtcPvvx(body)?.let { " — $it" } ?: ""
        0xFFF6 -> " — Matter smart-home commissioning"
        0xFE95 -> " — " + (BleFingerprinter.decodeXiaomiMiBeacon(body) ?: "Xiaomi MiBeacon sensor")
        0xFC81, 0xFE6B, 0xFE6C -> " — Axon / TASER equipment"
        0xFD8E, 0xFE04 -> " — Motorola Solutions radio / bodycam"
        0xFC6E -> " — Stryker ambulance equipment"
        0xFE22, 0xFE23 -> " — ZOLL defibrillator / monitor"
        0xFCD0 -> " — Laerdal Medical EMS equipment"
        0xFCDA -> " — Dräger SCBA / gas detector"
        0xFCF9, 0xFCFA -> " — Leupold ballistic riflescope / rangefinder"
        0xFCBB -> " — SharkNinja kitchen appliance / robot vacuum"
        0xFE0F, 0xFD8A, 0xFE4B -> " — Signify / Philips Hue smart light"
        0xFCB9 -> " — Aqara / Lumi smart home sensor"
        0xFDC0, 0xFDC1 -> " — Hunter Douglas smart blinds"
        0xFC1F -> " — Eight Sleep Pod smart mattress"
        0xFCCB -> " — TOTO Washlet smart toilet"
        0xFCA5 -> " — Hayward smart pool controller"
        0xFE07 -> " — Sonos wireless home speaker"
        0xFE0C, 0xFE0D -> " — Oral-B smart toothbrush"
        0xFC2C, 0xFD3A, 0xFD3B -> " — Verkada cloud / LPR camera"
        0xFDA9 -> " — Rhombus cloud / LPR camera"
        0xFCE7 -> " — TKH Security CCTV camera"
        0xFC2D, 0xFC2E, 0xFC2F, 0xFC30 -> " — Insta360 camera"
        0xFD4D, 0xFD4E -> " — 70mai dashcam"
        0xFC27 -> " — Fi / Barking Labs GPS tracker"
        0xFD03 -> " — Quuppa AoA people / asset tracking tag"
        0xFEC4 -> " — PLUS Location Systems RTLS tracker"
        0xFCE6 -> " — Guard RFID security tracker"
        0xFC6D, 0xFC70 -> " — Motive (KeepTruckin) vehicle tracker"
        0xFDC5 -> " — Automatic Labs OBD-II tracker"
        0xFEFC, 0xFEFD -> " — Gimbal proximity beacon"
        0xFE6A -> " — Kontakt.io proximity beacon"
        0xFDAC -> " — Tentacle Sync Track E audio recorder"
        0xFC58 -> " — Minew BLE beacon / tag"
        0xFCD7 -> " — PowerPal AU smart energy monitor"
        0xFE0E -> " — BMPRO / Setec caravan power system"
        0xFC44 -> " — Square / Block POS reader"
        0xFC8C -> " — VusionGroup electronic shelf label"
        0x1857 -> " — Electronic shelf label"
        0xFD66, 0xFE79 -> " — Zebra commercial scanner / printer"
        0xFC3F, 0xFDF5 -> " — Milwaukee ONE-KEY power tool"
        0xFD56 -> " — ResMed CPAP / sleep therapy device"
        0xFCD3 -> " — Fisher & Paykel Healthcare device"
        0xFEBC -> " — Dexcom continuous glucose monitor"
        0xFDE3 -> " — Abbott FreeStyle Libre CGM"
        0xFC55 -> " — BYD vehicle BLE"
        0xFFF2 -> " — Aliro smart lock"
        0xFD3D -> " — " + (BleFingerprinter.decodeSwitchBot(body)?.second ?: "SwitchBot smart-home device")
        0x3080, 0x3081, 0x3082, 0x3083 -> " — Flipper Zero"
        else -> {
            val sig = DeviceDb.sigService16(uuid)?.name?.let { " — $it" } ?: ""
            val txt = PayloadText.find(body).takeIf { it.isNotEmpty() }?.let { " — text \"${it.joinToString("\", \"")}\"" } ?: ""
            sig + txt
        }
    }

    private fun vendorNote(company: Int, body: ByteArray, rssi: Int?): String {
        val note = when (company) {
            0x004C -> {
                val msgs = BleFingerprinter.appleMessages(body)
                val extras = buildList {
                    msgs[0x07]?.let { p -> BleFingerprinter.decodeAppleProximity(p)?.let { add(it) } }
                    msgs[0x0E]?.let { p -> BleFingerprinter.decodeAppleTethering(p)?.let { add(it) } }
                    msgs[0x09]?.let { p -> BleFingerprinter.ipv4(p, 2)?.let { add("IP $it") } }
                    msgs[0x03]?.let { p ->
                        val port = if (p.size >= 5) ((p[3].toInt() and 0xFF) shl 8) or (p[4].toInt() and 0xFF) else null
                        BleFingerprinter.ipv4(p, 5)?.let { ip -> add(if (port != null) "$ip:$port" else ip) }
                    }
                    msgs[0x02]?.let { p ->
                        if (p.size >= 21) {
                            val major = ((p[16].toInt() and 0xFF) shl 8) or (p[17].toInt() and 0xFF)
                            val minor = ((p[18].toInt() and 0xFF) shl 8) or (p[19].toInt() and 0xFF)
                            val tx1m = p[20].toInt()
                            val est = if (rssi != null && tx1m in -95..-25) " ${formatDistance(estimateDistanceM(rssi, tx1m))}" else ""
                            add("maj $major min $minor TX1m $tx1m dBm$est")
                        }
                    }
                    msgs[0x10]?.let { p ->
                        p.firstOrNull()?.let { b -> BleFingerprinter.appleNearbyActivity(b.toInt() and 0x0F)?.let { add(it) } }
                        BleFingerprinter.decodeAppleNearbyFlags(p)?.let { add(it) }
                    }
                    msgs[0x12]?.let { p ->
                        val state = if (p.size >= 25) "separated" else "owner nearby"
                        val bat = p.firstOrNull()?.let { "bat ${BleFingerprinter.appleFindMyBattery(it.toInt() and 0xFF)}" }
                        val key = if (p.size >= 7) "key ${Hex.upper(p.copyOfRange(1, 7))}…" else null
                        add(listOfNotNull(state, bat, key).joinToString(", "))
                    }
                    msgs[0x05]?.takeIf { it.size >= 18 }?.let { add("contact hashes present") }
                }
                " — Apple Continuity: " + msgs.keys.joinToString { BleFingerprinter.appleTypeName(it) } +
                    (extras.takeIf { it.isNotEmpty() }?.joinToString("; ", " (", ")") ?: "")
            }
            0x0499 -> BleFingerprinter.decodeRuuviRawV2(body)?.let { " — RuuviTag RAWv2 ($it)" } ?: ""
            0xEC88 -> BleFingerprinter.decodeGovee(body)?.let { " — Govee ($it)" } ?: " — Govee sensor"
            0x0100 -> BleFingerprinter.decodeTpms(body)?.let { " — $it" } ?: ""
            0x0006 -> when (body.firstOrNull()?.toInt()?.and(0xFF)) {
                0x01 -> " — Microsoft CDP beacon, device type ${if (body.size > 1) body[1].toInt() and 0x1F else "?"}"
                0x03 -> " — Microsoft Swift Pair (pairing mode)"
                else -> ""
            }
            0x0075 -> if (body.size >= 2) " — Samsung frame %02X %02X".format(body[0].toInt() and 0xFF, body[1].toInt() and 0xFF) else ""
            0x08AA -> BleFingerprinter.djiOsmoModel(body)?.let { " — DJI $it camera" } ?: " — DJI drone / controller"
            0x09F3 -> " — HoverAir autonomous camera drone"
            0x0D53 -> " — Luxottica Ray-Ban / Oakley Meta smart glasses"
            0x0FB2 -> " — PLAUD Note / NotePin covert AI voice recorder"
            0x10F9 -> " — Even Realities smart glasses"
            0x05A1 -> " — Yi / Kami IP camera"
            0x0909 -> " — 70mai dashcam"
            0x0A45 -> " — 3SI Security covert GPS tracker"
            0x00C7 -> " — Quuppa AoA direction-finding RTLS"
            0x0757 -> " — ELA Innovation industrial RTLS tag"
            0x0A62 -> " — MokoSmart BLE tracking beacon"
            0x036E -> " — Motive (KeepTruckin) fleet dashcam / tracker"
            0x04EB -> " — DoorBird IP video intercom camera"
            0x07B3 -> " — 2N IP video intercom camera"
            0x043F -> " — Tentacle Sync Track E pocket audio recorder"
            0x0A2D -> " — Feasycom Bluetooth serial module"
            0x034D -> " — Axon / TASER police equipment"
            0x04EC -> " — Motorola Solutions radio / bodycam"
            0x088F -> " — Tait P25 two-way radio"
            0x025F -> " — Yardarm police firearm holster sensor"
            0x0B17 -> " — SIG SAUER BDX firearm optic / rangefinder"
            0x0AF0 -> " — Leupold ballistic riflescope / rangefinder"
            0x04CA -> " — Steiner-Optik tactical scope / laser optic"
            0x0308 -> " — SureFire tactical weapon light / switch"
            0x0761 -> " — MantisX rail-mounted firearm sensor"
            0x0B47 -> " — Gentex / Ops-Core tactical helmet comms"
            0x0ACF -> " — CACI Technologies military / intel RF gear"
            0x0D46 -> " — Thales military simulation & training gear"
            0x0BC1 -> " — Miele smart home appliance"
            0x01CF -> " — BSH (Bosch / Siemens) smart appliance"
            0x0705 -> " — Electrolux / Westinghouse smart appliance"
            0x0DB2 -> " — Whirlpool / KitchenAid smart appliance"
            0x0C4F -> " — SharkNinja kitchen appliance / robot vacuum"
            0x086E -> " — Vorwerk Thermomix / Kobold appliance"
            0x0DF2 -> " — Weber smart BBQ / Connect"
            0x037B -> " — MEATER wireless meat thermometer"
            0x0374 -> " — Holman AU smart garden tap / weather"
            0x0893 -> " — Maytronics Dolphin robotic pool cleaner"
            0x0C0A -> " — Whisker Litter-Robot smart litter box"
            0x0A69 -> " — Happiest Baby SNOO smart bassinet"
            0x1142 -> " — Eight Sleep Pod smart mattress"
            0x104F -> " — Safety Lighting Research AU emergency lightbar"
            0x0B2D -> " — REDARC AU 4WD / caravan power system"
            0x051F -> " — BMPRO / Setec AU caravan power system"
            0x0AB3 -> " — Inner Range AU commercial access control"
            0x03C9 -> " — Gallagher security access reader"
            0x02E1 -> BleFingerprinter.decodeVictron(body)?.let { " — $it" } ?: " — Victron Energy solar / battery"
            else -> when {
                body.size >= 23 && (body[0].toInt() and 0xFF) == 0xBE && (body[1].toInt() and 0xFF) == 0xAC -> {
                    val idHex = Hex.upper(body.copyOfRange(2, 10))
                    val tx1m = body[22].toInt()
                    val est = if (rssi != null && tx1m in -95..-25) " · ${formatDistance(estimateDistanceM(rssi, tx1m))}" else ""
                    " — AltBeacon (ID $idHex… · TX1m $tx1m dBm$est)"
                }
                body.size >= 2 && (body[0].toInt() and 0xFF) == 0x02 && (body[1].toInt() and 0xFF) == 0x15 -> {
                    val uuidHex = if (body.size >= 18) Hex.upper(body.copyOfRange(2, 18)) else ""
                    val known = uuidHex.takeIf { it.length == 32 }?.let { DeviceDb.iBeacon(it)?.name }
                    val txStr = if (body.size >= 23) {
                        val tx1m = body[22].toInt()
                        val est = if (rssi != null && tx1m in -95..-25) " · ${formatDistance(estimateDistanceM(rssi, tx1m))}" else ""
                        " · TX1m $tx1m dBm$est"
                    } else ""
                    (if (known != null) " — iBeacon ($known)" else " — iBeacon layout") + txStr
                }
                else -> DeviceDb.sigCompany(company)?.name?.let { " — $it" } ?: ""
            }
        }
        val text = PayloadText.find(body).takeIf { it.isNotEmpty() }?.let { " — text \"${it.joinToString("\", \"")}\"" } ?: ""
        return note + text
    }
}
