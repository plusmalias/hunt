package com.hunt.core.ident

import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * What a drone's broadcast Remote ID says about it. Every field is optional: drones send the
 * message types in rotation, so a full picture builds up over several adverts ([merge]).
 */
data class RemoteIdInfo(
    val serial: String? = null,
    val idType: Int? = null,
    val uaType: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val altitudeM: Double? = null,
    val heightAglM: Double? = null,
    val speedMps: Double? = null,
    val headingDeg: Double? = null,
    val operatorLat: Double? = null,
    val operatorLon: Double? = null,
    val operatorId: String? = null,
    val description: String? = null,
    val protocol: String = "ASTM F3411",
    val idTypeLabel: String? = null,
    val opStatus: String? = null,
    val isEmergency: Boolean = false,
    val verticalSpeedMps: Double? = null,
    val baroAltitudeM: Double? = null,
    val heightRef: String? = null,
    val horizAccM: String? = null,
    val vertAccM: String? = null,
    val timestampS: Double? = null,
    val authType: String? = null,
    val selfIdType: String? = null,
    val operatorLocType: String? = null,
    val operatorAltM: Double? = null,
    val areaCount: Int? = null,
    val areaRadiusM: Int? = null,
    val areaCeilingM: Double? = null,
    val areaFloorM: Double? = null,
    val uaCategoryEu: String? = null,
    val homeLat: Double? = null,
    val homeLon: Double? = null,
    val djiProductType: String? = null,
) {
    fun merge(newer: RemoteIdInfo) = RemoteIdInfo(
        serial = newer.serial ?: serial,
        idType = newer.idType ?: idType,
        uaType = newer.uaType ?: uaType,
        lat = newer.lat ?: lat,
        lon = newer.lon ?: lon,
        altitudeM = newer.altitudeM ?: altitudeM,
        heightAglM = newer.heightAglM ?: heightAglM,
        speedMps = newer.speedMps ?: speedMps,
        headingDeg = newer.headingDeg ?: headingDeg,
        operatorLat = newer.operatorLat ?: operatorLat,
        operatorLon = newer.operatorLon ?: operatorLon,
        operatorId = newer.operatorId ?: operatorId,
        description = newer.description ?: description,
        protocol = if (newer.protocol != "ASTM F3411") newer.protocol else protocol,
        idTypeLabel = newer.idTypeLabel ?: idTypeLabel,
        opStatus = newer.opStatus ?: opStatus,
        isEmergency = newer.isEmergency || isEmergency,
        verticalSpeedMps = newer.verticalSpeedMps ?: verticalSpeedMps,
        baroAltitudeM = newer.baroAltitudeM ?: baroAltitudeM,
        heightRef = newer.heightRef ?: heightRef,
        horizAccM = newer.horizAccM ?: horizAccM,
        vertAccM = newer.vertAccM ?: vertAccM,
        timestampS = newer.timestampS ?: timestampS,
        authType = newer.authType ?: authType,
        selfIdType = newer.selfIdType ?: selfIdType,
        operatorLocType = newer.operatorLocType ?: operatorLocType,
        operatorAltM = newer.operatorAltM ?: operatorAltM,
        areaCount = newer.areaCount ?: areaCount,
        areaRadiusM = newer.areaRadiusM ?: areaRadiusM,
        areaCeilingM = newer.areaCeilingM ?: areaCeilingM,
        areaFloorM = newer.areaFloorM ?: areaFloorM,
        uaCategoryEu = newer.uaCategoryEu ?: uaCategoryEu,
        homeLat = newer.homeLat ?: homeLat,
        homeLon = newer.homeLon ?: homeLon,
        djiProductType = newer.djiProductType ?: djiProductType,
    )

    /** Concise single-line live telemetry summary for alerts, list rows, and Advert Inspector. */
    fun summary(): String = buildList {
        opStatus?.takeIf { it != "Undeclared" }?.let { add(if (isEmergency) "⚠ $it" else it) }
        djiProductType?.let { add(it) } ?: uaType?.takeIf { it != "Unspecified" }?.let { add(it) }
        if (lat != null && lon != null) {
            val altStr = altitudeM?.let { " alt ${it.toInt()} m" } ?: baroAltitudeM?.let { " baro ${it.toInt()} m" } ?: ""
            add("drone %.5f, %.5f%s".format(Locale.US, lat, lon, altStr))
        }
        heightAglM?.let { h ->
            val ref = if (heightRef == "Above Takeoff") "ATO" else "AGL"
            add("$ref ${h.toInt()} m")
        }
        val vec = buildList {
            speedMps?.let { add("%.1f m/s".format(Locale.US, it)) }
            headingDeg?.let { add("%03d°".format(Locale.US, it.toInt())) }
            verticalSpeedMps?.takeIf { kotlin.math.abs(it) >= 0.3 }?.let { v ->
                add("%+.1f m/s climb".format(Locale.US, v))
            }
        }
        if (vec.isNotEmpty()) add(vec.joinToString(" "))
        if (operatorLat != null && operatorLon != null) {
            val locKind = operatorLocType?.let { " ($it)" } ?: ""
            val opAlt = operatorAltM?.let { " ${it.toInt()} m" } ?: ""
            add("pilot %.5f, %.5f%s%s".format(Locale.US, operatorLat, operatorLon, opAlt, locKind))
        }
        if (homeLat != null && homeLon != null && (operatorLat == null || kotlin.math.abs(homeLat - operatorLat) > 1e-4)) {
            add("home %.5f, %.5f".format(Locale.US, homeLat, homeLon))
        }
        operatorId?.let { add("op $it") }
        description?.let { add("“$it”") }
        if (areaCount != null && areaCount > 1) {
            add("$areaCount drones" + (areaRadiusM?.takeIf { it > 0 }?.let { " (${it} m radius)" } ?: ""))
        }
        authType?.let { add("auth $it") }
    }.joinToString(" · ")

    /** Structured key/value telemetry rows for the Drone Inspector sheet. */
    fun telemetryLines(): List<Pair<String, String>> = buildList {
        add("Protocol" to protocol)
        serial?.let { add((idTypeLabel ?: "Serial / ID") to it) }
        djiProductType?.let { add("Aircraft" to it) }
        uaType?.takeIf { it != "Unspecified" }?.let { add("UA Type" to it) }
        opStatus?.let { add("Status" to if (isEmergency) "⚠ $it" else it) }
        if (lat != null && lon != null) add("Drone GPS" to "%.6f, %.6f".format(Locale.US, lat, lon))
        val altParts = listOfNotNull(
            altitudeM?.let { "Geo %.1f m".format(Locale.US, it) },
            baroAltitudeM?.let { "Baro %.1f m".format(Locale.US, it) },
            heightAglM?.let { "${if (heightRef == "Above Takeoff") "ATO" else "AGL"} %.1f m".format(Locale.US, it) },
        )
        if (altParts.isNotEmpty()) add("Altitude" to altParts.joinToString(" · "))
        val vecParts = listOfNotNull(
            speedMps?.let { "%.1f m/s (%.0f km/h)".format(Locale.US, it, it * 3.6) },
            headingDeg?.let { "Hdg %03d°".format(Locale.US, it.toInt()) },
            verticalSpeedMps?.let { "V/S %+.1f m/s".format(Locale.US, it) },
        )
        if (vecParts.isNotEmpty()) add("Velocity" to vecParts.joinToString(" · "))
        if (horizAccM != null || vertAccM != null) {
            add("Accuracy" to listOfNotNull(horizAccM?.let { "H $it" }, vertAccM?.let { "V $it" }).joinToString(" · "))
        }
        if (operatorLat != null && operatorLon != null) {
            add("Pilot GPS" to "%.6f, %.6f".format(Locale.US, operatorLat, operatorLon) +
                (operatorAltM?.let { " (${it.toInt()} m)" } ?: "") +
                (operatorLocType?.let { " · $it" } ?: ""))
        }
        if (homeLat != null && homeLon != null) {
            add("Home Point" to "%.6f, %.6f".format(Locale.US, homeLat, homeLon))
        }
        operatorId?.let { add("Operator ID" to it) }
        description?.let { add((if (selfIdType != null && selfIdType != "Text") "Self-ID ($selfIdType)" else "Mission / Self-ID") to it) }
        if (areaCount != null && areaCount > 1) {
            val box = listOfNotNull(
                "$areaCount aircraft",
                areaRadiusM?.takeIf { it > 0 }?.let { "radius $it m" },
                areaFloorM?.let { f -> areaCeilingM?.let { c -> "${f.toInt()}–${c.toInt()} m" } },
            ).joinToString(" · ")
            add("Area / Swarm" to box)
        }
        uaCategoryEu?.let { add("EU Class" to it) }
        authType?.let { add("Authentication" to it) }
    }
}

