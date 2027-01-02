package com.eignex.lab.capacity

import com.eignex.lab.analysis.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.READ
import java.util.concurrent.atomic.AtomicReference

/** Provider adapters supply inventory only. This contract contains no credentials or provider API concepts. */
@Serializable
data class CapacityInstance(val id: String, val pool: String, val draining: Boolean = false, val countedInTarget: Boolean = true, val launchedAt: Long? = null)
@Serializable
data class CapacityInventory(val observedAt: Long, val pools: Set<String>, val instances: List<CapacityInstance>, val failures: Map<String, String> = emptyMap(),
    val capacityErrors: Map<String, CapacityError> = emptyMap())
@Serializable
data class CapacityError(val code: String, val at: Long)
@Serializable
data class CapacityIntegration(val settingsFile: String, val inventoryFiles: List<String>, val healthTokenFile: String,
    /** The file whose appearance makes the scaler's service restart it ([ScalerWatch]); none leaves a stall only reported. */
    val scalerRestartFile: String? = null,
    /** Optional private Nomad client mTLS secret JSON file served once per host via short-lived bootstrap tokens (for providers without a Secrets Manager, such as Hetzner). */
    val hostBootstrapSecretFile: String? = null)
@Serializable
data class CapacitySnapshot(val generatedAt: Long, val ageMs: Long, val decision: CapacityDecision, val nodes: List<CapacityNode>, val failures: Map<String, String>, val pools: List<CapacityPool> = emptyList(), val healthy: Boolean = true,
    val spotFallbacks: Map<String, String> = emptyMap(),
    /** The pools whose provider reports unavailable Spot capacity just now, with or without an on-demand fallback. */
    val spotShortages: Set<String> = emptySet(),
    /** Pools that cannot launch another node just now because their [CapacityPool.quotaGroup] lacks room for one. */
    val quotaLimitedPools: Set<String> = emptySet())
@Serializable
data class CapacityGrant(val payload: String, val signature: String)
@Serializable
private data class CapacityState(
    val history: Map<String, CapacityHistory> = emptyMap(),
    val idleSince: Map<String, Long> = emptyMap(),
    /** Each pool's last desired size: what a pool whose inventory goes stale holds. */
    val desired: Map<String, Int> = emptyMap(),
    /** When each short Spot pool's unmet work began waiting on its shortage (persisted across coordinator restarts). */
    val spotWaitingSince: Map<String, Long> = emptyMap(),
    /** Recent Spot reclaims and last-seen counted instances per Spot pool (persisted across coordinator restarts). */
    val reclaims: SpotReclaims.State = SpotReclaims.State(),
)

/**
 * The pure part of collecting capacity: what each provider instance is, as its Nomad node says, and what each session
 * waiting for capacity asks of which pool. No I/O; the collector reads Nomad and the store and hands the views in.
 */
internal object CapacityObservation {
    /** What a Nomad node says of itself. */
    data class NodeView(val id: String, val status: String?, val eligible: Boolean, val draining: Boolean) {
        companion object {
            fun of(node: JsonObject) = NodeView(
                node.getValue("ID").jsonPrimitive.content,
                node["Status"]?.jsonPrimitive?.content,
                node["SchedulingEligibility"]?.jsonPrimitive?.content != "ineligible",
                node["Drain"]?.jsonPrimitive?.booleanOrNull == true || node["DrainStrategy"]?.let { it != JsonNull } == true,
            )
        }
    }

    /** An allocation on a node, and the Nomad job it belongs to. */
    data class AllocationView(val id: String, val job: String, val status: String?, val desired: String? = null) {
        val holds get() = status in setOf("pending", "running", "unknown")
        /** The same rule as [NomadAllocation.retained], which a per-job allocation lookup applies. */
        val active get() = holds && desired == "run"

        companion object {
            fun of(allocation: JsonObject) = AllocationView(allocation.getValue("ID").jsonPrimitive.content,
                allocation.getValue("JobID").jsonPrimitive.content, allocation["ClientStatus"]?.jsonPrimitive?.content,
                allocation["DesiredStatus"]?.jsonPrimitive?.content)
        }
    }

    /** Nomad jobs with an active allocation among node allocations already read this pass. */
    fun activeJobs(allocations: Collection<AllocationView>): Set<String> = allocations.filter { it.active }.mapTo(hashSetOf()) { it.job }

