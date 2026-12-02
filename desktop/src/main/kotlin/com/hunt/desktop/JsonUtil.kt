package com.hunt.desktop

import java.util.Locale

/**
 * Tiny zero-dependency JSON builder and flat-object parser for Hunt Desktop's local HTTP API
 * and session metadata files. Keeps the :desktop module 100% offline-buildable with no external JSON libs.
 */
object JsonUtil {

    fun quote(s: String?): String {
        if (s == null) return "null"
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append(String.format(Locale.US, "\\u%04x", c.code)) else sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    fun num(v: Double?): String = if (v == null || v.isNaN() || v.isInfinite()) "null" else String.format(Locale.US, "%.6f", v).trimEnd('0').trimEnd('.')

    fun num2(v: Double?): String = if (v == null || v.isNaN() || v.isInfinite()) "null" else String.format(Locale.US, "%.2f", v)

    fun obj(vararg pairs: Pair<String, Any?>): String {
        val sb = StringBuilder(pairs.size * 24 + 8).append('{')
        var first = true
        for ((k, v) in pairs) {
            if (!first) sb.append(',')
            first = false
            sb.append(quote(k)).append(':').append(encode(v))
        }
        return sb.append('}').toString()
    }

    fun arr(items: Iterable<Any?>): String {
        val sb = StringBuilder().append('[')
        var first = true
        for (item in items) {
            if (!first) sb.append(',')
            first = false
            sb.append(encode(item))
        }
        return sb.append(']').toString()
    }

    /** Wrapper for pre-encoded raw JSON fragments. */
    @JvmInline
    value class Raw(val json: String)

    fun encode(v: Any?): String = when (v) {
        null -> "null"
        is Raw -> v.json
        is String -> quote(v)
        is Boolean -> if (v) "true" else "false"
        is Int, is Long, is Short, is Byte -> v.toString()
        is Double -> num(v)
        is Float -> num(v.toDouble())
        is DoubleArray -> arr(v.asIterable())
        is IntArray -> arr(v.asIterable())
        is Iterable<*> -> arr(v)
        is Map<*, *> -> {
            val sb = StringBuilder().append('{')
            var first = true
            for ((k, mv) in v) {
                if (!first) sb.append(',')
                first = false
                sb.append(quote(k.toString())).append(':').append(encode(mv))
            }
            sb.append('}').toString()
        }
        else -> quote(v.toString())
    }

    /** Extract a string field from a flat JSON object body (handles escaped quotes/slashes). */
    fun getString(json: String, key: String): String? {
        val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").find(json) ?: return null
        val raw = m.groupValues[1]
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val n = raw[i + 1]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'u' -> if (i + 5 < raw.length) {
                        val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                        if (code != null) { sb.append(code.toChar()); i += 4 } else sb.append('u')
                    }
                    else -> sb.append(n)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    fun getDouble(json: String, key: String): Double? =
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)")
            .find(json)?.groupValues?.get(1)?.toDoubleOrNull()

    fun getInt(json: String, key: String): Int? = getDouble(json, key)?.toInt()

    fun getLong(json: String, key: String): Long? = getDouble(json, key)?.toLong()

    fun getBool(json: String, key: String): Boolean? =
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(true|false)").find(json)?.groupValues?.get(1)?.toBooleanStrictOrNull()
}
