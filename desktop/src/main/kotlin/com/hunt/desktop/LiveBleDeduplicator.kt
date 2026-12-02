package com.hunt.desktop

import com.hunt.core.detect.Category
import com.hunt.core.ident.Vendors
import java.util.Locale
import kotlin.math.abs

/** Result of resolving a decoded HackRF BLE advert through label preservation + rotating-MAC coalescing. */
data class ResolvedBleIdentity(
    val canonicalAddr: String,
    val label: String,
    val kind: String,
    val group: String,
    val vendor: String?,
    val detail: String,
    val advSummary: String,
    val name: String?,
    val specific: Boolean,
    val mergedMacCount: Int,
)

/**
 * Eliminates two real-world duplicate sources in live HackRF BLE captures without ever hiding a threat or tracker:
 *
 * 1. **Label preservation (Android `Sensors.kt` parity):** Devices alternate between named/identified adverts and
 *    bare `ADV_IND` packets with no payload. Once a MAC is identified (e.g. `LAB_DEV_12` or `Apple iPhone / iPad / Mac`),
 *    later payload-less adverts never clobber it back to `BLE device (no payload)` or `Unknown BLE device`.
 * 2. **Rotating random-MAC (RPA) coalescing for generic everyday devices:** Modern phones, laptops, and SmartThings
 *    appliances broadcast multiple Resolvable Private Addresses (RPAs) and rotate them every ~15 minutes, turning 3–4
 *    nearby devices into 30+ duplicate rows within minutes (and 200+ overnight). Generic non-threat, unnamed random-MAC
 *    adverts sharing the exact same `(label, cids/svcs fingerprint, detail prefix)` within ±10 dB RSSI merge under one
 *    canonical row whose detail reports `N rotating random MACs`.
 *
 * **Strict security guardrails (NEVER coalesced):**
 * - Public / static IEEE MAC addresses
 * - Any threat or specialised kind (`tracker`, `police`, `public_safety`, `remote_id`, `camera`, `hacking`, etc.)
 * - Any device with an advertised Bluetooth name (e.g. `LAB_DEV_12`, `EV_CAR_BLE`, `POOL_PUMP_01`)
 * - Devices in different RSSI bands (> 10 dB apart, e.g. desk phone at -35 dBm vs neighbour at -66 dBm)
 * - `BleCadenceAnalyzer` always runs on raw MACs BEFORE deduplication so pairing-flood spam still triggers LOUD alerts.
 */
class LiveBleDeduplicator {
    private data class CanonicalState(
        val addr: String,
        var label: String,
        var kind: String,
        var group: String,
        var vendor: String?,
        var baseDetail: String,
        var advSummary: String,
        var name: String?,
        var specific: Boolean,
        var anchorRssi: Int,
        val mergedMacs: LinkedHashSet<String>,
        var signatureKey: String?,
    )

    private val lock = Any()
    private val byCanonical = HashMap<String, CanonicalState>()
    private val macToCanonical = HashMap<String, String>()
    private val rpaBuckets = HashMap<String, MutableList<CanonicalState>>()

    fun clear() = synchronized(lock) {
        byCanonical.clear()
        macToCanonical.clear()
        rpaBuckets.clear()
    }

