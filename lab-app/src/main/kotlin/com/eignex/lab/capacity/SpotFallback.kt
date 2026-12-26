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
     * behind it. A pool without a waiting time has waited for none. The [reclaimed] pools, whose running Spot instances
     * the provider took back ([SpotReclaims]), are short like those it could not launch in.
     */
    fun active(settings: CapacitySettings, fresh: List<CapacityInventory>, at: Long, waitingJobs: Map<String, Int> = emptyMap(),
               waitingSince: Map<String, Long> = emptyMap(), reclaimed: Set<String> = emptySet()): Map<String, String> {
        val short = shortages(fresh, at) + reclaimed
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

/**
 * Spot instances the provider took back. A reclaim is a shortage as much as a failed launch is: the pool's next
 * instance is likely to go the same way, so its work should move to another pool for [SpotFallback.RETRY_SPOT_MS].
 * The provider's inventory does not say why an instance left, so a reclaim is inferred: a real, counted instance of a
 * Spot pool is gone or terminating although the coordinator has not wanted fewer nodes of the pool within
 * [SHRINK_GRACE_MS] and did not retire it at startup. Pure; no I/O.
 */
internal object SpotReclaims {
    /** How long after the coordinator wanted fewer nodes a leaving instance is the scaler's own scale-in. */
    const val SHRINK_GRACE_MS = 180_000L

    /** Each pool's counted instances as last observed, when it last wanted fewer, and when it last lost one to a reclaim. */
    @kotlinx.serialization.Serializable
    data class State(val members: Map<String, Set<String>> = emptyMap(), val shrunkAt: Map<String, Long> = emptyMap(),
                     val reclaimedAt: Map<String, Long> = emptyMap())

    /**
     * [previous] after the providers listed [instances] at [at], when the last decision [desired] each pool's size.
     * Only the [observed] Spot pools, those of a fresh inventory, are judged; another pool keeps what it had.
     * [retiring] names the instances (as `pool:id`) the coordinator itself had replaced for not starting.
     */
    fun observe(previous: State, observed: Set<String>, instances: List<CapacityInstance>, desired: Map<String, Int>,
                retiring: Set<String>, at: Long): State {
        val members = previous.members.toMutableMap(); val shrunkAt = previous.shrunkAt.toMutableMap()
        val reclaimedAt = previous.reclaimedAt.toMutableMap()
        for (pool in observed) {
            val now = instances.filter { it.pool == pool && it.countedInTarget && !it.draining && !it.id.startsWith("booting-") }
                .mapTo(hashSetOf()) { it.id }
            val before = members.put(pool, now) ?: continue
            if ((desired[pool] ?: 0) < before.size) shrunkAt[pool] = at
            val lost = (before - now).filter { "$pool:$it" !in retiring }
            val shrinking = shrunkAt[pool]?.let { at - it in 0..SHRINK_GRACE_MS } == true
            if (lost.isNotEmpty() && !shrinking) reclaimedAt[pool] = at
        }
        return State(members, shrunkAt, reclaimedAt)
    }

    /** The pools of [state] that lost an instance to a reclaim within [SpotFallback.RETRY_SPOT_MS] of [at]. */
    fun short(state: State, at: Long): Set<String> = state.reclaimedAt.filterValues { at - it in 0..SpotFallback.RETRY_SPOT_MS }.keys
}
