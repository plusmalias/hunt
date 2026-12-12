package com.hunt.core.detect

/**
 * Turns a captured advert's summary ("c:034D,004C s:FE6B,FC81 u:12ab34cd tx:-59") into the robust
 * signature candidates a user can promote into a live rule — the field-capture → alert loop.
 *
 * Only *robust* evidence is offered: Bluetooth SIG company IDs (`c:`) and 16-bit service UUIDs (`s:`).
 * Names and OUIs are deliberately NOT offered, and 128-bit service UUIDs are skipped because the
 * summary only carries their first 8 hex (not enough to write an exact rule) — this keeps a
 * user-made signature on the same accurate-evidence footing as the bundled DB (weak evidence is shown
 * but never alerts), so a Fitbit named "FLEX2" can never again be promoted into a "police" alert.
 */
object SignatureFromAdvert {
    /** One promotable piece of evidence pulled from an advert summary. */
    data class Candidate(val type: String, val value: String, val human: String)

    private fun norm(hex: String) = "0x" + hex.trim().removePrefix("0x").removePrefix("0X").uppercase()

    /** Robust candidates (company IDs + 16-bit service UUIDs) from an advert summary; most-specific first, deduped. */
    fun candidates(adv: String): List<Candidate> {
        val out = LinkedHashMap<String, Candidate>()
        for (tok in adv.trim().split(' ')) {
            val (type, prefix, human) = when {
                tok.startsWith("c:") -> Triple("ble_cid", "c:", "Company ID")
                tok.startsWith("s:") -> Triple("ble_svc16", "s:", "Service UUID")
                else -> continue
            }
            for (raw in tok.removePrefix(prefix).split(',')) {
                val h = raw.trim()
                if (h.isEmpty() || !h.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) continue
                val value = norm(h)
                out[type + value] = Candidate(type, value, "$human $value")
            }
        }
        return out.values.toList()
    }

    /** Build a user rule from a chosen candidate. Robust evidence → ALERT (never demoted by HuntIdent). */
    fun rule(c: Candidate, category: String, label: String, note: String): FingerprintDb.Fp =
        FingerprintDb.Fp(c.type, c.value, category, label.ifBlank { "User signature" },
            FingerprintDb.Grade.ALERT, "USER", note)
}
