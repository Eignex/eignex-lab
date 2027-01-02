package com.eignex.lab

import com.eignex.lab.util.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.execution.*
import com.eignex.lab.worker.*
import com.eignex.lab.nomad.*
import com.eignex.lab.web.*
import com.eignex.lab.cli.*

import kotlin.test.*

class CapacityPolicyTest {
    @Test fun `cross build demand requests the preparation host pool and retains its purchasing policy`() {
        val spec = ExperimentSpec("cross-build", bench = BenchSpec("bench.json"), host = Experiments.AWS_HOST,
            nodeTags = NodeSelector(require = setOf("arch:arm64", "simd:sve")))
        val job = Job(1, spec.name, "main", status = Status.QUEUED, cancelRequested = false, setupDone = false, createdAt = 1, experiment = spec)
        val budget = ResourceBudget(2000, 4096)
        val session = ExecutionSession("prepare", job.id, 1, ExecutionClass.PREPARE, "release", budget, "nomad-prepare", Desired.RUN, null, null)
        val placement = SessionPlacement(CpuEnforcement.HARD_QUOTA, pool.nodeClass, NomadCpuCapacity(pool.cpuMillis, pool.vcpus))
        val contract = WorkerPreparation(setOf("platform:linux", "arch:x86_64"), WorkerBuildTarget("linux", "arm64"))
        val demand = assertNotNull(CapacityObservation.deriveDemand(session, budget, placement, job, settings, emptySet(), contract.selector(spec.nodeTags)))
        assertEquals(setOf("platform:linux", "arch:x86_64"), demand.selector!!.require)
        assertEquals(CapacityWork.BUILD, demand.work); assertEquals(pool.market, demand.market)
        val decision = CapacityPolicy.evaluate(settings, emptyList(), listOf(demand))
        assertEquals(pool.id, decision.placements.single().pool)
        assertEquals(1, decision.desired.getValue(pool.id))
        assertFailsWith<IllegalArgumentException> {
            CapacityObservation.deriveDemand(session, budget, placement, job, settings, emptySet(), NodeSelector(exclude = setOf("spot")))
        }
    }

    @Test fun `compiler slots place waiting preparations on an idle node while solves still share CPU`() {
        val busy = CapacityNode("busy", pool.id, CapacityNodeState.READY,
            List(2) { CapacityReservation("build-$it", it.toLong(), ResourceBudget(2000, 4096), CapacityWork.BUILD) })
        val idle = CapacityNode("idle", pool.id, CapacityNodeState.READY)
        val build = demand("next-build", 2000, 4096, work = CapacityWork.BUILD).copy(maxConcurrentBuildsPerNode = 2)
        val solve = demand("solve", 1000, 4096)
        val plan = CapacityPolicy.evaluate(settings, listOf(busy, idle), listOf(build, solve))
        assertEquals("idle", plan.placements.single { it.request == build.id }.node)
        assertEquals("busy", plan.placements.single { it.request == solve.id }.node)
        assertEquals(2, plan.desired[pool.id])
    }

    @Test fun `compiler admission never raises the pool or physical CPU quota`() {
        val busy = CapacityNode("busy", pool.id, CapacityNodeState.READY,
            List(2) { CapacityReservation("build-$it", it.toLong(), ResourceBudget(2000, 4096), CapacityWork.BUILD) })
        val build = demand("next-build", 2000, 4096, work = CapacityWork.BUILD).copy(maxConcurrentBuildsPerNode = 2)
        val plan = CapacityPolicy.evaluate(CapacitySettings(listOf(pool.copy(quotaGroup = "gcp")), quotaGroups = mapOf("gcp" to pool.vcpus)), listOf(busy), listOf(build))
        assertTrue(plan.placements.isEmpty())
        assertEquals("capacity or vCPU limit", plan.waiting.single().reason)
        assertEquals(1, plan.desired[pool.id])
    }

    @Test fun `largest fitting cold pool wins but warm smaller capacity is reused`() {
        val large = pool.copy(id = "z-large")
        val small = pool.copy(id = "a-small", nodeClass = "small", vcpus = 2, memoryMiB = 8192)
        val config = settings.copy(pools = listOf(small, large))
        val ask = demand("small", 1000, 4608)
        assertEquals(large.id, CapacityPolicy.evaluate(config, emptyList(), listOf(ask)).placements.single().pool)
        val warm = CapacityNode("warm-small", small.id, CapacityNodeState.READY)
        assertEquals(warm.id, CapacityPolicy.evaluate(config, listOf(warm), listOf(ask)).placements.single().node)
        assertEquals(large.id, CapacityPolicy.evaluate(config, emptyList(), listOf(demand("cpu", 4000, 4608))).placements.single().pool)
        assertEquals(large.id, CapacityPolicy.evaluate(config, emptyList(), listOf(demand("memory", 1000, 8192))).placements.single().pool)
    }

    @Test fun `six memory heavy workers share one large node instead of six small nodes`() {
        val small = pool.copy(id = "small", nodeClass = "small", vcpus = 2, memoryMiB = 8192, reserveMemoryMiB = 3072)
        val config = settings.copy(pools = listOf(small, pool))
        val asks = (1..6).map { demand("solve-$it", 1000, 4608, job = 1).copy(perHostParallel = null) }
        val plan = CapacityPolicy.evaluate(config, emptyList(), asks)
        assertEquals(mapOf(small.id to 0, pool.id to 1), plan.desired)
        assertEquals(6, plan.placements.size)
        assertEquals(1, plan.placements.map { it.node }.distinct().size)
        assertTrue(plan.waiting.isEmpty())
    }

    @Test fun `smaller cold pools remain usable when large nodes exceed quota or pool limits`() {
        val small = pool.copy(id = "small", nodeClass = "small", vcpus = 2, memoryMiB = 8192)
        val config = settings.copy(pools = listOf(small, pool))
        val ask = demand("small", 1000, 4608)
        val limited = CapacityPolicy.evaluate(
            CapacitySettings(listOf(small.copy(quotaGroup = "gcp"), pool.copy(quotaGroup = "gcp")), quotaGroups = mapOf("gcp" to 2)),
            emptyList(), listOf(ask),
        )
        assertEquals(small.id, limited.placements.single().pool)
        val full = CapacityNode("full", pool.id, CapacityNodeState.READY,
            listOf(CapacityReservation("busy", 2, ResourceBudget(pool.cpuMillis, pool.availableMemoryMiB))))
        val capped = CapacityPolicy.evaluate(config.copy(pools = listOf(small, pool.copy(maxNodes = 1))), listOf(full), listOf(ask))
        assertEquals(small.id, capped.placements.single().pool)
    }

