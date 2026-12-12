package com.hunt.core.marauder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbRadioPolicyTest {
    @Test fun autoPicksWhicheverRadioIsAttachedAndNeverBoth() {
        assertEquals(ActiveRadio.NONE, UsbRadioPolicy.resolve(UsbRadioChoice.AUTO, false, false, ActiveRadio.NONE))
        assertEquals(ActiveRadio.HACKRF, UsbRadioPolicy.resolve(UsbRadioChoice.AUTO, true, false, ActiveRadio.NONE))
        assertEquals(ActiveRadio.ESP32, UsbRadioPolicy.resolve(UsbRadioChoice.AUTO, false, true, ActiveRadio.NONE))
    }

    @Test fun autoKeepsCurrentActiveRadioWhenSecondDeviceIsPluggedIn() {
        assertEquals(ActiveRadio.ESP32, UsbRadioPolicy.resolve(UsbRadioChoice.AUTO, true, true, ActiveRadio.ESP32))
        assertEquals(ActiveRadio.HACKRF, UsbRadioPolicy.resolve(UsbRadioChoice.AUTO, true, true, ActiveRadio.HACKRF))
    }

    @Test fun autoFailsOverCleanlyWhenCurrentRadioUnplugs() {
        assertEquals(ActiveRadio.ESP32, UsbRadioPolicy.resolve(UsbRadioChoice.AUTO, false, true, ActiveRadio.HACKRF))
        assertEquals(ActiveRadio.HACKRF, UsbRadioPolicy.resolve(UsbRadioChoice.AUTO, true, false, ActiveRadio.ESP32))
        assertEquals(ActiveRadio.NONE, UsbRadioPolicy.resolve(UsbRadioChoice.AUTO, false, false, ActiveRadio.ESP32))
    }

    @Test fun explicitChoiceStrictlyEnforcesOneRadioAtATime() {
        // Explicit HackRF refuses ESP32 even when only ESP32 is attached.
        assertEquals(ActiveRadio.NONE, UsbRadioPolicy.resolve(UsbRadioChoice.HACKRF, false, true, ActiveRadio.ESP32))
        assertEquals(ActiveRadio.HACKRF, UsbRadioPolicy.resolve(UsbRadioChoice.HACKRF, true, true, ActiveRadio.ESP32))
        // Explicit ESP32 refuses HackRF even when only HackRF is attached.
        assertEquals(ActiveRadio.NONE, UsbRadioPolicy.resolve(UsbRadioChoice.ESP32, true, false, ActiveRadio.HACKRF))
        assertEquals(ActiveRadio.ESP32, UsbRadioPolicy.resolve(UsbRadioChoice.ESP32, true, true, ActiveRadio.HACKRF))
    }

    @Test fun parserDetectsMissingGpsAndValidNmeaFixes() {
        val p = MarauderParser()
        assertTrue(p.parse("GPS Not Found").single() is MarauderEvent.GpsMissing)
        assertTrue(p.parse("GPS Module not detected").single() is MarauderEvent.GpsMissing)

        // Sample South/East Australian NMEA GGA fix (Sydney CBD -33.8688, 151.2093)
        val gga = p.parse("\$GPGGA,001234.00,3352.1280,S,15112.5580,E,1,08,1.2,12.5,M,0.0,M,,*5E").single() as MarauderEvent.GpsFix
        assertEquals(-33.8688, gga.lat, 0.0005)
        assertEquals(151.2093, gga.lon, 0.0005)
        assertEquals(8, gga.sats)
        assertTrue(gga.accM < 20.0)

        // Invalid fix (quality 0) must not emit GpsFix
        assertFalse(p.parse("\$GPGGA,001234.00,,,,,0,00,,,,,,,*66").any { it is MarauderEvent.GpsFix })
    }

    @Test fun bridgePublishesRichWifiAndBleWardriveCaptures() {
        var now = 10_000L
        val bridge = MarauderBridge { now }
        bridge.ingest(MarauderEvent.Ap(-64, 6, "aa:bb:cc:dd:ee:ff", "LabRouter1"))
        bridge.ingest(MarauderEvent.Ap(-70, 1, "60:60:1f:83:48:03", "MAVIC-AIR-123"))
        bridge.ingest(MarauderEvent.AirTag(-58, "11:22:33:44:55:66", 29))
        bridge.ingest(MarauderEvent.Flipper(-62, "77:88:99:2f:03:9a", "Flipper Test"))

        val wifi = bridge.recentWifi()
        assertEquals(2, wifi.size)
        val tp = wifi.first { it.bssid == "aa:bb:cc:dd:ee:ff" }
        assertEquals(2437.0, tp.freqMHz, 0.1)
        assertEquals("LabRouter1", tp.ssid)
        assertEquals(-64, tp.rssi)

        val ble = bridge.recentBle()
        assertEquals(2, ble.size)
        assertNotNull(ble.firstOrNull { it.id == "11:22:33:44:55:66" && it.kind == "tracker" })
        assertNotNull(ble.firstOrNull { it.id == "77:88:99:2f:03:9a" && it.label.contains("Flipper") })

        // Stale entries expire after 15 s
        now += 20_000L
        assertTrue(bridge.recentWifi().isEmpty())
        assertTrue(bridge.recentBle().isEmpty())
        assertNull(bridge.espGps())
    }
}