    /**
     * The latest Nomad node for each `(NodeClass, lab_capacity_id)` pair. Cloud groups (such as GCP MIGs) recreate
     * preempted instances under the same instance id while Nomad retains older `down` or `disconnected` node entries;
     * prefer the highest `CreateIndex` (never `ModifyIndex`, which heartbeat misses keep advancing on dead nodes),
     * breaking ties by live status rank so a ready replacement is never masked by a stale record.
     */
    fun latestNodesByInstance(nodes: List<JsonObject>): Map<Pair<String, String>, NodeView> {
        val selected = LinkedHashMap<Pair<String, String>, Pair<Long, NodeView>>()
        for (node in nodes) {
            val nodeClass = node["NodeClass"]?.jsonPrimitive?.contentOrNull ?: continue
            val capacityId = (node["Meta"] as? JsonObject)?.get(CapacityWire.CAPACITY_ID_META)?.jsonPrimitive?.contentOrNull ?: continue
            val key = nodeClass to capacityId
            val view = NodeView.of(node)
            val createIndex = node["CreateIndex"]?.jsonPrimitive?.longOrNull ?: 0L
            val prior = selected[key]
            if (prior == null || isNewerNode(createIndex, view, prior.first, prior.second)) {
                selected[key] = createIndex to view
            }
        }
        return selected.mapValues { it.value.second }
    }

    private fun isNewerNode(createIndex: Long, candidate: NodeView, priorIndex: Long, prior: NodeView): Boolean =
        when {
            createIndex != priorIndex -> createIndex > priorIndex
            else -> nodeStatusRank(candidate) > nodeStatusRank(prior)
        }

    private fun nodeStatusRank(node: NodeView): Int = when {
        node.status == "ready" && node.eligible && !node.draining -> 4
        node.status == "ready" -> 3
        node.status == "initializing" -> 2
        node.status == "disconnected" -> 1
        else -> 0
    }

    /**
     * Each provider instance as a [CapacityNode]: its state from its Nomad node ([byInstance], by node class and instance
     * id), and what the allocations on it hold. Returns the nodes and when each ready, empty one became idle.
     */
    fun observeNodes(
        instances: List<CapacityInstance>,
        pools: Map<String, CapacityPool>,
        byInstance: Map<Pair<String, String>, NodeView>,
        allocations: (String) -> List<AllocationView>,
        sessions: Map<String, ExecutionSession>,
        idleSince: Map<String, Long>,
        at: Long,
    ): Pair<List<CapacityNode>, Map<String, Long>> {
        val idle = idleSince.toMutableMap()
        val nodes = instances.map { instance ->
            val pool = pools.getValue(instance.pool); val id = "${instance.pool}:${instance.id}"
            val node = byInstance[pool.nodeClass to instance.id]
            val draining = instance.draining || node?.draining == true
            val eligible = node?.eligible != false
            val ready = node?.status == "ready" && eligible && !draining
            val reservations = if (node == null) emptyList() else allocations(node.id).filter { it.holds }.map { allocation ->
                val session = sessions[allocation.job]
                // Unknown allocations consume the whole node until a known budget is available.
                val budget = session?.budget ?: ResourceBudget(pool.cpuMillis, pool.availableMemoryMiB)
                CapacityReservation(allocation.id, session?.jobId ?: -1, budget,
                    if (session?.executionClass in setOf(ExecutionClass.BUILD, ExecutionClass.PREPARE)) CapacityWork.BUILD else CapacityWork.SOLVE)
            }
            if (ready && reservations.isEmpty()) idle.putIfAbsent(id, at) else idle.remove(id)
            CapacityNode(id, pool.id, when {
                draining -> CapacityNodeState.DRAINING
                ready -> CapacityNodeState.READY
                node?.status == "down" || !eligible -> CapacityNodeState.UNAVAILABLE
                else -> CapacityNodeState.BOOTING
            }, reservations, idle[id], instance.countedInTarget, instance.launchedAt)
        }
        return nodes to idle
    }

