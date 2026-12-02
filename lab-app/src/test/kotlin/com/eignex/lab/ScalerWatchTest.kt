package com.eignex.lab

import com.eignex.lab.capacity.*
import kotlin.test.*

class ScalerWatchTest {
    private val pools = setOf("spot", "arm")
    private fun booting(pool: String, index: Int = 0) = CapacityInstance("booting-$index", pool)

    @Test fun `a pool whose provider target never rises to its desired size is stalled after the growth wait`() {
        var state = ScalerWatch.observe(ScalerWatch.State(), mapOf("spot" to 1, "arm" to 0), emptyList(), pools, 1000)
        state = ScalerWatch.observe(state, mapOf("spot" to 1), emptyList(), pools, 1000 + ScalerWatch.GROW_MS - 1)
        assertTrue(ScalerWatch.stalled(state, 1000 + ScalerWatch.GROW_MS - 1).isEmpty(), "the scaler reads the size only every ten seconds")
        assertFalse(ScalerWatch.restartDue(state, 1000 + ScalerWatch.GROW_MS - 1))
        val stalled = ScalerWatch.stalled(state, 1000 + ScalerWatch.GROW_MS)
        assertEquals(setOf("spot"), stalled.keys)
        assertEquals("the scaler has not requested the desired nodes for 180 s", stalled.getValue("spot"))
        assertTrue(ScalerWatch.restartDue(state, 1000 + ScalerWatch.GROW_MS))
    }

    @Test fun `a launch the provider is still filling is the scaler's work done`() {
        var state = ScalerWatch.observe(ScalerWatch.State(), mapOf("spot" to 1), emptyList(), pools, 0)
        // The scaler raised the group: the provider lists the unfilled launch, however long Spot takes to fill it.
        state = ScalerWatch.observe(state, mapOf("spot" to 1), listOf(booting("spot")), pools, 60_000)
        assertTrue(state.growSince.isEmpty())
        assertTrue(ScalerWatch.stalled(state, 10 * ScalerWatch.GROW_MS).isEmpty())
        // The wait starts again with the next unanswered request, not from the first.
        state = ScalerWatch.observe(state, mapOf("spot" to 2), listOf(booting("spot")), pools, 500_000)
        assertEquals(mapOf("spot" to 500_000L), state.growSince)
    }

    @Test fun `nodes a pool no longer wants are a stall only after the longer shrink wait`() {
        val node = CapacityInstance("i-1", "spot")
        var state = ScalerWatch.observe(ScalerWatch.State(), mapOf("spot" to 0), listOf(node), pools, 0)
        assertTrue(ScalerWatch.stalled(state, ScalerWatch.SHRINK_MS - 1).isEmpty(), "an unwanted boot is removed once it registered and idled")
        assertEquals(mapOf("spot" to "the scaler has not removed unwanted nodes for 900 s"), ScalerWatch.stalled(state, ScalerWatch.SHRINK_MS))
        // A terminating instance is no longer counted in the target, and the scaler cannot remove an unfilled launch.
        state = ScalerWatch.observe(state, mapOf("spot" to 0), listOf(node.copy(draining = true, countedInTarget = false), booting("spot")), pools, 1000)
        assertTrue(state.shrinkSince.isEmpty())
    }

    @Test fun `a pool without a fresh inventory keeps its wait and is not judged`() {
        var state = ScalerWatch.observe(ScalerWatch.State(), mapOf("spot" to 1, "arm" to 1), emptyList(), pools, 0)
        // Only arm is observed: its target caught up; spot's stale inventory neither clears nor restarts its wait.
        state = ScalerWatch.observe(state, mapOf("spot" to 0, "arm" to 1), listOf(booting("arm")), setOf("arm"), 50_000)
        assertEquals(mapOf("spot" to 0L), state.growSince)
        state = ScalerWatch.observe(state, mapOf("spot" to 0, "arm" to 1), listOf(booting("arm")), pools, 60_000)
        assertTrue(state.growSince.isEmpty(), "the desired size came back down to the target")
    }

    @Test fun `a restart that did not help is requested again only after a pause`() {
        val state = ScalerWatch.observe(ScalerWatch.State(), mapOf("spot" to 1), emptyList(), pools, 0)
        val at = ScalerWatch.GROW_MS
        assertTrue(ScalerWatch.restartDue(state, at))
        val asked = state.copy(restartAt = at)
        assertFalse(ScalerWatch.restartDue(asked, at + ScalerWatch.RESTART_EVERY_MS - 1))
        assertTrue(ScalerWatch.restartDue(asked, at + ScalerWatch.RESTART_EVERY_MS))
        assertFalse(ScalerWatch.restartDue(ScalerWatch.State(restartAt = 0), at + ScalerWatch.RESTART_EVERY_MS), "nothing is stalled")
    }
}
