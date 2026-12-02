package com.hunt.core.marauder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarauderCampaignTest {

    @Test fun handshakeHarvestBuildsTheRealCommand() {
        val cmd = MarauderCommands.byId.getValue("handshake_harvest")
        assertEquals("sniffpmkid -d -l", cmd.line())
        assertTrue(cmd.tx && cmd.streaming && cmd.campaign)
    }

    @Test fun campaignsAreFlaggedAndTransmit() {
        val campaigns = MarauderCommands.group(MarGroup.ATTACK).filter { it.campaign }
        val ids = campaigns.map { it.id }.toSet()
        assertTrue(ids.containsAll(setOf(
            "evil_twin_portal", "auto_karma", "beacon_swarm", "handshake_harvest", "deauth_all", "deauth_station", "deauth_spoof")))
        assertTrue("every campaign transmits", campaigns.all { it.tx })
    }

    @Test fun orchestratedCampaignsHaveNoRawToken() {
        // App-orchestrated chains carry no single CLI token (Esp builds the sequence); only handshake maps 1:1.
        for (id in listOf("evil_twin_portal", "auto_karma", "beacon_swarm", "deauth_all", "deauth_station"))
            assertEquals("", MarauderCommands.byId.getValue(id).token)
    }
}
