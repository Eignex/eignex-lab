package com.eignex.lab.capacity

/**
 * Whether the scaler applies the coordinator's desired pool sizes. The coordinator only publishes them; a separate
 * scaler (the Nomad Autoscaler) resizes each provider group, and one that runs without acting leaves every other part
 * of capacity healthy while no node is ever launched or removed. A pool whose provider target stays away from its
 * desired size is stalled: the coordinator reports it and asks the scaler's service to restart. Pure; no I/O.
 */
internal object ScalerWatch {
    /** How long a pool may want more nodes than its provider targets; the scaler reads the desired size every ten seconds. */
    const val GROW_MS = 180_000L
    /**
     * How long a pool may keep nodes it no longer wants. Longer than growth: a node that boots unwanted is removed only
     * once it has registered and idled, and an empty node drains for up to a minute first.
     */
    const val SHRINK_MS = 900_000L
    /** The least time between two restart requests: a restart that did not help is not repeated at once. */
    const val RESTART_EVERY_MS = 600_000L

    /** Since when each pool has wanted more ([growSince]) or fewer ([shrinkSince]) nodes, and the last restart request. */
    data class State(val growSince: Map<String, Long> = emptyMap(), val shrinkSince: Map<String, Long> = emptyMap(),
                     val restartAt: Long? = null)

    /**
     * [previous] after a decision that [desired] each pool's size while the providers listed [instances], at [at]. Only
     * the [observed] pools, those of a fresh inventory, are judged; another pool keeps what it had. A provider target
     * counts the launches it is still filling (`booting-` placeholders), so a pool the provider cannot fill is not
     * stalled; only real instances count as nodes to remove, since the scaler cannot remove an unfilled launch.
     */
    fun observe(previous: State, desired: Map<String, Int>, instances: List<CapacityInstance>, observed: Set<String>, at: Long): State {
        val counted = instances.filter { it.countedInTarget }
        val target = counted.groupingBy { it.pool }.eachCount()
        val real = counted.filter { !it.id.startsWith("booting-") }.groupingBy { it.pool }.eachCount()
        fun since(old: Map<String, Long>, away: (String) -> Boolean) =
            old.filterKeys { it !in observed } + observed.filter(away).associateWith { old[it] ?: at }
        return previous.copy(
            growSince = since(previous.growSince) { (desired[it] ?: 0) > (target[it] ?: 0) },
            shrinkSince = since(previous.shrinkSince) { (desired[it] ?: 0) < (real[it] ?: 0) },
        )
    }

    /** Each stalled pool of [state] at [at], and what the scaler has not done to it for how long. */
    fun stalled(state: State, at: Long): Map<String, String> =
        state.shrinkSince.filterValues { at - it >= SHRINK_MS }
            .mapValues { (_, since) -> "the scaler has not removed unwanted nodes for ${(at - since) / 1000} s" } +
            state.growSince.filterValues { at - it >= GROW_MS }
                .mapValues { (_, since) -> "the scaler has not requested the desired nodes for ${(at - since) / 1000} s" }

    /** Whether a pool of [state] is stalled at [at] and no restart was requested within [RESTART_EVERY_MS]. */
    fun restartDue(state: State, at: Long): Boolean =
        stalled(state, at).isNotEmpty() && (state.restartAt == null || at - state.restartAt >= RESTART_EVERY_MS)
}
