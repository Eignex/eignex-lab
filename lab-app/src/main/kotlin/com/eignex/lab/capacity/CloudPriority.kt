package com.eignex.lab.capacity

import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

/**
 * Cloud admission and pending-session priority, parallel to [NativePriority].
 *
 * A lower-priority job may not open or keep an unallocated cloud session on a node class while a higher-priority
 * active job has an unallocated cloud session competing for it: either targeting the same [nodeClass], or compatible
 * with that target's capabilities, market, platform and budget. Once higher-priority work has bound its sessions (or
 * has no unclaimed rows left), lower-priority work may reuse warm capacity or grow nodes.
 */
internal class CloudPriority(
    private val store: Store,
    private val targets: List<NomadQueueTarget> = emptyList(),
    private val activeNodeClasses: Set<String>? = null,
) {
    /** Whether job [id] may open or retain an unallocated cloud session on [nodeClass] now. */
    fun allows(id: Long, nodeClass: String?): Boolean {
        if (nodeClass == null) return true
        val active = store.active(withCommands = false)
        val job = active.firstOrNull { it.id == id } ?: store.jobsByIds(listOf(id)).singleOrNull() ?: return false
        val byId = active.associateBy { it.id }
        val pending = store.execution.pendingCloudSessions()
        if (pending.isEmpty()) return true
        val target = targets.firstOrNull { !it.native && it.template.nodeClass == nodeClass }
        val schedules by lazy { store.schedules.all() }
        val unclaimed = HashMap<Long, Int>()
        return pending.none { waiting ->
            val other = byId[waiting.jobId] ?: return@none false
            if (other.id == job.id || other.priority <= job.priority) return@none false
            if (other.paused || other.cancelRequested || other.preparedAdmissionHold != null) return@none false
            if (waiting.executionClass == ExecutionClass.SOLVE &&
                unclaimed.getOrPut(other.id) { store.unclaimed(other.id) } == 0) return@none false
            if (activeNodeClasses != null && waiting.nodeClass !in activeNodeClasses) return@none false
            if (waiting.nodeClass == nodeClass) return@none true
            if (target == null) return@none false
            val spec = other.experiment
            if (spec.host == Experiments.LAB_HOST ||
                Placement.localOnly(spec, other.origin, Placement.cloudSchedule(other.origin, schedules))) return@none false
            if (NodeTags.market(spec.nodeTags) != target.market) return@none false
            if (waiting.budget.cpuMillis > target.template.budget.cpuMillis ||
                waiting.budget.memoryMiB > target.template.budget.memoryMiB) return@none false
            val manifest = runCatching { store.execution.manifest(waiting.id) }.getOrNull()
            val selector = manifest?.placementTags ?: spec.nodeTags
            val required = (manifest?.bundles.orEmpty().flatMap {
                it.build?.let { build -> build.preparation?.requiredTags ?: build.requiredTags }.orEmpty()
            } + manifest?.cases.orEmpty().flatMap {
                (it.executionCase ?: it.problem.benchCase)?.resources?.requiredTags.orEmpty()
            }).toSet()
            NodeTags.matches(selector, target.capabilities) &&
                (required.isEmpty() || NodeTags.matches(NodeSelector(require = required), target.capabilities)) &&
                (manifest == null || manifest.bundles.isEmpty() || manifest.bundles.any { it.os == target.os && it.arch == target.arch })
        }
    }
}
