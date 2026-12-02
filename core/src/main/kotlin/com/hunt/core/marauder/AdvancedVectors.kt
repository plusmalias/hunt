package com.hunt.core.marauder

/**
 * The advanced / less-common phishing and credential-attack techniques, for hands-on study in an authorised lab.
 * Where a technique can actually run on Hunt's ESP captive portal it carries a [serveId] (a bundled template to
 * broadcast and analyse); the heavier ones (AiTM reverse-proxy, rogue 802.1X) need kit an ESP32 doesn't have, so
 * they are analysis modules — you study the mechanism, the traffic and the detection rather than run them here.
 *
 * Pure data, JVM-tested. The point is the *mechanism* and how to detect it, not a drop-in attack.
 */
enum class VectorTier { INTERMEDIATE, ADVANCED, EXPERT }

data class AdvVector(
    val id: String,
    val name: String,
    val tier: VectorTier,
    val tag: String,                 // short family label, e.g. "AiTM", "Rogue 802.1X"
    val summary: String,
    val howItWorks: List<String>,
    val handsOn: String,             // what you can actually do in Hunt
    val analyse: List<String>,       // what to look at / how to detect
    val defence: List<String>,
    val serveId: String? = null,     // bundled portal template id if it can be served on the ESP, else null
    val runsOnEsp: Boolean = false,  // true = hands-on on this hardware; false = study/analyse (needs other kit)
)