/**
 * Decoder for broadcast drone telemetry across:
 *  - ASTM F3411-22a / ASD-STAN prEN 4709-002 "Open Drone ID" over BLE service data (0xFFFA)
 *    and Wi-Fi beacon vendor-specific IE (OUI FA:0B:BC, type 0x0D).
 *  - French Drone ID Wi-Fi beacon vendor-specific IE (OUI 6A:5C:35, type 0x01).
 *  - DJI proprietary DroneID Wi-Fi beacon vendor-specific IE (OUI 26:37:12).
 *
 * Message layout follows opendroneid-core-c and alphafox02/droneid-go reference specifications.
 */
object RemoteIdParser {

    const val BLE_SERVICE_UUID = 0xFFFA
    private const val APP_CODE = 0x0D
    private const val MSG_SIZE = 25
    val WIFI_OUI = byteArrayOf(0xFA.toByte(), 0x0B, 0xBC.toByte())
    /** French DGAC Drone ID Wi-Fi beacon vendor OUI (6A:5C:35, type 0x01). */
    val FRENCH_OUI = byteArrayOf(0x6A, 0x5C, 0x35)
    /** DJI proprietary DroneID Wi-Fi beacon vendor OUI (26:37:12). */
    val DJI_OUI = byteArrayOf(0x26, 0x37, 0x12)

