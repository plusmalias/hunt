package com.hunt.core.detect

/**
 * Pure-Kotlin importer & exporter for RSI-1 (`radio-signature-interchange`, formatVersion 1),
 * the open signature format used by Fieldwatch and compatible tools. Zero external JSON libraries.
 *
 * Maps RSI fleet rules (`MANUFACTURER_ID`, `SERVICE_UUID` 16-bit & 128-bit, `OUI`, `NAME_GLOB`,
 * `NAME_CONTAINS`) into Hunt [FingerprintDb.Fp] rows and exports Hunt rows back to valid RSI-1 JSON.
 */
object RsiCodec {

    private val UUID16_RE = Regex("^[0-9A-Fa-f]{4}$")
    private val UUID128_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val OUI_RE = Regex("^[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}$")

    /** Parse an RSI-1 JSON file into Hunt [FingerprintDb.Fp] rules (malformed entries skipped safely). */
    @Suppress("UNCHECKED_CAST")
    fun parseRsi(json: String): List<FingerprintDb.Fp> {
        val root = parseJson(json) as? Map<String, Any?> ?: return emptyList()
        val fleets = root["fleets"] as? List<*> ?: return emptyList()
        val publisher = (root["publisher"] as? String)?.ifBlank { "RSI" } ?: "RSI"
        val out = ArrayList<FingerprintDb.Fp>()
        for (item in fleets) {
            val f = item as? Map<String, Any?> ?: continue
            if (f["enabled"] == false) continue
            val name = (f["name"] as? String)?.trim()?.ifEmpty { null } ?: continue
            val kind = (f["kind"] as? String)?.uppercase().orEmpty()
            val attn = (f["attentionNote"] as? String).orEmpty().trim()
            val notes = (f["notes"] as? String).orEmpty().trim()
            val cat = mapCategory(kind)
            val grade = when {
                attn.isNotEmpty() || kind in setOf("SURVEILLANCE", "LAW_ENFORCEMENT", "GLASSES") -> FingerprintDb.Grade.ALERT
                cat == "identity" -> FingerprintDb.Grade.INFO
                else -> FingerprintDb.Grade.NOTICE
            }
            val rules = f["rules"] as? List<*> ?: continue
            for (rObj in rules) {
                val r = rObj as? Map<String, Any?> ?: continue
                if (r["enabled"] == false) continue
                val rKind = (r["kind"] as? String)?.uppercase().orEmpty()
                val text = (r["text"] as? String)?.trim().orEmpty()
                val radio = (r["radio"] as? String)?.uppercase().orEmpty()
                val cid = (r["companyId"] as? Number)?.toInt() ?: 0
                val dataPrefixHex = (r["dataPrefixHex"] as? String)?.trim().orEmpty()
                when (rKind) {
                    "MANUFACTURER_ID" -> if (cid in 1..0xFFFF && dataPrefixHex.isEmpty()) {
                        out += FingerprintDb.Fp("ble_cid", "0x%04X".format(cid), cat, name, grade, "RSI:$publisher", notes)
                    }
                    "SERVICE_UUID", "SERVICE_DATA" -> if (rKind == "SERVICE_UUID" || dataPrefixHex.isEmpty()) {
                        val clean = text.removePrefix("0x").removePrefix("0X").trim()
                        when {
                            UUID16_RE.matches(clean) ->
                                out += FingerprintDb.Fp("ble_svc16", "0x${clean.uppercase()}", cat, name, grade, "RSI:$publisher", notes)
                            UUID128_RE.matches(clean.lowercase()) ->
                                out += FingerprintDb.Fp("ble_svc128", clean.lowercase(), cat, name, grade, "RSI:$publisher", notes)
                        }
                    }
                    "OUI" -> {
                        val norm = normalizeOui(text)
                        if (norm != null) {
                            out += FingerprintDb.Fp("mac_oui", norm, cat, name, grade, "RSI:$publisher", notes)
                        }
                    }
                    "NAME_GLOB", "NAME_CONTAINS" -> if (text.length >= 3) {
                        val rx = if (rKind == "NAME_GLOB") globToRegex(text) else Regex.escape(text)
                        if (runCatching { Regex(rx, RegexOption.IGNORE_CASE) }.isSuccess) {
                            if (radio == "WIFI") {
                                out += FingerprintDb.Fp("wifi_ssid", rx, cat, name, grade, "RSI:$publisher", notes)
                            } else {
                                out += FingerprintDb.Fp("ble_name", rx, cat, name, grade, "RSI:$publisher", notes)
                                if (radio.isEmpty()) {
                                    out += FingerprintDb.Fp("wifi_ssid", rx, cat, name, grade, "RSI:$publisher", notes)
                                }
                            }
                        }
                    }
                }
            }
        }
        return out
    }

