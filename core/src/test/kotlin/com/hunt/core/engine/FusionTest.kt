package com.hunt.core.engine

import com.hunt.core.detect.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cross-sensor corroboration: phone-radio identity + HackRF spectrum finding of the same kind. */
class FusionTest {
    private fun tait(rssi: Int = -70) = RadioSighting("AA:BB:CC:00:00:01", "ble", "Tait two-way radio", "public_safety", rssi)

    @Test fun phoneSafetyRadioAloneIsNotCorroborated() {
        val e = HuntEngine()
        e.onPhoneRadios(100.0, listOf(tait()))
        val f = e.snapshot(100.0).active.first { it.kind == "safety_ble" }
        assertEquals(Tier.NOTIFY, f.tier)
        assertFalse(f.threatFactors.any { it.startsWith("+Corroborated") })
    }

    @Test fun droneWifiNoticeIsNotRaisedByUnrelatedPhoneSightings() {
        val e = HuntEngine()
        e.onPhoneRadios(100.0, listOf(tait()))
        e.onPhoneRadios(101.0, listOf(RadioSighting("60:60:1F:00:00:01", "wifi", "DJI drone", "drone_wifi", -85)))
        val f = e.snapshot(101.0).active.first { it.kind == "drone_wifi" }
        assertEquals(Tier.QUIET, f.tier)       // weak + no HackRF drone link: stays quiet
        assertFalse(f.threatFactors.any { it.startsWith("+Corroborated") })
    }

    @Test fun groupsAreConsistent() {
        // A HackRF-free engine must never invent corroboration from phone sightings of other groups.
        val e = HuntEngine()
        e.onPhoneRadios(100.0, listOf(RadioSighting("x", "wifi", "Hikvision camera", "camera", -60), tait()))
        val s = e.snapshot(100.0).active
        assertTrue(s.none { f -> f.threatFactors.any { it.startsWith("+Corroborated") } })
    }

    @Test fun loudEscalationFiresOnAlertEvenWithinNotifyCooldown() {
        // Reproduces 09:13:24 gov_radio NOTIFY -> 09:13:27 gov_radio LOUD escalation being swallowed by 120 s cooldown.
        val e = HuntEngine()
        val alerted = ArrayList<com.hunt.core.detect.Finding>()
        e.onAlert = { alerted += it }
        e.ingestFinding(
            com.hunt.core.detect.Finding("gov-radio", "gov_radio", "Government two-way radio transmitting close",
                "422.930 MHz", Tier.NOTIFY, 0.6, 422.930, 39.0, 100.0, fingerprintId = "gov_radio"),
            100.0,
        )
        e.ingestFinding(
            com.hunt.core.detect.Finding("gov-radio", "gov_radio", "Government two-way radio transmitting close",
                "415.508 MHz", Tier.LOUD, 0.8, 415.508, 45.0, 103.0, fingerprintId = "gov_radio"),
            103.0,
        )
        assertEquals("Both initial NOTIFY and 3s-later LOUD escalation must trigger onAlert", 2, alerted.size)
        assertEquals(Tier.LOUD, alerted.last().tier)
    }
}
