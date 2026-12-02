package com.hunt.core.marauder

/**
 * Small intel aggregations for the ESP OVERVIEW / live views, kept pure for testing. The app feeds live records in
 * and renders the result (a channel-activity bar, busiest-channel hint, encryption mix).
 */
data class ChannelLoad(val channel: Int, val aps: Int, val strongestRssi: Int)
data class BandSummary(val total: Int, val open: Int, val wps: Int, val withClients: Int, val busiestChannel: Int?)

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
}
