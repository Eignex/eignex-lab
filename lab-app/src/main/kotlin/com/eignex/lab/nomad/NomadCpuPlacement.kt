package com.eignex.lab.nomad

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*

import kotlinx.serialization.json.*

/** Infrastructure placement may change CPU frequency without changing a session's vCPU budget or frozen inputs. */
internal class NomadCpuPlacement(private val nomad: NomadControl, private val nanoTime: () -> Long = System::nanoTime) {
    /** A Nomad node as calibration sees it: its class, CPU, and the CPU (MHz) and memory (MiB) still free on it. */
    internal data class Node(val id: String, val nodeClass: String, val capacity: NomadCpuCapacity,
                             val freeCpu: Long, val freeMemory: Long, val capacityId: String? = null,
                             val jobs: Set<String> = emptySet())
    private data class Snapshot(val sampledAt: Long, val nodes: List<Node>)
    @Volatile private var cached = Snapshot(Long.MIN_VALUE, emptyList())
    private val refreshLock = Any()

    fun hasCapacity(template: NomadBatchJob, budget: ResourceBudget): Boolean =
        fittingCapacityIds(template, budget).isNotEmpty()

    /** Whether [nomadJobId] already has a pending/running/unknown allocation on a ready node in the latest sample. */
    fun isPlacedOnReadyNode(nomadJobId: String): Boolean =
        currentNodes().any { nomadJobId in it.jobs }

    /** Capacity IDs (`meta.lab_capacity_id`, or null when unset) of ready nodes with enough free CPU and memory for [budget]. */
    fun fittingCapacityIds(template: NomadBatchJob, budget: ResourceBudget): List<String?> =
        currentNodes().filter { it.nodeClass == template.nodeClass && it.capacity.logicalCpus == template.cpuCapacity.logicalCpus &&
            it.id !in template.excludedNodes && it.freeCpu >= budget.nomadCpuMHz(it.capacity) && it.freeMemory >= budget.memoryMiB }
            .map { it.capacityId }

    /**
     * What each ready node [template] could be placed on has free, as last sampled: thousandths of a logical vCPU and
     * MiB. Placed allocations, pending ones included, already hold theirs.
     */
    fun idle(template: NomadBatchJob): List<Pair<Long, Long>> =
        currentNodes().filter { it.nodeClass == template.nodeClass && it.capacity.logicalCpus == template.cpuCapacity.logicalCpus &&
            it.id !in template.excludedNodes }.map { node ->
            val maxCpuMillis = node.capacity.logicalCpus * 1000L
            val freeCpuMillis = if (node.freeCpu <= 0L) 0L else
                (((node.freeCpu + 1L) * maxCpuMillis - 1L) / node.capacity.usableMHz).coerceAtMost(maxCpuMillis)
            freeCpuMillis to node.freeMemory.coerceAtLeast(0)
        }

    /**
     * Deduct a newly admitted cloud session locally from the best-fitting cached warm node so burst admission within
     * the 10-second sample window does not overcommit one warm node before Nomad reports the pending allocation.
     */
    fun recordPending(nodeClass: String, logicalCpus: Int, excludedNodes: Set<String>, budget: ResourceBudget) = synchronized(refreshLock) {
        val current = cached
        if (current.sampledAt == Long.MIN_VALUE || current.nodes.isEmpty()) return@synchronized
        val index = current.nodes.withIndex()
            .filter { (_, n) ->
                n.nodeClass == nodeClass && n.capacity.logicalCpus == logicalCpus &&
                    n.id !in excludedNodes &&
                    n.freeCpu >= budget.nomadCpuMHz(n.capacity) && n.freeMemory >= budget.memoryMiB
            }
            .minByOrNull { (_, n) -> n.freeCpu - budget.nomadCpuMHz(n.capacity) }
            ?.index ?: return@synchronized
        val node = current.nodes[index]
        val updated = current.nodes.toMutableList()
        updated[index] = node.copy(
            freeCpu = (node.freeCpu - budget.nomadCpuMHz(node.capacity)).coerceAtLeast(0L),
            freeMemory = (node.freeMemory - budget.memoryMiB).coerceAtLeast(0L),
        )
        cached = current.copy(nodes = updated)
    }

    private fun currentNodes(): List<Node> {
        val at = nanoTime()
        val fast = cached
        if (fast.sampledAt != Long.MIN_VALUE && at - fast.sampledAt < 10_000_000_000L) return fast.nodes
        return synchronized(refreshLock) {
            val now = nanoTime()
            val cur = cached
            if (cur.sampledAt != Long.MIN_VALUE && now - cur.sampledAt < 10_000_000_000L) return@synchronized cur.nodes
            val fresh = sample()
            cached = Snapshot(now, fresh)
            fresh
        }
    }

    /** [job] calibrated ([calibrate]) against the nodes as last sampled, at most ten seconds ago. */
    fun calibrate(job: JsonObject, budget: ResourceBudget): JsonObject = calibrate(job, budget, currentNodes())

