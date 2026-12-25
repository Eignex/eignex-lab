package com.eignex.lab.domain

import com.eignex.lab.bench.*

/** What the lab reads off a bench's planned cases, wherever the plan came from. */
object BenchCases {
    /** The identity a case is compared under across arms and revisions. */
    fun key(case: BenchCase): String = case.attributes["comparisonKey"] ?: case.id

    /** The most any case of [plan] asks for, once each case's own request is checked. */
    fun resources(plan: BenchPlan): BenchResources {
        require(plan.cases.isNotEmpty()) { "bench selection matched no cases" }
        return resourcesOf(plan.cases.asSequence().map { it.id to it.resources })
    }

    /** Aggregate and validate per-case resource requests without holding full [BenchCase] payloads. */
    internal fun resourcesOf(cases: Sequence<Pair<String, BenchResources>>): BenchResources {
        var any = false
        var maxCpus = 1
        var maxMemory = 0L
        var maxTimeout = 0L
        val requiredTags = LinkedHashSet<String>()
        for ((id, res) in cases) {
            require(res.cpus in 1..1024 && res.memoryMiB <= Int.MAX_VALUE && res.timeoutSeconds <= 604800) {
                "bench case $id asks for ${res.cpus} cpus, ${res.memoryMiB} MiB and ${res.timeoutSeconds} s: " +
                    "cpus must be 1 to 1024 and the timeout at most 604800 s"
            }
            NodeTags.validate(NodeSelector(require = res.requiredTags))
            if (!any) {
                any = true
                maxCpus = res.cpus
                maxMemory = res.memoryMiB
                maxTimeout = res.timeoutSeconds
            } else {
                if (res.cpus > maxCpus) maxCpus = res.cpus
                if (res.memoryMiB > maxMemory) maxMemory = res.memoryMiB
                if (res.timeoutSeconds > maxTimeout) maxTimeout = res.timeoutSeconds
            }
            requiredTags.addAll(res.requiredTags)
        }
        require(any) { "bench selection matched no cases" }
        return BenchResources(maxCpus, maxMemory, maxTimeout, requiredTags)
    }

    internal fun resourcesOrNull(cases: Sequence<Pair<String, BenchResources>>): BenchResources? {
        val iterator = cases.iterator()
        if (!iterator.hasNext()) return null
        return resourcesOf(iterator.asSequence())
    }
}
