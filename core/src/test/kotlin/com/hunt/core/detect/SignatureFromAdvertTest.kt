package com.hunt.core.detect

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SignatureFromAdvertTest {
    @Test fun extractsCompanyIdsAndServicesFromSummary() {
        val c = SignatureFromAdvert.candidates("c:034D,004C s:FE6B,FC81 u:12ab34cd tx:-59")
        assertEquals(
            listOf("ble_cid" to "0x034D", "ble_cid" to "0x004C", "ble_svc16" to "0xFE6B", "ble_svc16" to "0xFC81"),
            c.map { it.type to it.value },
        )
    }

    @Test fun skips128BitServicesAndUnparseableTokens() {
        // u: (128-bit, truncated in the summary) and tx: must never become candidates.
        val c = SignatureFromAdvert.candidates("u:12ab34cd tx:-59 name:whatever")
        assertTrue(c.isEmpty(), "got $c")
    }

    @Test fun nameOnlyAdvertYieldsNoRobustSignature() {
        assertTrue(SignatureFromAdvert.candidates("").isEmpty())
    }

    @Test fun builtRuleIsRobustAlertFromUser() {
        val cand = SignatureFromAdvert.candidates("c:034D").single()
        val fp = SignatureFromAdvert.rule(cand, "police", "QLD breath-test unit", "field 2026-12-12")
        assertEquals("ble_cid", fp.type)
        assertEquals("0x034D", fp.value)
        assertEquals("police", fp.category)
        assertEquals(FingerprintDb.Grade.ALERT, fp.grade)
        assertEquals("USER", fp.source)
    }
}
