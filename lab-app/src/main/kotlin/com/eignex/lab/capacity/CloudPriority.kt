package com.eignex.lab.capacity

import com.eignex.lab.bench.BenchPlan
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

/**
 * Cloud admission and pending-session priority, parallel to [NativePriority].
 *
 * A lower-priority job may not open or keep an unallocated cloud session on a node class while a higher-priority
 * active job has an unallocated cloud session competing for it: either targeting the same [nodeClass], or compatible
 * with that target's capabilities, market, platform, frozen target list and destination-specific budget. Once
 * higher-priority work has bound its sessions (or has no unclaimed rows left), lower-priority work may reuse warm
 * capacity or grow nodes.
 */
internal class CloudPriority(
    private val store: Store,
    private val targets: List<NomadQueueTarget> = emptyList(),
    private val activeNodeClasses: Set<String>? = null,
) {
    private val fallbackSettings by lazy {
        targets.takeIf { it.isNotEmpty() }?.let { NomadQueueSettings("default", "http://127.0.0.1", it) }
    }

    /** Whether job [id] may open or retain an unallocated cloud session on [nodeClass] now. */
    fun allows(id: Long, nodeClass: String?): Boolean {
        if (nodeClass == null) return true
        val active = store.active(withCommands = false)
        val job = active.firstOrNull { it.id == id } ?: store.jobsByIds(listOf(id)).singleOrNull() ?: return false
        val byId = active.associateBy { it.id }
        val pending = store.execution.pendingCloudSessions()
        if (pending.isEmpty()) return true
        val schedules by lazy { store.schedules.all() }
        val unclaimed = HashMap<Long, Int>()
        val recipes = HashMap<Long, NomadQueueSettings?>()
        return pending.none { waiting ->
            val other = byId[waiting.jobId] ?: return@none false
            if (other.id == job.id || other.priority <= job.priority) return@none false
            if (other.paused || other.cancelRequested || other.preparedAdmissionHold != null) return@none false
            if (waiting.executionClass == ExecutionClass.SOLVE &&
                unclaimed.getOrPut(other.id) { store.unclaimed(other.id) } == 0) return@none false
            if (activeNodeClasses != null && waiting.nodeClass !in activeNodeClasses) return@none false
            if (waiting.nodeClass == nodeClass) return@none true
            val recipe = recipes.getOrPut(other.id) { store.execution.storedQueueRecipe(other.id) }
            val candidateTarget = (recipe?.targets ?: targets).firstOrNull { !it.native && it.template.nodeClass == nodeClass }
                ?: return@none false
            val policy = recipe ?: fallbackSettings ?: return@none false
            val spec = other.experiment
            if (spec.host == Experiments.LAB_HOST ||
                Placement.localOnly(spec, other.origin, Placement.cloudSchedule(other.origin, schedules))) return@none false
            if (NodeTags.market(spec.nodeTags) != candidateTarget.market) return@none false
            val manifest = runCatching { store.execution.manifest(waiting.id) }.getOrNull()
            val selector = manifest?.placementTags ?: spec.nodeTags
            val required = (manifest?.bundles.orEmpty().flatMap {
                it.build?.let { build -> build.preparation?.requiredTags ?: build.requiredTags }.orEmpty()
            } + manifest?.cases.orEmpty().flatMap {
                (it.executionCase ?: it.problem.benchCase)?.resources?.requiredTags.orEmpty()
            }).toSet()
            if (!NodeTags.matches(selector, candidateTarget.capabilities) ||
                (required.isNotEmpty() && !NodeTags.matches(NodeSelector(require = required), candidateTarget.capabilities)) ||
                (manifest != null && manifest.bundles.isNotEmpty() &&
                    manifest.bundles.none { it.os == candidateTarget.os && it.arch == candidateTarget.arch })) return@none false
            if (waiting.executionClass != ExecutionClass.SOLVE) {
                val bundles = manifest?.bundles.orEmpty()
                val prepMemoryFloor = policy.preparationMemoryFloorMiB(bundles)
                val compatibleCloud = (recipe?.targets ?: targets).filter { target ->
                    !target.native &&
                        (activeNodeClasses == null || target.template.nodeClass in activeNodeClasses) &&
                        NodeTags.market(spec.nodeTags) == target.market &&
                        NodeTags.matches(selector, target.capabilities) &&
                        (required.isEmpty() || NodeTags.matches(NodeSelector(require = required), target.capabilities)) &&
                        (bundles.isEmpty() || bundles.any { it.os == target.os && it.arch == target.arch }) &&
                        target.template.budget.cpuMillis >= policy.preparationBudget.cpuMillis &&
                        target.template.budget.memoryMiB >= policy.preparationBudget.memoryMiB
                }
                policy.sizedPreparationTargets(other, compatibleCloud, prepMemoryFloor, bundles).any { it.template.nodeClass == nodeClass }
            } else {
                val minCases = if (!spec.simultaneousArms) 1 else manifest?.cases.orEmpty()
                    .groupingBy { Triple(it.problem, it.seed, it.repeat) }.eachCount().values.maxOrNull() ?: 1
                val benchCases = manifest?.cases.orEmpty().mapNotNull { it.executionCase ?: it.problem.benchCase }
                // A manifest expands the same case across seeds, repetitions and arms. Keep every resource request.
                val plan = benchCases.takeIf { it.isNotEmpty() }?.let { cases ->
                    BenchPlan(cases.mapIndexed { index, case -> case.copy(id = index.toString()) })
                }
                val minMemory = manifest?.let { policy.solveBuildMemoryMiB(candidateTarget, other, it.bundles) } ?: 0
                policy.solveBudget(candidateTarget, other, plan, minCases = minCases, minMemoryMiB = minMemory) != null
            }
        }
    }
}