    /** Export Hunt [FingerprintDb.Fp] rows into a standard RSI-1 JSON document. */
    fun exportRsi(rows: Collection<FingerprintDb.Fp>, publisher: String = "hunt", exportedAt: String = ""): String {
        val grouped = rows.filter { it.category != "identity" }.groupBy { it.category to it.label }
        val sb = StringBuilder(4096)
        sb.append("{\n")
        sb.append("  \"format\": \"radio-signatures\",\n")
        sb.append("  \"formatVersion\": 1,\n")
        sb.append("  \"exportedAt\": ").append(q(exportedAt)).append(",\n")
        sb.append("  \"appVersion\": \"hunt\",\n")
        sb.append("  \"publisher\": ").append(q(publisher)).append(",\n")
        sb.append("  \"fleets\": [\n")
        val entries = grouped.entries.toList()
        entries.forEachIndexed { idx, (key, fps) ->
            val (cat, label) = key
            val id = "hunt-" + (cat + "-" + label).lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(48)
            val rsiKind = toRsiKind(cat)
            val attn = if (fps.any { it.grade == FingerprintDb.Grade.ALERT }) label else ""
            val notes = fps.firstOrNull { it.note.isNotBlank() }?.note.orEmpty()
            val rules = fps.mapNotNull { fpToRsiRule(it) }
            sb.append("    {\n")
            sb.append("      \"id\": ").append(q(id)).append(",\n")
            sb.append("      \"name\": ").append(q(label)).append(",\n")
            sb.append("      \"enabled\": true,\n")
            sb.append("      \"matchAny\": true,\n")
            sb.append("      \"kind\": ").append(q(rsiKind)).append(",\n")
            sb.append("      \"notes\": ").append(q(notes)).append(",\n")
            sb.append("      \"attentionNote\": ").append(q(attn)).append(",\n")
            sb.append("      \"publisher\": ").append(q(publisher)).append(",\n")
            sb.append("      \"rules\": [")
            if (rules.isNotEmpty()) {
                sb.append("\n")
                rules.forEachIndexed { rIdx, r ->
                    sb.append("        ").append(r)
                    if (rIdx + 1 < rules.size) sb.append(",")
                    sb.append("\n")
                }
                sb.append("      ")
            }
            sb.append("]\n")
            sb.append("    }").append(if (idx + 1 < entries.size) ",\n" else "\n")
        }
        sb.append("  ]\n}\n")
        return sb.toString()
    }

    private fun fpToRsiRule(fp: FingerprintDb.Fp): String? {
        return when (fp.type) {
            "ble_cid" -> {
                val cid = fp.value.removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: return null
                """{"kind":"MANUFACTURER_ID","text":"","companyId":$cid,"dataPrefixHex":"","radio":"BLE","enabled":true}"""
            }
            "ble_svc16" -> {
                val u = fp.value.removePrefix("0x").removePrefix("0X").uppercase()
                """{"kind":"SERVICE_UUID","text":${q(u)},"companyId":0,"dataPrefixHex":"","radio":"BLE","enabled":true}"""
            }
            "ble_svc128" -> """{"kind":"SERVICE_UUID","text":${q(fp.value.lowercase())},"companyId":0,"dataPrefixHex":"","radio":"BLE","enabled":true}"""
            "mac_oui" -> """{"kind":"OUI","text":${q(fp.value.uppercase())},"companyId":0,"dataPrefixHex":"","radio":null,"enabled":true}"""
            "ble_name" -> exportNameRule(fp.value, "BLE")
            "wifi_ssid" -> exportNameRule(fp.value, "WIFI")
            else -> null
        }
    }

    private val REGEX_META_RE = Regex("""(?<!\\)[()\[\]{}|+*?.]""")

    private fun exportNameRule(rx: String, radio: String): String? {
        val anchoredStart = rx.startsWith("^")
        val anchoredEnd = rx.endsWith("$") && !rx.endsWith("\\$")
        val body = rx.removePrefix("^").let { if (anchoredEnd) it.dropLast(1) else it }
        if (REGEX_META_RE.containsMatchIn(body)) return null
        val literal = body.replace(Regex("""\\(.)"""), "$1").take(48)
        if (literal.length < 3) return null
        val (kind, text) = when {
            anchoredStart && anchoredEnd -> "NAME_GLOB" to literal
            anchoredStart -> "NAME_GLOB" to "$literal*"
            else -> "NAME_CONTAINS" to literal
        }
        return """{"kind":"$kind","text":${q(text)},"companyId":0,"dataPrefixHex":"","radio":"$radio","enabled":true}"""
    }

