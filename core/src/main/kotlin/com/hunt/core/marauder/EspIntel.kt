package com.hunt.core.marauder

/**
 * Small intel aggregations for the ESP OVERVIEW / live views, kept pure for testing. The app feeds live records in
 * and renders the result (a channel-activity bar, busiest-channel hint, encryption mix).
 */
data class ChannelLoad(val channel: Int, val aps: Int, val strongestRssi: Int)
data class BandSummary(val total: Int, val open: Int, val wps: Int, val withClients: Int, val busiestChannel: Int?)

data class TwinSuspect(
    val ssid: String,
    val bssids: List<String>,
    val channels: List<Int>,
    val vendors: List<String>,
    val hasEncryptionMismatch: Boolean,
    val strongestRssi: Int,
)

data class HygieneAudit(
    val evilTwinSuspects: List<TwinSuspect>,
    val openCount: Int,
    val wpsCount: Int,
    val hiddenCount: Int,
)

object EspIntel {
    /** APs grouped by Wi-Fi channel, ascending, with count and the strongest signal on each. */
    fun channelLoads(aps: List<ApRecord>): List<ChannelLoad> =
        aps.groupBy { it.channel }
            .map { (ch, list) -> ChannelLoad(ch, list.size, list.maxOf { it.rssi }) }
            .sortedBy { it.channel }

    /** Headline numbers for the overview card. */
    fun summary(aps: List<ApRecord>): BandSummary {
        val busiest = aps.groupBy { it.channel }.maxByOrNull { it.value.size }?.key
        return BandSummary(
            total = aps.size,
            open = aps.count { !it.encrypted },
            wps = aps.count { it.wps },
            withClients = aps.count { it.clients > 0 },
            busiestChannel = busiest,
        )
    }

    /**
     * Passive airspace hygiene & rogue-twin audit from scanned APs:
     * flags duplicate SSIDs where at least one BSSID is encrypted and another is OPEN (classic Evil-Twin /
     * Pineapple downgrade pattern), plus counts open, WPS-enabled, and hidden networks.
     */
    fun hygieneAudit(aps: List<ApRecord>): HygieneAudit {
        val suspects = aps
            .filter { it.ssid.isNotBlank() }
            .groupBy { it.ssid }
            .mapNotNull { (ssid, group) ->
                val distinctBssids = group.distinctBy { it.bssid.lowercase() }
                if (distinctBssids.size < 2) return@mapNotNull null
                val hasEnc = distinctBssids.any { it.encrypted }
                val hasOpen = distinctBssids.any { !it.encrypted }
                if (!hasEnc || !hasOpen) return@mapNotNull null
                TwinSuspect(
                    ssid = ssid,
                    bssids = distinctBssids.map { it.bssid },
                    channels = distinctBssids.map { it.channel }.distinct().sorted(),
                    vendors = distinctBssids.mapNotNull { it.vendor?.takeIf(String::isNotBlank) }.distinct(),
                    hasEncryptionMismatch = true,
                    strongestRssi = distinctBssids.maxOf { it.rssi },
                )
            }
            .sortedByDescending { it.strongestRssi }

        return HygieneAudit(
            evilTwinSuspects = suspects,
            openCount = aps.count { !it.encrypted && it.ssid.isNotBlank() },
            wpsCount = aps.count { it.wps },
            hiddenCount = aps.count { it.ssid.isBlank() },
        )
    }
}
