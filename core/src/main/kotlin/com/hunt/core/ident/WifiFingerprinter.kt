package com.hunt.core.ident

/** Security summary parsed from Android's `ScanResult.capabilities` string. */
enum class WifiSecurity(val label: String) {
    OPEN("Open"), OWE("Enhanced Open (OWE)"), WEP("WEP (insecure)"), WPA("WPA"), WPA2("WPA2"),
    WPA3("WPA3"), WPA2_WPA3("WPA2/WPA3"), ENTERPRISE("Enterprise (802.1X)"), UNKNOWN("Unknown"),
}

/**
 * Infers a [DeviceKind] for a Wi-Fi BSSID from its SSID and address, and summarises its
 * security and band. Without a payload to decode, Wi-Fi identification rests on the SSID
 * (user-settable) and the OUI — so most APs are simply [DeviceKind.NETWORK].
 */
object WifiFingerprinter {

    fun fingerprint(ssid: String?, bssid: String, ies: WifiIeInfo? = null): Fingerprint {
        var fp = classify(ssid, bssid)
        val wps = ies?.wps
        if (wps != null) {
            val model = WifiIes.modelLabel(wps)
            val wpsKind = WifiIes.kindFor(wps)
            // A declared WPS device type beats an SSID guess, except hotspot / drone SSIDs.
            val kind = if (wpsKind != null && fp.kind != DeviceKind.HOTSPOT && fp.kind != DeviceKind.DRONE) wpsKind else fp.kind
            val said = listOfNotNull(
                wps.manufacturer?.let { "maker \"$it\"" }, wps.modelName?.let { "model \"$it\"" },
                wps.modelNumber?.let { "number \"$it\"" }, wps.deviceName?.let { "device name \"$it\"" },
                wps.category?.let { "type $it" },
            )
            fp = fp.copy(
                kind = kind, model = model ?: fp.model,
                brand = wps.manufacturer?.let(VendorDb::shortName) ?: fp.brand,
                name = wps.deviceName,
                evidence = if (said.isEmpty()) fp.evidence else "WPS: " + said.joinToString(", ") + " · " + fp.evidence,
            )
        }
        ies?.vendors?.takeIf { it.isNotEmpty() }?.let { v ->
            fp = fp.copy(evidence = fp.evidence + " · vendor elements: " + v.joinToString())
            if (fp.brand == null && "Apple" in v) fp = fp.copy(brand = "Apple")
        }
        return if (fp.brand != null) fp else fp.copy(brand = VendorDb.ouiVendor(bssid))
    }

    private val GENERIC_WIFI_OUI_KINDS = setOf(
        DeviceKind.NETWORK, DeviceKind.PHONE, DeviceKind.COMPUTER, DeviceKind.UNKNOWN,
    )

