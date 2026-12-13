package com.hunt.core.marauder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EspIntelHygieneTest {

    @Test fun flagsEvilTwinEncryptionMismatchWithoutFalsePositiveOnNormalMesh() {
        val aps = listOf(
            // Legit encrypted corporate AP + open evil-twin impersonator on same SSID
            ApRecord("AA:11:22:80:7a:80", "LabOffice", 6, -54, "Cisco", encrypted = true, wps = false, clients = 4),
            ApRecord("DE:AD:00:09:cd:67", "LabOffice", 1, -48, "Espressif", encrypted = false, wps = false, clients = 0),
            // Legit dual-AP encrypted mesh (both encrypted -> NOT an open evil twin)
            ApRecord("BB:22:33:80:7a:80", "HomeMesh", 1, -60, "Netgear", encrypted = true, wps = false, clients = 2),
            ApRecord("BB:22:33:09:cd:67", "HomeMesh", 11, -66, "Netgear", encrypted = true, wps = false, clients = 1),
            // WPS enabled AP + Hidden AP
            ApRecord("CC:33:44:80:7a:80", "OldRouter", 6, -72, "TP-Link", encrypted = true, wps = true, clients = 0),
            ApRecord("DD:44:55:80:7a:80", "", 11, -59, "Unknown", encrypted = true, wps = false, clients = 1),
        )

        val audit = EspIntel.hygieneAudit(aps)
        assertEquals(1, audit.evilTwinSuspects.size)
        assertEquals("LabOffice", audit.evilTwinSuspects.single().ssid)
        assertTrue(audit.evilTwinSuspects.single().hasEncryptionMismatch)
        assertEquals(1, audit.openCount)
        assertEquals(1, audit.wpsCount)
        assertEquals(1, audit.hiddenCount)
    }
}
