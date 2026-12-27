package io.github.wmdhs12138.millet.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrozenSensorStateTest {

    @Test
    fun `normal freeze then stop then thaw then resume transitions through expected states`() {
        val state = FrozenSensorState()
        val gen = state.onFreezeQueued(10362)
        assertNotNull(gen)

        assertTrue(state.shouldApplyStop(10362, gen!!, stillFrozen = true))
        assertTrue(state.isStopped(10362))

        // Duplicate stop with same generation is a no-op
        assertFalse(state.shouldApplyStop(10362, gen, stillFrozen = true))

        // Thaw marks resume needed and worker consumes stopped state
        assertTrue(state.onThaw(10362))
        assertTrue(state.consumeStoppedForResume(10362))
        assertFalse(state.isStopped(10362))

        // Redundant thaw on untouched UID does not schedule work
        assertFalse(state.onThaw(10362))
    }

    @Test
    fun `fast freeze then thaw before worker runs discards stale stop`() {
        val state = FrozenSensorState()
        val gen = state.onFreezeQueued(10412)!!

        // Thaw arrives before worker executes stop
        assertTrue(state.onThaw(10412))

        // Worker runs stale stop task -> rejected by generation mismatch
        assertFalse(state.shouldApplyStop(10412, gen, stillFrozen = true))
        assertFalse(state.isStopped(10412))

        // Worker runs queued resume -> nothing was stopped, so no Binder resume call
        assertFalse(state.consumeStoppedForResume(10412))
    }

    @Test
    fun `stop skipped when uid is no longer frozen at worker execution time`() {
        val state = FrozenSensorState()
        val gen = state.onFreezeQueued(10304)!!

        assertFalse(state.shouldApplyStop(10304, gen, stillFrozen = false))
        assertFalse(state.isStopped(10304))
        assertFalse(state.onThaw(10304))
    }

    @Test
    fun `failed stop dispatch reverts stopped state`() {
        val state = FrozenSensorState()
        val gen = state.onFreezeQueued(10305)!!
        assertTrue(state.shouldApplyStop(10305, gen, stillFrozen = true))
        assertTrue(state.isStopped(10305))

        state.onStopDispatchFailed(10305)
        assertFalse(state.isStopped(10305))
        assertFalse(state.onThaw(10305))
    }

    @Test
    fun `onAllThawed and drainAllStoppedForCleanup return all tracked uids and reset state`() {
        val state = FrozenSensorState()
        val g1 = state.onFreezeQueued(10200)!!
        val g2 = state.onFreezeQueued(10201)!!
        assertTrue(state.shouldApplyStop(10200, g1, stillFrozen = true))
        assertTrue(state.shouldApplyStop(10201, g2, stillFrozen = true))

        val toResume = state.onAllThawed()
        assertEquals(setOf(10200, 10201), toResume.toSet())
        assertTrue(state.consumeStoppedForResume(10200))
        // Leave 10201 unconsumed to verify hot-reload cleanup drains remaining stopped UIDs
        val cleanupDrained = state.drainAllStoppedForCleanup()
        assertEquals(listOf(10201), cleanupDrained)
        assertFalse(state.isStopped(10201))
    }

    @Test
    fun `system uids are ignored and active sensor counts stay bounded`() {
        val state = FrozenSensorState(maxTrackedUids = 4, maxSensorsPerUid = 2)
        assertNull(state.onFreezeQueued(1000))
        assertFalse(state.onThaw(1000))

        state.onSensorStarted(1000, 1)
        assertEquals(0, state.activeSensorCount(1000))

        state.onSensorStarted(10362, 0x33)
        state.onSensorStarted(10362, 0x65)
        state.onSensorStarted(10362, 0x110) // capped at maxSensorsPerUid = 2
        assertEquals(2, state.activeSensorCount(10362))

        state.onSensorStopped(10362, 0x33)
        assertEquals(1, state.activeSensorCount(10362))

        state.clearUidSensors(10362)
        assertEquals(0, state.activeSensorCount(10362))
    }

    @Test
    fun `shouldLinkSensorFreeze always links on vivo freezer stack`() {
        assertTrue(
            FrozenSensorState.shouldLinkSensorFreeze(
                fromVmilletBridge = true,
                isDualApp = false,
                reason = "vivo_fast_freezer",
            )
        )
        assertTrue(
            FrozenSensorState.shouldLinkSensorFreeze(
                fromVmilletBridge = false,
                isDualApp = true,
                reason = "FAST",
            )
        )
    }
}