    private val UA_TYPES = listOf(
        "Unspecified", "Aeroplane", "Multirotor / helicopter", "Gyroplane", "Hybrid VTOL", "Ornithopter",
        "Glider", "Kite", "Free balloon", "Captive balloon", "Airship", "Parachute", "Rocket",
        "Tethered aircraft", "Ground obstacle", "Other",
    )

    private val ID_TYPES = mapOf(
        1 to "Serial (CTA-2063-A)",
        2 to "CAA Registration",
        3 to "UTM UUID",
        4 to "Specific Session ID",
    )

    private val OP_STATUSES = mapOf(
        0 to "Undeclared",
        1 to "Ground",
        2 to "Airborne",
        3 to "Emergency",
        4 to "Remote ID System Failure",
    )

    private val HORIZ_ACC = listOf(
        null, "<18.5 km", "<7.4 km", "<3.7 km", "<1.85 km", "<926 m", "<556 m",
        "<185 m", "<93 m", "<30 m", "<10 m", "<3 m", "<1 m",
    )

    private val VERT_ACC = listOf(null, "<150 m", "<45 m", "<25 m", "<10 m", "<3 m", "<1 m")

    private val AUTH_TYPES = mapOf(
        1 to "UAS ID Signature",
        2 to "Operator ID Signature",
        3 to "Message Set Signature",
        4 to "Network Remote ID",
        5 to "Specific Auth",
    )

    private val SELF_ID_TYPES = mapOf(0 to "Text", 1 to "Emergency", 2 to "Extended Status")
    private val OP_LOC_TYPES = mapOf(0 to "Takeoff", 1 to "Live GNSS", 2 to "Fixed")
    private val EU_CATEGORIES = mapOf(1 to "Open", 2 to "Specific", 3 to "Certified")

