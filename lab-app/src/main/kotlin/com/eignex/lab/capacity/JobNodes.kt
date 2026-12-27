package com.eignex.lab.capacity

import com.eignex.lab.analysis.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

internal data class JobNode(
    val id: String,
    val name: String,
    val profile: String?,
    val local: Boolean,
    val anchor: String?,
    val fullName: String? = null,
    val slots: Int = 0,
    val executing: Int = 0,
)

/** Shortens verbose cloud instance identifiers (such as GCP resource paths) for UI display. */
internal fun compactNodeName(id: String, pool: String? = null): String {
    val colon = id.indexOf(':')
    val prefix = if (colon > 0) id.substring(0, colon) else pool
    val raw = if (colon > 0) id.substring(colon + 1) else id
    if ("/instances/" in raw) {
        val instance = raw.substringAfterLast("/instances/")
        val stripped =
            prefix?.let {
                instance.removePrefix("lab-$it-").removePrefix("$it-")
            } ?: instance
        val suffix = MIG_INSTANCE_SUFFIX.matchEntire(stripped)?.groupValues?.get(1) ?: stripped
        return if (!prefix.isNullOrBlank()) "$prefix · $suffix" else suffix
    }
    if (raw.startsWith("oci/")) {
        val instance = raw.removePrefix("oci/")
        val suffix = instance.substringAfterLast('.').takeLast(8).ifEmpty { instance.takeLast(8) }
        return if (!prefix.isNullOrBlank()) "$prefix · $suffix" else "oci · $suffix"
    }
    if (raw.startsWith("hetzner/")) {
        val suffix = raw.removePrefix("hetzner/")
        if (suffix.isNotEmpty()) return if (!prefix.isNullOrBlank()) "$prefix · $suffix" else raw
    }
    return id
}

private val MIG_INSTANCE_SUFFIX = Regex("[0-9a-f]{8}-([a-z0-9]{4,8})")

/** Durable RUNNING means the experiment has started; it need not currently have a worker. */
internal fun jobActivity(job: Job, nodes: List<JobNode>): String? = when {
    job.backend != Backend.NOMAD || job.status != Status.RUNNING || job.experiment.isAnalysis == true || job.paused || job.cancelRequested -> null
    job.total > 0 && job.done == job.total -> "CHECKING"
    nodes.isEmpty() -> "WAITING"
    !job.setupDone -> "PREPARING"
    else -> null
}

/** Resolve active bindings from local state without making Nomad requests on the page's refresh path. */
internal fun jobNodes(
    status: StatusSettings,
    store: Store,
    jobs: Collection<Long>,
    /** The capacity settings, from the API's cache ([ApiServices.capacitySettings]); read from their file when not given. */
    settings: CapacitySettings? = runCatching { status.capacitySettings?.let { CapacitySettings.read(it) } }.getOrNull(),
): Map<Long, List<JobNode>> {
    if (jobs.isEmpty()) return emptyMap()
    val snapshot = readCapacityReport(status.paths.capacityReport)
    val allocations = snapshot?.nodes.orEmpty().flatMap { node -> node.reservations.map { it.id to node } }.toMap()
    val pools = (settings?.pools ?: snapshot?.pools).orEmpty()
    return store.execution.runningNodes(jobs).mapValues { (_, nodes) ->
        nodes.groupBy { it.id }.values.map { sessions ->
            val node = sessions.first()
            val capacity = sessions.firstNotNullOfOrNull { it.allocation?.let(allocations::get) }
            val pool = pools.singleOrNull { it.id == capacity?.pool || it.nodeClass == node.nodeClass }
            val display = when {
                node.local -> "native · ${node.id.take(8)}"
                capacity != null -> compactNodeName(capacity.id, capacity.pool)
                else -> "${node.nodeClass ?: "node"} · ${node.id.take(8)}"
            }
            val full = capacity?.id?.takeIf { !node.local && it != display }
            JobNode(node.id, display, if (node.local) NodeTags.hardwareProfile(status.local.tags) else pool?.let { NodeTags.hardwareProfile(it.tags) },
                node.local, if (node.local) "local-node" else capacity?.let { "node-${it.id}" }, full,
                sessions.sumOf { it.solveSlots }, sessions.sumOf { it.executing })
        }.sortedWith(compareBy<JobNode> { !it.local }.thenBy { it.name })
    }
}