object AdvancedVectors {
    val all: List<AdvVector> = listOf(
        AdvVector("bitb", "Browser-in-the-Browser (BITB)", VectorTier.ADVANCED, "UI spoof", serveId = "adv_bitb", runsOnEsp = true,
            summary = "Renders a fake browser pop-up window *inside* the page — complete with a spoofed address bar and padlock showing a trusted domain — so the victim trusts a URL that was never real.",
            howItWorks = listOf(
                "The phishing page draws a window chrome (title bar, traffic lights, address bar) in HTML/CSS",
                "The fake address bar shows https://accounts.<trusted>/… with a lock icon",
                "The login form sits inside the fake window; there is no real second window",
                "Because people verify the URL by looking, the drawn URL defeats that check"),
            handsOn = "Serve the BITB template and open it on a test device — notice the address bar is page content, not the browser's.",
            analyse = listOf("The 'window' can't leave the page — drag it past the edge and it clips",
                "View source: the URL is text, not a navigation; there's no TLS on the real connection",
                "The real browser's own address bar still shows the portal's IP/origin"),
            defence = listOf("Judge the real browser chrome, not drawn pixels", "Use a password manager — it won't autofill a drawn URL",
                "Open the site yourself from a bookmark")),

        AdvVector("oauth", "OAuth consent phishing", VectorTier.ADVANCED, "Token abuse", serveId = "adv_oauth", runsOnEsp = true,
            summary = "Instead of stealing a password, the attacker asks the victim to 'Allow' a malicious app access to their account — the grant hands over a token, and MFA doesn't help because nothing was cracked.",
            howItWorks = listOf(
                "A real-looking consent screen: 'App X wants to read your mail / profile — Allow?'",
                "A real OAuth flow would return an access/refresh token to the attacker's app",
                "No password is phished; the victim authorises access themselves",
                "Tokens persist until revoked, surviving password changes"),
            handsOn = "Serve the consent template and see how natural 'Allow' feels after a sign-in; note it asks for permission, not a password.",
            analyse = listOf("Which scopes are requested (mail.read, offline_access are red flags)",
                "The app name/publisher is unverified", "Grants live in the account's 'connected apps', not the password"),
            defence = listOf("Review and revoke connected apps/OAuth grants", "Admin consent policies + publisher verification",
                "Treat 'Allow access' like handing over a key")),

        AdvVector("mfa_otp", "MFA / OTP real-time phishing", VectorTier.ADVANCED, "MFA bypass", serveId = "adv_mfa", runsOnEsp = true,
            summary = "A two-step page takes the password, then immediately asks for the one-time code — which the attacker relays to the real site within its ~30s window, stepping through MFA.",
            howItWorks = listOf(
                "Step 1 captures username + password",
                "The page then shows 'enter the 6-digit code we just sent'",
                "In a live attack a backend replays both to the real site in real time",
                "The stolen session is valid even though MFA 'passed'"),
            handsOn = "Serve the two-step template and watch the flow — password, then code — the shape of a real-time relay.",
            analyse = listOf("The code is requested on the phishing origin, not the real one",
                "Timing: the attacker must relay inside the OTP window", "A captured OTP alone is useless after it expires"),
            defence = listOf("Phishing-resistant MFA: passkeys / FIDO2 / WebAuthn (bound to the real origin)",
                "Number-matching push, not plain OTP", "Short OTP lifetimes")),

        AdvVector("aitm", "AiTM reverse-proxy (evilginx-class)", VectorTier.EXPERT, "AiTM", runsOnEsp = false,
            summary = "A transparent reverse proxy sits between victim and the real site, relaying every request so the victim sees the genuine pages — and the attacker captures the live session cookie, defeating MFA entirely.",
            howItWorks = listOf(
                "Attacker runs a proxy (e.g. evilginx/modlishka) on a lookalike domain",
                "Victim's traffic is proxied to the real site; real login + real MFA happen",
                "The proxy harvests the authenticated session cookie/token",
                "Replaying the cookie gives a logged-in session with no password or OTP needed"),
            handsOn = "Needs a server + lookalike domain + TLS — not an ESP. Study it in your VM lab: stand up a proxy against a test site and watch the cookie get lifted.",
            analyse = listOf("The domain is a lookalike, not the real one (the one real tell left)",
                "Session cookie appears on the proxy host", "Impossible-travel / new-device signals on the real account"),
            defence = listOf("Passkeys/FIDO2 (origin-bound, can't be proxied)", "Token binding + conditional access",
                "Short-lived sessions, re-auth on sensitive actions")),

        AdvVector("wpe", "Rogue 802.1X / WPA-Enterprise (hostapd-wpe)", VectorTier.EXPERT, "Rogue 802.1X", runsOnEsp = false,
            summary = "A fake WPA2-Enterprise AP presents an EAP server that captures the client's MSCHAPv2 challenge/response — crackable offline into the user's domain credentials.",
            howItWorks = listOf(
                "Rogue AP clones an enterprise SSID and runs a malicious RADIUS/EAP server",
                "Clients that don't validate the server cert hand over EAP identity + MSCHAPv2",
                "The challenge/response is cracked offline (asleap/hashcat) to recover the password",
                "Those are often real domain credentials — very high value"),
            handsOn = "An ESP32 can't run EAP/RADIUS — this needs hostapd-wpe on Linux (your Kali VM). Study the captured challenge and crack it in the lab.",
            analyse = listOf("Clients configured without server-cert validation are the vulnerability",
                "Duplicate enterprise SSID from an unexpected BSSID (Hunt DEFEND flags evil twins)",
                "A RADIUS server the network doesn't recognise"),
            defence = listOf("Enforce server-certificate + CA validation on clients (and lock it)",
                "EAP-TLS (client certs) instead of PEAP-MSCHAPv2", "802.11w + monitoring for rogue enterprise SSIDs")),

        AdvVector("cna", "Captive-portal / CNA exploitation", VectorTier.INTERMEDIATE, "Captive portal", runsOnEsp = true,
            summary = "Devices auto-probe a connectivity-check URL to decide if a network needs sign-in; a rogue portal answers those checks to force the 'sign in' pop-up to appear on its own.",
            howItWorks = listOf(
                "Phones hit captive.apple.com / connectivitycheck.gstatic.com / msftconnecttest.com on join",
                "A normal network returns the expected success response",
                "The rogue portal intercepts and redirects those checks to its page",
                "The OS Captive Network Assistant pops the attacker's page unprompted"),
            handsOn = "Join Hunt's evil portal with a test phone and watch the sign-in page auto-launch — that's CNA being exploited.",
            analyse = listOf("The pop-up appeared without you opening a browser",
                "The connectivity-check domains resolve to a local IP", "An open network you didn't expect to need a login"),
            defence = listOf("Don't enter credentials in a captive pop-up", "Disable auto-join for open networks",
                "Use always-on VPN so the CNA path is untrusted")),

        AdvVector("homograph", "Homograph / IDN lookalike domains", VectorTier.INTERMEDIATE, "Lookalike", runsOnEsp = false,
            summary = "A domain that looks identical to a trusted one using mixed scripts (Cyrillic 'а' for Latin 'a') or typosquats, so even a careful URL check is fooled.",
            howItWorks = listOf(
                "Register an IDN/punycode domain whose glyphs match the target",
                "Or a typosquat (rn vs m, 0 vs o, extra subdomain)",
                "Pair it with a cloned page or an AiTM proxy",
                "The victim 'checks the URL' and it looks right"),
            handsOn = "Study it: render a punycode lookalike next to the real string and see how identical they look; decode xn-- with a tool.",
            analyse = listOf("Punycode xn-- prefix when decoded", "Mixed-script labels in the hostname",
                "Certificate issued to the lookalike, not the brand"),
            defence = listOf("Browsers that force-show punycode for mixed scripts", "Bookmarks over typing/clicking",
                "A password manager keyed to the exact origin")),

        AdvVector("quishing", "Quishing (QR-code phishing)", VectorTier.INTERMEDIATE, "QR", runsOnEsp = false,
            summary = "A QR code carries the phishing URL, moving the lure off-screen onto the victim's phone camera — past email URL filters and harder to inspect.",
            howItWorks = listOf(
                "A poster/email/PDF shows a QR that encodes the attacker URL",
                "Phones open it in a mobile browser where the URL bar is tiny",
                "Often lands on an AiTM proxy or a mobile-styled login",
                "Bypasses link scanners that don't read images"),
            handsOn = "Generate a QR to your lab portal URL and scan it with a test phone — see how little of the URL you can verify on mobile.",
            analyse = listOf("Decode the QR to plain text before trusting it",
                "Preview the expanded URL", "Unexpected QR in email/physical space"),
            defence = listOf("Don't scan unsolicited QRs for logins", "Expand/preview the URL first",
                "Mobile browsers that show the full domain")),

        AdvVector("devicecode", "OAuth device-code phishing", VectorTier.ADVANCED, "Token abuse", runsOnEsp = false,
            summary = "Abuses the legitimate device-authorization flow: the attacker starts a device-code login and tricks the victim into entering the attacker's code on the real site, authorising the attacker's session.",
            howItWorks = listOf(
                "Attacker requests a device code from the real identity provider",
                "Victim is told to visit the real URL and enter a short code",
                "Everything is on the genuine site, so it looks legitimate",
                "Approving binds the attacker's session to the victim's account"),
            handsOn = "Study the flow against a test tenant — note the whole thing happens on the real login page, which is what makes it slippery.",
            analyse = listOf("An unsolicited 'enter this code' prompt", "Device-code grants in sign-in logs",
                "The code came from someone else, not a device you own"),
            defence = listOf("Restrict/disable device-code flow where unused", "Conditional access on device-code grants",
                "User training: never enter a code someone sent you")),
    )

    val byId = all.associateBy { it.id }
    val serveable = all.filter { it.serveId != null }
}