    private val DJI_PRODUCTS = mapOf(
        1 to "DJI Inspire 1", 2 to "DJI Phantom 3 Standard", 3 to "DJI Phantom 3 Adv",
        4 to "DJI Phantom 3 Pro", 5 to "DJI Osmo", 6 to "DJI Matrice 100",
        7 to "DJI Phantom 4", 8 to "DJI LB2", 9 to "DJI Inspire 1 Pro",
        10 to "DJI Agras MG-1", 11 to "DJI Phantom 3 4K", 12 to "DJI Mavic Pro",
        13 to "DJI Inspire 2", 14 to "DJI Phantom 4 Pro", 16 to "DJI Matrice 600",
        17 to "DJI Phantom 3 SE", 18 to "DJI Matrice 200", 21 to "DJI Spark",
        23 to "DJI Matrice 600 Pro", 24 to "DJI Mavic Air", 25 to "DJI Matrice 210",
        26 to "DJI Matrice 210 RTK", 28 to "DJI Phantom 4 Adv", 31 to "DJI Matrice 200 V2",
        33 to "DJI Matrice 210 V2", 34 to "DJI Matrice 210 RTK V2", 35 to "DJI Phantom 4 RTK",
        36 to "DJI Phantom 4 Pro V2", 41 to "DJI Mavic 2", 42 to "DJI Mavic 2 Enterprise",
        44 to "DJI Phantom 4 Multispectral", 51 to "DJI Mavic 2 Enterprise Dual",
        53 to "DJI Mavic Mini", 58 to "DJI Mavic Air 2", 59 to "DJI Mini 2",
        60 to "DJI Matrice 300 RTK", 61 to "DJI DJI FPV", 63 to "DJI Mini SE",
        66 to "DJI Air 2S", 67 to "DJI Mavic 2 Enterprise Adv", 68 to "DJI Mavic 3",
        69 to "DJI Mavic 3 Cine", 70 to "DJI Matrice 30", 71 to "DJI Matrice 30T",
        73 to "DJI Mini 3 Pro", 74 to "DJI Avata", 77 to "DJI Mavic 3 Enterprise",
        78 to "DJI Mavic 3 Thermal", 79 to "DJI Mavic 3 Classic", 80 to "DJI Mini 3",
        81 to "DJI Inspire 3", 82 to "DJI Mavic 3 Pro", 84 to "DJI Air 3",
        86 to "DJI Mini 4 Pro", 89 to "DJI Matrice 350 RTK", 90 to "DJI Avata 2",
        91 to "DJI Matrice 3D / Dock", 92 to "DJI Matrice 3TD / Dock", 93 to "DJI Mini 4K",
        95 to "DJI Air 3S", 96 to "DJI Neo", 97 to "DJI Flip", 99 to "DJI Matrice 4E / 4T",
        100 to "DJI Agras T20/T30/T40/T50",
    )

    /** Parse BLE service data under UUID 0xFFFA. */
    fun parseBleServiceData(data: ByteArray): RemoteIdInfo? {
        if (data.size < 2 + MSG_SIZE || (data[0].toInt() and 0xFF) != APP_CODE) return null
        return parseMessage(data, 2)
    }

    /** Parse a Wi-Fi vendor-specific element body (starting with the 3-byte OUI): ASTM F3411, French Drone ID, or DJI DroneID. */
    fun parseWifiVendorElement(body: ByteArray): RemoteIdInfo? {
        if (body.size < 4) return null
        val oui = body.copyOfRange(0, 3)
        return when {
            oui.contentEquals(WIFI_OUI) && body.size >= 5 + 3 && (body[3].toInt() and 0xFF) == APP_CODE -> parseMessage(body, 5)
            oui.contentEquals(FRENCH_OUI) && (body[3].toInt() and 0xFF) == 0x01 -> parseFrenchWifiElement(body)
            oui.contentEquals(DJI_OUI) -> parseDjiWifiElement(body)
            else -> null
        }
    }

    /** Parse one ASTM F3411 message (or a message pack) starting at [offset]. */
    fun parseMessage(b: ByteArray, offset: Int): RemoteIdInfo? {
        if (b.size - offset < 2) return null
        return when ((b[offset].toInt() and 0xF0) ushr 4) {
            0xF -> {
                val size = b[offset + 1].toInt() and 0xFF
                val count = b.getOrNull(offset + 2)?.toInt()?.and(0xFF) ?: return null
                if (size != MSG_SIZE) return null
                var info: RemoteIdInfo? = null
                val limit = count.coerceAtMost(10)
                for (i in 0 until limit) {
                    val start = offset + 3 + i * MSG_SIZE
                    if (start + MSG_SIZE > b.size) break
                    single(b, start)?.let { info = info?.merge(it) ?: it }
                }
                info
            }
            else -> if (b.size - offset >= MSG_SIZE) single(b, offset) else null
        }
    }