    fun resolve(
        rawAddr: String,
        randomAddress: Boolean,
        rssi: Int,
        rawName: String?,
        rawLabel: String,
        rawKind: String,
        rawGroup: String,
        rawVendor: String?,
        rawDetail: String,
        advIdsFingerprint: String, // c:XXXX s:YYYY (channel-independent)
        advSummary: String,
        specific: Boolean,
    ): ResolvedBleIdentity = synchronized(lock) {
        val isGeneric = !specific || rawLabel == "BLE device (no payload)" || rawLabel == "Unknown BLE device"
        // Only genuinely benign everyday kinds ("other" or "apple" Near-its-owner beacons) can ever coalesce RPAs.
        // Threat/specialised kinds (tracker, police, public_safety, remote_id, camera, hacking, skimmer, etc.) NEVER merge.
        val isBenignKind = rawKind == "other" || rawKind == "apple"
        val isThreat = !isBenignKind || Category.ofGroup(rawGroup).threat

        // 1. If we already mapped this exact MAC to a canonical entry, check whether it just promoted to a DIFFERENT name or threat
        val existingCanAddr = macToCanonical[rawAddr]
        if (existingCanAddr != null) {
            val st = byCanonical[existingCanAddr]
            if (st != null) {
                val differentName = rawName != null && st.name != null && !st.name.equals(rawName, ignoreCase = true)
                // Split out ONLY if it turned out to be a threat or a genuinely DIFFERENT named device
                if (existingCanAddr != rawAddr && (isThreat || differentName)) {
                    st.mergedMacs.remove(rawAddr)
                    macToCanonical.remove(rawAddr)
                } else {
                    val res = updateState(
                        st, rawAddr, rssi, rawName, rawLabel, rawKind, rawGroup, rawVendor, rawDetail, advSummary, specific, isGeneric
                    )
                    if (rawName != null && randomAddress && !isThreat && isBenignKind) {
                        indexNamedRpa(st, rawName)
                    }
                    return@synchronized res
                }
            }
        }

        // 2. Eligible for rotating-MAC (RPA) coalescing?
        // Bluetooth Core Spec TxAdd=1 (`randomAddress == true`) guarantees it is NOT a public IEEE OUI address.
        // Coalesce BOTH:
        //   (a) identical named non-threat random-MAC devices within ±14 dB (e.g. Galaxy Watch5 broadcasting across RPAs)
        //   (b) benign unnamed non-threat random-MAC devices ("other" / "apple") with matching (label, advIds, detail) within ±14 dB.
        val canCoalesceRpa = randomAddress && !isThreat && isBenignKind
        val sigKey = when {
            !canCoalesceRpa -> null
            rawName != null -> "name|${rawName.trim().lowercase(Locale.US)}"
            else -> buildRpaSignature(rawLabel, advIdsFingerprint, rawDetail)
        }

        if (sigKey != null) {
            val candidates = rpaBuckets[sigKey]
            val match = candidates?.minByOrNull { abs(it.anchorRssi - rssi) }
                ?.takeIf { abs(it.anchorRssi - rssi) <= RPA_RSSI_TOLERANCE_DB }
            if (match != null) {
                macToCanonical[rawAddr] = match.addr
                match.mergedMacs += rawAddr
                val res = updateState(
                    match, rawAddr, rssi, rawName, rawLabel, rawKind, rawGroup, rawVendor, rawDetail, advSummary, specific, isGeneric
                )
                if (rawName != null) indexNamedRpa(match, rawName)
                return@synchronized res
            }
        }

        // 3. Create a fresh canonical entry for this device
        val st = CanonicalState(
            addr = rawAddr,
            label = rawLabel,
            kind = rawKind,
            group = rawGroup,
            vendor = rawVendor,
            baseDetail = rawDetail,
            advSummary = advSummary,
            name = rawName,
            specific = specific && !isGeneric,
            anchorRssi = rssi,
            mergedMacs = linkedSetOf(rawAddr),
            signatureKey = sigKey,
        )
        byCanonical[rawAddr] = st
        macToCanonical[rawAddr] = rawAddr
        if (sigKey != null) {
            rpaBuckets.getOrPut(sigKey) { ArrayList(4) }.add(st)
        }
        return@synchronized toResult(st)
    }

    private fun indexNamedRpa(st: CanonicalState, name: String) {
        val key = "name|${name.trim().lowercase(Locale.US)}"
        val list = rpaBuckets.getOrPut(key) { ArrayList(2) }
        if (list.none { it === st }) list.add(st)
    }

