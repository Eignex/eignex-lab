package com.eignex.lab.domain

import com.eignex.lab.util.*

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path

@Serializable
enum class CapacityMarket(val tag: String) { @SerialName("spot") SPOT("spot"), @SerialName("on-demand") ON_DEMAND("on-demand") }
@Serializable
enum class CapacityWork { SOLVE, MEASUREMENT, PROFILE, BUILD }
@Serializable
enum class CapacityNodeState { READY, BOOTING, REPLACING, DRAINING, UNAVAILABLE }

/** A homogeneous, provider-neutral pool. Physical logical-vCPU quota and schedulable budgets stay distinct. */
@Serializable
data class CapacityPool(
    val id: String, val nodeClass: String, val vcpus: Int, val memoryMiB: Int, val maxNodes: Int,
    val tags: Set<String>, val market: CapacityMarket = CapacityMarket.SPOT,
    val reserveMemoryMiB: Int = 1024,
    val minPriority: Int = 0, val sustainedMs: Long = 30_000, val cooldownMs: Long = 60_000, val idleMs: Long = 300_000,
    /** Ready nodes kept without demand, so small jobs skip a node boot; a standing manual lease. Costs while idle. */
    val warmNodes: Int = 0,
    /** How long an empty node is kept when no active job could use the pool at all; [idleMs] when unset. */
    val idleUnqueuedMs: Long? = null,
    /** Equivalent on-demand pool used after a provider reports unavailable Spot capacity. */
    val onDemandFallback: String? = null,
    /** How long work waits on unavailable Spot capacity before [onDemandFallback] buys on-demand, whatever the backlog. */
    val onDemandAfterMs: Long = 1_200_000,
    /** The backlog that buys on-demand sooner: this many distinct jobs waiting on the shortage for [onDemandBacklogMs]. */
    val onDemandAfterJobs: Int = 3,
    /** How long a backlog of [onDemandAfterJobs] jobs waits first, so a launch the provider's next attempt fills buys nothing. */
    val onDemandBacklogMs: Long = 300_000,
    /** The expected price of one node per hour, which ranks compatible pools by [hourlyCostPerCase]. Every pool of a market has one, or none does. */
    val hourlyUsd: Double? = null,
    /** Optional quota group sharing a vCPU ceiling in [CapacitySettings.quotaGroups] (for example, one cloud provider's quota). */
    val quotaGroup: String? = null,
    /**
     * Optional billing quantum in milliseconds (for example `3_600_000` for hourly-billed providers such as Hetzner).
     * When set, an idle ready node with a known [CapacityNode.launchedAt] stays warm until its current billing block
     * is within [billingRolloverBufferMs] of rolling over, avoiding tearing down already-paid capacity early.
     */
    val billingIncrementMs: Long? = null,
    /**
     * Window before the end of a [billingIncrementMs] block during which an idle ready node may retire. Must lie in
     * `1 until billingIncrementMs` when [billingIncrementMs] is set.
     */
    val billingRolloverBufferMs: Long = 300_000,
) {
    init {
        require(hourlyUsd == null || hourlyUsd.isFinite() && hourlyUsd > 0) { "hourlyUsd must be a positive price" }
        require(quotaGroup == null || quotaGroup.matches(Regex("[a-z][a-z0-9-]{0,47}"))) { "invalid quotaGroup $quotaGroup" }
        require(billingIncrementMs == null || billingIncrementMs > 0) { "billingIncrementMs must be positive" }
        require(billingRolloverBufferMs >= 0) { "billingRolloverBufferMs must be non-negative" }
        require(billingIncrementMs == null || billingRolloverBufferMs in 1 until billingIncrementMs) {
            "billingRolloverBufferMs must be in 1 until billingIncrementMs"
        }
        require(onDemandAfterJobs >= 1 && onDemandAfterMs >= 0 && onDemandBacklogMs >= 0)
        require(id.matches(Regex("[a-z][a-z0-9-]{0,47}")) && nodeClass.isNotBlank())
        require(vcpus in 1..1024 && memoryMiB > 0 && maxNodes in 1..1000)
        require(reserveMemoryMiB in 0 until memoryMiB)
        require(sustainedMs >= 0 && cooldownMs >= 0 && idleMs >= 0)
        require(idleUnqueuedMs == null || idleUnqueuedMs in 0..idleMs)
        require(warmNodes in 0..maxNodes)
        NodeTags.validate(NodeSelector(require = tags))
        require("hardware:unknown" !in tags && tags.count { it.startsWith("arch:") } == 1)
        require(tags.none { it in setOf("spot", "on-demand", "local") })
    }
    val cpuMillis get() = vcpus * 1000
    val availableMemoryMiB get() = memoryMiB - reserveMemoryMiB
    /**
     * What a case of [budget] costs per hour here: its part of the node's price, by whichever of CPU and memory [budget]
     * takes more of, so a cheap node that holds few cases does not look cheap. Null without [hourlyUsd].
     */
    fun hourlyCostPerCase(budget: ResourceBudget): Double? = hourlyUsd?.let { price ->
        price * maxOf(budget.cpuMillis.toDouble() / cpuMillis, budget.memoryMiB.toDouble() / availableMemoryMiB) / budget.parallel
    }
    val capabilities get() = tags + setOf("cloud", "platform:linux", market.tag)
    /**
     * Remaining milliseconds in the current [billingIncrementMs] block for a node launched at [launchedAt] observed
     * at [at], or `null` when this pool has no billing increment or [launchedAt] is absent/non-positive.
     */
    fun billingRemainingMs(launchedAt: Long?, at: Long): Long? {
        val increment = billingIncrementMs ?: return null
        if (launchedAt == null || launchedAt <= 0L) return null
        val elapsed = (at - launchedAt).coerceAtLeast(0L)
        return increment - (elapsed % increment)
    }
    /** Whether an idle node launched at [launchedAt] may retire at [at] under this pool's billing increment policy. */
    fun inBillingRetirementWindow(launchedAt: Long?, at: Long): Boolean {
        val remaining = billingRemainingMs(launchedAt, at) ?: return true
        return remaining <= billingRolloverBufferMs
    }
}