    private fun validCoord(lat: Double, lon: Double): Boolean =
        !(lat == 0.0 && lon == 0.0) && lat in -90.0..90.0 && lon in -180.0..180.0

    private fun single(b: ByteArray, o: Int): RemoteIdInfo? = when ((b[o].toInt() and 0xF0) ushr 4) {
        0 -> {
            val idType = (b[o + 1].toInt() and 0xF0) ushr 4
            val ua = b[o + 1].toInt() and 0x0F
            RemoteIdInfo(
                serial = ascii(b, o + 2, 20),
                idType = idType,
                idTypeLabel = ID_TYPES[idType],
                uaType = UA_TYPES.getOrNull(ua),
            )
        }
        1 -> {
            val flags = b[o + 1].toInt() and 0xFF
            val opCode = (flags ushr 4) and 0x0F
            val heightRef = if ((flags and 0x04) != 0) "AGL" else "Above Takeoff"
            val ewDirection = (flags and 0x02) != 0
            val speedMult = (flags and 0x01) != 0
            val rawDir = b[o + 2].toInt() and 0xFF
            val dir = if (rawDir > 180) null else (rawDir + if (ewDirection) 180 else 0).takeIf { it in 0..359 }
            val rawSpeed = b[o + 3].toInt() and 0xFF
            val speed = if (rawSpeed == 255) null else if (speedMult) rawSpeed * 0.75 + 255 * 0.25 else rawSpeed * 0.25
            val rawVs = b[o + 4].toInt() // signed byte
            val vertSpeed = if (rawVs == 63) null else rawVs * 0.5
            val lat = int32Le(b, o + 5) * 1e-7
            val lon = int32Le(b, o + 9) * 1e-7
            val valid = validCoord(lat, lon)
            val accByte = b[o + 19].toInt() and 0xFF
            val vAcc = VERT_ACC.getOrNull((accByte ushr 4) and 0x0F)
            val hAcc = HORIZ_ACC.getOrNull(accByte and 0x0F)
            val rawTs = u16Le(b, o + 21)
            val tsS = if (rawTs == 0xFFFF || rawTs == 0) null else rawTs * 0.1
            RemoteIdInfo(
                lat = if (valid) lat else null,
                lon = if (valid) lon else null,
                baroAltitudeM = altitude(b, o + 13),
                altitudeM = altitude(b, o + 15),
                heightAglM = altitude(b, o + 17),
                heightRef = heightRef,
                speedMps = speed,
                verticalSpeedMps = vertSpeed,
                headingDeg = dir?.toDouble(),
                opStatus = OP_STATUSES[opCode],
                isEmergency = opCode == 3 || opCode == 4,
                horizAccM = hAcc,
                vertAccM = vAcc,
                timestampS = tsS,
            )
        }
        2 -> {
            val authCode = (b[o + 1].toInt() and 0xF0) ushr 4
            RemoteIdInfo(authType = AUTH_TYPES[authCode] ?: "Auth type $authCode")
        }
        3 -> {
            val dType = b[o + 1].toInt() and 0xFF
            RemoteIdInfo(
                description = ascii(b, o + 2, 23),
                selfIdType = SELF_ID_TYPES[dType],
                isEmergency = dType == 1,
            )
        }
        4 -> {
            val flags = b[o + 1].toInt() and 0xFF
            val locType = OP_LOC_TYPES[flags and 0x03]
            val classType = (flags ushr 2) and 0x07
            val lat = int32Le(b, o + 2) * 1e-7
            val lon = int32Le(b, o + 6) * 1e-7
            val valid = validCoord(lat, lon)
            val count = u16Le(b, o + 10).takeIf { it in 1..10_000 }
            val radius = (b[o + 12].toInt() and 0xFF).takeIf { it > 0 }?.times(10)
            val ceiling = altitude(b, o + 13)
            val floor = altitude(b, o + 15)
            val euByte = b[o + 17].toInt() and 0xFF
            val euClass = if (classType == 1 && euByte != 0) {
                val cat = EU_CATEGORIES[(euByte ushr 4) and 0x0F]
                val cls = (euByte and 0x0F).takeIf { it > 0 }?.let { "C${it - 1}" }
                listOfNotNull(cat, cls).joinToString(" ").ifEmpty { null }
            } else null
            RemoteIdInfo(
                operatorLat = if (valid) lat else null,
                operatorLon = if (valid) lon else null,
                operatorLocType = locType,
                operatorAltM = altitude(b, o + 18),
                areaCount = count,
                areaRadiusM = radius,
                areaCeilingM = ceiling,
                areaFloorM = floor,
                uaCategoryEu = euClass,
            )
        }
        5 -> RemoteIdInfo(operatorId = ascii(b, o + 2, 20))
        else -> null
    }

