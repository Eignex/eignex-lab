package com.eignex.lab

import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
import com.eignex.lab.nomad.*
import kotlinx.serialization.json.*
import kotlin.test.*

class SpotFallbackTest {
    private val spot = CapacityPool("general-spot", "linux-spot", 4, 8192, 4, setOf("arch:x86_64", "simd:avx2"), onDemandFallback = "general-on-demand")
    private val demand = spot.copy(id = "general-on-demand", nodeClass = "linux-on-demand", market = CapacityMarket.ON_DEMAND, onDemandFallback = null)
    private val capacity = CapacitySettings(listOf(spot, demand))
    private val template = NomadBatchJob("worker", NomadPlatform.LINUX, spot.nodeClass, NomadCpuCapacity(8000, 4),
        ResourceBudget(2000, 2048), listOf("worker"), "registry/worker@sha256:" + "d".repeat(64), statusHostVolume = "lab-status",
        environment = mapOf("LAB_WORKER_EXPERIMENT" to "7"))
    private val target = NomadQueueTarget(template, spot.tags)
    private val fallback = target.copy(template = template.copy(nodeClass = demand.nodeClass), market = CapacityMarket.ON_DEMAND)
    private val queue = NomadQueueSettings("release", "https://lab.example", listOf(target, fallback))
    private val cluster = ClusterSettings(queue, capacity)
    private var spec = ExperimentSpec("test", host = HostPlacement.CLOUD)
    private var sample: CapacitySnapshot? = CapacitySnapshot(1000, 0,
        CapacityDecision(emptyMap(), emptyList(), emptyList(), emptyMap()), emptyList(), emptyMap(), capacity.pools,
        spotFallbacks = mapOf(spot.id to demand.id))
    private var interruptions = 0
    private val policy = NomadSpotFallback(cluster, { sample }, { spec }, { job, nodeClass ->
        assertEquals(7L, job); assertEquals(spot.nodeClass, nodeClass); interruptions
    })

    @Test fun `an instance that leaves a pool the coordinator was not shrinking is a reclaim and makes the pool short`() {
        fun node(id: String, draining: Boolean = false) = CapacityInstance(id, spot.id, draining, countedInTarget = !draining)
        val pools = setOf(spot.id)
        var state = SpotReclaims.observe(SpotReclaims.State(), pools, listOf(node("a"), node("b")), mapOf(spot.id to 2), emptySet(), 1000)
        assertTrue(SpotReclaims.short(state, 1000).isEmpty(), "the first sight of a pool has nothing to compare")
        // The provider takes one back while both are wanted: it is terminating, then gone.
        state = SpotReclaims.observe(state, pools, listOf(node("a"), node("b", draining = true)), mapOf(spot.id to 2), emptySet(), 6000)
        assertEquals(setOf(spot.id), SpotReclaims.short(state, 6000))
        state = SpotReclaims.observe(state, pools, listOf(node("a")), mapOf(spot.id to 2), emptySet(), 11_000)
        assertEquals(mapOf(spot.id to 6000L), state.reclaimedAt, "one reclaim is counted once")
        assertEquals(setOf(spot.id), SpotReclaims.short(state, 6000 + SpotFallback.RETRY_SPOT_MS))
        assertTrue(SpotReclaims.short(state, 6001 + SpotFallback.RETRY_SPOT_MS).isEmpty(), "Spot is tried again after the usual pause")
        assertEquals(mapOf(spot.id to demand.id), SpotFallback.active(capacity.copy(pools = listOf(spot.copy(onDemandAfterMs = 0), demand)),
            emptyList(), 6000, reclaimed = SpotReclaims.short(state, 6000)), "a reclaim is gated towards on-demand like a failed launch")
    }

    @Test fun `the scaler's own scale-in, a startup retirement and an unfilled launch are not reclaims`() {
        fun node(id: String, draining: Boolean = false) = CapacityInstance(id, spot.id, draining, countedInTarget = !draining)
        val pools = setOf(spot.id); val two = listOf(node("a"), node("b"))
        // The coordinator wants one node fewer, and a little later the scaler drains and removes it.
        var state = SpotReclaims.observe(SpotReclaims.State(), pools, two, mapOf(spot.id to 2), emptySet(), 0)
        state = SpotReclaims.observe(state, pools, two, mapOf(spot.id to 1), emptySet(), 5000)
        // Work arrives and the pool wants two again before the removal shows: still the scale-in under way.
        state = SpotReclaims.observe(state, pools, listOf(node("a")), mapOf(spot.id to 2), emptySet(), 5000 + SpotReclaims.SHRINK_GRACE_MS)
        assertTrue(state.reclaimedAt.isEmpty())
        // Long after any scale-in, the same loss is the provider's doing.
        state = SpotReclaims.observe(state, pools, two, mapOf(spot.id to 2), emptySet(), 1_000_000)
        state = SpotReclaims.observe(state, pools, listOf(node("a")), mapOf(spot.id to 2), emptySet(), 1_005_000)
        assertEquals(mapOf(spot.id to 1_005_000L), state.reclaimedAt)
        // An instance the coordinator had replaced for never registering.
        var retired = SpotReclaims.observe(SpotReclaims.State(), pools, two, mapOf(spot.id to 2), emptySet(), 0)
        retired = SpotReclaims.observe(retired, pools, listOf(node("a")), mapOf(spot.id to 2), setOf("${spot.id}:b"), 5000)
        assertTrue(retired.reclaimedAt.isEmpty())
        // A launch the provider never filled was no instance, and a pool that is not observed is not judged.
        var unfilled = SpotReclaims.observe(SpotReclaims.State(), pools, listOf(node("a"), CapacityInstance("booting-0", spot.id)), mapOf(spot.id to 2), emptySet(), 0)
        unfilled = SpotReclaims.observe(unfilled, pools, listOf(node("a")), mapOf(spot.id to 2), emptySet(), 5000)
        unfilled = SpotReclaims.observe(unfilled, emptySet(), emptyList(), mapOf(spot.id to 2), emptySet(), 10_000)
        assertTrue(unfilled.reclaimedAt.isEmpty())
        assertEquals(setOf("a"), unfilled.members[spot.id])
    }

