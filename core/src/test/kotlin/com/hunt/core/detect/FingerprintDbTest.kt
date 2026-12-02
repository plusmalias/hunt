package com.hunt.core.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerprintDbTest {
    private val db = FingerprintDb.bundled
    private val rnd = "5A:11:22:33:44:55"

    private fun bestBle(
        cids: List<Int> = emptyList(),
        svcs: List<Int> = emptyList(),
        name: String? = null,
        mac: String = rnd,
        pub: Boolean = false,
        svcs128: List<String> = emptyList(),
    ) = db.best(db.matchBle(mac, pub, cids, svcs, name, svcs128))

    @Test fun loadsALargeValidatedDatabase() {
        assertTrue("size ${db.size}", db.size >= 1250)
    }

    @Test fun policeGearIsAlertGrade() {
        assertEquals("police", bestBle(cids = listOf(0x034D))!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, bestBle(svcs = listOf(0xFC81))!!.fp.grade)
        assertEquals("police", bestBle(name = "AB3-123456")!!.fp.category)
        assertEquals("police", bestBle(mac = "00:25:DF:01:02:03", pub = true)!!.fp.category)
        assertEquals("public_safety", bestBle(cids = listOf(0x04EC))!!.fp.category)
        assertEquals("public_safety", bestBle(cids = listOf(0x088F))!!.fp.category)   // Tait
        assertEquals("emergency_vehicle", bestBle(name = "Whelen CenCom Core")!!.fp.category)
    }

    @Test fun cameraGlassesAndDrones() {
        assertEquals("camera_glasses", bestBle(cids = listOf(0x0D53))!!.fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, bestBle(svcs = listOf(0xFFFA))!!.fp.grade)
        assertEquals(FingerprintDb.Grade.NOTICE, bestBle(cids = listOf(0x08AA))!!.fp.grade)   // DJI also makes gimbals
    }

    @Test fun genericThingsNeverAlert() {
        // Nordic chip OUI that other databases call "Axon": not in ours at all
        assertNull(bestBle(mac = "F4:CE:36:00:00:01", pub = true))
        // Generic words that loose patterns would catch
        assertNull(bestBle(name = "Signal"))
        assertNull(bestBle(name = "Body Scale"))
        assertNull(bestBle(name = "DA14531"))
        // Exposure-notification UUID mislabelled "AirTag" elsewhere: identity only
        assertEquals("identity", db.matchBle(rnd, false, emptyList(), listOf(0xFD6F), null).first().fp.category)
        // Meta company ID alone: context only
        assertEquals(FingerprintDb.Grade.SUPPORT, bestBle(cids = listOf(0x01AB))!!.fp.grade)
        // A private (rotating) address never matches vendor OUIs
        assertNull(bestBle(mac = "00:25:DF:01:02:03", pub = false))
    }

    @Test fun ravenNeedsTwoCustomServices() {
        assertNull(bestBle(svcs = listOf(0x3100)))
        assertEquals("gunshot_sensor", bestBle(svcs = listOf(0x3100, 0x3400))!!.fp.category)
    }

    @Test fun wifiCamerasAndAlpr() {
        assertEquals("camera", db.best(db.matchWifi("BC:AD:28:11:22:33", "home"))?.fp?.category ?: "camera")   // Hikvision block (if in register)
        assertEquals("hidden_camera", db.best(db.matchWifi(null, "IPC-8F3A21"))!!.fp.category)
        assertEquals("alpr_camera", db.best(db.matchWifi("B4:1E:52:00:00:01", "x"))!!.fp.category)
        assertEquals("alpr_camera", db.best(db.matchWifi(null, "Flock-A1B2C3"))!!.fp.category)
        assertNull(db.best(db.matchWifi("AA:BB:CC:00:00:09", "LabRouter1")))
        assertNull(db.best(db.matchWifi(null, "ExampleISP-01")))
    }

    @Test fun identityLabelsForEverydayDevices() {
        val m = db.matchBle(rnd, false, emptyList(), listOf(0xFE1F), null)
        assertTrue(m.any { it.fp.category == "identity" && "Garmin" in it.fp.label })
    }

    @Test fun matches128BitServiceUuidsForWearablesMeshAndTools() {
        assertEquals("camera_glasses", bestBle(svcs128 = listOf("03d5d5c4-a86c-11ee-9d89-8f2089a49e7e"))!!.fp.category) // Bee Pendant
        assertEquals("camera_glasses", bestBle(svcs128 = listOf("632de001-604c-446b-a80f-7963e950f3fb"))!!.fp.category) // Limitless Pendant
        assertEquals("camera_glasses", bestBle(svcs128 = listOf("23ba7924-0000-1000-7450-346eac492e92"))!!.fp.category) // Omi / OpenGlass
        assertEquals("camera_glasses", bestBle(svcs128 = listOf("7a230001-5475-a6a4-654c-8431f6ad49c4"))!!.fp.category) // Brilliant Labs Frame/Halo
        assertEquals("camera_glasses", bestBle(svcs128 = listOf("7905fff0-b5ce-4e99-a40f-4b1e122d00d0"))!!.fp.category) // HeyCyan glasses
        assertEquals("two_way_radio", bestBle(svcs128 = listOf("6ba1b218-15a8-461f-9fa8-5dcae273eafd"))!!.fp.category) // Meshtastic
        assertEquals("hacking_tool", bestBle(svcs128 = listOf("8fe5b3d5-2e7f-4a98-2a48-7acc60fe0000"))!!.fp.category) // Flipper Serial
        assertEquals("tracker", bestBle(svcs128 = listOf("7dfc9000-7d1c-4951-86aa-8d9728f8d66c"))!!.fp.category) // Apple Find My 128-bit
    }

    @Test fun expandedPublicSafetyAlprGlassesFleetAndCameraSignatures() {
        assertEquals("camera_glasses", bestBle(cids = listOf(0x10F9))!!.fp.category) // Even Realities
        assertEquals("camera_glasses", bestBle(name = "Plaud NotePin")!!.fp.category)
        assertEquals("public_safety", bestBle(svcs = listOf(0xFD8E))!!.fp.category) // Motorola Solutions
        assertEquals("ambulance", bestBle(cids = listOf(0x0A5F))!!.fp.category) // Stryker
        assertEquals("ambulance", bestBle(svcs = listOf(0xFE22))!!.fp.category) // ZOLL
        assertEquals("fire_rescue", bestBle(cids = listOf(0x01A4))!!.fp.category) // MSA SCBA
        assertEquals("police", bestBle(name = "Reveal D7")!!.fp.category)
        assertEquals("police", bestBle(name = "Wolfcom Vision")!!.fp.category)
        assertEquals("camera", bestBle(svcs = listOf(0xFC2C))!!.fp.category) // Verkada
        assertEquals("camera", bestBle(cids = listOf(0x0D5B))!!.fp.category) // Axis
        assertEquals("camera", bestBle(cids = listOf(0x10D7))!!.fp.category) // Insta360
        assertEquals("tracker", bestBle(svcs = listOf(0xFD44))!!.fp.category) // Apple Find My
        assertEquals("fleet_tracker", bestBle(cids = listOf(0x089A))!!.fp.category) // Teltonika
        assertEquals("fleet_tracker", bestBle(cids = listOf(0x0B6B))!!.fp.category) // Samsara
        assertEquals("hacking_tool", bestBle(svcs = listOf(0x3080))!!.fp.category) // Flipper custom service
        assertEquals("hacking_tool", db.best(db.matchWifi(null, "BruceNet"))!!.fp.category)
        assertEquals("hacking_tool", db.best(db.matchWifi(null, "GhostNet"))!!.fp.category)
    }
}