    /**
     * The pools of [settings] that none of the [active] jobs could use: each is paused, cancelled, held on prepared
     * admission, already fully claimed, kept on the local machine, or its tags, prepared requirements or market rule
     * the pool out. A pool's empty nodes then wait only for a job not yet submitted ([CapacityPool.idleUnqueuedMs]).
     */
    fun unqueued(
        settings: CapacitySettings,
        active: List<Job>,
        schedules: List<Schedule>,
        unclaimed: (Long) -> Int = { 1 },
        requiredTags: (Long) -> Set<String> = { emptySet() },
        poolCompatible: ((Long, CapacityPool) -> Boolean)? = null,
    ): Set<String> {
        val candidates = active.filter { job ->
            val spec = job.experiment
            !job.paused && !job.cancelRequested &&
                !(job.setupDone && unclaimed(job.id) == 0) &&
                spec.host != Experiments.LAB_HOST &&
                !Placement.localOnly(spec, job.origin, Placement.cloudSchedule(job.origin, schedules))
        }
        val preparedTags = HashMap<Long, Set<String>>()
        return settings.pools.filter { pool -> candidates.none { job ->
            val marketMatches = NodeTags.market(job.experiment.nodeTags) == pool.market || settings.pools.any {
                it.onDemandFallback == pool.id && !NodeTags.spotOnly(job.experiment.nodeTags)
            }
            if (!marketMatches || !NodeTags.matches(job.experiment.nodeTags, pool.capabilities)) return@none false
            if (poolCompatible != null) return@none poolCompatible(job.id, pool)
            val required = preparedTags.getOrPut(job.id) { requiredTags(job.id) }
            required.isEmpty() || NodeTags.matches(NodeSelector(require = required), pool.capabilities)
        } }.mapTo(hashSetOf()) { it.id }
    }

    /**
     * What session [session] of [job], placed as [placement] with [budget], asks of its pool, the one of its node
     * class; null when no configured pool has it. Its experiment's market must be its pool's.
     */
    fun deriveDemand(
        session: ExecutionSession,
        budget: ResourceBudget,
        placement: SessionPlacement,
        job: Job,
        settings: CapacitySettings,
        localTags: Set<String>,
        selector: NodeSelector? = job.experiment.nodeTags,
    ): CapacityDemand? {
        val pool = settings.pools.singleOrNull { it.nodeClass == placement.nodeClass } ?: return null
        val experiment = job.experiment
        require(NodeTags.market(selector) == NodeTags.market(experiment.nodeTags)) { "phase selector changed the purchasing policy" }
        require(pool.market == NodeTags.market(experiment.nodeTags) || settings.pools.any {
            it.onDemandFallback == pool.id && !NodeTags.spotOnly(experiment.nodeTags) && !NodeTags.spotOnly(selector)
        }) { "session purchasing policy differs from pool" }
        val work = when {
            session.executionClass in setOf(ExecutionClass.BUILD, ExecutionClass.PREPARE) -> CapacityWork.BUILD
            experiment.isProfile -> CapacityWork.PROFILE
            experiment.measuresCli -> CapacityWork.MEASUREMENT
            else -> CapacityWork.SOLVE
        }
        return CapacityDemand(session.id, job.id, budget, job.priority, (placement.pool as? WorkerPool.Cloud)?.perHostParallel, selector,
            pool.market, experiment.host != Experiments.AWS_HOST && NodeTags.matches(selector, localTags), work, pool.id,
            maxConcurrentBuildsPerNode = if (work == CapacityWork.BUILD) placement.preparationSlots ?: 2 else null)
    }
}

/**
 * What capacity collection reads of the cluster: its nodes and what runs on them. The capacity layer owns this port and
 * the Nomad client implements it ([NomadControl]), so collecting capacity depends on no Nomad type.
 */
interface ClusterNodes {
    /** Every node, briefly: its id, class and modify index. */
    fun nodes(): List<JsonObject>
    /** Node [id] whole, or null when it is gone. */
    fun node(id: String): JsonObject?
    /** The allocations on node [id]. */
    fun nodeAllocations(id: String): List<JsonObject>
    /** Whether Nomad job [job] has an allocation still scheduled, including during reconnect. */
    fun hasActiveAllocation(job: String): Boolean
}

