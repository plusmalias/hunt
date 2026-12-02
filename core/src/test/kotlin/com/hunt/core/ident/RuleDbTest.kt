package com.hunt.core.ident

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleDbTest {
    @Test fun packsLoad() {
        val cats = RuleDb.rules.map { it.category }.toSet()
        for (c in listOf(RuleDb.LAW, RuleDb.EMS, RuleDb.FLEET, RuleDb.DRONE, RuleDb.CAMERA, RuleDb.TRACKER, RuleDb.ATTACK))
            assertTrue("missing $c", c in cats)
        assertTrue(RuleDb.rules.size >= 50)
    }

    @Test fun taserByCompanyId() {
        val m = RuleDb.matchBle("D1:22:33:44:55:66", false, listOf(0x034D), emptyList(), null)
        assertNotNull(m); assertEquals(RuleDb.LAW, m!!.rule.category)
    }

    @Test fun flipperByName() {
        val m = RuleDb.matchBle("D1:22:33:44:55:66", false, emptyList(), emptyList(), "Flipper El1a7te")
        assertEquals("flipper_zero", m?.rule?.id)
    }

    @Test fun ouiOnlyForPublicAddresses() {
        // 00:25:DF = Axon. A random address that happens to start the same is not Axon.
        assertEquals(RuleDb.LAW, RuleDb.matchBle("00:25:DF:11:22:33", true, emptyList(), emptyList(), null)?.rule?.category)
        assertNull(RuleDb.matchBle("00:25:DF:11:22:33", false, emptyList(), emptyList(), null))
    }

    @Test fun wifiPineappleBySsid() {
        assertEquals(RuleDb.ATTACK, RuleDb.matchWifi("02:11:22:33:44:55", "Pineapple_A1B2")?.rule?.category)
        assertNull(RuleDb.matchWifi("02:11:22:33:44:55", "HomeNetwork"))
    }

    @Test fun findMyTrackerByService() {
        assertEquals(RuleDb.TRACKER, RuleDb.matchBle("D1:22:33:44:55:66", false, emptyList(), listOf(0xFD44), null)?.rule?.category)
    }
}
