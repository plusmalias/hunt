package com.hunt.core.marauder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhishStudyTest {
    private fun cred(u: String, p: String, portal: String = "Free WiFi") = CredRecord(u, p, portal, 0)

    @Test fun commonPasswordIsWeakAndFlagged() {
        val a = PhishAnalysis.analyze("password")
        assertEquals(PassStrength.WEAK, a.strength)
        assertTrue(a.common)
    }

    @Test fun shortOrSingleClassIsWeak() {
        assertEquals(PassStrength.WEAK, PhishAnalysis.analyze("abc12").strength)      // < 8
        assertEquals(PassStrength.WEAK, PhishAnalysis.analyze("12345678").strength)   // digits only (also common)
        assertEquals(PassStrength.WEAK, PhishAnalysis.analyze("abcdefgh").strength)   // one class
    }

    @Test fun longMixedIsStrong() {
        val a = PhishAnalysis.analyze("Tr0ub4dour&3xtra")
        assertEquals(PassStrength.STRONG, a.strength)
        assertFalse(a.common)
    }

    @Test fun mediumInBetween() {
        assertEquals(PassStrength.MEDIUM, PhishAnalysis.analyze("Summer21").strength) // 8, 2 classes
    }

    @Test fun funnelRate() {
        val f = PhishAnalysis.Funnel(visitors = 4, captures = 1)
        assertEquals(25, f.ratePct)
        assertEquals(0, PhishAnalysis.Funnel(0, 0).ratePct)
    }

    @Test fun talliesAndReuse() {
        val creds = listOf(cred("a", "x", "Hotel"), cred("b", "x", "Hotel"), cred("c", "y", "Cafe"))
        val t = PhishAnalysis.tallies(creds)
        assertEquals("Hotel", t.first().portal); assertEquals(2, t.first().count)
        assertEquals(setOf("x"), PhishAnalysis.reusedPasswords(creds))
        val s = PhishAnalysis.summary(creds)
        assertEquals(3, s.total); assertEquals("Hotel", s.topLure); assertEquals(2, s.reused)
    }

    @Test fun everyLeverMapsAndReferenceIsComplete() {
        assertTrue(PhishingStudy.levers.size >= 5)
        // leverFor always returns something
        assertTrue(PhishingStudy.leverFor("Authority/urgency lure aimed at admin").name.isNotBlank())
        assertTrue(PhishingStudy.leverFor("totally unrelated text").name.isNotBlank())
        assertTrue(PhishingStudy.reference.size >= 4)
        for (s in PhishingStudy.reference) {
            assertFalse(s.title.isBlank()); assertFalse(s.body.isBlank()); assertTrue(s.points.isNotEmpty())
        }
    }
}