    @Test fun `small sustained backlog grows beyond two nodes without an estimated core hour threshold`() {
        val p = pool.copy(sustainedMs = 30000)
        val configuration = settings.copy(pools = listOf(p))
        val nodes = (1..2).map { CapacityNode("full-$it", p.id, CapacityNodeState.READY, listOf(CapacityReservation("used-$it", it.toLong(), ResourceBudget(16000, 16384)))) }
        val asked = demand("small", 1000)
        val first = CapacityPolicy.evaluate(configuration, nodes, listOf(asked), at = 1000)
        assertEquals(2, first.desired[p.id])
        val next = CapacityPolicy.evaluate(configuration, nodes, listOf(asked), previous = first.history, at = 31000)
        assertEquals(3, next.desired[p.id]); assertTrue(next.waiting.isEmpty())
        val booting = nodes + CapacityNode("booting", p.id, CapacityNodeState.BOOTING)
        val covered = CapacityPolicy.evaluate(configuration, booting, listOf(asked), previous = next.history, at = 32000)
        // Covered by a node still booting, the demand still waits: the pool keeps its pressure until it is placed.
        assertEquals(3, covered.desired[p.id]); assertEquals(1000, covered.history[p.id]?.pressureSince)
        val placed = booting.map { if (it.id == "booting") it.copy(state = CapacityNodeState.READY, reservations = listOf(CapacityReservation("small", 9, asked.budget))) else it }
        assertNull(CapacityPolicy.evaluate(configuration, placed, emptyList(), previous = covered.history, at = 33000).history[p.id]?.pressureSince)
    }

    @Test fun `a new node starts in the pool where the work costs least, not the cheapest node or the first name`() {
        val sve = pool.copy(id = "a-sve", nodeClass = "sve", vcpus = 8, memoryMiB = 32768, reserveMemoryMiB = 3584, hourlyUsd = 0.098)
        val neon = sve.copy(id = "z-neon", nodeClass = "neon", hourlyUsd = 0.072)
        // The cheapest node, but its memory holds so few cases that each costs the most.
        val lean = sve.copy(id = "b-lean", nodeClass = "lean", memoryMiB = 16384, hourlyUsd = 0.069)
        val priced = settings.copy(pools = listOf(sve, lean, neon))
        val case = demand("case", 1000, 4608)
        fun started(configuration: CapacitySettings, blocked: Set<String> = emptySet()) =
            CapacityPolicy.evaluate(configuration, emptyList(), listOf(case), at = 1000, growthBlocked = blocked).placements.single().pool
        assertEquals(neon.id, started(priced))
        assertEquals(sve.id, started(priced, setOf(neon.id)), "the next cheapest when the cheapest cannot grow")
        assertEquals(sve.id, started(priced.copy(pools = priced.pools.map { it.copy(hourlyUsd = null) })), "without prices the previous order holds")
        val warm = CapacityNode("warm", sve.id, CapacityNodeState.READY)
        assertEquals(sve.id, CapacityPolicy.evaluate(priced, listOf(warm), listOf(case), at = 1000).placements.single().pool, "a running node is reused first")
    }

    @Test fun `pool prices are positive and cover a whole market`() {
        assertFailsWith<IllegalArgumentException> { pool.copy(hourlyUsd = 0.0) }
        val other = pool.copy(id = "other", nodeClass = "other")
        val failure = assertFailsWith<IllegalArgumentException> { settings.copy(pools = listOf(pool.copy(hourlyUsd = 0.1), other)) }
        assertContains(failure.message.orEmpty(), "other has no price")
        settings.copy(pools = listOf(pool.copy(hourlyUsd = 0.1), other.copy(market = CapacityMarket.ON_DEMAND)))
    }

    @Test fun `one decision adds every node its backlog needs and the cooldown runs from the previous decision`() {
        val p = pool.copy(cooldownMs = 60_000)
        val configuration = settings.copy(pools = listOf(p))
        val asks = (1..3).map { demand("wide-$it", 15000, 16384) } + demand("narrow", 1000, 1024)
        val plan = CapacityPolicy.evaluate(configuration, emptyList(), asks, at = 1000)
        // Three nearly whole-node sessions take three new nodes, and the narrow one shares one of them.
        assertEquals(3, plan.desired[p.id]); assertTrue(plan.waiting.isEmpty())
        assertEquals(3, plan.placements.map { it.node }.distinct().size)
        assertEquals(1000, plan.history[p.id]?.lastIncrease)
        // Within the cooldown of that decision's growth, a later one waits rather than growing again.
        val nodes = (0..2).map { CapacityNode("booting-$it", p.id, CapacityNodeState.BOOTING) }
        val later = CapacityPolicy.evaluate(configuration, nodes, asks + demand("wide-4", 15000, 16384), previous = plan.history, at = 30_000)
        assertEquals(3, later.desired[p.id]); assertEquals("sustained pressure or cooldown", later.waiting.single().reason)
        // The provider quota group and the pool's size still bound one decision.
        assertEquals(2, CapacityPolicy.evaluate(
            CapacitySettings(listOf(p.copy(quotaGroup = "gcp")), quotaGroups = mapOf("gcp" to 32)), emptyList(), asks, at = 1000).desired[p.id])
        assertEquals(2, CapacityPolicy.evaluate(settings.copy(pools = listOf(p.copy(maxNodes = 2))), emptyList(), asks, at = 1000).desired[p.id])
    }

    @Test fun `a decision keeps its growth until the provider lists the new nodes`() {
        val p = pool.copy(cooldownMs = 60_000)
        val configuration = settings.copy(pools = listOf(p))
        val asks = listOf(demand("a", 15000, 16384), demand("b", 15000, 16384))
        val grown = CapacityPolicy.evaluate(configuration, emptyList(), asks, at = 1000)
        assertEquals(2, grown.desired[p.id])
        // Five seconds on, neither the autoscaler nor the inventory has seen the new size: the pool keeps it, and the
        // demand waits on the nodes it asked for rather than on a cooldown.
        val held = CapacityPolicy.evaluate(configuration, emptyList(), asks, previous = grown.history, at = 6000, launched = grown.desired)
        assertEquals(2, held.desired[p.id]); assertTrue(held.waiting.isEmpty())
        assertEquals(2, held.placements.map { it.node }.distinct().size)
        // Once the provider lists one of them, only the other is still held.
        val listed = listOf(CapacityNode("booting-1", p.id, CapacityNodeState.BOOTING))
        assertEquals(2, CapacityPolicy.evaluate(configuration, listed, asks, previous = held.history, at = 11_000, launched = held.desired).desired[p.id])
        // Demand that went away withdraws the launches it no longer needs.
        assertEquals(1, CapacityPolicy.evaluate(configuration, emptyList(), asks.take(1), previous = held.history, at = 11_000, launched = held.desired).desired[p.id])
        assertEquals(0, CapacityPolicy.evaluate(configuration, emptyList(), emptyList(), previous = held.history, at = 11_000, launched = held.desired).desired[p.id])
        // After the cooldown, still unlisted nodes are asked for again by the demand itself, not held for it.
        assertEquals(2, CapacityPolicy.evaluate(configuration, emptyList(), asks, previous = held.history, at = 61_000, launched = held.desired).desired[p.id])
        assertEquals(0, CapacityPolicy.evaluate(configuration, emptyList(), emptyList(), previous = held.history, at = 61_000, launched = held.desired).desired[p.id])
    }

