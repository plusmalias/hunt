package com.hunt.core.ident

/**
 * Offline BLE/Wi-Fi brand and product catalog ported from Orca (iOS) BrandDatabase
 * (curated automotive, mobility, TV, camera, smart-home, audio, wearable, health,
 * industrial, and Home Assistant / Theengs verified matchers — ~800 entries).
 *
 * Loaded lazily from `/devices/brands.tsv` with indexed lookups by SIG company ID,
 * 16-bit & 128-bit service UUID, anchored name regex, name prefix (boundary-guarded
 * for short prefixes), and whole-word / camelCase tokens.
 */
object BrandDb {

    enum class Via(val label: String) {
        COMPANY("SIG company ID"),
        SERVICE("service UUID"),
        REGEX("name pattern"),
        PREFIX("name prefix"),
        TOKEN("name keyword"),
        VENDOR("vendor name"),
    }

    data class Entry(
        val brand: String,
        val kind: DeviceKind,
        val product: String?,
        val prefixes: List<String>,
        val tokens: List<String>,
        val regexes: List<String>,
        val companyIds: List<Int>,
        val services16: List<Int>,
        val services128: List<String>,
        val conf: Int,
    )

    data class Match(
        val entry: Entry,
        val via: Via,
        val evidence: String,
        val score: Int,
    ) {
        val brand: String get() = entry.brand
        val kind: DeviceKind get() = entry.kind
        val product: String? get() = entry.product
    }

    private class Index(
        val entries: List<Entry>,
        val byCompany: Map<Int, List<Int>>,
        val bySvc16: Map<Int, List<Int>>,
        val bySvc128: Map<String, List<Int>>,
        val regexes: List<Triple<Regex, Int, String>>,
        val prefixesByChar: Map<Char, List<Pair<String, Int>>>,
        val tokensByFirst: Map<String, List<Pair<List<String>, Int>>>,
    )

    /** Standard GATT services almost any BLE device may expose — never brand-identifying. */
    private val GENERIC_SERVICES = setOf(0x1800, 0x1801, 0x1805, 0x180A, 0x180F, 0x1811)

    private val index: Index by lazy { load() }

    val size: Int get() = index.entries.size

    fun match(
        name: String? = null,
        vendor: String? = null,
        companyIds: Collection<Int> = emptyList(),
        services16: Collection<Int> = emptyList(),
        services128: Collection<String> = emptyList(),
    ): Match? = allMatches(name, vendor, companyIds, services16, services128).firstOrNull()

