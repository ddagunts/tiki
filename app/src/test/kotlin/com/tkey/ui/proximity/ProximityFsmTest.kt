package com.tkey.ui.proximity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ProximityFsmTest {

    private val cfg = ProximityConfig(
        enabled = true,
        unlockRssi = -65,
        lockRssi = -90,
        enterDwellMs = 1_500,
        exitDwellMs = 30_000,
    )

    @Test
    fun unlocksOnlyAfterEnterDwell() {
        val fsm = ProximityFsm(cfg)
        assertNull(fsm.feed(-50, 0))
        assertNull(fsm.feed(-50, 1_000))
        assertEquals(ProximityFsm.Action.Unlock, fsm.feed(-50, 1_500))
        assertEquals(ProximityFsm.State.Near, fsm.currentState)
    }

    @Test
    fun tickFiresUnlockThatBecameDueBetweenSamples() {
        val fsm = ProximityFsm(cfg)
        assertNull(fsm.feed(-50, 0))
        assertEquals(ProximityFsm.Action.Unlock, fsm.tick(2_000))
    }

    @Test
    fun weakSampleResetsEnterDwell() {
        val fsm = ProximityFsm(cfg)
        fsm.feed(-50, 0)
        // Drag the EMA well below the unlock threshold, then back up.
        repeat(5) { fsm.feed(-100, 500L + it) }
        repeat(10) { fsm.feed(-40, 1_000L + it) }
        // Dwell restarted at ~1000 ms, so 2000 ms is too early.
        assertNull(fsm.tick(2_000))
        assertEquals(ProximityFsm.Action.Unlock, fsm.tick(2_600))
    }

    @Test
    fun locksOnlyAfterExitDwellAndCooldown() {
        val fsm = ProximityFsm(cfg)
        fsm.feed(-50, 0)
        assertEquals(ProximityFsm.Action.Unlock, fsm.feed(-50, 1_500))
        repeat(10) { fsm.feed(-105, 2_000L + it) }
        // Exit dwell (30 s) satisfied at ~32 s, but the 60 s cooldown since the unlock isn't.
        assertNull(fsm.tick(40_000))
        assertEquals(ProximityFsm.Action.Lock, fsm.tick(61_500))
        assertEquals(ProximityFsm.State.Far, fsm.currentState)
    }

    @Test
    fun silenceDoesNotLock() {
        val fsm = ProximityFsm(cfg)
        fsm.feed(-50, 0)
        fsm.feed(-50, 1_500)
        // Five minutes with no beacons at all: stay NEAR.
        assertNull(fsm.tick(5 * 60_000L))
        assertEquals(ProximityFsm.State.Near, fsm.currentState)
    }

    @Test
    fun staleNearFallsBackToLockAfterTenMinutes() {
        val fsm = ProximityFsm(cfg)
        fsm.feed(-50, 0)
        fsm.feed(-50, 1_500)
        assertEquals(ProximityFsm.Action.Lock, fsm.tick(1_500 + 10 * 60_000L))
        assertEquals(ProximityFsm.State.Far, fsm.currentState)
    }

    @Test
    fun configEnforcesHysteresis() {
        assertThrows(IllegalArgumentException::class.java) {
            ProximityConfig(unlockRssi = -70, lockRssi = -68)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProximityConfig(unlockRssi = -70, lockRssi = -72)
        }
    }
}
