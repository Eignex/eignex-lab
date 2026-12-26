package com.eignex.lab.capacity

import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

/**
 * Cloud admission, pending-session and bound-solve row-boundary priority, parallel to [NativePriority].
 *
 * A lower-priority job may not open or keep an unallocated cloud session on a node class while a higher-priority
 * active job has an unallocated cloud session competing for it: either targeting the same [nodeClass], or compatible
 * with that target's capabilities, market, platform, frozen target list and destination-specific budget. Bound cloud
 * solve sessions likewise yield at row boundaries via [allowsRow] once an unplaced competing session has waited
 * [yieldGraceMs], using a short-TTL [cacheMs] snapshot so worker claims stay cheap under large active queues. Once
 * higher-priority work has bound its sessions (or has no unclaimed rows left), lower-priority work may reuse warm
 * capacity or grow nodes.
 */
internal class CloudPriority(
    private val store: Store,
    private val targets: List<NomadQueueTarget> = emptyList(),
    private val activeNodeClasses: Set<String>? = null,
    private val yieldGraceMs: Long = 0L,
    private val cacheMs: Long = 0L,
    private val clock: () -> Long = System::currentTimeMillis,
    private val isPlaced: (String) -> Boolean = { false },
) {
    private val fallbackSettings by lazy {
        targets.takeIf { it.isNotEmpty() }?.let { NomadQueueSettings("default", "http://127.0.0.1", it) }
    }

    internal data class ManifestInfo(
        val manifest: ManifestSummary?,
        val bundles: List<BundleSummary>,
        val casesSummary: CasesSummary?,
    )

    internal class Snapshot(
        val pending: List<ExecutionStore.PendingCloudSession>,
        val active: List<Job>,
        loadSchedules: () -> List<Schedule>,
    ) {
        val byId: Map<Long, Job> = active.associateBy { it.id }
        val schedules by lazy(loadSchedules)
        val unclaimed = HashMap<Long, Int>()
        val recipes = HashMap<Long, NomadQueueSettings?>()
        val manifests = HashMap<Pair<String, Boolean>, ManifestInfo>()
        val jobsById = HashMap<Long, Job?>()
    }

    /** Open one pass-scoped snapshot reused across multiple [allows] evaluations in a queue admission pass. */
    internal fun openSnapshot(active: List<Job>, schedules: List<Schedule>): Snapshot? {
        val pending = store.execution.pendingCloudSessions()
        if (pending.isEmpty()) return null
        return Snapshot(pending, active) { schedules }
    }

    /** Whether job [id] may open or retain an unallocated cloud session on [nodeClass] now, reusing [snapshot]. */
    internal fun allows(id: Long, nodeClass: String?, snapshot: Snapshot?): Boolean {
        if (nodeClass == null || snapshot == null) return true
        return evaluate(id, nodeClass, snapshot)
    }

    private val cacheLock = Any()
    private var cachedRowAtMs: Long = 0L
    private var cachedRowSnapshot: Snapshot? = null

    /** Whether job [id] may open or retain an unallocated cloud session on [nodeClass] now. */
    fun allows(id: Long, nodeClass: String?): Boolean {
        if (nodeClass == null) return true
        val pending = store.execution.pendingCloudSessions()
        if (pending.isEmpty()) return true
        return evaluate(id, nodeClass, Snapshot(pending, store.activeJobs(), store.schedules::all))
    }

    /**
     * Whether a bound cloud solve session of job [id] on [nodeClass] may claim a new row now.
     *
     * Only unplaced competing sessions (`node == null` and not [isPlaced] by Nomad reconciliation) that have waited
     * at least [yieldGraceMs] trigger yielding, so sessions that Nomad already placed or that bind quickly to warm
     * nodes do not churn running workers.
     */
    fun allowsRow(id: Long, nodeClass: String?): Boolean {
        if (nodeClass == null) return true
        val snapshot = rowSnapshot() ?: return true
        return synchronized(snapshot) { evaluate(id, nodeClass, snapshot) }
    }

    private fun rowSnapshot(): Snapshot? {
        val now = clock()
        fun load(): Snapshot? {
            val pending = store.execution.pendingCloudSessions().filter {
                it.node == null && !isPlaced(it.id) && now - it.createdAt >= yieldGraceMs
            }
            if (pending.isEmpty()) return null
            return Snapshot(pending, store.activeJobs(), store.schedules::all)
        }
        if (cacheMs <= 0L) return load()
        synchronized(cacheLock) {
            val current = cachedRowSnapshot
            if (cachedRowAtMs != 0L && now - cachedRowAtMs in 0 until cacheMs) return current
            val next = load()
            cachedRowSnapshot = next
            cachedRowAtMs = now
            return next
        }
    }

    private fun evaluate(id: Long, nodeClass: String, snapshot: Snapshot): Boolean {
        val job = snapshot.byId[id]
            ?: snapshot.jobsById.getOrPut(id) { store.jobsByIds(listOf(id)).singleOrNull() }
            ?: return false
        return snapshot.pending.none { waiting ->
            val other = snapshot.byId[waiting.jobId] ?: return@none false
            if (other.id == job.id || other.priority <= job.priority) return@none false
            if (other.paused || other.cancelRequested) return@none false
            if (waiting.executionClass == ExecutionClass.SOLVE &&
                snapshot.unclaimed.getOrPut(other.id) { store.unclaimed(other.id) } == 0) return@none false
            if (activeNodeClasses != null && waiting.nodeClass !in activeNodeClasses) return@none false
            if (waiting.nodeClass == nodeClass) return@none true
            val recipe = snapshot.recipes.getOrPut(other.id) { store.execution.storedQueueRecipe(other.id) }
            val candidateTarget = (recipe?.targets ?: targets).firstOrNull { !it.native && it.template.nodeClass == nodeClass }
                ?: return@none false
            val policy = recipe ?: fallbackSettings ?: return@none false
            val spec = other.experiment
            if (spec.host == Experiments.LAB_HOST ||
                Placement.localOnly(spec, other.origin, Placement.cloudSchedule(other.origin, snapshot.schedules))) return@none false
            if (NodeTags.market(spec.nodeTags) != candidateTarget.market) return@none false
            val includeRowWidth = waiting.executionClass == ExecutionClass.SOLVE && spec.simultaneousArms
            val info = snapshot.manifests.getOrPut(waiting.id to includeRowWidth) {
                val manifest = runCatching { store.execution.manifestSummary(waiting.id) }.getOrNull()
                val bundles = manifest?.let { runCatching { store.execution.manifestBundles(it) }.getOrNull() }.orEmpty()
                val casesSummary = manifest?.let {
                    runCatching { store.execution.manifestCasesSummary(it, includeRowWidth = includeRowWidth) }.getOrNull()
                }
                ManifestInfo(manifest, bundles, casesSummary)
            }
            val manifest = info.manifest
            val bundles = info.bundles
            val casesSummary = info.casesSummary
            val selector = manifest?.let {
                if (it.preparationTimeoutSec == null) it.experiment.nodeTags
                else bundles.firstOrNull()?.build?.preparation?.selector(it.experiment.nodeTags) ?: it.experiment.nodeTags
            } ?: spec.nodeTags
            val required = (bundles.flatMap {
                it.build?.let { build -> build.preparation?.requiredTags ?: build.requiredTags }.orEmpty()
            } + casesSummary?.resources?.requiredTags.orEmpty()).toSet()
            if (!NodeTags.matches(selector, candidateTarget.capabilities) ||
                (required.isNotEmpty() && !NodeTags.matches(NodeSelector(require = required), candidateTarget.capabilities)) ||
                (bundles.isNotEmpty() &&
                    bundles.none { it.os == candidateTarget.os && it.arch == candidateTarget.arch })) return@none false
            if (waiting.executionClass != ExecutionClass.SOLVE) {
                val prepMemoryFloor = policy.preparationMemoryFloorMiB(bundles)
                val compatibleCloud = (recipe?.targets ?: targets).filter { target ->
                    !target.native &&
                        (activeNodeClasses == null || target.template.nodeClass in activeNodeClasses) &&
                        NodeTags.market(spec.nodeTags) == target.market &&
                        NodeTags.matches(selector, target.capabilities) &&
                        (required.isEmpty() || NodeTags.matches(NodeSelector(require = required), target.capabilities)) &&
                        (bundles.isEmpty() || bundles.any { it.os == target.os && it.arch == target.arch }) &&
                        policy.fitsPreparation(target)
                }
                policy.sizedPreparationTargets(compatibleCloud, prepMemoryFloor, bundles).any { it.template.nodeClass == nodeClass }
            } else {
                val minCases = if (!spec.simultaneousArms) 1 else casesSummary?.maxSimultaneousRowWidth ?: 1
                val caseCpus = casesSummary?.resources?.cpus ?: Experiments.caseCpus(spec)
                val minMemory = if (manifest != null) policy.solveBuildMemoryMiB(candidateTarget, bundles,
                    sessionCpuMillis = maxOf(Math.multiplyExact(policy.maxSessionVcpus, 1000), sessionCpuMillis(minCases, caseCpus))) else 0
                policy.solveBudgetForResources(candidateTarget, other, casesSummary?.resources, minCases = minCases, minMemoryMiB = minMemory) != null
            }
        }
    }
}