    @Test fun `repeated preparation interruptions use stable fallback even when Spot capacity is free`() {
        sample = sample!!.copy(spotFallbacks = emptyMap(), nodes = listOf(CapacityNode("ready", spot.id, CapacityNodeState.READY)))
        val preparation = PreparationAdmission.mark(template.render(), 2)
        interruptions = 1
        assertEquals(preparation, policy.apply(preparation, template.budget))
        interruptions = 2
        val next = policy.apply(preparation, template.budget)
        assertEquals(demand.nodeClass, SessionPlacement.of(next).nodeClass)
        assertEquals(preparation["TaskGroups"], next["TaskGroups"])
        assertEquals("repeated-preparation-interruption", next.getValue("Meta").jsonObject.getValue("lab_spot_fallback_reason").jsonPrimitive.content)
        assertEquals(template.render(), policy.apply(template.render(), template.budget), "solve placement stays automatic")
        spec = spec.copy(nodeTags = NodeSelector(require = setOf("spot")))
        assertEquals(preparation, policy.apply(preparation, template.budget))
        spec = spec.copy(nodeTags = null)
        sample = sample!!.copy(healthy = false)
        assertEquals(preparation, policy.apply(preparation, template.budget))
    }

    @Test fun `a shortage buys on-demand only behind a waiting backlog or after a long wait`() {
        val start = 1_000_000L
        fun active(waited: Long, jobs: Int, waiting: Boolean = true) = (start + waited).let { at -> SpotFallback.active(capacity,
            listOf(CapacityInventory(at, capacity.pools.map { it.id }.toSet(), emptyList(), capacityErrors = mapOf(spot.id to CapacityError("UnfulfillableCapacity", at)))),
            at, mapOf(spot.id to jobs), if (waiting) mapOf(spot.id to start) else emptyMap()) }
        val bought = mapOf(spot.id to demand.id)
        assertTrue(active(spot.onDemandAfterMs, 10, waiting = false).isEmpty(), "work that has not waited buys nothing")
        assertTrue(active(spot.onDemandBacklogMs - 1, 3).isEmpty(), "the provider's next attempts may still fill the launch")
        assertEquals(bought, active(spot.onDemandBacklogMs, 3))
        assertTrue(active(spot.onDemandBacklogMs, 2).isEmpty(), "two jobs keep waiting for Spot")
        assertTrue(active(spot.onDemandAfterMs - 1, 1).isEmpty())
        assertEquals(bought, active(spot.onDemandAfterMs, 1), "no job waits for Spot indefinitely")
        assertEquals(bought, active(spot.onDemandAfterMs, 0), "nor does an operator's request")
        assertFailsWith<IllegalArgumentException> { spot.copy(onDemandAfterJobs = 0) }
        assertFailsWith<IllegalArgumentException> { spot.copy(onDemandBacklogMs = -1) }
    }

    @Test fun `the wait on a shortage lasts only while the pool stays short with work waiting`() {
        val short = setOf(spot.id)
        assertEquals(mapOf(spot.id to 5L), SpotFallback.waitingSince(emptyMap(), short, short, 5))
        assertEquals(mapOf(spot.id to 5L), SpotFallback.waitingSince(mapOf(spot.id to 5L), short, short, 9))
        assertTrue(SpotFallback.waitingSince(mapOf(spot.id to 5L), emptySet(), short, 9).isEmpty(), "a filled launch ends the wait")
        assertTrue(SpotFallback.waitingSince(mapOf(spot.id to 5L), short, emptySet(), 9).isEmpty(), "so does work that left the pool")
        assertEquals(mapOf(spot.id to 3L), SpotFallback.waitingSince(mapOf(spot.id to 5L), short, short, 3), "a clock that went back starts again")
        val plain = spot.copy(id = "plain-spot", nodeClass = "plain", onDemandFallback = null)
        assertEquals(setOf(plain.id), SpotFallback.shortages(listOf(CapacityInventory(9, setOf(plain.id), emptyList(),
            capacityErrors = mapOf(plain.id to CapacityError("UnfulfillableCapacity", 9), spot.id to CapacityError("VcpuLimitExceeded", 9)))), 9),
            "a pool without a fallback is short too")
    }