    private fun classify(ssid: String?, bssid: String): Fingerprint {
        val firstOctet = bssid.substringBefore(':').toIntOrNull(16)
        val locallyAdministered = firstOctet?.let(VendorDb::isLocallyAdministered) ?: false
        val ouiVendor = if (!locallyAdministered) VendorDb.ouiVendor(bssid) else null
        if (ssid != null) {
            if (ssid.startsWith("DIRECT-", ignoreCase = true)) {
                val tail = ssid.removeRange(0, 7)
                val hint = NameHints.wifi(tail, locallyAdministered)
                val brand = BrandDb.match(name = tail)
                val kind = hint?.kind?.takeIf { it != DeviceKind.HOTSPOT }
                    ?: brand?.kind?.takeIf { it != DeviceKind.HOTSPOT && it != DeviceKind.UNKNOWN }
                    ?: DeviceKind.SMART_HOME
                val extra = brand?.product ?: hint?.evidence
                return Fingerprint(
                    kind,
                    "Wi-Fi Direct" + (brand?.brand?.let { " · $it" } ?: " device"),
                    "Wi-Fi Direct SSID" + (extra?.let { " · $it" } ?: ""),
                    brand = brand?.brand,
                )
            }
            NameHints.wifi(ssid, locallyAdministered)?.let { nh ->
                // Enrich with BrandDb model/brand when available without weakening hotspot/drone/safe classification.
                val bm = BrandDb.match(name = ssid)
                return if (bm != null && (bm.kind == nh.kind || nh.kind == DeviceKind.SMART_HOME)) {
                    val model = bm.product?.let { p -> if (p.contains(bm.brand, true)) p else "${bm.brand} $p" } ?: bm.brand
                    nh.copy(model = nh.model ?: model, brand = nh.brand ?: bm.brand)
                } else nh
            }
            // Specific brand/product SSIDs (safes, solar inverters, EV chargers, shopping centres, ISPs, retail gear).
            BrandDb.match(name = ssid)?.let { bm ->
                val model = bm.product?.let { p -> if (p.contains(bm.brand, true)) p else "${bm.brand} $p" } ?: bm.brand
                if (bm.kind != DeviceKind.UNKNOWN) {
                    return Fingerprint(
                        kind = bm.kind,
                        model = model,
                        evidence = "SSID brand match: ${bm.via.label} ${bm.evidence}",
                        brand = bm.brand,
                    )
                }
            }
        }
        // Dedicated non-router hardware identified by IEEE OUI (safes, EFTPOS, ESL gateways, elevators, solar, signage, printers).
        if (!locallyAdministered && bssid.isNotBlank()) {
            val infoHit = com.hunt.core.detect.FingerprintDb.bundled.matchWifi(bssid, null)
                .firstOrNull { it.fp.category == "identity" }
            val brandByVendor = ouiVendor?.let { BrandDb.match(vendor = it) }
            if (brandByVendor != null && brandByVendor.kind !in GENERIC_WIFI_OUI_KINDS) {
                val model = infoHit?.fp?.label
                    ?: brandByVendor.product?.let { p -> if (p.contains(brandByVendor.brand, true)) p else "${brandByVendor.brand} $p" }
                    ?: brandByVendor.brand
                return Fingerprint(
                    kind = brandByVendor.kind,
                    model = model,
                    evidence = "Wi-Fi OUI: ${ouiVendor} (${brandByVendor.via.label})",
                    brand = brandByVendor.brand,
                )
            }
            val companyHint = ouiVendor?.let { NameHints.company(it) }
            if (companyHint != null && companyHint.kind !in GENERIC_WIFI_OUI_KINDS) {
                return companyHint.copy(
                    model = infoHit?.fp?.label ?: "${ouiVendor} ${companyHint.kind.label}",
                    brand = ouiVendor,
                )
            }
            if (infoHit != null) {
                return Fingerprint(
                    kind = DeviceKind.NETWORK,
                    model = infoHit.fp.label,
                    evidence = "Wi-Fi OUI: ${infoHit.evidence}",
                    brand = ouiVendor,
                )
            }
        }
        return Fingerprint(
            DeviceKind.NETWORK,
            evidence = if (ssid == null) "hidden SSID" else "no device-specific SSID/vendor hint",
        )
    }

    fun security(capabilities: String): WifiSecurity {
        val c = capabilities.uppercase()
        val sae = "SAE" in c
        val psk = "PSK" in c
        return when {
            "EAP" in c -> WifiSecurity.ENTERPRISE
            sae && psk -> WifiSecurity.WPA2_WPA3
            sae -> WifiSecurity.WPA3
            "OWE" in c -> WifiSecurity.OWE
            ("RSN" in c || "WPA2" in c) && psk -> WifiSecurity.WPA2
            "WPA" in c && psk -> WifiSecurity.WPA
            "WEP" in c -> WifiSecurity.WEP
            c.isBlank() || c.replace("[ESS]", "").replace("[WPS]", "").replace("[BSS]", "").isBlank() -> WifiSecurity.OPEN
            else -> WifiSecurity.UNKNOWN
        }
    }

    fun band(frequencyMhz: Int): String? = when (frequencyMhz) {
        in 2400..2500 -> "2.4 GHz"
        in 4900..5900 -> "5 GHz"
        in 5925..7125 -> "6 GHz"
        else -> null
    }
}