    internal companion object {
        /**
         * [job], a hard-quota worker of [budget], asking for the CPU of a node among [nodes] it would fit on: the nodes
         * of its class may run at another frequency than its constraints say, and Nomad counts CPU in MHz. The job as it
         * is when it fits as it is, or no node of its class fits better. Pure: [nodes] are what the caller sampled.
         */
        fun calibrate(job: JsonObject, budget: ResourceBudget, nodes: List<Node>): JsonObject {
            val placement = SessionPlacement.of(job)
            val cloud = placement.pool as? WorkerPool.Cloud ?: return job
            val constraints = job.getValue("Constraints").jsonArray.map { it.jsonObject }
            val nodeClass = placement.nodeClass ?: return job
            val capacity = placement.cpuCapacity ?: return job
            val excluded = cloud.excludedNodes
            val candidates = nodes.filter { it.nodeClass == nodeClass && it.capacity.logicalCpus == capacity.logicalCpus && it.id !in excluded }
            val fitting = candidates.filter { it.freeCpu >= budget.nomadCpuMHz(it.capacity) && it.freeMemory >= budget.memoryMiB }
            if (fitting.any { it.capacity == capacity }) return job
            val selected = fitting.minByOrNull { it.freeCpu - budget.nomadCpuMHz(it.capacity) }
                ?: if (candidates.any { it.capacity == capacity }) return job else candidates.minByOrNull { it.capacity.usableMHz }
                ?: return job
            if (selected.capacity == capacity) return job
            val groups = job.getValue("TaskGroups").jsonArray.map { group ->
                val tasks = group.jsonObject.getValue("Tasks").jsonArray.map { task ->
                    val resources = task.jsonObject.getValue("Resources").jsonObject
                    require(resources.getValue("CPU").jsonPrimitive.int == budget.nomadCpuMHz(capacity))
                    JsonObject(task.jsonObject + ("Resources" to JsonObject(resources + ("CPU" to JsonPrimitive(budget.nomadCpuMHz(selected.capacity))))))
                }
                JsonObject(group.jsonObject + ("Tasks" to JsonArray(tasks)))
            }
            return JsonObject(job + mapOf("TaskGroups" to JsonArray(groups), "Constraints" to JsonArray(constraints.map {
                if (it["LTarget"]?.jsonPrimitive?.content == "${'$'}{attr.cpu.usablecompute}")
                    JsonObject(it + ("RTarget" to JsonPrimitive(selected.capacity.usableMHz.toString()))) else it
            })))
        }
    }

    private fun sample(): List<Node> = nomad.nodes().filter {
        it["Status"]?.jsonPrimitive?.content == "ready" && it["SchedulingEligibility"]?.jsonPrimitive?.content != "ineligible"
    }.mapNotNull { brief ->
        val id = brief.getValue("ID").jsonPrimitive.content
        val node = nomad.node(id) ?: return@mapNotNull null
        if (node["Status"]?.jsonPrimitive?.content != "ready" || node["SchedulingEligibility"]?.jsonPrimitive?.content == "ineligible" ||
            node["Drain"]?.jsonPrimitive?.booleanOrNull == true || node["DrainStrategy"]?.let { it != JsonNull } == true) return@mapNotNull null
        val attrs = node["Attributes"]?.jsonObject ?: return@mapNotNull null
        if (attrs["kernel.name"]?.jsonPrimitive?.content != "linux") return@mapNotNull null
        val mhz = attrs["cpu.usablecompute"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
        val cores = attrs["cpu.numcores"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
        val allocations = nomad.nodeAllocations(id).filter { it["ClientStatus"]?.jsonPrimitive?.content in setOf("pending", "running", "unknown") }
        val tasks = allocations.flatMap {
            ((it["AllocatedResources"] as? JsonObject)?.get("Tasks") as? JsonObject)?.values
                ?.map { value -> value as? JsonObject ?: return@mapNotNull null } ?: return@mapNotNull null
        }
        fun memory(resources: JsonObject?) = ((resources?.get("Memory") as? JsonObject)?.get("MemoryMB") as? JsonPrimitive)?.longOrNull ?: 0
        val cpu = tasks.sumOf { ((it["Cpu"] as? JsonObject)?.get("CpuShares") as? JsonPrimitive)?.longOrNull ?: mhz.toLong() }
        val freeMemory = memory(node["NodeResources"] as? JsonObject) - memory(node["ReservedResources"] as? JsonObject) - tasks.sumOf(::memory)
        val capacityId = (node["Meta"] as? JsonObject)?.get(CapacityWire.CAPACITY_ID_META)?.jsonPrimitive?.content
        val jobs = allocations.mapNotNull { it["JobID"]?.jsonPrimitive?.content }.toSet()
        Node(id, node.getValue("NodeClass").jsonPrimitive.content, NomadCpuCapacity(mhz, cores), mhz.toLong() - cpu, freeMemory, capacityId, jobs)
    }
}
