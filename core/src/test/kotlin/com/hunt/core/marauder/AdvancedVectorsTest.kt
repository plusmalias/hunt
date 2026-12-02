package com.hunt.core.marauder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvancedVectorsTest {
    @Test fun vectorsAreWellFormed() {
        assertTrue(AdvancedVectors.all.size >= 6)
        for (v in AdvancedVectors.all) {
            assertFalse("name ${v.id}", v.name.isBlank())
            assertTrue("summary ${v.id}", v.summary.length > 30)
            assertTrue("howItWorks ${v.id}", v.howItWorks.size >= 3)
            assertTrue("analyse ${v.id}", v.analyse.isNotEmpty())
            assertTrue("defence ${v.id}", v.defence.isNotEmpty())
        }
    }

    @Test fun serveableVectorsRunOnEspAndHaveATemplateId() {
        assertTrue(AdvancedVectors.serveable.isNotEmpty())
        for (v in AdvancedVectors.serveable) {
            assertTrue("serveable '${v.id}' runs on ESP", v.runsOnEsp)
            assertFalse("serveable '${v.id}' has serveId", v.serveId.isNullOrBlank())
        }
    }

    @Test fun expertVectorsAreStudyOnly() {
        // The heavy ones (AiTM, rogue 802.1X) can't run on an ESP — they must be flagged study-only.
        for (v in AdvancedVectors.all.filter { it.tier == VectorTier.EXPERT })
            assertFalse("expert '${v.id}' is not claimed hands-on on ESP", v.runsOnEsp)
    }

    @Test fun byIdResolves() {
        assertTrue(AdvancedVectors.byId.containsKey("bitb"))
        assertTrue(AdvancedVectors.byId.containsKey("aitm"))
    }
}