    /** Parse French DGAC Drone ID Wi-Fi beacon vendor IE (OUI 6A:5C:35, type 0x01, TLV stream). */
    fun parseFrenchWifiElement(body: ByteArray): RemoteIdInfo? {
        if (body.size < 6 || !body.copyOfRange(0, 3).contentEquals(FRENCH_OUI) || (body[3].toInt() and 0xFF) != 0x01) return null
        var serial: String? = null
        var lat: Double? = null; var lon: Double? = null
        var altM: Double? = null; var heightAglM: Double? = null
        var opLat: Double? = null; var opLon: Double? = null
        var speedMps: Double? = null; var headingDeg: Double? = null
        var i = 4
        var fields = 0
        while (i + 1 < body.size) {
            val t = body[i].toInt() and 0xFF
            val len = body[i + 1].toInt() and 0xFF
            val start = i + 2
            if (len <= 0 || start + len > body.size) break
            when (t) {
                0x02 -> { if (serial == null) serial = ascii(body, start, len); fields++ }
                0x03 -> { serial = ascii(body, start, len) ?: serial; fields++ }
                0x04 -> if (len == 4) { lat = int32Be(body, start) * 1e-5; fields++ }
                0x05 -> if (len == 4) { lon = int32Be(body, start) * 1e-5; fields++ }
                0x06 -> if (len == 2) { altM = int16Be(body, start).toDouble(); fields++ }
                0x07 -> if (len == 2) { heightAglM = int16Be(body, start).toDouble(); fields++ }
                0x08 -> if (len == 4) { opLat = int32Be(body, start) * 1e-5; fields++ }
                0x09 -> if (len == 4) { opLon = int32Be(body, start) * 1e-5; fields++ }
                0x0A -> if (len == 1) { speedMps = (body[start].toInt() and 0xFF).toDouble(); fields++ }
                0x0B -> if (len == 2) { headingDeg = u16Be(body, start).takeIf { it in 0..359 }?.toDouble(); fields++ }
            }
            i = start + len
        }
        if (fields == 0) return null
        val droneValid = lat != null && lon != null && validCoord(lat, lon)
        val opValid = opLat != null && opLon != null && validCoord(opLat, opLon)
        return RemoteIdInfo(
            serial = serial,
            lat = if (droneValid) lat else null,
            lon = if (droneValid) lon else null,
            altitudeM = altM,
            heightAglM = heightAglM,
            heightRef = if (heightAglM != null) "AGL" else null,
            speedMps = speedMps,
            headingDeg = headingDeg,
            operatorLat = if (opValid) opLat else null,
            operatorLon = if (opValid) opLon else null,
            operatorLocType = if (opValid) "Takeoff" else null,
            protocol = "French Drone ID",
        )
    }