    fun allMatches(
        name: String? = null,
        vendor: String? = null,
        companyIds: Collection<Int> = emptyList(),
        services16: Collection<Int> = emptyList(),
        services128: Collection<String> = emptyList(),
    ): List<Match> {
        val ix = index
        val found = ArrayList<Match>(4)

        fun add(idx: Int, via: Via, evidence: String) {
            val e = ix.entries[idx]
            val base = when (via) {
                Via.COMPANY -> 95
                Via.SERVICE -> 90
                Via.REGEX -> 88
                Via.PREFIX -> 82
                Via.TOKEN -> 66
                Via.VENDOR -> 56
            }
            val adj = when {
                e.conf >= 3 -> 0
                e.conf == 2 -> -10
                else -> -18
            }
            val score = base + adj + minOf(evidence.length, 14) / 2
            if (score >= 48) found += Match(e, via, evidence, score)
        }

        for (c in companyIds) {
            ix.byCompany[c]?.forEach { add(it, Via.COMPANY, "0x%04X".format(c)) }
        }
        for (s in services16) {
            if (s !in GENERIC_SERVICES) ix.bySvc16[s]?.forEach { add(it, Via.SERVICE, "0x%04X".format(s)) }
        }
        for (u in services128) {
            val low = u.lowercase()
            ix.bySvc128[low]?.forEach { add(it, Via.SERVICE, low.take(8)) }
        }
        val cleanName = name?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanName != null) {
            val lower = cleanName.lowercase()
            for ((rx, idx, pat) in ix.regexes) {
                if (rx.matches(cleanName)) add(idx, Via.REGEX, pat)
            }
            ix.prefixesByChar[lower[0]]?.forEach { (p, idx) ->
                if (prefixMatches(lower, p)) add(idx, Via.PREFIX, p)
            }
            matchTokens(cleanName, ix) { idx, phrase -> add(idx, Via.TOKEN, phrase) }
        }
        val cleanVendor = vendor?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanVendor != null) {
            matchTokens(cleanVendor, ix) { idx, phrase -> add(idx, Via.VENDOR, phrase) }
        }

        // Best-scoring evidence per (brand, kind), preferring specific kinds over UNKNOWN when scores tie.
        val best = LinkedHashMap<String, Match>()
        for (m in found) {
            val prev = best[m.brand]
            if (prev == null || m.score > prev.score || (m.score == prev.score && prev.kind == DeviceKind.UNKNOWN && m.kind != DeviceKind.UNKNOWN)) {
                best[m.brand] = m
            }
        }
        return best.values.sortedWith(
            compareByDescending<Match> { it.score }
                .thenByDescending { it.kind != DeviceKind.UNKNOWN }
                .thenByDescending { it.evidence.length }
                .thenBy { it.brand },
        )
    }

    /**
     * Boundary-guarded prefix check: short prefixes (<= 4 chars, not ending in a delimiter) must be
     * followed by end-of-string or a non-letter so e.g. "jbl" matches "JBL Flip 6" / "JBL123" while
     * "nut" does not match "Nutrition".
     */
    private fun prefixMatches(lower: String, prefix: String): Boolean {
        if (!lower.startsWith(prefix)) return false
        if (prefix.length > 4 || !prefix.last().isLetter()) return true
        return lower.length == prefix.length || !lower[prefix.length].isLetter()
    }

    private fun matchTokens(text: String, ix: Index, hit: (Int, String) -> Unit) {
        for (words in listOf(splitWords(text), splitCamelWords(text))) {
            if (words.isEmpty()) continue
            for (i in words.indices) {
                val cands = ix.tokensByFirst[words[i]] ?: continue
                for ((phrase, idx) in cands) {
                    if (i + phrase.size <= words.size) {
                        var ok = true
                        for (j in 1 until phrase.size) {
                            if (words[i + j] != phrase[j]) { ok = false; break }
                        }
                        if (ok) hit(idx, phrase.joinToString(" "))
                    }
                }
            }
        }
    }

    internal fun splitWords(s: String): List<String> {
        val out = ArrayList<String>(4)
        val cur = StringBuilder()
        for (ch in s.lowercase()) {
            if (ch.isLetterOrDigit()) cur.append(ch)
            else if (cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0) }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    internal fun splitCamelWords(s: String): List<String> {
        val out = ArrayList<String>(6)
        val cur = StringBuilder()
        fun flush() { if (cur.isNotEmpty()) { out += cur.toString().lowercase(); cur.setLength(0) } }
        for (i in s.indices) {
            val ch = s[i]
            if (!ch.isLetterOrDigit()) { flush(); continue }
            if (cur.isNotEmpty()) {
                val prev = cur[cur.length - 1]
                val next = s.getOrNull(i + 1)
                val boundary = (prev.isLowerCase() && ch.isUpperCase()) ||
                    (prev.isLetter() && ch.isDigit()) || (prev.isDigit() && ch.isLetter()) ||
                    (prev.isUpperCase() && ch.isUpperCase() && next?.isLowerCase() == true)
                if (boundary) flush()
            }
            cur.append(ch)
        }
        flush()
        return out
    }

    private fun load(): Index {
        val entries = ArrayList<Entry>(820)
        val byCompany = HashMap<Int, MutableList<Int>>()
        val bySvc16 = HashMap<Int, MutableList<Int>>()
        val bySvc128 = HashMap<String, MutableList<Int>>()
        val regexes = ArrayList<Triple<Regex, Int, String>>()
        val prefixesByChar = HashMap<Char, MutableList<Pair<String, Int>>>()
        val tokensByFirst = HashMap<String, MutableList<Pair<List<String>, Int>>>()

        BrandDb::class.java.getResourceAsStream("/devices/brands.tsv")?.bufferedReader()?.useLines { lines ->
            lines.forEach { raw ->
                if (raw.isBlank() || raw.startsWith("#")) return@forEach
                val c = raw.split('\t')
                if (c.size < 9) return@forEach
                val brand = c[0].trim().ifEmpty { return@forEach }
                val kind = runCatching { DeviceKind.valueOf(c[1].trim()) }.getOrDefault(DeviceKind.UNKNOWN)
                val product = c[2].trim().ifEmpty { null }
                val prefixes = c[3].split(';').map { it.trim().lowercase() }.filter { it.length >= 2 }
                val tokens = c[4].split(';').map { it.trim().lowercase() }.filter { it.length >= 3 }
                val rxs = c[5].split(';').map { it.trim() }.filter { it.isNotEmpty() }
                val cids = c[6].split(';').mapNotNull { it.trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16) }
                val svcs16 = ArrayList<Int>()
                val svcs128 = ArrayList<String>()
                for (s in c[7].split(';')) {
                    val clean = s.trim()
                    if (clean.length == 4) clean.toIntOrNull(16)?.takeIf { it !in GENERIC_SERVICES }?.let { svcs16 += it }
                    else if (clean.length == 36) svcs128 += clean.lowercase()
                }
                val conf = c[8].trim().toIntOrNull() ?: 3
                val idx = entries.size
                entries += Entry(brand, kind, product, prefixes, tokens, rxs, cids, svcs16, svcs128, conf)

                for (cid in cids) byCompany.getOrPut(cid) { ArrayList(2) } += idx
                for (u16 in svcs16) bySvc16.getOrPut(u16) { ArrayList(2) } += idx
                for (u128 in svcs128) bySvc128.getOrPut(u128) { ArrayList(2) } += idx
                for (pat in rxs) runCatching { Regex(pat, RegexOption.IGNORE_CASE) }.getOrNull()?.let { regexes += Triple(it, idx, pat) }
                for (p in prefixes) prefixesByChar.getOrPut(p[0]) { ArrayList() } += p to idx
                for (t in tokens) {
                    val words = splitWords(t)
                    if (words.isNotEmpty()) tokensByFirst.getOrPut(words[0]) { ArrayList() } += words to idx
                }
            }
        }
        return Index(entries, byCompany, bySvc16, bySvc128, regexes, prefixesByChar, tokensByFirst)
    }
}
