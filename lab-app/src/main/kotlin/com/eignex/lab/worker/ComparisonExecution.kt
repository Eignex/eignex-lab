package com.eignex.lab.worker

import kotlinx.serialization.json.*

/** Accepted worker observations, separate from repository-reported controls and changing resource counters. */
internal object ComparisonExecution {
    fun record(text: String?, observation: ResourceObservation?, receipt: String?, release: String): String? {
        val record = text?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return text
        // Provenance belongs to the accepted attempt, independent of the adapter's result schema.
        val clean = record - setOf("labExecution", "labAdapterResources")
        if (observation == null || receipt == null) return JsonObject(clean).toString()
        val frame = buildJsonObject {
            put("enforcement", observation.enforcement)
            put("budget", buildJsonObject {
                put("cpuMillis", observation.budget.cpuMillis)
                put("memoryMiB", observation.budget.memoryMiB)
                put("parallel", observation.budget.parallel)
            })
            observation.cpuMax?.let { put("cpuMax", it) }
            observation.memoryMax?.let { put("memoryMax", it) }
            observation.cpuIdentity?.let { put("cpuIdentity", it) }
            observation.iterationParallel?.let { put("iterationParallel", it) }
            observation.iterationCases?.let { put("iterationCases", it) }
            put("javaVersion", observation.javaVersion)
            put("os", observation.os)
            put("arch", observation.arch)
            put("release", release)
        }
        return JsonObject(clean + ("labExecution" to buildJsonObject {
            put("policy", "worker-receipt-v1")
            put("receiptSha256", receipt)
            put("frame", frame)
        })).toString()
    }
}
