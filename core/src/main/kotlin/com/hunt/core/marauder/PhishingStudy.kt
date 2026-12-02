package com.hunt.core.marauder

/**
 * The teaching content behind the phishing-study dashboard: the psychological levers a lure pulls, and a short
 * reference on how an evil-portal attack works, what users miss, and how a defender catches it. Pure data so the UI
 * just renders it (and it's unit-tested for completeness). Written for a learner moving into pentesting / blue-teaming.
 */

/** A psychological lever a phishing lure exploits. [match] keys let a template's note be tagged to a lever. */
data class PhishLever(val name: String, val principle: String, val example: String, val match: List<String>)

/** A section of the study reference. */
data class StudySection(val title: String, val body: String, val points: List<String>)

object PhishingStudy {

    val levers: List<PhishLever> = listOf(
        PhishLever("Authority", "People comply with figures or systems that seem official (IT, a bank, a router admin).",
            "A 'Single Sign-On' or 'router update' page implies the request is sanctioned.", listOf("authority", "sso", "admin", "official", "institution", "corporate")),
        PhishLever("Urgency", "A deadline or threat short-circuits careful thinking and forces a fast decision.",
            "'Unusual sign-in detected — verify now' pushes action before scrutiny.", listOf("urgency", "required", "expired", "alert", "immediately", "now")),
        PhishLever("Scarcity", "A limited offer makes people act before the chance is gone.",
            "'60 minutes free Wi-Fi' or 'limited offer' rushes the click.", listOf("scarcity", "free-offer", "limited", "free")),
        PhishLever("Familiarity / Trust", "A context or look you expect lowers your guard.",
            "A café or hotel portal matching the venue feels routine, so a login seems normal.", listOf("baseline", "context", "trust", "reassurance", "expected", "familiar")),
        PhishLever("Reward / Greed", "The promise of a prize overrides suspicion.",
            "'Claim 5 GB free data' trades a small gift for your details.", listOf("reward", "greed", "incentive", "prize", "gift")),
        PhishLever("Loss aversion", "Fear of losing something you have is a stronger driver than gaining.",
            "'Verify your subscription to keep watching' threatens a loss you'll act to avoid.", listOf("loss", "verify", "keep", "lose", "suspend")),
        PhishLever("Low friction", "A tiny ask (just an email, a pre-ticked box) feels harmless and slips through.",
            "'Enter your email and accept the terms' collects data with almost no resistance.", listOf("low-friction", "consent", "reciprocity", "survey", "small")),
    )

    /** Best-effort lever for a lure note, by keyword. Falls back to Familiarity/Trust. */
    fun leverFor(note: String): PhishLever {
        val n = note.lowercase()
        return levers.firstOrNull { l -> l.match.any { it in n } } ?: levers.first { it.name.startsWith("Familiarity") }
    }

    val reference: List<StudySection> = listOf(
        StudySection("How an evil-portal attack works",
            "An attacker stands up an open Wi-Fi with a captive portal — the 'sign in to continue' page a network shows before it lets you online. The page looks like a login, but it belongs to the attacker and logs whatever is typed. With a deauth or karma step first, a device can be pushed onto the twin without the user choosing it.",
            listOf("Open AP broadcast under a trusted-looking name",
                "Captive portal serves a login page over the local network",
                "Submitted credentials are logged, then the user is waved through or shown an error",
                "Deauth / evil-twin can force devices off the real AP onto the clone")),
        StudySection("The lure",
            "The page itself is social engineering. It borrows a context you expect and pulls one or two psychological levers so entering credentials feels like the normal thing to do. The strongest lures ask for exactly what fits the setting — a room number in a hotel, a work email at an 'SSO' page.",
            levers.map { "${it.name}: ${it.principle}" }),
        StudySection("Red flags users miss",
            "Most victims could have stopped at one of these. Teaching them is the blue-team payoff of running the exercise.",
            listOf("A Wi-Fi network should never need your email *password* to get online",
                "The page isn't HTTPS, or the domain is wrong / an IP address",
                "An open network you don't recognise, or two networks with the same name",
                "A 'security alert' or 'verify' arriving via a Wi-Fi portal, not the real service",
                "Auto-join connected you somewhere you never chose")),
        StudySection("How a defender catches it",
            "The same radio that serves the lure gives it away. Hunt's DEFEND tab flags the signatures; users have their own defences.",
            listOf("DEFEND: one radio advertising many SSIDs, a Pineapple fingerprint, or two BSSIDs sharing an SSID (evil twin)",
                "DEFEND: a deauth burst preceding the twin",
                "Users: turn off auto-join for open networks and forget old SSIDs",
                "Users: a password manager won't autofill on the wrong domain — that silence is a warning",
                "Orgs: WPA3 or 802.1X with server-certificate validation so a nameless twin can't be trusted")),
        StudySection("Rules of engagement",
            "This is a harassment-free study tool for your own lab. Transmitting a portal reaches real devices nearby, so it is for networks and devices you own or are explicitly authorised to test. The templates here are generic archetypes, never clones of a real brand.",
            listOf("Arm TX is off by default and gates every transmit",
                "Only run against your own kit or with written authorisation",
                "Captured data stays on the phone — nothing is uploaded",
                "Know the radio and computer-crime law where you are")),
    )
}
