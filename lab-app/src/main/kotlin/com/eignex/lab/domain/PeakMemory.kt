package com.eignex.lab.domain

import kotlinx.serialization.Serializable

/**
 * The peak resident memory of a job's case processes, from each record's `labExecution.resources.maxRssKiB`
 * ([com.eignex.lab.worker.ComparisonExecution]): how many of its [cases] were [measured], and the nearest-rank median,
 * 95th percentile and maximum of those, in MiB rounded up; null when none was. [arms] has the same for each arm's cases.
 */
@Serializable
data class PeakMemory(val cases: Int, val measured: Int, val p50MiB: Long? = null, val p95MiB: Long? = null, val maxMiB: Long? = null,
                      val arms: Map<String, PeakMemory> = emptyMap()) {
    companion object {
        /** From each case's arm label and its peak in KiB, null when it was not measured. */
        fun of(cases: List<Pair<String, Long?>>): PeakMemory =
            summary(cases.map { it.second }, cases.groupBy({ it.first }, { it.second }).mapValues { (_, peaks) -> summary(peaks) })

        private fun summary(peaks: List<Long?>, arms: Map<String, PeakMemory> = emptyMap()): PeakMemory {
            val sorted = peaks.filterNotNull().sorted()
            fun mib(kib: Long) = (kib + 1023) / 1024
            fun rank(quantile: Double) = if (sorted.isEmpty()) null
                else mib(sorted[(Math.ceil(quantile * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)])
            return PeakMemory(peaks.size, sorted.size, rank(.5), rank(.95), sorted.lastOrNull()?.let(::mib), arms)
        }
    }
}