    private fun mapCategory(rsiKind: String): String = when (rsiKind) {
        "LAW_ENFORCEMENT" -> "police"
        "SURVEILLANCE" -> "alpr_camera"
        "GLASSES" -> "camera_glasses"
        "CAMERA" -> "camera"
        "DRONE" -> "drone"
        "FINDER" -> "tracker"
        "HACKING" -> "hacking_tool"
        "TWO_WAY", "MESH" -> "two_way_radio"
        "WEARABLE" -> "camera_glasses"
        else -> "identity"
    }

    private fun toRsiKind(cat: String): String = when (cat) {
        "police", "public_safety", "emergency_vehicle", "forensics" -> "LAW_ENFORCEMENT"
        "alpr_camera", "gunshot_sensor" -> "SURVEILLANCE"
        "camera_glasses" -> "GLASSES"
        "camera", "hidden_camera" -> "CAMERA"
        "drone" -> "DRONE"
        "tracker" -> "FINDER"
        "fleet_tracker", "fleet_modem" -> "VEHICLE"
        "hacking_tool", "skimmer" -> "HACKING"
        "two_way_radio" -> "TWO_WAY"
        else -> "OTHER"
    }

    private fun normalizeOui(s: String): String? {
        val hex = s.filter { it.isLetterOrDigit() }.uppercase()
        if (hex.length < 6) return null
        val out = "${hex.substring(0, 2)}:${hex.substring(2, 4)}:${hex.substring(4, 6)}"
        return if (OUI_RE.matches(out)) out else null
    }

    private fun globToRegex(glob: String): String {
        val sb = StringBuilder("^")
        for (ch in glob) when (ch) {
            '*' -> sb.append(".*")
            '?' -> sb.append(".")
            in ".+()[]{}|^$\\" -> sb.append('\\').append(ch)
            else -> sb.append(ch)
        }
        sb.append("$")
        return sb.toString()
    }

    private fun q(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
        return sb.append('"').toString()
    }

    // ---- Minimal recursive-descent JSON parser (RFC 8259) ----

    private fun parseJson(src: String): Any? {
        var i = 0
        val n = src.length
        fun ws() { while (i < n && src[i] <= ' ') i++ }
        fun str(): String {
            i++ // skip opening '"'
            val sb = StringBuilder()
            while (i < n) {
                val c = src[i++]
                if (c == '"') return sb.toString()
                if (c == '\\' && i < n) {
                    when (val e = src[i++]) {
                        '"', '\\', '/' -> sb.append(e)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> if (i + 4 <= n) {
                            sb.append(src.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: '?')
                            i += 4
                        }
                        else -> sb.append(e)
                    }
                } else sb.append(c)
            }
            return sb.toString()
        }
        fun value(): Any? {
            ws()
            if (i >= n) return null
            return when (src[i]) {
                '{' -> {
                    i++
                    val m = LinkedHashMap<String, Any?>()
                    ws()
                    if (i < n && src[i] == '}') { i++; return m }
                    while (i < n) {
                        ws()
                        if (i >= n || src[i] != '"') break
                        val k = str()
                        ws()
                        if (i < n && src[i] == ':') i++
                        m[k] = value()
                        ws()
                        if (i < n && src[i] == ',') { i++; continue }
                        if (i < n && src[i] == '}') { i++; break }
                        break
                    }
                    m
                }
                '[' -> {
                    i++
                    val l = ArrayList<Any?>()
                    ws()
                    if (i < n && src[i] == ']') { i++; return l }
                    while (i < n) {
                        l += value()
                        ws()
                        if (i < n && src[i] == ',') { i++; continue }
                        if (i < n && src[i] == ']') { i++; break }
                        break
                    }
                    l
                }
                '"' -> str()
                't' -> { i += 4; true }
                'f' -> { i += 5; false }
                'n' -> { i += 4; null }
                else -> {
                    val start = i
                    while (i < n && src[i] in "-0123456789.eE+") i++
                    val tok = src.substring(start, i)
                    tok.toLongOrNull() ?: tok.toDoubleOrNull()
                }
            }
        }
        return runCatching { value() }.getOrNull()
    }
}