@Serializable
data class CapacityReservation(val id: String, val job: Long, val budget: ResourceBudget, val work: CapacityWork = CapacityWork.SOLVE) {
    val caseParallel get() = if (work == CapacityWork.BUILD) 0 else budget.parallel
}
@Serializable
data class CapacityNode(val id: String, val pool: String, val state: CapacityNodeState, val reservations: List<CapacityReservation> = emptyList(), val emptySince: Long? = null, val countedInTarget: Boolean = true, val launchedAt: Long? = null)
@Serializable
data class CapacityDemand(
    val id: String, val job: Long, val budget: ResourceBudget, val priority: Int,
    val perHostParallel: Int? = null, val selector: NodeSelector? = null, val market: CapacityMarket = CapacityMarket.SPOT,
    val localEligible: Boolean = true, val work: CapacityWork = CapacityWork.SOLVE, val pool: String? = null,
    val maxConcurrentBuildsPerNode: Int? = null,
) {
    init {
        require(id.isNotBlank() && (perHostParallel == null || perHostParallel > 0))
        require(maxConcurrentBuildsPerNode == null || work == CapacityWork.BUILD && maxConcurrentBuildsPerNode in 1..64)
        NodeTags.validate(selector)
    }
    val caseParallel get() = if (work == CapacityWork.BUILD) 0 else budget.parallel
}
@Serializable
data class ManualCapacityLease(val id: String, val pool: String, val nodes: Int, val expiresAt: Long) { init { require(nodes >= 0) } }
@Serializable
data class CapacityHistory(val pressureSince: Long? = null, val lastIncrease: Long? = null)
@Serializable
data class CapacityPlacement(val request: String, val node: String, val pool: String, val ready: Boolean)
@Serializable
data class CapacityWait(val request: String, val reason: String)
@Serializable
data class CapacityDecision(val desired: Map<String, Int>, val placements: List<CapacityPlacement>, val waiting: List<CapacityWait>, val history: Map<String, CapacityHistory>)
@Serializable
data class CapacitySettings(
    val pools: List<CapacityPool>,
    /** Optional per-provider physical vCPU ceilings shared by pools naming the same [CapacityPool.quotaGroup]. */
    val quotaGroups: Map<String, Int> = emptyMap(),
) {
    init {
        require(pools.isNotEmpty() && pools.map { it.id }.distinct().size == pools.size && pools.map { it.nodeClass }.distinct().size == pools.size)
        for ((group, limit) in quotaGroups) {
            require(group.matches(Regex("[a-z][a-z0-9-]{0,47}"))) { "invalid quotaGroup $group" }
            require(limit > 0) { "quotaGroup $group limit must be positive" }
        }
        val usedGroups = pools.mapNotNull { it.quotaGroup }.toSet()
        for (pool in pools) {
            val group = pool.quotaGroup ?: continue
            require(group in quotaGroups) { "pool ${pool.id} references unknown quotaGroup $group" }
        }
        for (group in quotaGroups.keys) {
            require(group in usedGroups) { "quotaGroup $group is not assigned to any pool" }
        }
        for ((market, priced) in pools.groupBy { it.market }) require(priced.all { it.hourlyUsd == null } || priced.none { it.hourlyUsd == null }) {
            "set hourlyUsd on every ${market.tag} pool or on none: ${priced.filter { it.hourlyUsd == null }.joinToString { it.id }} has no price"
        }
        for (source in pools.filter { it.onDemandFallback != null }) {
            val fallback = requireNotNull(pools.singleOrNull { it.id == source.onDemandFallback }) { "on-demand fallback pool is missing" }
            require(source.market == CapacityMarket.SPOT && fallback.market == CapacityMarket.ON_DEMAND && fallback.onDemandFallback == null) {
                "fallback must go from Spot to on-demand"
            }
            require(source.vcpus == fallback.vcpus && source.memoryMiB == fallback.memoryMiB && source.tags == fallback.tags &&
                source.reserveMemoryMiB == fallback.reserveMemoryMiB && source.maxNodes <= fallback.maxNodes) {
                "on-demand fallback must preserve hardware, usable resources and pool limits"
            }
        }
        require(pools.mapNotNull { it.onDemandFallback }.distinct().size == pools.count { it.onDemandFallback != null }) {
            "on-demand fallback pools must be distinct"
        }
    }

    /** Effective physical vCPU ceiling for [pool]: its [CapacityPool.quotaGroup] ceiling when grouped, else its own node limit. */
    fun vcpuLimit(pool: CapacityPool): Int =
        pool.quotaGroup?.let { quotaGroups.getValue(it) } ?: Math.multiplyExact(pool.maxNodes, pool.vcpus)

    /** Maximum nodes [pool] can hold within both its own [CapacityPool.maxNodes] and its [CapacityPool.quotaGroup] ceiling. */
    fun maxNodesFor(pool: CapacityPool): Int =
        pool.quotaGroup?.let { minOf(pool.maxNodes, quotaGroups.getValue(it) / pool.vcpus) } ?: pool.maxNodes

    companion object {
        /** Settings an older lab read that decide nothing now: a file still naming one is refused, saying which. */
        private val RETIRED = setOf("localCores", "localPressureHours", "maxVcpus")
        private val RETIRED_POOL = setOf("reserveCpuMillis", "minLaunchVcpus", "minLaunchAfterMs")

        fun read(path: Path): CapacitySettings {
            val body = Json.parseToJsonElement(Files.readString(path))
            val retired = (body as? JsonObject)?.let { settings ->
                settings.keys.intersect(RETIRED) + (settings["pools"] as? JsonArray).orEmpty()
                    .flatMap { pool -> (pool as? JsonObject)?.keys?.intersect(RETIRED_POOL).orEmpty() }
            }.orEmpty().toSortedSet()
            require(retired.isEmpty()) { "remove retired capacity setting${if (retired.size > 1) "s" else ""} ${retired.joinToString()} from $path" }
            return Json.decodeFromJsonElement(serializer(), body)
        }
    }
}