    @Test fun `only recent explicit Spot shortages enable configured fallback`() {
        val capacity = CapacitySettings(listOf(spot.copy(onDemandAfterMs = 0), demand))
        fun active(code: String = "UnfulfillableCapacity", time: Long = 1000) = SpotFallback.active(capacity,
            listOf(CapacityInventory(2000, capacity.pools.map { it.id }.toSet(), emptyList(), capacityErrors = mapOf(spot.id to CapacityError(code, time)))), 2000)
        assertEquals(mapOf(spot.id to demand.id), active())
        for (code in listOf("VcpuLimitExceeded", "AccessDenied", "InsufficientInstanceCapacity")) assertTrue(active(code).isEmpty())
        assertTrue(active(time = 2001).isEmpty())
        assertTrue(active(time = -SpotFallback.RETRY_SPOT_MS).isEmpty())
        assertTrue(SpotFallback.active(capacity, emptyList(), 2000).isEmpty())
    }

    @Test fun `fallback changes infrastructure constraints without changing resources commands or environment`() {
        val job = template.render()
        val next = policy.apply(job, template.budget)
        assertEquals(demand.nodeClass, SessionPlacement.of(next).nodeClass)
        assertEquals(job["TaskGroups"], next["TaskGroups"])
        assertEquals(SessionPlacement.of(job).cpuCapacity, SessionPlacement.of(next).cpuCapacity)
        assertEquals("UnfulfillableCapacity", next.getValue("Meta").jsonObject.getValue("lab_spot_fallback_reason").jsonPrimitive.content)
        assertEquals(next, policy.apply(next, template.budget), "on-demand sessions never churn back to Spot")
    }

    @Test fun `Spot-only selectors and stale missing or unhealthy samples never trigger fallback`() {
        val job = template.render()
        for (selector in listOf(NodeSelector(require = setOf("spot")), NodeSelector(exclude = setOf("on-demand")))) {
            spec = spec.copy(nodeTags = selector)
            assertEquals(job, policy.apply(job, template.budget))
        }
        spec = spec.copy(nodeTags = null)
        val original = sample!!
        for (unusable in listOf(null, original.copy(ageMs = CapacityCollector.FRESH_MS + 1), original.copy(healthy = false), original.copy(spotFallbacks = emptyMap()))) {
            sample = unusable
            assertEquals(job, policy.apply(job, template.budget))
        }
    }

    @Test fun `ready Spot capacity is reused but a full node permits on-demand growth`() {
        val ready = CapacityNode("spot-ready", spot.id, CapacityNodeState.READY)
        sample = sample!!.copy(nodes = listOf(ready))
        assertEquals(template.render(), policy.apply(template.render(), template.budget))
        sample = sample!!.copy(nodes = listOf(ready.copy(reservations = listOf(CapacityReservation("busy", 1, ResourceBudget(4000, 7000))))))
        assertEquals(demand.nodeClass, SessionPlacement.of(policy.apply(template.render(), template.budget)).nodeClass)
    }

    @Test fun `fallback configuration refuses hardware market and worker-runtime mismatches`() {
        for (wrong in listOf(demand.copy(tags = setOf("arch:arm64")), demand.copy(vcpus = 8), demand.copy(market = CapacityMarket.SPOT), demand.copy(reserveMemoryMiB = 2048))) {
            assertFailsWith<IllegalArgumentException> { CapacitySettings(listOf(spot, wrong)) }
        }
        assertFailsWith<IllegalArgumentException> { ClusterSettings(queue.copy(targets = listOf(target,
            fallback.copy(template = fallback.template.copy(environment = mapOf("DIFFERENT" to "runtime"))))), capacity) }
        assertFailsWith<IllegalArgumentException> { CapacitySettings(listOf(spot)) }
    }

    @Test fun `fallback demand stays under the shared vCPU budget including real failed Spot instances`() {
        val requested = CapacityDemand("pending", 7, template.budget, 100, pool = demand.id, market = CapacityMarket.ON_DEMAND, localEligible = false)
        val ready = CapacityNode("existing", spot.id, CapacityNodeState.UNAVAILABLE)
        val full = CapacitySettings(capacity.pools.map { it.copy(quotaGroup = "gcp") }, quotaGroups = mapOf("gcp" to 4))
        val decision = CapacityPolicy.evaluate(full, listOf(ready), listOf(requested), at = 1000000)
        assertEquals(0, decision.desired[demand.id]); assertTrue(decision.placements.isEmpty())
        assertEquals("capacity or vCPU limit", decision.waiting.single().reason)
    }
}
