package com.hunt.core.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Active findings must age out even when no sweeps arrive (HackRF unplugged), except the one being tracked. */
class ExpiryTest {
    private fun tait() = RadioSighting("AA:BB:CC:00:00:01", "ble", "Tait two-way radio", "public_safety", -70)

    @Test fun findingsExpireWithoutSweeps() {
        val e = HuntEngine()
        e.onPhoneRadios(100.0, listOf(tait()))
        assertTrue(e.snapshot(100.0).active.any { it.kind == "safety_ble" })
        assertTrue(e.snapshot(100.0 + HuntEngine.ACTIVE_S - 1).active.any { it.kind == "safety_ble" })
        assertFalse(e.snapshot(100.0 + HuntEngine.ACTIVE_S + 1).active.any { it.kind == "safety_ble" })
    }

    @Test fun trackedFindingStaysWhileLocked() {
        val e = HuntEngine()
        e.onPhoneRadios(100.0, listOf(tait()))
        val f = e.snapshot(100.0).active.first { it.kind == "safety_ble" }
        e.lockTarget(LockedTarget(f.key, f.title, 0.0, 0.0, radioId = "AA:BB:CC:00:00:01"))
        assertTrue(e.snapshot(100.0 + HuntEngine.ACTIVE_S + 30).active.any { it.key == f.key })
        e.lockTarget(null)
        assertFalse(e.snapshot(100.0 + HuntEngine.ACTIVE_S + 31).active.any { it.key == f.key })
    }

    @Test fun radioLiveFollowsSweepAge() {
        val e = HuntEngine()
        assertFalse(e.snapshot(0.0).radioLive)          // never had a sweep
    }
}