    @Test fun `work arriving while a node boots grows the pool without a second sustained wait`() {
        val p = pool.copy(sustainedMs = 30_000, cooldownMs = 10_000)
        val configuration = settings.copy(pools = listOf(p))
        val first = demand("first", 16000, 16384)
        val waited = CapacityPolicy.evaluate(configuration, emptyList(), listOf(first), at = 1000)
        val grown = CapacityPolicy.evaluate(configuration, emptyList(), listOf(first), previous = waited.history, at = 31_000)
        assertEquals(1, grown.desired[p.id])
        // The first session waits on its booting node; a second arrives that the node cannot hold.
        val booting = listOf(CapacityNode("booting", p.id, CapacityNodeState.BOOTING))
        val covered = CapacityPolicy.evaluate(configuration, booting, listOf(first), previous = grown.history, at = 35_000)
        assertEquals(1, covered.desired[p.id]); assertEquals(1000, covered.history[p.id]?.pressureSince)
        val second = demand("second", 16000, 16384)
        val next = CapacityPolicy.evaluate(configuration, booting, listOf(first, second), previous = covered.history, at = 45_000)
        assertEquals(2, next.desired[p.id]); assertTrue(next.waiting.isEmpty())
    }

    @Test fun `a settings file still naming a retired setting is refused with the key and the file`() {
        val root = testDir("capacity-settings")
        try {
            val poolJson = """{"id": "general", "nodeClass": "general", "vcpus": 16, "memoryMiB": 65536, "maxNodes": 4, "tags": ["arch:x86_64"]"""
            val current = root.resolve("current.json").also { java.nio.file.Files.writeString(it, """{"pools": [$poolJson}]}""") }
            assertEquals(64, CapacitySettings.read(current).vcpuLimit(CapacitySettings.read(current).pools.single()))
            val retiredMax = root.resolve("max.json").also { java.nio.file.Files.writeString(it, """{"maxVcpus": 64, "pools": [$poolJson}]}""") }
            assertEquals("remove retired capacity setting maxVcpus from $retiredMax",
                assertFailsWith<IllegalArgumentException> { CapacitySettings.read(retiredMax) }.message)
            val top = root.resolve("top.json").also { java.nio.file.Files.writeString(it, """{"localCores": 8, "pools": [$poolJson}]}""") }
            assertEquals("remove retired capacity setting localCores from $top",
                assertFailsWith<IllegalArgumentException> { CapacitySettings.read(top) }.message)
            val both = root.resolve("both.json").also { java.nio.file.Files.writeString(it,
                """{"localPressureHours": 0.25, "pools": [$poolJson, "reserveCpuMillis": 2000, "minLaunchVcpus": 4, "minLaunchAfterMs": 60000}]}""") }
            assertEquals("remove retired capacity settings localPressureHours, minLaunchAfterMs, minLaunchVcpus, reserveCpuMillis from $both",
                assertFailsWith<IllegalArgumentException> { CapacitySettings.read(both) }.message)
        } finally { deleteTree(root) }
    }

    @Test fun `logical CPU packing matches Nomad hard quotas without subtracting a second host reserve`() {
        val p = pool
        val asks = (1..8).map { demand("build-$it", 2000, 4096, work = CapacityWork.BUILD) }
        val plan = CapacityPolicy.evaluate(settings.copy(pools = listOf(p)), emptyList(), asks)
        assertEquals(16000, p.cpuMillis)
        assertEquals(36400, asks.sumOf { it.budget.nomadCpuMHz(NomadCpuCapacity(36400, 16)) })
        assertEquals(1, plan.desired[p.id]); assertTrue(plan.waiting.isEmpty())
    }

    private val pool = CapacityPool("general", "general", 16, 65536, 4, setOf("arch:x86_64", "simd:avx2"), sustainedMs = 0, cooldownMs = 0)
    private val settings = CapacitySettings(listOf(pool))
    private fun demand(id: String, cpu: Int = 4000, memory: Int = 8192, job: Long = id.hashCode().toLong(), work: CapacityWork = CapacityWork.SOLVE) =
        CapacityDemand(id, job, ResourceBudget(cpu, memory, 1), 10, 4, work = work)

