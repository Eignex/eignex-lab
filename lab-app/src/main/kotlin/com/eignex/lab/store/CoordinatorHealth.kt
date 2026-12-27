package com.eignex.lab.store

import com.eignex.lab.util.*

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class CoordinatorLoopStatus(
    val inProgress: Boolean,
    val inProgressMs: Long = 0,
    val lastStartedAt: Long? = null,
    val lastFinishedAt: Long? = null,
    val lastDurationMs: Long? = null,
    val passes: Long = 0,
    val ok: Boolean = true,
    val lastError: String? = null,
)

@Serializable
data class CoordinatorHeartbeatsReport(
    val generatedAt: Long,
    val pid: Long,
    val startedAt: Long,
    val loops: Map<String, CoordinatorLoopStatus>,
    val volumeProblem: String? = null,
    val ageMs: Long = 0,
) {
    val stale: Boolean get() = ageMs > 30_000
}

/**
 * Tracks start/finish timestamps and errors of each coordinator loop so an out-of-process watchdog can distinguish
 * a healthy idle loop from one wedged inside a pass.
 */
internal class CoordinatorHeartbeats(
    private val clock: () -> Long = ::now,
    private val pid: Long = ProcessHandle.current().pid(),
    private val volumeProblem: () -> String? = { null },
) {
    private val startedAt = clock()
    private val loops = ConcurrentHashMap<String, LoopState>()

    private class LoopState {
        var activeCount = 0
        var activeSince: Long? = null
        var lastStartedAt: Long? = null
        var lastFinishedAt: Long? = null
        var lastDurationMs: Long? = null
        var passes = 0L
        var ok = true
        var lastError: String? = null
    }

    /** Ensure [name] appears in [snapshot] even before its first pass begins. */
    fun register(name: String) {
        loops.computeIfAbsent(name) { LoopState() }
    }

    /** Run [block] while recording pass liveness, duration and error status under [name]. Safe for concurrent tasks. */
    fun <T> track(name: String, block: () -> T): T {
        val state = loops.computeIfAbsent(name) { LoopState() }
        val began = clock()
        synchronized(state) {
            state.lastStartedAt = began
            if (state.activeCount == 0) state.activeSince = began
            state.activeCount += 1
        }
        var failure: Throwable? = null
        return try {
            block()
        } catch (interrupted: InterruptedException) {
            throw interrupted
        } catch (thrown: Throwable) {
            failure = thrown
            throw thrown
        } finally {
            val ended = clock()
            synchronized(state) {
                state.activeCount = (state.activeCount - 1).coerceAtLeast(0)
                if (state.activeCount == 0) state.activeSince = null
                state.lastFinishedAt = ended
                state.lastDurationMs = (ended - began).coerceAtLeast(0)
                state.passes += 1
                if (failure == null) {
                    state.ok = true
                    state.lastError = null
                } else {
                    state.ok = false
                    state.lastError = describeFailure(failure)
                }
            }
        }
    }

    fun snapshot(at: Long = clock()): CoordinatorHeartbeatsReport {
        val map = sortedMapOf<String, CoordinatorLoopStatus>()
        for ((name, state) in loops) {
            map[name] = synchronized(state) {
                val inProgress = state.activeCount > 0
                val since = state.activeSince
                val inProgressMs = if (inProgress && since != null) (at - since).coerceAtLeast(0) else 0L
                CoordinatorLoopStatus(
                    inProgress = inProgress,
                    inProgressMs = inProgressMs,
                    lastStartedAt = state.lastStartedAt,
                    lastFinishedAt = state.lastFinishedAt,
                    lastDurationMs = state.lastDurationMs,
                    passes = state.passes,
                    ok = state.ok,
                    lastError = state.lastError,
                )
            }
        }
        return CoordinatorHeartbeatsReport(
            generatedAt = at, pid = pid, startedAt = startedAt, loops = map,
            volumeProblem = runCatching { volumeProblem() }.getOrNull(),
        )
    }
}

@Serializable
data class WatchdogReport(
    val at: Long,
    val ok: Boolean,
    val coordinatorPid: Long? = null,
    val stalls: List<String> = emptyList(),
    val purgedNodes: List<String> = emptyList(),
    val recoveredNodes: List<String> = emptyList(),
    val scalerNudged: Boolean = false,
    val restarted: Boolean = false,
    val restartSkipped: String? = null,
    val restartsLastHour: Int = 0,
    val lastRestartAt: Long? = null,
    val lastRestartReason: String? = null,
    val lastJstack: String? = null,
    val errors: List<String> = emptyList(),
    val ageMs: Long = 0,
) {
    val stale: Boolean get() = ageMs > 600_000
}

/** Disposable heartbeat snapshot, written atomically on the internal SSD under [path]. */
internal fun writeCoordinatorHeartbeats(path: Path, heartbeats: CoordinatorHeartbeats) {
    path.writeAtomically(Json.encodeToString(heartbeats.snapshot()), durable = false)
}

/** The coordinator's last loop heartbeat snapshot under [dataDir], with its age; null when unreadable. */
internal fun readCoordinatorHeartbeats(dataDir: Path, at: Long = now()): CoordinatorHeartbeatsReport? = runCatching {
    val path = dataDir.resolve("nomad/coordinator-heartbeats.json")
    require(Files.size(path) <= 16_384)
    lenientJson.decodeFromString<CoordinatorHeartbeatsReport>(Files.readString(path))
        .let { it.copy(ageMs = (at - it.generatedAt).coerceAtLeast(0)) }
}.getOrNull()

/** The out-of-process watchdog's last report under [dataDir], with its age; null when unreadable. */
internal fun readWatchdogReport(dataDir: Path, at: Long = now()): WatchdogReport? = runCatching {
    val path = dataDir.resolve("maintenance/watchdog.json")
    require(Files.size(path) <= 16_384)
    lenientJson.decodeFromString<WatchdogReport>(Files.readString(path))
        .let { it.copy(ageMs = (at - it.at * 1_000L).coerceAtLeast(0)) }
}.getOrNull()