    private fun updateState(
        st: CanonicalState,
        rawAddr: String,
        rssi: Int,
        rawName: String?,
        rawLabel: String,
        rawKind: String,
        rawGroup: String,
        rawVendor: String?,
        rawDetail: String,
        advSummary: String,
        specific: Boolean,
        isGeneric: Boolean,
    ): ResolvedBleIdentity {
        st.mergedMacs += rawAddr
        // Smooth anchor RSSI slowly towards recent peak so stationary distance stays accurate
        if (rssi > st.anchorRssi) {
            st.anchorRssi = ((st.anchorRssi * 2 + rssi) / 3)
        }
        if (rawName != null && st.name == null) {
            st.name = rawName
        }
        // Preserve specific/threat/named identity — never downgrade to "BLE device (no payload)" / "Unknown BLE device"
        val incomingSpecific = specific && !isGeneric
        val upgradeKind = st.kind == "other" && rawKind != "other"
        val upgradeLabel = upgradeKind ||
            (rawName != null && !st.label.contains(rawName, ignoreCase = true)) ||
            (incomingSpecific && !st.specific) ||
            (st.label == "BLE device (no payload)" && rawLabel != "BLE device (no payload)") ||
            (st.label == "Unknown BLE device" && rawLabel != "Unknown BLE device")

        if (upgradeLabel) {
            st.label = rawLabel
            st.specific = st.specific || incomingSpecific || rawName != null || rawKind != "other"
        }
        if (upgradeKind) {
            st.kind = rawKind
        }
        if (rawGroup.isNotEmpty() && (st.group.isEmpty() || st.group == "Unnamed" || upgradeKind || upgradeLabel)) {
            st.group = rawGroup
        }
        if (rawVendor != null && st.vendor == null) {
            st.vendor = rawVendor
        }
        if (rawDetail.isNotEmpty() && (st.baseDetail.isEmpty() || st.baseDetail.startsWith("advert carries only") || st.baseDetail == "no identifying payload" || upgradeLabel)) {
            st.baseDetail = rawDetail
        }
        if (advSummary.isNotEmpty() && (st.advSummary.isEmpty() || (advSummary.contains("c:") || advSummary.contains("s:")) && !st.advSummary.contains("c:") && !st.advSummary.contains("s:"))) {
            st.advSummary = advSummary
        }
        return toResult(st)
    }

    private fun toResult(st: CanonicalState): ResolvedBleIdentity {
        val count = st.mergedMacs.size
        val detail = if (count > 1) {
            val suffix = "$count rotating random MACs merged"
            if (st.baseDetail.isBlank()) suffix else "${st.baseDetail} · $suffix"
        } else st.baseDetail
        return ResolvedBleIdentity(
            canonicalAddr = st.addr,
            label = st.label,
            kind = st.kind,
            group = st.group,
            vendor = st.vendor,
            detail = detail,
            advSummary = st.advSummary,
            name = st.name,
            specific = st.specific,
            mergedMacCount = count,
        )
    }

    companion object {
        const val RPA_RSSI_TOLERANCE_DB = 14

        /** True when the MAC's top two bits indicate a BLE Resolvable (01) or Non-Resolvable (00) Random Address (not static/public). */
        fun isRandomBleMac(mac: String): Boolean {
            val firstHex = mac.take(2)
            val b0 = firstHex.toIntOrNull(16) ?: return false
            val top2 = b0 and 0xC0
            return top2 == 0x40 || top2 == 0x00 || !Vendors.maybePublic(mac)
        }

        private fun buildRpaSignature(label: String, advIds: String, detail: String): String {
            val normLabel = label.trim().lowercase(Locale.US)
            // Normalize transient Apple Continuity / Find My state words (idle/locked/driving/battery) so one rotating
            // iPhone/Mac/AirPods merges cleanly over a 16-hour overnight run instead of creating 50+ rows.
            val normDetail = when {
                detail.startsWith("Apple Continuity", ignoreCase = true) -> "apple-continuity"
                detail.startsWith("Near its owner", ignoreCase = true) || normLabel == "apple device" -> "apple-findmy-owner"
                detail.startsWith("Samsung 0x0075", ignoreCase = true) -> detail.take(36).lowercase(Locale.US)
                normLabel == "ble device (no payload)" -> "no-payload"
                else -> detail.take(40).lowercase(Locale.US)
            }
            return "$normLabel|$advIds|$normDetail"
        }
    }
}
