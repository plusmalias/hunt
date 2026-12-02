package com.hunt.core.marauder

/**
 * Analysis for the phishing-study dashboard: it turns a pile of captured logins into something to learn from — a
 * conversion funnel (how many connected devices actually submitted), which lure caught the most, how reused the
 * passwords are, and a password-strength read on each one. Pure Kotlin, JVM-tested. For authorised lab study.
 */
enum class PassStrength { WEAK, MEDIUM, STRONG }

data class PassAnalysis(val strength: PassStrength, val reasons: List<String>, val common: Boolean)

object PhishAnalysis {
    /** A small set of the most-seen passwords, for the "this would have been cracked instantly" teaching point. */
    val COMMON = setOf(
        "password", "password1", "123456", "12345678", "123456789", "12345", "1234567", "qwerty", "qwerty123",
        "111111", "000000", "abc123", "letmein", "welcome", "admin", "admin123", "iloveyou", "monkey", "dragon",
        "football", "princess", "sunshine", "login", "passw0rd", "hunter2", "changeme", "secret", "root", "test",
    )

    fun analyze(pass: String): PassAnalysis {
        val p = pass.trim()
        if (p.isEmpty()) return PassAnalysis(PassStrength.WEAK, listOf("empty"), false)
        val common = p.lowercase() in COMMON
        val lower = p.any { it in 'a'..'z' }
        val upper = p.any { it in 'A'..'Z' }
        val digit = p.any { it.isDigit() }
        val symbol = p.any { !it.isLetterOrDigit() }
        val classes = listOf(lower, upper, digit, symbol).count { it }
        val reasons = ArrayList<String>()
        if (common) reasons.add("a top-common password — cracked instantly")
        if (p.length < 8) reasons.add("only ${p.length} characters")
        if (classes == 1) reasons.add(if (digit && !lower && !upper) "digits only" else "one character type")
        if (!digit) reasons.add("no digits")
        if (!symbol) reasons.add("no symbols")
        val strength = when {
            common || p.length < 8 || classes == 1 -> PassStrength.WEAK
            p.length >= 12 && classes >= 3 -> PassStrength.STRONG
            else -> PassStrength.MEDIUM
        }
        if (strength == PassStrength.STRONG && reasons.isEmpty()) reasons.add("long and mixed — would resist cracking")
        return PassAnalysis(strength, reasons, common)
    }

    data class Funnel(val visitors: Int, val captures: Int) {
        /** Submissions per connected device (0..1+); a crude "how convincing was the lure" read. */
        val rate: Double get() = if (visitors <= 0) 0.0 else captures.toDouble() / visitors
        val ratePct: Int get() = (rate * 100).toInt()
    }

    data class LureTally(val portal: String, val count: Int)

    /** Captures grouped by the portal/lure that caught them, most first. */
    fun tallies(creds: List<CredRecord>): List<LureTally> =
        creds.groupingBy { it.portal }.eachCount().map { LureTally(it.key, it.value) }.sortedByDescending { it.count }

    /** Passwords submitted more than once (reuse across victims/portals) — the real-world amplifier. */
    fun reusedPasswords(creds: List<CredRecord>): Set<String> =
        creds.groupingBy { it.pass }.eachCount().filter { it.value > 1 && it.key.isNotBlank() }.keys

    /** Headline study numbers. */
    data class Summary(val total: Int, val weak: Int, val reused: Int, val topLure: String?)
    fun summary(creds: List<CredRecord>): Summary {
        val weak = creds.count { analyze(it.pass).strength == PassStrength.WEAK }
        val reusedSet = reusedPasswords(creds)
        val reusedCount = creds.count { it.pass in reusedSet }
        return Summary(creds.size, weak, reusedCount, tallies(creds).firstOrNull()?.portal)
    }
}