class CapacityCollector(
    val settings: CapacitySettings, private val inventoryFiles: List<Path>, private val tokenFile: Path,
    private val stateFile: Path, private val store: Store, private val nomad: ClusterNodes,
    private val allowed: () -> Boolean, private val localTags: Set<String>,
    private val clock: () -> Long = ::now, private val monotonic: () -> Long = System::nanoTime,
    private val scalerRestartFile: Path? = null,
) {
    private data class Sample(val snapshot: CapacitySnapshot, val nanos: Long)
    private val latest = AtomicReference<Sample?>()
    private var state = if (Files.isRegularFile(stateFile)) Json.decodeFromString<CapacityState>(Files.readString(stateFile)) else CapacityState()
    private val startupFile = stateFile.resolveSibling("capacity-startup-state.json")
    private var startupState = if (Files.isRegularFile(startupFile)) Json.decodeFromString<CapacityStartupState>(Files.readString(startupFile)) else CapacityStartupState()
    private var startupDurable = true
    /** When each short Spot pool's work began waiting on its shortage; persisted in [stateFile]. */
    private var spotWaitingSince = state.spotWaitingSince
    /** Each Spot pool's instances as last seen, to tell a reclaim from a scale-in; persisted in [stateFile]. */
    private var reclaims = state.reclaims
    /** How long each pool's provider target has been away from its desired size; a restart starts the wait again. */
    private var scaler = ScalerWatch.State()
    private val pools = settings.pools.associateBy { it.id }
    private data class CachedNode(val index: Long, val node: JsonObject)
    private val nodeCache = mutableMapOf<String, CachedNode>()
    fun authorized(token: String): Boolean = java.security.MessageDigest.isEqual(Files.readString(tokenFile).trim().toByteArray(), token.toByteArray()) && token.length >= 32

    /**
     * Observe the providers' inventories, the Nomad nodes and the sessions waiting for capacity, decide each pool's
     * desired size ([CapacityPolicy]) and publish it. Each provider's inventory is judged on its own: a pool whose
     * inventory is stale holds the size it last had, so one slow provider neither blocks the others nor scales its own
     * pools down. With every inventory stale nothing is decided.
     */
    @Synchronized
    fun collect() {
        check(allowed()) { "capacity collection held" }
        val at = clock()
        val started = monotonic()
        val inventories = inventoryFiles.map { Json.decodeFromString<CapacityInventory>(Files.readString(it)) }
        require(inventories.isNotEmpty()) { "no provider inventory" }
        require(inventories.flatMap { it.pools }.toSet() == pools.keys)
        val (fresh, stale) = inventories.partition { at - it.observedAt in -CapacityWire.CLOCK_SKEW_MS..FRESH_MS }
        require(fresh.isNotEmpty()) { "provider inventory stale" }
        val stalePools = stale.flatMap { it.pools }.toSet()
        val instances = fresh.flatMap { it.instances }
        require(instances.all { it.pool in pools } && instances.map { it.pool to it.id }.distinct().size == instances.size)
        val classes = instances.map { pools.getValue(it.pool).nodeClass }.toSet()
        val nodes = nomadNodes(classes)
        val byInstance = CapacityObservation.latestNodesByInstance(nodes)
        // Only the sessions this decision reads: those owning the nodes' allocations, and those not yet stopped.
        val allocations = byInstance.values.associate { node -> node.id to nomad.nodeAllocations(node.id).map(CapacityObservation.AllocationView::of) }
        val byJob = store.execution.sessionsOfNomadJobs(allocations.values.flatten().map { it.job }).associateBy { it.nomadJobId }
        val (observed, idle) = CapacityObservation.observeNodes(instances, pools, byInstance, { node ->
            allocations[node] ?: nomad.nodeAllocations(node).map(CapacityObservation.AllocationView::of)
        }, byJob, state.idleSince, at)
        val registered = instances.filter { (pools.getValue(it.pool).nodeClass to it.id) in byInstance }.map(CapacityStartup::key).toSet()
        val ready = observed.filter { it.state == CapacityNodeState.READY }.map { it.id }.toSet()
        val retainedStartup = startupState.copy(
            everReady = startupState.everReady.filterKeys { it.substringBefore(':') in pools },
            retiring = startupState.retiring.filterKeys { it.substringBefore(':') in pools },
            failed = startupState.failed.filterKeys { it in pools },
        )
        val startup = CapacityStartup.observe(retainedStartup, instances, fresh.flatMap { it.pools }.toSet(), registered, ready, at)
        saveStartup(startup)
        val byCapacityId = instances.associateBy(CapacityStartup::key)
        val observations = observed.map { node ->
            val instance = byCapacityId.getValue(node.id)
            when {
                !instance.draining && node.state !in setOf(CapacityNodeState.READY, CapacityNodeState.DRAINING) &&
                    node.id in startup.retiring && node.id !in startup.everReady &&
                    (node.id !in registered || startup.retiring.getValue(node.id).authorized) -> node.copy(state = CapacityNodeState.REPLACING)
                !instance.draining && node.state != CapacityNodeState.DRAINING &&
                    node.id !in registered && CapacityStartup.expired(instance, at) -> node.copy(state = CapacityNodeState.UNAVAILABLE)
                else -> node
            }
        }
        // A job already seen active on a capacity node needs no per-job lookup; native sessions never need cloud capacity.
        val active = CapacityObservation.activeJobs(allocations.values.flatten())
        val activeJobsList = store.activeJobs()
        val activeJobsById = activeJobsList.associateBy { it.id }
        val unclaimedByJob = HashMap<Long, Int>()
        fun unclaimed(jobId: Long): Int = unclaimedByJob.getOrPut(jobId) { store.unclaimed(jobId) }
        val demands = store.execution.liveSessions().mapNotNull { s ->
            if (s.desired != Desired.RUN) return@mapNotNull null
            val job = activeJobsById[s.jobId] ?: return@mapNotNull null
            if (!job.status.isActive || job.paused || job.cancelRequested) return@mapNotNull null
            if (s.executionClass == ExecutionClass.SOLVE && unclaimed(s.jobId) == 0) return@mapNotNull null
            val placement = store.execution.placement(s.id)
            if (placement.native || placement.nodeClass == null) return@mapNotNull null
            if (s.nomadJobId in active || nomad.hasActiveAllocation(s.nomadJobId)) return@mapNotNull null
            val (budget, placementTags) = store.execution.manifestDemand(s.id)
            CapacityObservation.deriveDemand(s, budget, placement, job, settings, localTags, placementTags)
        }.filter { it.pool !in stalePools }
        val inventoryAge = fresh.maxOf { (at - it.observedAt).coerceAtLeast(0) }
        check(inventoryAge + (monotonic() - started) / 1_000_000 <= FRESH_MS) { "capacity collection exceeded freshness bound" }
        val blocked = startup.failed.filterValues { it.size >= CapacityStartup.MAX_REPLACEMENTS }.keys
        reclaims = SpotReclaims.observe(reclaims, settings.pools.filter { it.market == CapacityMarket.SPOT }.mapTo(hashSetOf()) { it.id } - stalePools,
            // The fresh inventory already removed departed instances from startup.retiring.
            instances, state.desired, retainedStartup.retiring.filterValues { it.authorized }.keys, at)
        val reclaimed = SpotReclaims.short(reclaims, at) - stalePools
        val short = SpotFallback.shortages(fresh, at) + reclaimed - stalePools
        // Work already moved to a pool's on-demand fallback still waits on that pool's shortage.
        val waitingJobs = settings.pools.associate { pool ->
            pool.id to demands.filter { it.pool == pool.id || pool.onDemandFallback != null && it.pool == pool.onDemandFallback }.map { it.job }.distinct().size
        }
        // A lease can outlive a pool or a reduction in its limit. Keep the original request in the store.
        val leases = store.capacityLeases.active(at).mapNotNull { lease ->
            pools[lease.pool]?.let { lease.copy(nodes = minOf(lease.nodes, it.maxNodes)) }
        }
        spotWaitingSince = SpotFallback.waitingSince(spotWaitingSince, short,
            waitingJobs.filterValues { it > 0 }.keys + leases.map { it.pool }, at)
        val fallbacks = SpotFallback.active(settings, fresh, at, waitingJobs, spotWaitingSince, reclaimed).filterValues { it !in stalePools }
        val unqueued = if (settings.pools.size <= 1 && settings.pools.none { it.idleUnqueuedMs != null }) emptySet()
            else CapacityObservation.unqueued(settings, activeJobsList, store.schedules.all(),
                unclaimed = ::unclaimed, poolCompatible = ::preparedMatchesPool)
        fun ready(pool: String) = observations.count { it.pool == pool && it.state == CapacityNodeState.READY }
        val effective = settings.copy(pools = settings.pools.map { pool -> when {
            pool.id in fallbacks -> pool.copy(warmNodes = minOf(pool.warmNodes, ready(pool.id)))
            pool.id in fallbacks.values -> pool.copy(warmNodes = maxOf(pool.warmNodes,
                settings.pools.single { fallbacks[it.id] == pool.id }.let { (it.warmNodes - ready(it.id)).coerceAtLeast(0) }))
            else -> pool
        } })
        val manual = leases.flatMap { lease -> fallbacks[lease.pool]?.let {
            val retained = minOf(lease.nodes, ready(lease.pool))
            listOf(lease.copy(nodes = retained), lease.copy(pool = it, nodes = lease.nodes - retained))
        } ?: listOf(lease) }
        // A stale pool holds its last target. Reserve both that capacity and any excess instances still
        // visible at the last observation, including terminating instances outside the target.
        val staleInstances = stale.flatMap { it.instances }.groupBy { it.pool }
        val counted = stalePools.associateWith { pool -> staleInstances[pool].orEmpty().count { it.countedInTarget } }
        val held = counted.mapValues { (pool, size) -> state.desired[pool] ?: size }
        val staleVcpusByPool = held.mapValues { (pool, target) ->
            val extra = (target - counted.getValue(pool)).coerceAtLeast(0)
            (staleInstances[pool].orEmpty().size.toLong() + extra) * pools.getValue(pool).vcpus
        }
        val reservedGroupVcpus = staleVcpusByPool.entries
            .mapNotNull { (pool, vcpus) -> pools.getValue(pool).quotaGroup?.let { it to vcpus } }
            .groupingBy { it.first }
            .fold(0L) { acc, (_, vcpus) -> acc + vcpus }
        val evaluated = CapacityPolicy.evaluate(effective, observations, demands, manual, state.history, at,
            growthBlocked = blocked + stalePools, launched = state.desired, unqueued = unqueued,
            reservedGroupVcpus = reservedGroupVcpus)
        val decision = evaluated.copy(desired = evaluated.desired + held)
        state = CapacityState(decision.history, idle.filterKeys { id -> id.substringBefore(':') in stalePools || observations.any { it.id == id } }, decision.desired,
            spotWaitingSince = spotWaitingSince, reclaims = reclaims)
        saveState()
        val unregisteredExpired = instances.filter { !it.draining && CapacityStartup.key(it) !in registered && CapacityStartup.expired(it, at) }
        val startupFailures = unregisteredExpired.groupBy { it.pool }.mapValues { (_, failed) ->
            val (lost, neverJoined) = failed.partition { CapacityStartup.key(it) in startup.everReady }
            buildList {
                if (neverJoined.isNotEmpty()) add("${neverJoined.size} instances exceeded Nomad registration grace; replacement pending")
                if (lost.isNotEmpty()) add("${lost.size} previously ready instances lost Nomad registration; awaiting provider retirement")
            }.joinToString("; ")
        } + blocked.associateWith { "startup replacement circuit open after ${CapacityStartup.MAX_REPLACEMENTS} distinct authorizations; review startup failure or register a healthy new worker" }
        scaler = ScalerWatch.observe(scaler, decision.desired, instances, pools.keys - stalePools, at)
        val stalled = ScalerWatch.stalled(scaler, at)
        if (ScalerWatch.restartDue(scaler, at)) requestScalerRestart(stalled.keys, at)
        // A provider's own account of a pool, and a startup failure, say more than the stall they cause.
        val failures = stalled + inventories.flatMap { it.failures.entries }.associate { it.toPair() } +
            stalePools.associateWith { "inventory stale: holding ${held[it]} nodes" } + startupFailures
        val observedByPool = observations.groupingBy { it.pool }.eachCount()
        val countedByPool = observations.filter { it.countedInTarget }.groupingBy { it.pool }.eachCount()
        val freshVcpusByPool = settings.pools.filter { it.id !in stalePools }.associate { pool ->
            val observedCount = observedByPool[pool.id] ?: 0
            val extraDesired = (decision.desired.getValue(pool.id) - (countedByPool[pool.id] ?: 0)).coerceAtLeast(0)
            pool.id to (observedCount.toLong() + extraDesired) * pool.vcpus
        }
        val spentByGroup = settings.quotaGroups.keys.associateWith { group ->
            settings.pools.filter { it.quotaGroup == group && it.id !in stalePools }
                .sumOf { freshVcpusByPool.getValue(it.id) } + (reservedGroupVcpus[group] ?: 0L)
        }
        val quotaLimitedPools = settings.pools.filter { pool ->
            val groupRemaining = pool.quotaGroup?.let { group ->
                settings.quotaGroups.getValue(group).toLong() - spentByGroup.getValue(group)
            } ?: Long.MAX_VALUE
            groupRemaining < pool.vcpus
        }.mapTo(hashSetOf()) { it.id }
        val snapshot = CapacitySnapshot(at - inventoryAge, inventoryAge, decision, observations, failures, settings.pools,
            spotFallbacks = fallbacks, spotShortages = short, quotaLimitedPools = quotaLimitedPools)
        val report = stateFile.resolveSibling("capacity-report.json")
        report.writeAtomically(Json.encodeToString(snapshot), durable = false)
        latest.set(Sample(snapshot, started - inventoryAge * 1_000_000))
    }

    /**
     * Ask the scaler's service to restart it, by creating the file it watches for; without one the stall is only
     * reported. Asking again waits [ScalerWatch.RESTART_EVERY_MS] whether or not the file could be written.
     */
    private fun requestScalerRestart(pools: Set<String>, at: Long) {
        scaler = scaler.copy(restartAt = at)
        val file = scalerRestartFile
        val outcome = if (file == null) "no scalerRestartFile is configured, so it is only reported" else try {
            Files.writeString(file, "$at\n")
            "asked its service to restart it"
        } catch (failure: java.io.IOException) {
            "cannot ask its service to restart it: ${failure.javaClass.simpleName}"
        }
        System.err.println("nomad capacity: the scaler is not applying the desired size of ${pools.sorted().joinToString()}; $outcome")
    }

    private fun preparedMatchesPool(jobId: Long, pool: CapacityPool): Boolean {
        val preparations = store.execution.acceptedPreparationSummaries(jobId)
        if (preparations.isEmpty()) return true
        val (manifest, manifestBundles) = store.execution.acceptedPreparationManifestSummary(jobId)
        val buildTarget = manifestBundles.firstOrNull()?.build?.preparation?.target
        if (buildTarget != null && !NodeTags.matches(NodeSelector(require = buildTarget.tags), pool.capabilities)) return false
        val matchesExisting = preparations.any { prep ->
            val planTags = prep.caseResources?.requiredTags.orEmpty()
            planTags.isEmpty() || NodeTags.matches(NodeSelector(require = planTags), pool.capabilities)
        }
        if (matchesExisting) return true
        if (buildTarget != null || !manifest.experiment.isBench || manifest.hasBenchReplay) return false
        val poolArch = when (pool.tags.singleOrNull { it.startsWith("arch:") }) {
            "arch:arm64" -> "arm64"
            "arch:x86_64" -> "amd64"
            else -> return false
        }
        val prepIter = ExecutionStore.platformPreparation("linux", poolArch)
        if (prepIter in store.execution.rejectedSupplementalPreparations(jobId)) return false
        val committedRequired = manifestBundles.flatMap { it.build?.requiredTags.orEmpty() }.toSet()
        if (committedRequired.isNotEmpty() && !NodeTags.matches(NodeSelector(require = committedRequired), pool.capabilities)) return false
        return manifest.arms.all { arm ->
            manifestBundles.any { it.commit == arm.sha && it.os == "linux" && it.arch == poolArch && it.build != null }
        }
    }

    /** Keep rare destructive-action history durable without adding a barrier to every capacity refresh. */
    private fun saveStartup(next: CapacityStartupState) {
        if (next == startupState && startupDurable) return
        startupState = next
        startupDurable = false
        Files.createDirectories(startupFile.parent)
        startupFile.writeAtomically(Json.encodeToString(next))
        FileChannel.open(startupFile.parent, READ).use { it.force(true) }
        startupDurable = true
    }

    private fun saveState() {
        Files.createDirectories(stateFile.parent)
        stateFile.writeAtomically(Json.encodeToString(state), durable = false)
    }

    /** The Nomad nodes of [classes], read whole only when they changed since the last read. */
    private fun nomadNodes(classes: Set<String>): List<JsonObject> {
        val briefs = if (classes.isEmpty()) emptyList() else nomad.nodes().filter {
            it["NodeClass"]?.jsonPrimitive?.content.let { nodeClass -> nodeClass == null || nodeClass in classes }
        }
        nodeCache.keys.retainAll(briefs.map { it.getValue("ID").jsonPrimitive.content }.toSet())
        return briefs.mapNotNull { brief ->
            val id = brief.getValue("ID").jsonPrimitive.content
            val index = brief["ModifyIndex"]?.jsonPrimitive?.longOrNull
            nodeCache[id]?.takeIf { index != null && it.index == index }?.node ?: nomad.node(id)?.also {
                if (index != null) nodeCache[id] = CachedNode(index, it)
            }
        }
    }
    fun snapshot(): CapacitySnapshot {
        check(allowed()) { "capacity held" }
        val sample = latest.get() ?: error("capacity not sampled")
        val age = (monotonic() - sample.nanos) / 1_000_000
        check(age in 0..FRESH_MS) { "capacity sample expired" }
        return sample.snapshot.copy(ageMs = age)
    }
    /** Only a fresh reconciliation may renew provider capacity. The provider verifies with its own clock. */
    @Synchronized
    fun grant(pool: String): CapacityGrant {
        val sample = snapshot()
        val definition = requireNotNull(pools[pool]) { "unknown capacity pool" }
        val candidates = startupState.retiring.filterKeys { id -> id.substringBefore(':') == pool && id !in startupState.everReady && sample.nodes.any { it.id == id } }
        // Bypass the node cache and revalidate server absence immediately before authorizing replacement.
        // A first join after this check is normal Spot-like loss: durable whole-row replacement retains its costs.
        val freshNodes = if (candidates.isEmpty()) emptyList() else nomad.nodes()
            .mapNotNull { brief -> nomad.node(brief.getValue("ID").jsonPrimitive.content) }
        val registered = candidates.values.filter { action -> freshNodes.any { CapacityStartup.registered(it, action.id) } }.map { it.id }.toSet()
        if (candidates.isNotEmpty()) {
            saveStartup(CapacityStartup.authorize(startupState, pool, registered))
        }
        val retirements = startupState.retiring.filterKeys { it in candidates }.values.filter { it.id !in registered }
        snapshot() // Slow/failed revalidation never authorizes an expired observation.
        val payload = buildJsonObject {
            put("schemaVersion", if (retirements.isEmpty()) CapacityWire.GRANT_SCHEMA_VERSION else CapacityWire.STARTUP_GRANT_SCHEMA_VERSION)
            put("pool", pool); put("maxNodes", definition.maxNodes)
            put("desired", sample.decision.desired.getValue(pool)); put("issuedAt", clock())
            put("nonce", java.util.UUID.randomUUID().toString())
            if (retirements.isNotEmpty()) putJsonArray("startupRetirements") {
                retirements.forEach { item -> add(buildJsonObject { put("id", item.id); put("launchedAt", item.launchedAt) }) }
            }
        }.toString().toByteArray(Charsets.UTF_8)
        val key = Files.readString(tokenFile).trim()
        require(key.toByteArray(Charsets.UTF_8).size >= 32) { "capacity key too short" }
        // The cloud functions verify it with the same code (lab-capacity's CapacityGrants).
        return Json.decodeFromJsonElement<CapacityGrant>(com.eignex.lab.cloud.CapacityGrants.sign(payload, key))
    }
    fun metrics(): String = snapshot().let { sample -> settings.pools.joinToString("\n", postfix = "\n") { p ->
        "${CapacityWire.DESIRED_METRIC}{pool=\"${p.id}\"} ${sample.decision.desired.getValue(p.id)}\nlab_capacity_sample_timestamp_seconds{pool=\"${p.id}\"} ${sample.generatedAt / 1000.0}"
    } }
    companion object { const val FRESH_MS = CapacityWire.FRESH_MS }
}