    /**
     * Parse DJI proprietary DroneID Wi-Fi beacon vendor IE (OUI 26:37:12).
     * Decodes unencrypted Flight Info v1/v2 frames (serial, drone lat/lon/alt/AGL/velocity/heading,
     * pilot/app lat/lon, home point, DJI product model), and falls back cleanly to presence detection
     * on compact/encrypted frames so a DJI DroneID beacon is never silently dropped.
     */
    fun parseDjiWifiElement(body: ByteArray): RemoteIdInfo? {
        if (body.size < 4 || !body.copyOfRange(0, 3).contentEquals(DJI_OUI)) return null
        // Locate Flight Info subcommand 0x10 (after 3-byte vendor header 58 62 13, or directly after OUI).
        val sub = when {
            body.size >= 8 && (body[6].toInt() and 0xFF) == 0x10 && (body[7].toInt() and 0xFF) in 1..2 -> 6
            body.size >= 5 && (body[3].toInt() and 0xFF) == 0x10 && (body[4].toInt() and 0xFF) in 1..2 -> 3
            else -> -1
        }
        if (sub < 0 || sub + 70 > body.size) {
            return RemoteIdInfo(protocol = "DJI DroneID", description = "DJI DroneID Wi-Fi beacon (compact/encrypted)")
        }
        val serial = ascii(body, sub + 7, 16)
        fun radDeg(off: Int): Double = int32Le(body, off) / 1e7 * 180.0 / PI
        val lon = radDeg(sub + 23)
        val lat = radDeg(sub + 27)
        val droneOk = validCoord(lat, lon)
        val altM = int16Le(body, sub + 31).toDouble()
        val heightAglM = int16Le(body, sub + 33).toDouble()
        val vNorth = int16Le(body, sub + 35) / 100.0
        val vEast = int16Le(body, sub + 37) / 100.0
        val vUp = int16Le(body, sub + 39) / 100.0
        val speedMps = hypot(vNorth, vEast)
        val headingDeg = if (speedMps >= 0.2) ((Math.toDegrees(atan2(vEast, vNorth)) + 360.0) % 360.0) else null
        val opLat = radDeg(sub + 53)
        val opLon = radDeg(sub + 57)
        val opOk = validCoord(opLat, opLon)
        val homeLon = radDeg(sub + 61)
        val homeLat = radDeg(sub + 65)
        val homeOk = validCoord(homeLat, homeLon)
        val prodId = body[sub + 69].toInt() and 0xFF
        val product = DJI_PRODUCTS[prodId] ?: if (prodId > 0) "DJI model #$prodId" else null
        return RemoteIdInfo(
            serial = serial,
            uaType = "Multirotor / helicopter",
            lat = if (droneOk) lat else null,
            lon = if (droneOk) lon else null,
            altitudeM = altM,
            heightAglM = heightAglM,
            heightRef = "AGL",
            speedMps = speedMps,
            verticalSpeedMps = vUp,
            headingDeg = headingDeg,
            operatorLat = if (opOk) opLat else if (homeOk) homeLat else null,
            operatorLon = if (opOk) opLon else if (homeOk) homeLon else null,
            operatorLocType = if (opOk) "Live GNSS" else if (homeOk) "Takeoff" else null,
            homeLat = if (homeOk) homeLat else null,
            homeLon = if (homeOk) homeLon else null,
            djiProductType = product,
            protocol = "DJI DroneID",
        )
    }

    private fun u16Le(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun int16Le(b: ByteArray, i: Int): Int = u16Le(b, i).toShort().toInt()
    private fun u16Be(b: ByteArray, i: Int): Int = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
    private fun int16Be(b: ByteArray, i: Int): Int = u16Be(b, i).toShort().toInt()
    private fun int32Le(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8) or ((b[i + 2].toInt() and 0xFF) shl 16) or (b[i + 3].toInt() shl 24)
    private fun int32Be(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) shl 24) or ((b[i + 1].toInt() and 0xFF) shl 16) or ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)

    /** Altitude encoding: uint16 × 0.5 − 1000 m; 0 means unknown. */
    private fun altitude(b: ByteArray, i: Int): Double? {
        val raw = u16Le(b, i)
        return if (raw == 0) null else raw * 0.5 - 1000.0
    }

    private fun ascii(b: ByteArray, i: Int, len: Int): String? =
        String(b.copyOfRange(i, minOf(i + len, b.size)), Charsets.US_ASCII)
            .filter { it in ' '..'~' }.trim().ifBlank { null }
}
