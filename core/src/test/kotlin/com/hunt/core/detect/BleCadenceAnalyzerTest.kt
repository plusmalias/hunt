package com.hunt.core.detect

import com.hunt.core.ident.BleAdvertisement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleCadenceAnalyzerTest {

    private fun adv(
        addr: String,
        rssi: Int = -60,
        tMs: Long = 1000L,
        mfr: Map<Int, ByteArray> = emptyMap(),
        svc16: Set<Int> = emptySet(),
        sd16: Map<Int, ByteArray> = emptyMap(),
        name: String? = null,
    ) = BleAdvertisement(
        manufacturerData = mfr,
        serviceData16 = sd16,
        serviceUuids16 = svc16,
        address = addr,
        rssi = rssi,
        timestampMs = tMs,
        localName = name,
    )

    @Test
    fun detectsAppleProximityPairingFloodFromRotatingMacs() {
        val a = BleCadenceAnalyzer()
        val applePairing = mapOf(0x004C to byteArrayOf(0x07, 0x19, 0x01, 0x02, 0x20))
        val findings = ArrayList<Finding>()
        for (i in 0 until 6) {
            val mac = "42:11:22:33:44:%02X".format(i)
            findings += a.observe(mac, 1000L + i * 400L, -58 - (i % 4), adv(mac, -58 - (i % 4), 1000L + i * 400L, mfr = applePairing))
        }
        assertEquals(1, findings.size)
        val f = findings.first()
        assertEquals("ble_spam", f.kind)
        assertEquals(Tier.LOUD, f.tier)
        assertTrue(f.detail.contains("Apple Proximity Pairing"))
    }

    @Test
    fun ignoresSpreadOutRssiOrFewAddresses() {
        val a = BleCadenceAnalyzer()
        val fastPair = mapOf(0xFE2C to byteArrayOf(0x11, 0x22, 0x33))
        val findings = ArrayList<Finding>()
        val rssis = listOf(-40, -90, -55, -82, -48, -88) // spread 50 dB -> many separate devices, not one spammer
        for (i in rssis.indices) {
            val mac = "52:00:00:00:00:%02X".format(i)
            findings += a.observe(mac, 1000L + i * 300L, rssis[i], adv(mac, rssis[i], 1000L + i * 300L, sd16 = fastPair))
        }
        assertTrue(findings.isEmpty())
    }

    @Test
    fun detectsAxonActivationBurstWithHonestyCaveat() {
        val a = BleCadenceAnalyzer()
        val mac = "00:25:DF:2F:03:9A"
        val axonAdv = adv(mac, -62, 1000L, svc16 = setOf(0xFC81), name = "Axon Body 4")
        val findings = ArrayList<Finding>()
        // 32 packets across 1.6 s -> 16 pps over 2 s window (>= 15 pps)
        for (i in 0 until 32) {
            findings += a.observe(mac, 1000L + i * 50L, -62, axonAdv, name = "Axon Body 4", publicAddr = true)
        }
        assertEquals(1, findings.size)
        val f = findings.first()
        assertEquals("police_ble", f.kind)
        assertEquals(Tier.LOUD, f.tier)
        assertTrue(f.detail.contains("Does not prove recording"))
        assertTrue(f.threatFactors.any { it.contains("does not prove") })
    }

    @Test
    fun computesRegularEngineeredBeaconCadence() {
        val a = BleCadenceAnalyzer()
        val mac = "AA:BB:CC:83:48:03"
        val emptyAdv = adv(mac, -70, 0L)
        for (i in 0 until 10) {
            a.observe(mac, 1000L + i * 250L, -70, emptyAdv)
        }
        val stats = a.cadence(mac, 3500L)
        assertNotNull(stats)
        assertTrue(stats!!.engineeredBeacon)
        assertEquals(250.0, stats.meanIntervalMs, 1.0)
        assertTrue(stats.jitterCv < 0.05)
        assertTrue(a.cadenceText(mac, 3500L)!!.contains("regular beacon"))

        // High-jitter bursty device should not be flagged as engineered
        val burstMac = "AA:BB:CC:77:f3:de"
        val times = listOf(1000L, 1030L, 1050L, 2800L, 2820L, 5100L)
        for (t in times) a.observe(burstMac, t, -75, adv(burstMac, -75, t))
        val burstStats = a.cadence(burstMac, 5200L)!!
        assertFalse(burstStats.engineeredBeacon)
    }
}
