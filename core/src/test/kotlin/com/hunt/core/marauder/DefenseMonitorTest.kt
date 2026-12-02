package com.hunt.core.marauder

import com.hunt.core.detect.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DefenseMonitorTest {
    private var clock = 1_000_000L
    private fun mon() = DefenseMonitor { clock }

    @Test fun singleDeauthIsNotAThreat() {
        val m = mon()
        m.ingest(MarauderEvent.Deauth(-40, 6, "aa:aa:aa:aa:aa:aa", "ff:ff:ff:ff:ff:ff"))
        assertTrue(m.threats().isEmpty())
    }

    @Test fun deauthBurstRaisesLoudThreatAndCountsUp() {
        val m = mon()
        repeat(10) { m.ingest(MarauderEvent.Deauth(-40, 6, "aa:aa:aa:aa:aa:aa", "ff:ff:ff:ff:ff:ff")) }
        val t = m.threats().single()
        assertEquals("deauth_attack", t.kind)
        assertEquals(Tier.LOUD, t.tier)
        assertEquals(3, t.count)          // frames 8,9,10 each bump once past the burst threshold
    }

    @Test fun twoBssidsOnOneSsidIsEvilTwin() {
        val m = mon()
        m.ingest(MarauderEvent.Ap(-50, 6, "aa:aa:aa:aa:aa:aa", "HomeNet"))
        assertTrue("one AP is fine", m.threats().isEmpty())
        m.ingest(MarauderEvent.Ap(-55, 11, "bb:bb:bb:bb:bb:bb", "HomeNet"))
        val t = m.threats().single()
        assertEquals("evil_twin", t.kind)
        assertEquals(Tier.LOUD, t.tier)
        assertTrue(t.detail.contains("HomeNet"))
    }

    @Test fun hiddenSsidNeverTriggersEvilTwin() {
        val m = mon()
        m.ingest(MarauderEvent.Ap(-50, 6, "aa:aa:aa:aa:aa:aa", ""))
        m.ingest(MarauderEvent.Ap(-55, 11, "bb:bb:bb:bb:bb:bb", ""))
        assertTrue(m.threats().isEmpty())
    }

    @Test fun pineappleAndSpamAndPwnAreSeparateRows() {
        val m = mon()
        m.ingest(MarauderEvent.PineAp("aa:bb:cc:dd:ee:ff", 6, -50, "SUSP_OUI", "FreeWiFi"))
        m.ingest(MarauderEvent.MultiSsid("bb:bb:bb:bb:bb:bb", 1, -40, 12, "Spam"))
        m.ingest(MarauderEvent.Pwnagotchi("pwny"))
        assertEquals(setOf("wifi_pineapple", "ssid_spam", "pwnagotchi"), m.threats().map { it.kind }.toSet())
    }

    @Test fun spamSeverityDependsOnSsidCount() {
        val m = mon()
        m.ingest(MarauderEvent.MultiSsid("bb:bb:bb:bb:bb:bb", 1, -40, 4, "x"))
        assertEquals(Tier.NOTIFY, m.threats().single { it.kind == "ssid_spam" }.tier)
        m.ingest(MarauderEvent.MultiSsid("bb:bb:bb:bb:bb:bb", 1, -40, 20, "x"))
        assertEquals(Tier.LOUD, m.threats().single { it.kind == "ssid_spam" }.tier)
    }

    @Test fun loudSortsAboveNotify() {
        val m = mon()
        m.ingest(MarauderEvent.Flipper(-55, "de:ad:be:ef:00:01", "Flip"))   // NOTIFY
        repeat(8) { m.ingest(MarauderEvent.Deauth(-40, 6, "aa:aa:aa:aa:aa:aa", "ff:ff:ff:ff:ff:ff")) } // LOUD
        assertEquals(Tier.LOUD, m.threats().first().tier)
    }

    @Test fun staleThreatsDropWhenFiltered() {
        val m = mon()
        m.ingest(MarauderEvent.Pwnagotchi("pwny"))
        assertEquals(1, m.threats(staleMs = 10_000).size)
        clock += 20_000
        assertTrue(m.threats(staleMs = 10_000).isEmpty())
        assertEquals("no filter keeps it", 1, m.threats().size)
    }

    @Test fun flipperHasTeachKey() {
        val m = mon()
        m.ingest(MarauderEvent.Flipper(-55, "de:ad:be:ef:00:01", "Flip"))
        assertEquals("threat:flipper", m.threats().single().teachKey)
    }

    @Test fun clearEmptiesEverything() {
        val m = mon()
        repeat(8) { m.ingest(MarauderEvent.Deauth(-40, 6, "aa:aa:aa:aa:aa:aa", "ff:ff:ff:ff:ff:ff")) }
        m.clear()
        assertTrue(m.threats().isEmpty())
    }
}
