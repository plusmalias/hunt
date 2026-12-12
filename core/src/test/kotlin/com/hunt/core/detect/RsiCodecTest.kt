package com.hunt.core.detect

import com.hunt.core.ident.BleAdvertisement
import com.hunt.core.ident.Makers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RsiCodecTest {

    @After
    fun tearDown() {
        FingerprintDb.clearUserRules()
    }

    @Test
    fun parsesRsi1FleetsAndOverlaysOntoBundledDb() {
        val sampleRsi = """
            {
              "format": "radio-signatures",
              "formatVersion": 1,
              "publisher": "community-test",
              "fleets": [
                {
                  "id": "custom-sensor",
                  "name": "Acme Pole Sensor",
                  "enabled": true,
                  "kind": "SURVEILLANCE",
                  "attentionNote": "Pole sensor",
                  "notes": "Test import",
                  "rules": [
                    {"kind": "MANUFACTURER_ID", "companyId": 65279, "radio": "BLE", "enabled": true},
                    {"kind": "SERVICE_UUID", "text": "12345678-1234-1234-1234-1234567890ab", "radio": "BLE", "enabled": true},
                    {"kind": "OUI", "text": "DE-AD-BE", "enabled": true},
                    {"kind": "NAME_GLOB", "text": "ACME-POLE-*", "radio": "BLE", "enabled": true}
                  ]
                },
                {
                  "id": "disabled-fleet",
                  "name": "Ignored Disabled",
                  "enabled": false,
                  "kind": "CAMERA",
                  "rules": [{"kind": "NAME_CONTAINS", "text": "IGNORE_ME", "enabled": true}]
                }
              ]
            }
        """.trimIndent()

        val rows = RsiCodec.parseRsi(sampleRsi)
        assertEquals(4, rows.size)
        FingerprintDb.setUserRules(rows)
        assertEquals(4, FingerprintDb.userRuleCount)

        val adv = BleAdvertisement(
            manufacturerData = mapOf(0xFEFF to byteArrayOf(1, 2)),
            serviceData16 = emptyMap(),
            serviceUuids16 = emptySet(),
            address = "DE:AD:BE:83:48:03",
            rssi = -60,
            timestampMs = 1000L,
            localName = "ACME-POLE-42",
            serviceUuids128 = setOf("12345678-1234-1234-1234-1234567890ab"),
        )
        val id = Makers.ble(adv, adv.address, adv.localName, pub = true)
        assertNotNull(id)
        assertEquals("Acme Pole Sensor", id!!.label)
    }

    @Test
    fun roundTripsExportedBundledRulesThroughRsi1() {
        val sample = FingerprintDb.bundled.allRows.filter { it.category != "identity" }.take(25)
        val json = RsiCodec.exportRsi(sample, publisher = "hunt-test", exportedAt = "2026-11-24T00:00:00Z")
        assertTrue(json.contains("\"format\": \"radio-signatures\""))
        assertTrue(json.contains("\"formatVersion\": 1"))
        val reparsed = RsiCodec.parseRsi(json)
        assertTrue("Expected reparsed rules from exported RSI-1 JSON", reparsed.size >= 10)
    }
}
