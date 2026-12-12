package com.hunt.core.marauder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarauderBridgeTest {
    private var clock = 1_000_000L
    private fun bridge() = MarauderBridge { clock }

    @Test fun apBecomesWifiSighting() {
        val b = bridge()
        b.ingest(MarauderEvent.Ap(-60, 6, "aa:bb:cc:dd:ee:ff", "HomeNet"))
        val s = b.sightings().single()
        assertEquals("wifi", s.source); assertEquals("aa:bb:cc:dd:ee:ff", s.id); assertEquals(-60, s.rssi)
        assertTrue(s.detail.contains("HomeNet") && s.detail.contains("ESP"))
    }

    @Test fun probeForSurveillanceNetworkSurfacesAsNotice() {
        val b = bridge()
        // A device remembering an AU enforcement-camera network (Acusensus) leaks it in a probe request.
        b.ingest(MarauderEvent.Probe(-55, 6, "aa:bb:cc:dd:ee:ff", "Acusensus-Trailer"))
        val s = b.sightings().single()
        assertEquals("notice", s.kind)           // a probe proves memory, not presence — never a flash
        assertTrue(s.label.contains("probing", ignoreCase = true))
        assertTrue(s.detail.contains("Acusensus-Trailer"))
    }

    @Test fun probeForEverydayNetworkIsIgnored() {
        val b = bridge()
        b.ingest(MarauderEvent.Probe(-55, 6, "aa:bb:cc:dd:ee:ff", "Starbucks WiFi"))
        assertTrue(b.sightings().isEmpty())
    }

    @Test fun bleDeviceBecomesSighting() {
        val b = bridge()
        b.ingest(MarauderEvent.Ble(-70, "11:22:33:44:55:66", null))
        assertEquals("11:22:33:44:55:66", b.sightings().single().id)
    }

    @Test fun staleSightingsDropOut() {
        val b = bridge()
        b.ingest(MarauderEvent.Ap(-60, 6, "aa:bb:cc:dd:ee:ff", "X"))
        clock += 20_000
        assertTrue("older than 15 s is gone", b.sightings().isEmpty())
    }

    @Test fun oneDeauthFrameIsNotAnAlert() {
        val b = bridge()
        b.ingest(MarauderEvent.Deauth(-40, 6, "aa:aa:aa:aa:aa:aa", "ff:ff:ff:ff:ff:ff"))
        assertTrue("a single frame must not alert", b.drainAlerts().isEmpty())
    }

    @Test fun deauthBurstRaisesLoudAlert() {
        val b = bridge()
        repeat(8) { b.ingest(MarauderEvent.Deauth(-40, 6, "aa:aa:aa:aa:aa:aa", "ff:ff:ff:ff:ff:ff")) }
        val a = b.drainAlerts().single()
        assertEquals("deauth_attack", a.kind); assertEquals(com.hunt.core.detect.Tier.LOUD, a.tier)
    }

    @Test fun pineappleAndSpamAlert() {
        val b = bridge()
        b.ingest(MarauderEvent.PineAp("aa:bb:cc:dd:ee:ff", 6, -50, "SUSP_OUI", "FreeWiFi"))
        b.ingest(MarauderEvent.MultiSsid("bb:bb:bb:bb:bb:bb", 1, -40, 12, "Spam"))
        val kinds = b.drainAlerts().map { it.kind }.toSet()
        assertEquals(setOf("wifi_pineapple", "ssid_spam"), kinds)
    }

    @Test fun flipperRaisesHackingToolAndSighting() {
        val b = bridge()
        b.ingest(MarauderEvent.Flipper(-55, "de:ad:be:ef:00:01", "Flipper Zap"))
        assertEquals("hacking_tool", b.drainAlerts().single().kind)
        assertTrue(b.sightings().any { it.id == "de:ad:be:ef:00:01" })
    }

    @Test fun attackAlertsDoNotRepeatWithinWindow() {
        val b = bridge()
        repeat(8) { b.ingest(MarauderEvent.Deauth(-40, 6, "aa:aa:aa:aa:aa:aa", "ff:ff:ff:ff:ff:ff")) }
        assertEquals(1, b.drainAlerts().size)
        b.ingest(MarauderEvent.Deauth(-40, 6, "aa:aa:aa:aa:aa:aa", "ff:ff:ff:ff:ff:ff"))
        assertTrue("suppressed within 30 s", b.drainAlerts().isEmpty())
    }

    @Test fun attackKindsMapToHackingCategory() {
        for (k in listOf("deauth_attack", "ssid_spam", "wifi_pineapple", "hacking_tool"))
            assertEquals(com.hunt.core.detect.Category.HACKING, com.hunt.core.detect.Category.of(k))
    }
}
