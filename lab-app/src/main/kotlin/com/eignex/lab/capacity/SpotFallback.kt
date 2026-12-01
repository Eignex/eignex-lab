package com.eignex.lab.capacity

import com.eignex.lab.domain.*

/** Only a recent, explicit capacity shortage changes purchasing policy; quotas and configuration errors do not. */
internal object SpotFallback {
    const val RETRY_SPOT_MS = 10 * 60_000L

    /** The pools whose provider reported unavailable Spot capacity within [RETRY_SPOT_MS], with or without a fallback. */
    fun shortages(fresh: List<CapacityInventory>, at: Long): Set<String> =
        fresh.flatMap { it.capacityErrors.entries }.associate { it.toPair() }
            .filterValues { it.code == "UnfulfillableCapacity" && at - it.at in 0..RETRY_SPOT_MS }.keys

    /**
     * The short Spot pools that buy their on-demand fallback now. On-demand costs several times Spot, so a shortage
     * alone does not buy it: the pool's work must have waited on the shortage since [waitingSince] for
     * [CapacityPool.onDemandAfterMs], so that nothing waits for Spot indefinitely, or for the shorter
     * [CapacityPool.onDemandBacklogMs] with [waitingJobs] of at least [CapacityPool.onDemandAfterJobs] distinct jobs
     * behind it. A pool without a waiting time has waited for none.
     */
    fun active(settings: CapacitySettings, fresh: List<CapacityInventory>, at: Long, waitingJobs: Map<String, Int> = emptyMap(),
               waitingSince: Map<String, Long> = emptyMap()): Map<String, String> {
        val short = shortages(fresh, at)
        return settings.pools.mapNotNull { pool ->
            val target = pool.onDemandFallback ?: return@mapNotNull null
            val waited = at - (waitingSince[pool.id] ?: at)
            (pool.id to target).takeIf { pool.id in short && (waited >= pool.onDemandAfterMs ||
                waited >= pool.onDemandBacklogMs && (waitingJobs[pool.id] ?: 0) >= pool.onDemandAfterJobs) }
        }.toMap()
    }

    /**
     * When each short pool's unmet work began waiting on its shortage: [previous] carried over while the pool stays in
     * [short] and [needed], [at] for a pool that starts now, and nothing once the shortage or the need ends.
     */
    fun waitingSince(previous: Map<String, Long>, short: Set<String>, needed: Set<String>, at: Long): Map<String, Long> =
        short.intersect(needed).associateWith { previous[it]?.takeIf { since -> since <= at } ?: at }
}
