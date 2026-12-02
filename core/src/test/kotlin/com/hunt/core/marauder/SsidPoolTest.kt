package com.hunt.core.marauder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SsidPoolTest {
    @Test fun poolsAreNonEmptyAndNamed() {
        assertTrue(SsidPool.all.size >= 3)
        for (p in SsidPool.all) {
            assertTrue("pool '${p.id}' has names", p.names.size >= 5)
            assertTrue("pool '${p.id}' has a note", p.note.length > 15)
            assertTrue("pool '${p.id}' names are non-blank", p.names.all { it.isNotBlank() })
        }
    }

    @Test fun everythingIsDeduped() {
        val every = SsidPool.everything
        assertEquals("no duplicate names", every.size, every.toSet().size)
        assertTrue("everything spans the pools", every.size >= SsidPool.all.maxOf { it.names.size })
    }
}