    @Test fun `solves measurements profiles and a build fill one shared node before growing`() {
        val work = listOf(demand("solve"), demand("measure", work = CapacityWork.MEASUREMENT), demand("profile", work = CapacityWork.PROFILE), demand("build", 2000, work = CapacityWork.BUILD))
        val plan = CapacityPolicy.evaluate(settings, emptyList(), work, at = 1000)
        assertEquals(1, plan.desired["general"]); assertEquals(1, plan.placements.map { it.node }.distinct().size)
        assertTrue(plan.waiting.isEmpty())
    }
    @Test fun `free memory and CPU both govern packing and host reserves are not spent`() {
        val node = CapacityNode("node", "general", CapacityNodeState.READY, listOf(CapacityReservation("used", 1, ResourceBudget(10000, 60000))))
        val plan = CapacityPolicy.evaluate(settings, listOf(node), listOf(demand("fit", 4000, 4096), demand("wait", 1000, 8192)))
        assertEquals("node", plan.placements.single { it.request == "fit" }.node)
        assertNotEquals("node", plan.placements.single { it.request == "wait" }.node)
        assertEquals(2, plan.desired["general"])
    }
    @Test fun `booting workers cover pending allocations and do not launch twice`() {
        val node = CapacityNode("booting", "general", CapacityNodeState.BOOTING)
        val plan = CapacityPolicy.evaluate(settings, listOf(node), listOf(demand("a"), demand("b")))
        assertEquals(1, plan.desired["general"]); assertTrue(plan.placements.all { !it.ready && it.node == "booting" })
    }
    @Test fun `unavailable nodes cannot satisfy demand and replacements still respect physical vCPU quota`() {
        val node = CapacityNode("unavailable", pool.id, CapacityNodeState.UNAVAILABLE)
        val plan = CapacityPolicy.evaluate(settings, listOf(node), listOf(demand("replacement")))
        assertEquals(2, plan.desired[pool.id])
        assertTrue(plan.placements.none { it.node == node.id })
        val limited = CapacityPolicy.evaluate(
            CapacitySettings(listOf(pool.copy(quotaGroup = "gcp")), quotaGroups = mapOf("gcp" to pool.vcpus)),
            listOf(node), listOf(demand("replacement")),
        )
        assertEquals(1, limited.desired[pool.id])
        assertTrue(limited.placements.isEmpty())
        assertEquals("capacity or vCPU limit", limited.waiting.single().reason)
    }
    @Test fun `cancelled demand withdraws unused launches while pending work and manual requests keep them`() {
        val nodes = listOf(CapacityNode("booting", pool.id, CapacityNodeState.BOOTING))
        assertEquals(0, CapacityPolicy.evaluate(settings, nodes, emptyList()).desired[pool.id])
        assertEquals(1, CapacityPolicy.evaluate(settings, nodes, listOf(demand("pending"))).desired[pool.id])
        val lease = ManualCapacityLease("manual", pool.id, 1, 2000)
        assertEquals(1, CapacityPolicy.evaluate(settings, nodes, emptyList(), listOf(lease), at = 1000).desired[pool.id])
        assertEquals(0, CapacityPolicy.evaluate(settings, nodes, emptyList(), listOf(lease), at = 2000).desired[pool.id])
        val allocated = nodes.single().copy(reservations = listOf(CapacityReservation("allocation", 1, ResourceBudget(1000, 1024))))
        assertEquals(1, CapacityPolicy.evaluate(settings, listOf(allocated), emptyList()).desired[pool.id])
    }
    @Test fun `spot requests never silently enable on demand even when it is warm`() {
        val expensive = pool.copy(id = "explicit", nodeClass = "explicit", market = CapacityMarket.ON_DEMAND)
        val config = settings.copy(pools = listOf(expensive))
        val plan = CapacityPolicy.evaluate(config, listOf(CapacityNode("warm", "explicit", CapacityNodeState.READY)), listOf(demand("spot")))
        assertTrue(plan.placements.isEmpty()); assertTrue(plan.waiting.single().reason.contains("spot"))
    }
    @Test fun `provider quotaGroup counts booting and draining pools and hardware requirements`() {
        val grouped = pool.copy(quotaGroup = "gcp")
        val second = pool.copy(id = "arm", nodeClass = "arm", tags = setOf("arch:arm64", "simd:neon"), quotaGroup = "gcp")
        val config = CapacitySettings(listOf(grouped, second), quotaGroups = mapOf("gcp" to 16))
        val nodes = listOf(CapacityNode("departing", "general", CapacityNodeState.DRAINING))
        val asked = demand("arm").copy(selector = NodeSelector(require = setOf("arch:arm64")))
        val plan = CapacityPolicy.evaluate(config, nodes, listOf(asked))
        assertTrue(plan.placements.isEmpty()); assertEquals("capacity or vCPU limit", plan.waiting.single().reason)
    }
    @Test fun `priority floor and sustained pressure apply to growth while warm workers take eligible work`() {
        val p = pool.copy(minPriority = 10, sustainedMs = 30000, cooldownMs = 60000)
        val config = settings.copy(pools = listOf(p))
        val low = demand("low").copy(priority = 1)
        assertTrue(CapacityPolicy.evaluate(config, emptyList(), listOf(low), at = 1000).placements.isEmpty())
        assertEquals("warm", CapacityPolicy.evaluate(config, listOf(CapacityNode("warm", p.id, CapacityNodeState.READY)), listOf(low), at = 1000).placements.single().node)
        val high = demand("high"); val first = CapacityPolicy.evaluate(config, emptyList(), listOf(high), at = 1000)
        assertEquals(0, first.desired[p.id])
        val sustained = CapacityPolicy.evaluate(config, emptyList(), listOf(high), previous = first.history, at = 31000)
        assertEquals(1, sustained.desired[p.id])
        assertEquals(0, CapacityPolicy.evaluate(config, emptyList(), listOf(high), previous = sustained.history, at = 32000).desired[p.id])
    }
    @Test fun `scale in removes only old empty nodes and manual holds expire`() {
        val nodes = listOf(CapacityNode("empty", pool.id, CapacityNodeState.READY, emptySince = 0), CapacityNode("busy", pool.id, CapacityNodeState.READY, listOf(CapacityReservation("active", 1, ResourceBudget(1000, 1024)))))
        val manual = ManualCapacityLease("operator", pool.id, 2, 400000)
        assertEquals(2, CapacityPolicy.evaluate(settings, nodes, emptyList(), listOf(manual), at = 350000).desired[pool.id])
        assertEquals(1, CapacityPolicy.evaluate(settings, nodes, emptyList(), listOf(manual), at = 400000).desired[pool.id])
    }
    @Test fun `warm nodes stay ready without demand and never exceed the pool`() {
        val warm = CapacitySettings(listOf(pool.copy(warmNodes = 1)))
        assertEquals(1, CapacityPolicy.evaluate(warm, emptyList(), emptyList(), at = 0).desired[pool.id], "an empty pool starts its warm node")
        val idle = listOf(CapacityNode("old", pool.id, CapacityNodeState.READY, emptySince = 0), CapacityNode("older", pool.id, CapacityNodeState.READY, emptySince = 0))
        assertEquals(1, CapacityPolicy.evaluate(warm, idle, emptyList(), at = 1_000_000).desired[pool.id], "idle retirement stops at the warm floor")
        assertEquals(0, CapacityPolicy.evaluate(settings, idle, emptyList(), at = 1_000_000).desired[pool.id])
        assertFailsWith<IllegalArgumentException> { pool.copy(warmNodes = pool.maxNodes + 1) }
    }
    @Test fun `an empty node retires sooner only while no active job could use its pool`() {
        val quick = settings.copy(pools = listOf(pool.copy(idleUnqueuedMs = 60_000)))
        val empty = listOf(CapacityNode("empty", pool.id, CapacityNodeState.READY, emptySince = 0))
        // Two minutes empty: kept while compatible work is queued, retired once none is.
        assertEquals(1, CapacityPolicy.evaluate(quick, empty, emptyList(), at = 120_000).desired[pool.id])
        assertEquals(0, CapacityPolicy.evaluate(quick, empty, emptyList(), at = 120_000, unqueued = setOf(pool.id)).desired[pool.id])
        // Not yet a minute, or without the setting, the pool's idleMs still holds; so does its warm floor.
        assertEquals(1, CapacityPolicy.evaluate(quick, empty, emptyList(), at = 59_000, unqueued = setOf(pool.id)).desired[pool.id])
        assertEquals(1, CapacityPolicy.evaluate(settings, empty, emptyList(), at = 120_000, unqueued = setOf(pool.id)).desired[pool.id])
        val warm = settings.copy(pools = listOf(pool.copy(idleUnqueuedMs = 60_000, warmNodes = 1)))
        assertEquals(1, CapacityPolicy.evaluate(warm, empty, emptyList(), at = 120_000, unqueued = setOf(pool.id)).desired[pool.id])
        assertFailsWith<IllegalArgumentException> { pool.copy(idleUnqueuedMs = pool.idleMs + 1) }
    }

