package com.eignex.lab.nomad

import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
import kotlinx.serialization.json.*

/**
 * Steers pending Nomad jobs away from hourly-billed nodes that are inside their retirement window
 * ([CapacityPool.inBillingRetirementWindow]) using soft Nomad affinities on `meta.lab_capacity_id`.
 * Because affinities are soft, Nomad still schedules onto a near-rollover node when no fresher node has room,
 * while preferring fresher nodes whenever both fit so near-rollover nodes stay empty and retire cleanly.
 */
internal class NomadBillingAffinity(
    private val snapshot: () -> CapacitySnapshot?,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    fun apply(job: JsonObject): JsonObject {
        val placement = SessionPlacement.of(job)
        if (placement.native) return job
        val nodeClass = placement.nodeClass ?: return job
        val sample = snapshot()?.takeIf { it.healthy && it.ageMs in 0..CapacityCollector.FRESH_MS } ?: return job
        val pool = sample.pools.singleOrNull { it.nodeClass == nodeClass }
        val target = "${'$'}{meta.${CapacityWire.CAPACITY_ID_META}}"
        val billingAffinities = if (pool?.billingIncrementMs != null) {
            val at = nowMs()
            val prefix = "${pool.id}:"
            sample.nodes.asSequence()
                .filter { it.pool == pool.id && it.state == CapacityNodeState.READY && it.id.startsWith(prefix) && it.launchedAt != null }
                .filter { pool.inBillingRetirementWindow(it.launchedAt, at) }
                .map { it.id.removePrefix(prefix) }
                .distinct()
                .sorted()
                .map { capacityId ->
                    buildJsonObject {
                        put("LTarget", target)
                        put("Operand", "=")
                        put("RTarget", capacityId)
                        put("Weight", RETIREMENT_WINDOW_WEIGHT)
                    }
                }
                .toList()
        } else emptyList()

        val preserved = job["Affinities"]?.jsonArray.orEmpty().map { it.jsonObject }.filterNot {
            it["LTarget"]?.jsonPrimitive?.content == target
        }
        val combined = preserved + billingAffinities
        val updated = LinkedHashMap(job)
        if (combined.isNotEmpty()) updated["Affinities"] = JsonArray(combined)
        else updated.remove("Affinities")
        return JsonObject(updated)
    }

    companion object {
        const val RETIREMENT_WINDOW_WEIGHT = -100
    }
}