/** Pure packing/admission policy. No provider types, credentials, SDKs, instance names or cloud commands. */
object CapacityPolicy {
    /** Empty nodes beyond one warm spare per pool retire after at most this grace period (within billing windows). */
    const val EXCESS_IDLE_MS = 60_000L

    fun evaluate(settings: CapacitySettings, nodes: List<CapacityNode>, demands: List<CapacityDemand>,
                 manual: List<ManualCapacityLease> = emptyList(), previous: Map<String, CapacityHistory> = emptyMap(), at: Long = now(), growthBlocked: Set<String> = emptySet(),
                 /** Each pool's size as the previous decision desired it. */
                 launched: Map<String, Int> = emptyMap(),
                 /** Pools no active job could use ([CapacityPool.idleUnqueuedMs]). */
                 unqueued: Set<String> = emptySet(),
                 /** Per-group quota held outside [nodes] by providers whose inventory is stale. */
                 reservedGroupVcpus: Map<String, Long> = emptyMap()): CapacityDecision {
        require(reservedGroupVcpus.all { (group, vcpus) -> group in settings.quotaGroups && vcpus >= 0 }) {
            "reservedGroupVcpus must reference configured quotaGroups with non-negative vCPUs"
        }
        require(nodes.map { it.id }.distinct().size == nodes.size && demands.map { it.id }.distinct().size == demands.size)
        val pools = settings.pools.associateBy { it.id }
        require(nodes.all { it.pool in pools } && manual.all { it.pool in pools && it.nodes <= pools.getValue(it.pool).maxNodes })
        data class Bin(val node: CapacityNode, val allocations: MutableList<CapacityReservation>)
        // Unavailable instances still spend provider quota, but cannot satisfy pending work.
        val bins = nodes.filter { it.state in setOf(CapacityNodeState.READY, CapacityNodeState.BOOTING, CapacityNodeState.REPLACING) }
            .map { Bin(it, it.reservations.toMutableList()) }.toMutableList()
        val counts = settings.pools.associate { it.id to nodes.count { node -> node.pool == it.id && node.countedInTarget } }.toMutableMap()
        val history = previous.toMutableMap()
        val placements = mutableListOf<CapacityPlacement>(); val waiting = mutableListOf<CapacityWait>()
        val waitingDemands = mutableListOf<CapacityDemand>()
        val groupQuota = settings.quotaGroups.mapValues { (group, limit) ->
            limit.toLong() - (reservedGroupVcpus[group] ?: 0L) -
                nodes.filter { pools.getValue(it.pool).quotaGroup == group }.sumOf { pools.getValue(it.pool).vcpus.toLong() }
        }.toMutableMap()
        fun hasQuota(p: CapacityPool): Boolean =
            p.quotaGroup == null || groupQuota.getValue(p.quotaGroup) >= p.vcpus
        fun compatible(d: CapacityDemand, p: CapacityPool) = (d.pool == null || d.pool == p.id) && d.market == p.market && NodeTags.matches(d.selector, p.capabilities) && d.budget.cpuMillis <= p.cpuMillis && d.budget.memoryMiB <= p.availableMemoryMiB
        fun fits(d: CapacityDemand, b: Bin): Boolean {
            val p = pools.getValue(b.node.pool)
            return compatible(d, p) && b.allocations.sumOf { it.budget.cpuMillis.toLong() } + d.budget.cpuMillis <= p.cpuMillis &&
                b.allocations.sumOf { it.budget.memoryMiB.toLong() } + d.budget.memoryMiB <= p.availableMemoryMiB &&
                (d.perHostParallel == null || b.allocations.filter { it.job == d.job }.sumOf { it.caseParallel.toLong() } + d.caseParallel <= d.perHostParallel) &&
                (d.maxConcurrentBuildsPerNode == null || b.allocations.count { it.work == CapacityWork.BUILD } < d.maxConcurrentBuildsPerNode)
        }
        // Best fit: ready nodes before booting ones, then nodes outside their billing retirement window before nodes
        // nearing rollover (matching NomadBillingAffinity), then least CPU free (filling partial nodes across
        // experiments), then more paid billing time remaining.
        fun bestFit(d: CapacityDemand): Bin? = bins.filter { fits(d, it) }.minWithOrNull(compareBy<Bin> { it.node.state != CapacityNodeState.READY }
            .thenBy { pools.getValue(it.node.pool).inBillingRetirementWindow(it.node.launchedAt, at) }
            .thenBy { pools.getValue(it.node.pool).cpuMillis.toLong() - it.allocations.sumOf { a -> a.budget.cpuMillis.toLong() } }
            .thenByDescending { pools.getValue(it.node.pool).billingRemainingMs(it.node.launchedAt, at) ?: Long.MIN_VALUE }
            .thenBy { it.node.id })
        fun place(d: CapacityDemand, bin: Bin) {
            bin.allocations += CapacityReservation(d.id, d.job, d.budget, d.work)
            placements += CapacityPlacement(d.id, bin.node.id, bin.node.pool, bin.node.state == CapacityNodeState.READY)
        }
        fun grow(p: CapacityPool) {
            counts[p.id] = counts.getValue(p.id) + 1
            p.quotaGroup?.let { group -> groupQuota[group] = groupQuota.getValue(group) - p.vcpus }
        }
        // Nodes an earlier decision added that the provider does not list yet: the autoscaler and the provider's inventory
        // each take a few seconds to see a new size, and a decision that dropped them meanwhile would withdraw its own
        // growth before anything read it. Within the cooldown they are held as booting; unused ones are withdrawn below.
        for (p in settings.pools) {
            val increased = previous[p.id]?.lastIncrease ?: continue
            if (p.id in growthBlocked || at - increased >= p.cooldownMs) continue
            while (counts.getValue(p.id) < minOf(launched[p.id] ?: 0, p.maxNodes) && hasQuota(p)) {
                bins += Bin(CapacityNode("launch:${p.id}:${counts.getValue(p.id)}", p.id, CapacityNodeState.BOOTING), mutableListOf())
                grow(p)
            }
        }
        val ordered = demands.sortedWith(compareByDescending<CapacityDemand> { it.priority }.thenBy { it.id })
        // Demand only booting capacity covers still waits for a node: it keeps its pool's pressure, so work arriving
        // while that node boots grows the pool without a second sustained wait.
        val booting = mutableListOf<CapacityDemand>()
        // Account for warm and already-booting capacity before starting the backlog timer.
        val remaining = ordered.filter { d ->
            val bin = bestFit(d)
            if (bin != null) {
                place(d, bin)
                if (bin.node.state != CapacityNodeState.READY) booting += d
            }
            bin == null
        }
        for (p in settings.pools) {
            val qualified = (remaining + booting).any { compatible(it, p) && (it.priority >= p.minPriority || !it.localEligible) }
            val old = previous[p.id] ?: CapacityHistory()
            history[p.id] = old.copy(pressureSince = if (qualified) old.pressureSince ?: at else null)
        }
        val groupQuotaWaiting = mutableListOf<CapacityDemand>()
        for (d in remaining) {
            // Fit warm and booting bins before considering growth.
            var bin = bestFit(d)
            if (bin == null) {
                val candidates = settings.pools.filter { compatible(d, it) }
                    .sortedWith(compareBy<CapacityPool, Double?>(nullsLast<Double>()) { it.hourlyCostPerCase(d.budget) }
                        .thenByDescending { it.vcpus }.thenByDescending { it.memoryMiB }.thenBy { it.id })
                // The cooldown runs from the previous decision's growth: one decision adds as many nodes as its
                // backlog needs (each filled before the next), rather than one per cooldown.
                fun mayGrowIgnoringGroupQuota(p: CapacityPool): Boolean {
                    val h = history.getValue(p.id)
                    val increased = previous[p.id]?.lastIncrease
                    return p.id !in growthBlocked && (d.priority >= p.minPriority || !d.localEligible) && h.pressureSince != null && at - h.pressureSince >= p.sustainedMs &&
                        (increased == null || at - increased >= p.cooldownMs) && counts.getValue(p.id) < p.maxNodes &&
                        (d.perHostParallel == null || d.caseParallel <= d.perHostParallel)
                }
                fun mayGrow(p: CapacityPool): Boolean = mayGrowIgnoringGroupQuota(p) && hasQuota(p)
                val p = candidates.firstOrNull { mayGrow(it) }
                if (p != null) {
                    val node = CapacityNode("new:${p.id}:${counts.getValue(p.id)}", p.id, CapacityNodeState.BOOTING)
                    bin = Bin(node, mutableListOf()); bins += bin
                    grow(p)
                    history[p.id] = history.getValue(p.id).copy(lastIncrease = at)
                } else {
                    if (candidates.any { mayGrowIgnoringGroupQuota(it) && it.quotaGroup != null && !hasQuota(it) }) {
                        groupQuotaWaiting += d
                    }
                    waitingDemands += d
                    waiting += CapacityWait(d.id, when {
                        candidates.isEmpty() -> "no compatible ${d.market.tag} pool"
                        candidates.all { it.id in growthBlocked } -> "startup replacement circuit open"
                        candidates.all { counts.getValue(it.id) >= it.maxNodes || !hasQuota(it) } -> "capacity or vCPU limit"
                        else -> "sustained pressure or cooldown"
                    })
                }
            }
            if (bin != null) place(d, bin)
        }
        // Estimate per-group vCPU shortfall for demands blocked solely by their provider's quotaGroup ceiling.
        val groupQuotaShortfall = mutableMapOf<String, Long>()
        if (groupQuotaWaiting.isNotEmpty()) {
            val simBins = mutableListOf<Bin>()
            val simCounts = counts.toMutableMap()
            val simNeededByGroup = mutableMapOf<String, Long>()
            for (d in groupQuotaWaiting) {
                if (simBins.any { fits(d, it) }) {
                    simBins.first { fits(d, it) }.allocations += CapacityReservation(d.id, d.job, d.budget, d.work)
                    continue
                }
                val candidate = settings.pools.filter { compatible(d, it) }
                    .sortedWith(compareBy<CapacityPool, Double?>(nullsLast<Double>()) { it.hourlyCostPerCase(d.budget) }
                        .thenByDescending { it.vcpus }.thenByDescending { it.memoryMiB }.thenBy { it.id })
                    .firstOrNull { p ->
                        val h = history.getValue(p.id)
                        val increased = previous[p.id]?.lastIncrease
                        p.quotaGroup != null &&
                            p.id !in growthBlocked && (d.priority >= p.minPriority || !d.localEligible) &&
                            h.pressureSince != null && at - h.pressureSince >= p.sustainedMs &&
                            (increased == null || at - increased >= p.cooldownMs) &&
                            simCounts.getValue(p.id) < p.maxNodes &&
                            (d.perHostParallel == null || d.caseParallel <= d.perHostParallel)
                    } ?: continue
                val group = checkNotNull(candidate.quotaGroup)
                simCounts[candidate.id] = simCounts.getValue(candidate.id) + 1
                simNeededByGroup[group] = (simNeededByGroup[group] ?: 0L) + candidate.vcpus
                simBins += Bin(CapacityNode("sim:${candidate.id}:${simCounts.getValue(candidate.id)}", candidate.id, CapacityNodeState.BOOTING),
                    mutableListOf(CapacityReservation(d.id, d.job, d.budget, d.work)))
            }
            for ((group, needed) in simNeededByGroup) {
                val shortfall = (needed - groupQuota.getValue(group).coerceAtLeast(0L)).coerceAtLeast(0L)
                if (shortfall > 0L) groupQuotaShortfall[group] = shortfall
            }
        }
        val poolFloors = settings.pools.associate { p ->
            p.id to maxOf(p.warmNodes, manual.filter { it.pool == p.id && it.expiresAt > at }.maxOfOrNull { it.nodes } ?: 0)
        }
        val retirableEmptyByPool = settings.pools.associate { p ->
            p.id to bins.filter {
                it.node.pool == p.id && it.node.state == CapacityNodeState.READY && it.allocations.isEmpty() &&
                    p.inBillingRetirementWindow(it.node.launchedAt, at)
            }.sortedBy { it.node.emptySince ?: Long.MAX_VALUE }
        }
        // Pools that already retain an empty READY node regardless of idle grace (outside an hourly billing retirement
        // window, or kept empty by a warm/manual floor) already provide warm idle capacity at zero extra marginal cost.
        val heldEmptyPools = settings.pools.filter { p ->
            val emptyReady = bins.filter { it.node.pool == p.id && it.node.state == CapacityNodeState.READY && it.allocations.isEmpty() }
            if (emptyReady.isEmpty()) return@filter false
            val floor = poolFloors.getValue(p.id)
            val nonEmptyBins = bins.count { it.node.pool == p.id && it.allocations.isNotEmpty() }
            emptyReady.any { !p.inBillingRetirementWindow(it.node.launchedAt, at) } || floor > nonEmptyBins
        }.mapTo(hashSetOf()) { it.id }
        val spareRank = compareBy<Bin> { it.node.pool in unqueued }
            .thenBy { pools.getValue(it.node.pool).hourlyUsd ?: Double.POSITIVE_INFINITY }
            .thenByDescending { it.node.emptySince ?: Long.MIN_VALUE }
            .thenBy { it.node.id }
        // Keep at most one retirable warm spare per (market, arch) for full [keep] grace (none if an already-held
        // paid-block or floored empty node covers that group). Across unqueued pools of the same market, keep at most
        // one retirable spare in all so multi-pool fleets do not hold one idle node per pool for the full idleMs.
        val archSpares = settings.pools.groupBy { p -> p.market to p.tags.first { it.startsWith("arch:") } }
            .values.mapNotNull { group ->
                if (group.any { it.id in heldEmptyPools }) return@mapNotNull null
                group.flatMap { retirableEmptyByPool.getValue(it.id) }.minWithOrNull(spareRank)
            }
        val warmSpareNodeIds = archSpares.groupBy { pools.getValue(it.node.pool).market }.flatMap { (market, spares) ->
            val marketHasHeldEmpty = settings.pools.any { it.market == market && it.id in heldEmptyPools }
            val (unqueuedSpares, queuedSpares) = spares.partition { it.node.pool in unqueued }
            when {
                marketHasHeldEmpty || queuedSpares.isNotEmpty() -> queuedSpares
                else -> listOfNotNull(unqueuedSpares.minWithOrNull(spareRank))
            }
        }.mapTo(hashSetOf()) { it.node.id }
        val retiredNodes = mutableSetOf<String>()
        for (p in settings.pools) {
            val floor = poolFloors.getValue(p.id)
            // With no active job that could use the pool, an empty node only waits for a job not yet submitted.
            val keep = if (p.id in unqueued) p.idleUnqueuedMs ?: p.idleMs else p.idleMs
            val excessKeep = minOf(keep, EXCESS_IDLE_MS)
            val retirableEmpty = retirableEmptyByPool.getValue(p.id)
            val retiring = retirableEmpty.filter { bin ->
                val required = if (bin.node.id in warmSpareNodeIds) keep else excessKeep
                bin.node.emptySince?.let { since -> at - since >= required } == true
            }
            // A launch request with no remaining work must not survive indefinitely when Spot is unavailable.
            val unusedLaunches = bins.count { it.node.pool == p.id && it.node.state in setOf(CapacityNodeState.BOOTING, CapacityNodeState.REPLACING) && it.allocations.isEmpty() }
            // Empty DRAINING/UNAVAILABLE nodes still counted in the provider target during an in-progress scale-in
            // (cordoned, draining, or purged before provider inventory refreshes) must not bounce desired back up
            // unless this pool has active replacement or waiting demand that needs the target held.
            val current = counts.getValue(p.id)
            val pendingScaleIn = (current - (launched[p.id] ?: current)).coerceAtLeast(0)
            val needsReplacement = bins.any { it.node.pool == p.id && it.node.state != CapacityNodeState.READY && it.allocations.isNotEmpty() } ||
                waitingDemands.any { compatible(it, p) }
            val departing = if (needsReplacement || pendingScaleIn == 0) 0 else minOf(
                pendingScaleIn,
                nodes.count {
                    it.pool == p.id && it.countedInTarget &&
                        it.state in setOf(CapacityNodeState.DRAINING, CapacityNodeState.UNAVAILABLE) &&
                        it.reservations.isEmpty()
                },
            )
            val after = maxOf(current - retiring.size - unusedLaunches - departing, minOf(floor, current))
            val actualRetired = (current - after).coerceAtLeast(0)
            retiring.take((actualRetired - unusedLaunches - departing).coerceAtLeast(0)).forEach { retiredNodes += it.node.id }
            if (actualRetired > 0) {
                p.quotaGroup?.let { group ->
                    groupQuotaShortfall[group]?.let { remainingShortfall ->
                        groupQuotaShortfall[group] = (remainingShortfall - actualRetired.toLong() * p.vcpus).coerceAtLeast(0L)
                    }
                }
            }
            counts[p.id] = after
            // Manual capacity is still finite, quota-bounded and expires. It cannot change purchasing market.
            while (p.id !in growthBlocked && counts.getValue(p.id) < floor && counts.getValue(p.id) < p.maxNodes && hasQuota(p)) {
                grow(p)
            }
        }
        // When another pool in the same quotaGroup is starved by that group's vCPU ceiling, release idle hourly-billed
        // nodes in unused pools of that same group (least paid time remaining first) so sunk-cost retention never
        // deadlocks scaling within a provider.
        if (groupQuotaShortfall.values.any { it > 0L }) {
            val activeDemandPools = settings.pools.filter { p -> (remaining + booting).any { compatible(it, p) } }.mapTo(hashSetOf()) { it.id }
            val heldHourlyEmpty = bins.filter { bin ->
                val p = pools.getValue(bin.node.pool)
                val group = p.quotaGroup
                group != null && (groupQuotaShortfall[group] ?: 0L) > 0L &&
                    bin.node.id !in retiredNodes &&
                    bin.node.pool !in activeDemandPools &&
                    bin.node.state == CapacityNodeState.READY &&
                    bin.allocations.isEmpty() &&
                    !p.inBillingRetirementWindow(bin.node.launchedAt, at) &&
                    bin.node.emptySince?.let { since ->
                        val keep = if (p.id in unqueued) p.idleUnqueuedMs ?: p.idleMs else p.idleMs
                        at - since >= minOf(keep, EXCESS_IDLE_MS)
                    } == true
            }.sortedWith(compareBy<Bin> { pools.getValue(it.node.pool).billingRemainingMs(it.node.launchedAt, at) ?: Long.MAX_VALUE }
                .thenBy { it.node.emptySince ?: Long.MAX_VALUE }
                .thenBy { it.node.id })
            for (bin in heldHourlyEmpty) {
                val p = pools.getValue(bin.node.pool)
                val group = p.quotaGroup ?: continue
                val shortfall = groupQuotaShortfall[group] ?: 0L
                if (shortfall <= 0L) continue
                val floor = poolFloors.getValue(p.id)
                val current = counts.getValue(p.id)
                if (current <= floor) continue
                counts[p.id] = current - 1
                groupQuotaShortfall[group] = (shortfall - p.vcpus).coerceAtLeast(0L)
            }
        }
        return CapacityDecision(counts, placements, waiting, history)
    }
}