    @Test fun `a pool is unqueued when no active job could use it`() {
        val arm = pool.copy(id = "arm", nodeClass = "arm", tags = setOf("arch:arm64", "simd:neon"))
        val both = settings.copy(pools = listOf(pool, arm))
        fun job(id: Long, spec: ExperimentSpec, paused: Boolean = false) = Job(id, spec.name, "main", status = Status.QUEUED,
            cancelRequested = false, setupDone = false, createdAt = 1, experiment = spec, paused = paused)
        val x86 = ExperimentSpec("x86", bench = BenchSpec("bench.json"), host = Experiments.AWS_HOST,
            nodeTags = NodeSelector(require = setOf("arch:x86_64")))
        val auto = ExperimentSpec("auto", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val local = ExperimentSpec("local", bench = BenchSpec("bench.json"), host = Experiments.LAB_HOST)
        val onDemand = x86.copy(nodeTags = NodeSelector(require = setOf("arch:x86_64", "on-demand")))
        assertEquals(setOf("arm"), CapacityObservation.unqueued(both, listOf(job(1, x86)), emptyList()))
        assertEquals(emptySet(), CapacityObservation.unqueued(both, listOf(job(1, auto)), emptyList()))
        assertEquals(setOf("general", "arm"), CapacityObservation.unqueued(both, listOf(job(1, local), job(2, auto, paused = true), job(3, onDemand)), emptyList()))
        // Fully claimed prepared jobs and prepared requiredTags also mark incompatible pools unqueued.
        val fullyClaimed = job(5, auto).copy(setupDone = true)
        assertEquals(setOf("general", "arm"), CapacityObservation.unqueued(both, listOf(fullyClaimed), emptyList(), unclaimed = { 0 }))
        // Unprepared jobs have 0 commands/unclaimed rows before planning, so they still keep compatible pools queued.
        assertEquals(emptySet(), CapacityObservation.unqueued(both, listOf(job(6, auto)), emptyList(), unclaimed = { 0 }))
        assertEquals(setOf("general", "arm"), CapacityObservation.unqueued(both, listOf(job(7, auto)), emptyList(),
            requiredTags = { setOf("platform:mac", "arch:arm64") }))
        assertEquals(setOf("general"), CapacityObservation.unqueued(both, listOf(job(8, auto)), emptyList(),
            requiredTags = { setOf("platform:linux", "arch:arm64") }))
    }

    @Test fun `excess empty nodes beyond one warm spare retire after 60s while preserving one spare and billing windows`() {
        val nodes = listOf(
            CapacityNode("n1", pool.id, CapacityNodeState.READY, emptySince = 0),
            CapacityNode("n2", pool.id, CapacityNodeState.READY, emptySince = 15_000),
            CapacityNode("n3", pool.id, CapacityNodeState.READY, emptySince = 30_000),
            CapacityNode("n4", pool.id, CapacityNodeState.READY, emptySince = 45_000),
        )
        // Before 60s on the oldest node, all 4 stay.
        assertEquals(4, CapacityPolicy.evaluate(settings, nodes, emptyList(), at = 59_000).desired[pool.id])
        // At 105s, the 3 oldest empty nodes are all >= 60s empty and retire together, leaving 1 warm spare for idleMs (300s).
        assertEquals(1, CapacityPolicy.evaluate(settings, nodes, emptyList(), at = 105_000).desired[pool.id])
        // The single newest empty node retires once it reaches idleMs (45s + 300s = 345s).
        assertEquals(1, CapacityPolicy.evaluate(settings, nodes, emptyList(), at = 344_000).desired[pool.id])
        assertEquals(0, CapacityPolicy.evaluate(settings, nodes, emptyList(), at = 345_000).desired[pool.id])

        // Warm floors and billing-increment retention still protect excess nodes.
        val warmTwo = CapacitySettings(listOf(pool.copy(warmNodes = 2)))
        assertEquals(2, CapacityPolicy.evaluate(warmTwo, nodes, emptyList(), at = 105_000).desired[pool.id])
        val hourly = pool.copy(id = "hetzner", nodeClass = "hetzner", idleMs = 300_000,
            billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000)
        val paidNodes = listOf(
            CapacityNode("h1", hourly.id, CapacityNodeState.READY, emptySince = 10_000, launchedAt = 1_000),
            CapacityNode("h2", hourly.id, CapacityNodeState.READY, emptySince = 20_000, launchedAt = 1_000),
        )
        assertEquals(2, CapacityPolicy.evaluate(CapacitySettings(listOf(hourly)), paidNodes, emptyList(), at = 1_000_000).desired[hourly.id])
    }

    @Test fun `a terminating instance still consumes quota but cannot restore an old desired count`() {
        val node = CapacityNode("terminating", pool.id, CapacityNodeState.DRAINING, countedInTarget = false)
        val plan = CapacityPolicy.evaluate(CapacitySettings(listOf(pool.copy(quotaGroup = "gcp")), quotaGroups = mapOf("gcp" to 16)), listOf(node), listOf(demand("new")))
        assertEquals(0, plan.desired[pool.id]); assertTrue(plan.placements.isEmpty())
    }
    @Test fun `pending sessions remain pinned to their selected capability pool`() {
        val alternate = pool.copy(id = "alternate", nodeClass = "alternate")
        val config = settings.copy(pools = listOf(pool, alternate))
        val asked = demand("pending").copy(pool = pool.id)
        val plan = CapacityPolicy.evaluate(config, listOf(CapacityNode("wrong-pool", alternate.id, CapacityNodeState.READY)), listOf(asked))
        assertEquals(pool.id, plan.placements.single().pool)
    }
    @Test fun `same experiment fills CPU and memory on warm nodes without a default per host cap`() {
        val asks = (1..16).map { demand("work-$it", 1000, 2048, job = 1).copy(perHostParallel = null) }
        val plan = CapacityPolicy.evaluate(settings, listOf(CapacityNode("warm", pool.id, CapacityNodeState.READY)), asks)
        assertEquals(1, plan.desired[pool.id])
        assertEquals(16, plan.placements.count { it.node == "warm" })
        assertTrue(plan.waiting.isEmpty())
    }

    @Test fun `per experiment per host cap applies across sessions without build exclusivity`() {
        val work = (1..3).map { demand("a$it", 2000, job = 1).copy(perHostParallel = 2) } + demand("build", 2000, job = 1, work = CapacityWork.BUILD)
        val plan = CapacityPolicy.evaluate(settings, listOf(CapacityNode("warm", pool.id, CapacityNodeState.READY)), work)
        assertEquals(2, plan.placements.filter { it.request.startsWith("a") && it.node == "warm" }.size)
        assertEquals("warm", plan.placements.single { it.request == "build" }.node)
    }

    @Test fun `quotaGroups cap pools per provider independently`() {
        val gcpX86 = pool.copy(id = "gcp-x86", nodeClass = "gcp-x86", vcpus = 8, memoryMiB = 32768, maxNodes = 4, hourlyUsd = 0.20, quotaGroup = "gcp")
        val gcpArm = pool.copy(id = "gcp-arm", nodeClass = "gcp-arm", vcpus = 8, memoryMiB = 32768, maxNodes = 4,
            tags = setOf("arch:arm64", "simd:neon"), hourlyUsd = 0.10, quotaGroup = "gcp")
        val hetzner = pool.copy(id = "hetzner-x86", nodeClass = "hetzner-x86", vcpus = 8, memoryMiB = 32768, maxNodes = 4, hourlyUsd = 0.25, quotaGroup = "hetzner")
        val multi = CapacitySettings(listOf(gcpX86, gcpArm, hetzner), quotaGroups = mapOf("gcp" to 16, "hetzner" to 32))

        // GCP already uses 16/16 vCPUs across a ready arm node and a draining x86 node.
        val nodes = listOf(
            CapacityNode("arm-1", gcpArm.id, CapacityNodeState.READY, listOf(CapacityReservation("r1", 1, ResourceBudget(8000, 8192)))),
            CapacityNode("x86-draining", gcpX86.id, CapacityNodeState.DRAINING, countedInTarget = false),
        )
        // Another ARM request is blocked by GCP's group quota; x86 requests spill over from cheaper gcp-x86 to hetzner-x86.
        val armAsk = demand("arm-2", 4000, 8192).copy(selector = NodeSelector(require = setOf("arch:arm64")))
        val x86Asks = (1..3).map { demand("x86-$it", 8000, 8192) }
        val plan = CapacityPolicy.evaluate(multi, nodes, listOf(armAsk) + x86Asks)
        assertEquals(mapOf(gcpX86.id to 0, gcpArm.id to 1, hetzner.id to 3), plan.desired)
        assertEquals("capacity or vCPU limit", plan.waiting.single().reason)
        assertEquals(armAsk.id, plan.waiting.single().request)
        assertTrue(plan.placements.all { it.pool == hetzner.id })
        assertEquals(16, multi.vcpuLimit(gcpX86))
        assertEquals(32, multi.vcpuLimit(hetzner))

        // Manual leases and warm nodes also respect quotaGroups.
        val lease = ManualCapacityLease("manual", gcpX86.id, 3, 10_000)
        val manualPlan = CapacityPolicy.evaluate(multi, listOf(nodes.first()), emptyList(), listOf(lease), at = 1000)
        assertEquals(1, manualPlan.desired[gcpX86.id], "1 ready arm node (8 vCPU) leaves room for 1 gcp-x86 node within gcp's 16 vCPU cap")
    }

    @Test fun `quotaGroups settings validate names limits references and JSON reading`() {
        val grouped = pool.copy(quotaGroup = "gcp")
        assertFailsWith<IllegalArgumentException> { pool.copy(quotaGroup = "Bad_Name") }
        assertFailsWith<IllegalArgumentException> { CapacitySettings(listOf(grouped)) }
        assertFailsWith<IllegalArgumentException> { CapacitySettings(listOf(grouped), mapOf("gcp" to 0)) }
        assertFailsWith<IllegalArgumentException> { CapacitySettings(listOf(grouped), mapOf("gcp" to 32, "unused" to 16)) }
        assertFailsWith<IllegalArgumentException> {
            CapacityPolicy.evaluate(CapacitySettings(listOf(grouped), mapOf("gcp" to 32)), emptyList(), emptyList(),
                reservedGroupVcpus = mapOf("unknown" to 8))
        }
        val root = testDir("quota-groups-settings")
        try {
            val file = root.resolve("capacity.json")
            java.nio.file.Files.writeString(file, """{
                "quotaGroups": {"gcp": 32},
                "pools": [{"id": "gcp-a", "nodeClass": "gcp-a", "vcpus": 8, "memoryMiB": 32768, "maxNodes": 4, "tags": ["arch:x86_64"], "quotaGroup": "gcp"}]
            }""")
            val loaded = CapacitySettings.read(file)
            assertEquals(mapOf("gcp" to 32), loaded.quotaGroups)
            assertEquals("gcp", loaded.pools.single().quotaGroup)
            assertEquals(32, loaded.vcpuLimit(loaded.pools.single()))
            assertEquals(4, loaded.maxNodesFor(loaded.pools.single()))
        } finally { deleteTree(root) }
    }

    @Test fun `billingIncrementMs holds idle nodes warm until near rollover and retires inside the rollover window`() {
        val hourly = pool.copy(id = "hetzner", nodeClass = "hetzner", idleMs = 60_000, billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000)
        val config = CapacitySettings(listOf(hourly))
        val launchedAt = 1_000_000L
        val node = CapacityNode("h-1", hourly.id, CapacityNodeState.READY, emptySince = launchedAt + 600_000L, launchedAt = launchedAt)

        // Idle for 10m at 20m uptime (40m left in hour 1): keep warm.
        assertEquals(1, CapacityPolicy.evaluate(config, listOf(node), emptyList(), at = launchedAt + 1_200_000L).desired[hourly.id])
        // Still 1 ms outside the 5m rollover window (54:59.999): keep warm.
        assertEquals(1, CapacityPolicy.evaluate(config, listOf(node), emptyList(), at = launchedAt + 3_299_999L).desired[hourly.id])
        // Inside the 5m rollover window (55:00.000) and idle >= idleMs: retire.
        assertEquals(0, CapacityPolicy.evaluate(config, listOf(node), emptyList(), at = launchedAt + 3_300_000L).desired[hourly.id])
        // Still inside the rollover window at 59:59.999: retire.
        assertEquals(0, CapacityPolicy.evaluate(config, listOf(node), emptyList(), at = launchedAt + 3_599_999L).desired[hourly.id])
        // If it crossed 60:00.000 into hour 2, the new hour is already paid for: hold warm until 1h55m.
        assertEquals(1, CapacityPolicy.evaluate(config, listOf(node), emptyList(), at = launchedAt + 3_600_000L).desired[hourly.id])
        assertEquals(1, CapacityPolicy.evaluate(config, listOf(node), emptyList(), at = launchedAt + 6_899_999L).desired[hourly.id])
        assertEquals(0, CapacityPolicy.evaluate(config, listOf(node), emptyList(), at = launchedAt + 6_900_000L).desired[hourly.id])

        // Even inside the rollover window, a node that just became empty still waits its idleMs before retiring.
        val justFinished = node.copy(emptySince = launchedAt + 3_300_000L)
        assertEquals(1, CapacityPolicy.evaluate(config, listOf(justFinished), emptyList(), at = launchedAt + 3_330_000L).desired[hourly.id])
        assertEquals(0, CapacityPolicy.evaluate(config, listOf(justFinished), emptyList(), at = launchedAt + 3_360_000L).desired[hourly.id])

        // Without launchedAt, fall back to plain idleMs so nodes are never stranded.
        val unknownLaunch = node.copy(launchedAt = null)
        assertEquals(0, CapacityPolicy.evaluate(config, listOf(unknownLaunch), emptyList(), at = launchedAt + 1_200_000L).desired[hourly.id])
    }

    @Test fun `bestFit prefers an empty node with more paid billing time remaining so a near-rollover node retires`() {
        val hourly = pool.copy(id = "hetzner", nodeClass = "hetzner", idleMs = 60_000, billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000)
        val config = CapacitySettings(listOf(hourly))
        val now = 10_000_000L
        val nearRollover = CapacityNode("a-near", hourly.id, CapacityNodeState.READY, emptySince = now - 600_000L, launchedAt = now - 3_360_000L) // 4m left
        val freshHour = CapacityNode("z-fresh", hourly.id, CapacityNodeState.READY, emptySince = now - 600_000L, launchedAt = now - 1_200_000L) // 40m left
        val plan = CapacityPolicy.evaluate(config, listOf(nearRollover, freshHour), listOf(demand("work", 2000, 4096)), at = now)
        assertEquals("z-fresh", plan.placements.single().node, "place on node with 40m paid time remaining")
        assertEquals(1, plan.desired[hourly.id], "leave near-rollover node empty so it retires before hour 2")
    }

    @Test fun `billingIncrementMs settings validate bounds and JSON reading`() {
        assertFailsWith<IllegalArgumentException> { pool.copy(billingIncrementMs = 0) }
        assertFailsWith<IllegalArgumentException> { pool.copy(billingIncrementMs = -1) }
        assertFailsWith<IllegalArgumentException> { pool.copy(billingRolloverBufferMs = -1) }
        assertFailsWith<IllegalArgumentException> { pool.copy(billingIncrementMs = 300_000, billingRolloverBufferMs = 300_000) }
        assertFailsWith<IllegalArgumentException> { pool.copy(billingIncrementMs = 3_600_000, billingRolloverBufferMs = 0) }
        val root = testDir("billing-increment-settings")
        try {
            val file = root.resolve("capacity.json")
            java.nio.file.Files.writeString(file, """{
                "pools": [{
                    "id": "hetzner-a", "nodeClass": "hetzner-a", "vcpus": 8, "memoryMiB": 32768, "maxNodes": 3,
                    "tags": ["arch:x86_64"], "idleMs": 60000, "billingIncrementMs": 3600000, "billingRolloverBufferMs": 300000
                }]
            }""")
            val loaded = CapacitySettings.read(file).pools.single()
            assertEquals(3_600_000L, loaded.billingIncrementMs)
            assertEquals(300_000L, loaded.billingRolloverBufferMs)
        } finally { deleteTree(root) }
    }

    @Test fun `idle hourly-billed nodes retire early only when another pool in the same quotaGroup is starved`() {
        val arm = pool.copy(id = "hetzner-arm", nodeClass = "hetzner-arm", vcpus = 8, memoryMiB = 32768, maxNodes = 4,
            tags = setOf("arch:arm64", "simd:neon"), hourlyUsd = 0.10, quotaGroup = "hetzner", sustainedMs = 10_000)
        val x86 = pool.copy(id = "hetzner-x86", nodeClass = "hetzner-x86", vcpus = 8, memoryMiB = 32768, maxNodes = 3,
            tags = setOf("arch:x86_64", "simd:avx2"), hourlyUsd = 0.20, quotaGroup = "hetzner",
            idleMs = 60_000, billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000)
        val config = CapacitySettings(listOf(arm, x86), quotaGroups = mapOf("hetzner" to 48))
        val now = 2_000_000L
        // 3 full arm nodes (24 vCPU) + 3 idle x86 nodes (24 vCPU) = 48/48 hetzner group vCPU.
        // x86 nodes have 40m left in their paid hour and have been empty for 90s (>= 60s).
        val fullArm = (1..3).map { i ->
            CapacityNode("arm-$i", arm.id, CapacityNodeState.READY,
                listOf(CapacityReservation("r-$i", 1, ResourceBudget(8000, 8192))))
        }
        val idleX86 = (1..3).map { i ->
            CapacityNode("h-$i", x86.id, CapacityNodeState.READY, emptySince = now - 90_000L, launchedAt = now - 1_200_000L)
        }
        val nodes = fullArm + idleX86
        val armDemand = demand("arm-wait", 2000, 4096).copy(selector = NodeSelector(require = setOf("arch:arm64")))
        val history = mapOf(arm.id to CapacityHistory(pressureSince = now - 20_000L))

        // Arm needs 1 more node (8 vCPU), has maxNodes (3 < 4), blocked by hetzner's 48 vCPU quotaGroup.
        // Exactly 1 idle x86 node retires early to free 8 vCPU while the other 2 paid nodes stay warm.
        val starved = CapacityPolicy.evaluate(config, nodes, listOf(armDemand), previous = history, at = now)
        assertEquals(mapOf(arm.id to 3, x86.id to 2), starved.desired)
        assertEquals("capacity or vCPU limit", starved.waiting.single().reason)

        // When arm is in a separate provider quotaGroup (gcp), retiring hetzner cannot help arm: keep hetzner warm.
        val separateProviders = CapacitySettings(
            listOf(arm.copy(quotaGroup = "gcp"), x86),
            quotaGroups = mapOf("gcp" to 24, "hetzner" to 24),
        )
        val groupBlocked = CapacityPolicy.evaluate(separateProviders, nodes, listOf(armDemand), previous = history, at = now)
        assertEquals(mapOf(arm.id to 3, x86.id to 3), groupBlocked.desired)

        // When no demand is starved on group quota, all 3 paid x86 nodes stay warm.
        val quiet = CapacityPolicy.evaluate(config, nodes, emptyList(), at = now)
        assertEquals(mapOf(arm.id to 3, x86.id to 3), quiet.desired)
    }

    @Test fun `scale-in does not bounce desired back up when a retiring node becomes unavailable or draining`() {
        val now = 200_000L
        // 1. Two idle nodes: excess node retires after 60s -> desired drops 2 -> 1.
        val n1 = CapacityNode("n1", pool.id, CapacityNodeState.READY, emptySince = 100_000L)
        val n2 = CapacityNode("n2", pool.id, CapacityNodeState.READY, emptySince = 110_000L)
        val first = CapacityPolicy.evaluate(settings, listOf(n1, n2), emptyList(), at = now)
        assertEquals(1, first.desired[pool.id])

        // While the scaler cordons/drains/purges n1 (still countedInTarget=true in provider inventory),
        // desired must remain 1 instead of bouncing back to 2.
        for (transition in listOf(CapacityNodeState.UNAVAILABLE, CapacityNodeState.DRAINING)) {
            val mid = CapacityPolicy.evaluate(
                settings,
                listOf(n1.copy(state = transition, emptySince = null), n2),
                emptyList(),
                launched = first.desired,
                at = now + 5_000L,
            )
            assertEquals(1, mid.desired[pool.id], "desired must not bounce when retiring node is $transition")
        }

        // 2. Busy + retiring node (e.g. Hetzner billing rollover): purged node still in stale inventory must not bounce desired 1 -> 2.
        val busy = CapacityNode("busy", pool.id, CapacityNodeState.READY, listOf(CapacityReservation("r1", 1, ResourceBudget(4000, 8192))))
        val purged = CapacityNode("purged", pool.id, CapacityNodeState.UNAVAILABLE, emptySince = null)
        val hetznerBounce = CapacityPolicy.evaluate(settings, listOf(busy, purged), emptyList(), launched = mapOf(pool.id to 1), at = now)
        assertEquals(1, hetznerBounce.desired[pool.id])

        // 3. Scale-in to 0: transitioning the last node through UNAVAILABLE/DRAINING keeps desired at 0.
        val toZero = CapacityPolicy.evaluate(settings, listOf(purged), emptyList(), launched = mapOf(pool.id to 0), at = now)
        assertEquals(0, toZero.desired[pool.id])

        // 4. If new unmet demand arrives during scale-in, growth still proceeds normally.
        val regrow = CapacityPolicy.evaluate(
            settings,
            listOf(busy, purged),
            listOf(demand("d1", 14000, 4096)),
            launched = mapOf(pool.id to 1),
            at = now,
        )
        assertEquals(3, regrow.desired[pool.id])
    }

    @Test fun `multi-pool fleets keep at most one retirable warm spare per market when unqueued and yield to paid hourly blocks`() {
        val oci = pool.copy(id = "oci-x86", nodeClass = "oci-x86", vcpus = 8, memoryMiB = 32768, hourlyUsd = 0.074, idleMs = 300_000)
        val gcpX86 = pool.copy(id = "gcp-x86", nodeClass = "gcp-x86", vcpus = 8, memoryMiB = 32768, hourlyUsd = 0.206, idleMs = 300_000)
        val gcpArm = pool.copy(id = "gcp-arm", nodeClass = "gcp-arm", vcpus = 8, memoryMiB = 32768,
            tags = setOf("arch:arm64", "simd:neon"), hourlyUsd = 0.106, idleMs = 300_000)
        val hetzner = pool.copy(id = "hetzner-x86", nodeClass = "hetzner-x86", vcpus = 8, memoryMiB = 32768,
            hourlyUsd = 0.203, idleMs = 60_000, billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000)
        val fleet = CapacitySettings(listOf(oci, gcpX86, gcpArm, hetzner))
        val now = 200_000L
        val idleOci = CapacityNode("oci-1", oci.id, CapacityNodeState.READY, emptySince = 100_000L)
        val idleGcpX86 = CapacityNode("gcp-x86-1", gcpX86.id, CapacityNodeState.READY, emptySince = 100_000L)
        val idleGcpArm = CapacityNode("gcp-arm-1", gcpArm.id, CapacityNodeState.READY, emptySince = 100_000L)
        val paidHetzner = CapacityNode("hetz-1", hetzner.id, CapacityNodeState.READY, emptySince = 100_000L, launchedAt = 50_000L)
        val allPools = setOf(oci.id, gcpX86.id, gcpArm.id, hetzner.id)

        // When Hetzner already holds an empty paid-block node and all pools are unqueued, all per-second empty nodes retire at 60s.
        val withPaid = CapacityPolicy.evaluate(fleet, listOf(idleOci, idleGcpX86, idleGcpArm, paidHetzner), emptyList(), at = now, unqueued = allPools)
        assertEquals(mapOf(oci.id to 0, gcpX86.id to 0, gcpArm.id to 0, hetzner.id to 1), withPaid.desired)

        // Without Hetzner, when all pools are unqueued, only the single cheapest pool (OCI) keeps its 300s warm spare;
        // more expensive GCP x86 and ARM nodes retire at 60s.
        val withoutPaid = CapacityPolicy.evaluate(fleet, listOf(idleOci, idleGcpX86, idleGcpArm), emptyList(), at = now, unqueued = allPools)
        assertEquals(mapOf(oci.id to 1, gcpX86.id to 0, gcpArm.id to 0, hetzner.id to 0), withoutPaid.desired)

        // When both architectures still have compatible active work (neither unqueued), each arch keeps its cheapest spare
        // while redundant x86 pools (gcp-x86 alongside cheaper oci-x86) still retire at 60s.
        val bothQueued = CapacityPolicy.evaluate(fleet, listOf(idleOci, idleGcpX86, idleGcpArm), emptyList(), at = now, unqueued = emptySet())
        assertEquals(mapOf(oci.id to 1, gcpX86.id to 0, gcpArm.id to 1, hetzner.id to 0), bothQueued.desired)
    }
}
