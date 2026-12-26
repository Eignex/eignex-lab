package com.eignex.lab.store

import com.eignex.lab.bench.BenchResources
import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.ResultSet

internal data class PreparationExitFailure(val count: Int, val stage: String, val release: String)
internal data class PreparationRetry(val event: Long, val session: String)

internal data class CasesSummary(
    val resources: BenchResources?,
    val maxSimultaneousRowWidth: Int,
)

internal data class ManifestSummary(
    val session: String,
    val release: String,
    val experiment: ExperimentSpec,
    val arms: List<PlannedArm>,
    val budget: ResourceBudget,
    val schemaVersion: Int,
    val preparationTimeoutSec: Long?,
    val hasReusableBuilds: Boolean,
    val hasBenchReplay: Boolean,
    val bundlesPartRef: String?,
    val inlineBundles: List<BundleSummary>?,
    val casesPartRef: String?,
    val inlineCasesSummary: CasesSummary?,
)

internal data class PreparationSummary(
    val iteration: String,
    val generation: Int,
    val bundles: List<BundleSummary>,
    val artifacts: Map<String, String>,
    val builds: List<PreparedBuild>,
    val caseResources: BenchResources?,
)

private class BoundedLru<K, V>(private val limit: Int) {
    private val map = object : LinkedHashMap<K, V>(minOf(limit, 64), 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > limit
    }
    @Synchronized fun get(key: K): V? = map[key]
    @Synchronized fun put(key: K, value: V): V { map[key] = value; return value }
    @Synchronized fun getOrPut(key: K, compute: () -> V): V {
        map[key]?.let { return it }
        val value = compute()
        map[key] = value
        return value
    }
}

private val summaryJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class RawBenchCaseResources(val id: String = "", val resources: BenchResources = BenchResources())

@Serializable
private data class RawBenchPlanResources(val cases: List<RawBenchCaseResources> = emptyList())

@Serializable
private data class RawProblemBenchCase(val benchCase: RawBenchCaseResources? = null)

@Serializable
private data class RawWorkCaseResources(
    val problem: RawProblemBenchCase? = null,
    val executionCase: RawBenchCaseResources? = null,
)

@Serializable
private data class RawWorkCaseWithRow(
    val problem: Problem,
    val seed: Long? = null,
    val repeat: Int = 0,
    val executionCase: RawBenchCaseResources? = null,
)

@Serializable
private data class RawManifestStub(
    val session: String,
    val release: String,
    val experiment: ExperimentSpec,
    val arms: List<PlannedArm> = emptyList(),
    val budget: ResourceBudget,
    val schemaVersion: Int = 1,
    val preparationTimeoutSec: Long? = null,
    val reusableBuildsPartRef: String? = null,
    val reusableBuilds: JsonElement? = null,
    val benchReplay: JsonElement? = null,
    val bundlesPartRef: String? = null,
    val bundles: List<BundleSummary>? = null,
    val casesPartRef: String? = null,
    val cases: JsonArray? = null,
)

@Serializable
private data class RawManifestInputsStub(
    val bundlesPartRef: String? = null,
    val bundles: List<WorkerBundle>? = null,
    val inputCorpus: WorkerBundle? = null,
    val sourceInputs: WorkerBundle? = null,
)

@Serializable
private data class RawPreparationSummary(
    val bundlesPartRef: String? = null,
    val bundles: List<BundleSummary>? = null,
    val artifacts: Map<String, String> = emptyMap(),
    val builds: List<PreparedBuild> = emptyList(),
    val benchPlan: RawBenchPlanResources? = null,
    val armPlans: Map<String, RawBenchPlanResources> = emptyMap(),
)

@Serializable
private data class RawPreparationSummaryEnvelope(val preparation: RawPreparationSummary? = null)

@Serializable
private data class RawSharedInputsPrep(val sharedInputs: List<SharedInput> = emptyList())

@Serializable
private data class RawSharedInputsEnvelope(val preparation: RawSharedInputsPrep? = null)

private fun summarizeCasesFromJson(raw: String, includeRowWidth: Boolean): CasesSummary {
    return if (includeRowWidth) {
        val cases = summaryJson.decodeFromString(ListSerializer(RawWorkCaseWithRow.serializer()), raw)
        val resources = BenchCases.resourcesOrNull(
            cases.asSequence().mapNotNull { c ->
                val res = c.executionCase?.resources ?: c.problem.benchCase?.resources ?: return@mapNotNull null
                (c.executionCase?.id ?: c.problem.benchCase?.id ?: "") to res
            },
        )
        val maxRowWidth = cases.groupingBy { Triple(it.problem, it.seed, it.repeat) }.eachCount().values.maxOrNull() ?: 1
        CasesSummary(resources, maxRowWidth)
    } else {
        val cases = summaryJson.decodeFromString(ListSerializer(RawWorkCaseResources.serializer()), raw)
        val resources = BenchCases.resourcesOrNull(
            cases.asSequence().mapNotNull { c ->
                val res = c.executionCase?.resources ?: c.problem?.benchCase?.resources ?: return@mapNotNull null
                (c.executionCase?.id ?: c.problem?.benchCase?.id ?: "") to res
            },
        )
        CasesSummary(resources, 1)
    }
}

/** All worker mutations share Store's IMMEDIATE write transaction, including cancellation and case projection. */
class ExecutionStore internal constructor(private val store: Store) {
    private val manifestStubCache = BoundedLru<String, ManifestSummary>(1024)
    private val bundleSummaryCache = BoundedLru<String, List<BundleSummary>>(256)
    private val casesSummaryCache = BoundedLru<Pair<String, Boolean>, CasesSummary>(256)
    private val prepSummaryCache = BoundedLru<Triple<Long, String, Int>, PreparationSummary>(256)
    private val prepSharedInputsCache = BoundedLru<Pair<Long, Int>, List<SharedInput>>(8)
    /** The newest event id of [job], or null without events: a cheap change marker for its projected log. */
    fun lastEventId(job: Long): Long? = store.executionRead { db ->
        db.sqlRows("SELECT MAX(id) FROM execution_events WHERE job_id = ?", job) { it.getLong(1).takeUnless { _ -> it.wasNull() } }.single()
    }
    fun events(job: Long): List<ExecutionEvent> = store.executionRead { db ->
        db.sqlRows("SELECT * FROM execution_events WHERE job_id = ? ORDER BY id DESC LIMIT 5000", job) {
            ExecutionEvent(it.getLong("id"), it.getString("session_id"), it.getString("detail"), it.getLong("at"))
        }.reversed()
    }
    fun liveLog(job: Long, index: Int, at: Long = now()): LiveLog? = store.executionRead { db ->
        db.sqlRows("SELECT a.* FROM iteration_attempts a JOIN execution_sessions s ON s.id = a.session_id WHERE a.job_id = ? AND a.state IN $ACTIVE_ATTEMPTS AND a.lease_until > ? AND s.desired != 'stop' AND s.allocation_id = a.allocation_id", job, at, map = ::attemptRow)
            .singleOrNull { index in it.indices }?.let { LiveLog(it.session, it.iteration, it.generation) }
    }

    fun session(id: String): ExecutionSession? = store.executionRead { it.session(id) }

    internal fun observation(id: String): String? = store.executionRead { db ->
        db.sqlRows("SELECT observation FROM execution_sessions WHERE id = ?", id) { it.getString(1) }.singleOrNull()
    }

    internal fun yieldedForPriority(job: Long, id: String): Boolean = store.executionRead { db ->
        db.sqlRows(
            "SELECT 1 FROM execution_events WHERE job_id = ? AND detail = 'yield:priority' AND session_id = ? LIMIT 1",
            job, id,
        ) { true }.isNotEmpty()
    }

    /** Where session [id]'s worker was placed ([SessionPlacement]), as kept when it was created. */
    fun placement(id: String): SessionPlacement = store.executionRead { it.sessionPlacement(id) }

    private fun Tx.sessionPlacement(id: String): SessionPlacement =
        sqlRows("SELECT placement, preparation_slots FROM execution_sessions WHERE id = ?", id) { row ->
            row.getString(1)?.let { value -> SessionPlacement.parse(value).copy(preparationSlots = row.getObject(2)?.let { row.getInt(2) }) }
        }.singleOrNull() ?: SessionPlacement.of(sqlRows("SELECT payload FROM execution_outbox WHERE id = ?", "$id:submit") { it.getString(1) }.single())

    /** Explicit provider losses of unfinished preparations only; successful receipts and unexplained exits do not count. */
    internal fun preparationInterruptions(job: Long, nodeClass: String): Int = store.executionRead { db ->
        db.sqlRows("""SELECT s.placement FROM execution_sessions s WHERE s.job_id = ? AND s.execution_class = 'prepare'
            AND json_extract(s.resource_checkpoint, '$.retirement') = 'provider-interruption'
            AND EXISTS (SELECT 1 FROM iteration_attempts a WHERE a.session_id = s.id AND a.state = 'lost')
            AND NOT EXISTS (SELECT 1 FROM iteration_attempts a WHERE a.session_id = s.id AND a.state = 'committed')""", job) {
            it.getString(1)?.let(SessionPlacement::parse)?.nodeClass
        }.count { it == nodeClass }
    }
    /** Live solve concurrency: executing claims under live leases, bound solve slots, and unallocated solve slots. */
    internal fun parallelism(jobs: Collection<Long>, at: Long = now()): Map<Long, JobParallelism> {
        if (jobs.isEmpty()) return emptyMap()
        return store.executionRead { db ->
            val seen = HashSet<String>()
            val executing = HashMap<Long, Int>()
            val allocated = HashMap<Long, Int>()
            val pending = HashMap<Long, Int>()
            db.sqlRows("""SELECT s.id, s.job_id, s.budget, s.allocation_id, a.state, a.parallel_limit, a.lease_until
                FROM execution_sessions s LEFT JOIN iteration_attempts a ON a.session_id = s.id AND a.state IN $ACTIVE_ATTEMPTS
                WHERE s.execution_class = 'solve' AND s.desired != 'stop' AND s.job_id IN (${jobs.joinToString(",") { "?" }})""",
                *jobs.toTypedArray()) { row ->
                val sessionId = row.getString(1)
                val jobId = row.getLong(2)
                if (seen.add(sessionId)) {
                    val slots = Json.decodeFromString<ResourceBudget>(row.getString(3)).parallel
                    if (row.getString(4) == null) pending[jobId] = (pending[jobId] ?: 0) + slots
                    else allocated[jobId] = (allocated[jobId] ?: 0) + slots
                }
                if (row.getString(5) == "executing" && row.getLong(7) > at) {
                    executing[jobId] = (executing[jobId] ?: 0) + row.getInt(6)
                }
            }
            (executing.keys + allocated.keys + pending.keys).associateWith { jobId ->
                JobParallelism(executing[jobId] ?: 0, allocated[jobId] ?: 0, pending[jobId] ?: 0)
            }
        }
    }

    fun reports(job: Long): List<ExecutionSessionReport> = store.executionRead { db ->
        val terminations = db.sqlRows("SELECT session_id, detail FROM execution_events WHERE job_id = ? AND detail GLOB 'allocation-termination:*' ORDER BY id", job) {
            it.getString(1) to Json.decodeFromString<AllocationTerminationReceipt>(it.getString(2).removePrefix("allocation-termination:"))
        }.toMap()
        db.sqlRows("SELECT $SESSION_COLUMNS, observed_at, observation, resource_checkpoint FROM execution_sessions WHERE job_id = ? ORDER BY created_at, id", job) { row ->
            val s = sessionRow(row)
            val active = db.sqlRows("""SELECT state, generation, preparation_progress, preparation_updated_at, preparation_caches, preparation_diagnostics
                FROM iteration_attempts WHERE session_id = ?
                ORDER BY CASE WHEN state = 'preparing' AND preparation_progress IS NOT NULL THEN 0
                    WHEN state = 'preparing' THEN 1 ELSE 2 END, generation DESC, started_at DESC, iteration_id LIMIT 1""", s.id) { attempt ->
                Triple(attempt.getString(1), attempt.getInt(2), attempt.getString(3)?.let {
                    PreparationStatus(Json.decodeFromString<PreparationProgress>(it).copy(caches = attempt.getString(5)?.let { value ->
                        Json.decodeFromString<Map<String, PreparationCacheEvent>>(value)
                    }.orEmpty()), attempt.getLong(4), attempt.getString(6)?.let { value -> Json.decodeFromString<PreparationDiagnostics>(value) })
                })
            }.singleOrNull()
            val done = db.sqlRows("SELECT COUNT(*) FROM iteration_attempts WHERE session_id = ? AND state = 'committed'", s.id) { it.getInt(1) }.single()
            val observed = row.getObject("observed_at")?.let { row.getLong("observed_at") }
            ExecutionSessionReport(s, active?.first, active?.second, done, row.getString("observation"), observed, active?.third,
                row.getString("resource_checkpoint")?.let { Json.decodeFromString<ResourceCheckpoint>(it) }, terminations[s.id])
        }
    }
    /**
     * The jobs with a cloud (hard-quota) worker bound and not yet stopped: those preparing there, and those solving
     * there. One read through the partial index on live sessions.
     */
    internal fun cloudWork(): Pair<Set<Long>, Set<Long>> = store.executionRead { db ->
        val preparing = HashSet<Long>(); val solving = HashSet<Long>()
        db.sqlRows("SELECT job_id, execution_class FROM execution_sessions INDEXED BY session_live WHERE desired != 'stop' AND allocation_id IS NOT NULL AND cpu_enforcement = ?",
            CpuEnforcement.HARD_QUOTA.stored) { row ->
            when (row.getString(2)) {
                ExecutionClass.SOLVE.stored -> solving += row.getLong(1)
                else -> preparing += row.getLong(1)
            }
        }
        preparing to solving
    }

    /** The jobs with at least one bound, non-stopped worker session (native or cloud). */
    internal fun boundJobs(): Set<Long> = store.executionRead { db ->
        db.sqlRows("SELECT DISTINCT job_id FROM execution_sessions INDEXED BY session_live WHERE desired != 'stop' AND allocation_id IS NOT NULL") {
            it.getLong(1)
        }.toHashSet()
    }

    internal data class PendingCloudSession(
        val id: String,
        val jobId: Long,
        val executionClass: ExecutionClass,
        val budget: ResourceBudget,
        val nodeClass: String?,
        val node: String? = null,
        val createdAt: Long = 0L,
    )

    /** Unallocated cloud sessions still awaiting placement, through the partial index on live sessions. */
    internal fun pendingCloudSessions(): List<PendingCloudSession> = store.executionRead { db ->
        db.sqlRows("""SELECT s.id, s.job_id, s.execution_class, s.budget, s.placement, s.node_id, s.created_at, o.payload
            FROM execution_sessions s INDEXED BY session_live
            JOIN execution_outbox o ON o.id = s.id || ':submit'
            WHERE s.desired != 'stop' AND s.desired = 'run' AND s.allocation_id IS NULL AND s.cpu_enforcement = ?
            ORDER BY s.id""", CpuEnforcement.HARD_QUOTA.stored) { row ->
            val placement = row.getString("placement")?.let(SessionPlacement::parse) ?: SessionPlacement.of(row.getString("payload"))
            PendingCloudSession(
                row.getString("id"),
                row.getLong("job_id"),
                ExecutionClass.of(row.getString("execution_class")),
                Json.decodeFromString(row.getString("budget")),
                placement.nodeClass,
                row.getString("node_id"),
                row.getLong("created_at"),
            )
        }
    }

    /** Live native footprint of one job: solve CPU/memory/parallel/sessions plus preparation CPU/memory. */
    internal data class NativeJobWork(
        val solveCpuMillis: Long = 0L,
        val solveMemoryMiB: Long = 0L,
        val solveParallel: Int = 0,
        val solveSessions: Int = 0,
        val prepCpuMillis: Long = 0L,
        val prepMemoryMiB: Long = 0L,
    ) {
        val totalMemoryMiB: Long get() = solveMemoryMiB + prepMemoryMiB
        fun solvePoolCpuMillis(buildsApart: Boolean): Long =
            if (buildsApart) solveCpuMillis else solveCpuMillis + prepCpuMillis
    }

    /**
     * The active jobs with native (advisory) sessions not yet stopped, each with its live solve and preparation
     * footprints. One read through the partial index on live sessions.
     */
    internal fun nativeWork(): Map<Long, NativeJobWork> = store.executionRead { db ->
        val held = HashMap<Long, NativeJobWork>()
        db.sqlRows("""SELECT s.job_id, s.execution_class, json_extract(s.budget, '$.cpuMillis'), COALESCE(json_extract(s.budget, '$.memoryMiB'), 0), COALESCE(json_extract(s.budget, '$.parallel'), 1)
            FROM execution_sessions s INDEXED BY session_live
            JOIN jobs j ON j.id = s.job_id
            WHERE s.desired != 'stop' AND s.cpu_enforcement = ? AND j.status IN ('QUEUED', 'RUNNING')""".trimIndent(),
            CpuEnforcement.ADVISORY_NATIVE.stored) { row ->
            val jobId = row.getLong(1)
            val prev = held[jobId] ?: NativeJobWork()
            held[jobId] = if (row.getString(2) == ExecutionClass.SOLVE.stored)
                prev.copy(solveCpuMillis = prev.solveCpuMillis + row.getLong(3),
                    solveMemoryMiB = prev.solveMemoryMiB + row.getLong(4),
                    solveParallel = prev.solveParallel + row.getInt(5),
                    solveSessions = prev.solveSessions + 1)
            else
                prev.copy(prepCpuMillis = prev.prepCpuMillis + row.getLong(3),
                    prepMemoryMiB = prev.prepMemoryMiB + row.getLong(4))
        }
        held
    }

    internal fun activePreparations(): List<ExecutionSession> = store.executionRead { db ->
        db.sqlRows("SELECT $SESSION_COLUMNS FROM execution_sessions WHERE desired != 'stop' AND execution_class IN ('prepare', 'build')", map = ::sessionRow)
    }

    /** A Nomad scheduling hint, never authentication, ownership or a charged claim. Pending image
     * pulls reserve compiler placement without serializing a whole pool until worker registration. */
    internal fun preparationNode(id: String, node: String?) = store.executionTransaction { db ->
        require(node == null || node.isNotBlank())
        db.sqlUpdate("UPDATE execution_sessions SET node_id = ? WHERE id = ? AND allocation_id IS NULL AND desired != 'stop' AND execution_class = 'prepare'", node, id)
    }

    /** Late cost evidence never renews a lease or accepts a result. Attempt token and bound allocation
     * still authenticate it; only the newest cumulative sample survives, bounded to one per session. */
    fun resourceCheckpoint(owner: AttemptOwner, checkpoint: ResourceCheckpoint, at: Long = now()) = store.executionTransaction { db ->
        val attempt = db.findAttempt(owner) ?: throw ExecutionFenced("unknown resource attempt")
        val session = db.session(owner.session) ?: throw ExecutionFenced("unknown resource session")
        if (session.allocation != owner.allocation || at > attempt.leaseUntil + 120_000) throw ExecutionFenced("resource evidence expired")
        require(checkpoint.budget == session.budget) { "resource budget differs from reservation" }
        val prior = db.sqlRows("SELECT resource_checkpoint FROM execution_sessions WHERE id = ?", session.id) {
            it.getString(1)?.let { value -> Json.decodeFromString<ResourceCheckpoint>(value) }
        }.single()
        val stale = prior != null && (checkpoint.elapsedMs < prior.elapsedMs ||
            prior.cpuUsec?.let { before -> checkpoint.cpuUsec?.let { it < before } ?: true } == true)
        if (checkpoint.retirement != null && session.desired != Desired.STOP) {
            val active = db.sqlRows("SELECT * FROM iteration_attempts WHERE session_id = ? AND state IN $ACTIVE_ATTEMPTS", session.id, map = ::attemptRow)
            // A worker running several attempts retires all of them under any one it still runs.
            require(active.isEmpty() || active.any { it.iteration == owner.iteration && it.generation == owner.generation }) { "retirement attempt superseded" }
            val reason = "interrupted:${checkpoint.retirement}"
            db.sqlUpdate("UPDATE execution_sessions SET desired = 'stop', observation = ? WHERE id = ?", reason, session.id)
            active.forEach { db.invalidate(it, "lost", at) }
            db.stopIntent(session)
            db.event(session.jobId, session.id, reason, at)
            db.sqlUpdate("UPDATE jobs SET run_ms = run_ms + COALESCE(? - running_since, 0), running_since = NULL WHERE id = ? AND backend = 'nomad' AND status = 'RUNNING' AND NOT EXISTS (SELECT 1 FROM execution_sessions WHERE job_id = ? AND desired != 'stop')", at, session.jobId, session.jobId)
        }
        val best = if (stale) requireNotNull(prior) else checkpoint
        val retirement = if (checkpoint.retirement == "provider-interruption" || prior?.retirement == "provider-interruption") "provider-interruption"
            else checkpoint.retirement ?: prior?.retirement
        val next = best.copy(retirement = retirement)
        db.sqlUpdate("UPDATE execution_sessions SET resource_checkpoint = ? WHERE id = ?", Json.encodeToString(next), session.id)
    }

    /** Sessions not yet stopped, through the partial index on them. */
    fun liveSessions(): List<ExecutionSession> = store.executionRead { db ->
        db.sqlRows("SELECT $SESSION_COLUMNS FROM execution_sessions INDEXED BY session_live WHERE desired != 'stop' ORDER BY id", map = ::sessionRow)
    }
    /** Sessions of these Nomad jobs, by their unique Nomad job id: the ones a node's allocations belong to. */
    fun sessionsOfNomadJobs(ids: Collection<String>): List<ExecutionSession> = store.executionRead { db ->
        ids.distinct().chunked(500).flatMap { chunk ->
            db.sqlRows("SELECT $SESSION_COLUMNS FROM execution_sessions WHERE nomad_job_id IN (${chunk.joinToString(",") { "?" }})",
                *chunk.toTypedArray(), map = ::sessionRow)
        }
    }
    fun sessions(jobId: Long? = null): List<ExecutionSession> = store.executionRead { db ->
        db.sqlRows("SELECT $SESSION_COLUMNS FROM execution_sessions" + if (jobId == null) " ORDER BY id" else " WHERE job_id = ? ORDER BY id",
            *listOfNotNull(jobId).toTypedArray(), map = ::sessionRow)
    }

    /** Creation order is the event sequence, even for sessions created in the same millisecond. */
    internal fun latestSession(jobId: Long, executionClass: ExecutionClass): ExecutionSession? = store.executionRead { db ->
        db.sqlRows("""
            SELECT e.session_id FROM execution_events e JOIN execution_sessions s ON s.id = e.session_id
            WHERE e.job_id = ? AND e.detail = 'session-created' AND s.execution_class = ?
            ORDER BY e.id DESC LIMIT 1
        """, jobId, executionClass.stored) { it.getString(1) }.singleOrNull()?.let { db.session(it) }
    }

    /** Current assignments, including preparation before any case has started; stopped generations are omitted. */
    internal fun runningNodes(jobs: Collection<Long>, at: Long = now()): Map<Long, List<RunningNode>> {
        if (jobs.isEmpty()) return emptyMap()
        return store.executionRead { db ->
            val sessions = LinkedHashMap<String, Pair<Long, RunningNode>>()
            db.sqlRows("""SELECT s.id, s.job_id, s.node_id, s.allocation_id, s.placement, o.payload, s.execution_class, s.budget,
                a.state, a.parallel_limit, a.lease_until
                FROM execution_sessions s JOIN execution_outbox o ON o.id = s.id || ':submit'
                LEFT JOIN iteration_attempts a ON a.session_id = s.id AND a.state IN $ACTIVE_ATTEMPTS
                WHERE s.job_id IN (${jobs.joinToString(",") { "?" }}) AND s.desired != 'stop' AND s.node_id IS NOT NULL
                ORDER BY s.job_id, s.node_id, s.id""", *jobs.toTypedArray()) { row ->
                val sessionId = row.getString("id")
                val jobId = row.getLong("job_id")
                val solve = row.getString("execution_class") == ExecutionClass.SOLVE.stored && row.getString("allocation_id") != null
                val executing = if (solve && row.getString("state") == "executing" && row.getLong("lease_until") > at)
                    row.getInt("parallel_limit") else 0
                val existing = sessions[sessionId]
                if (existing == null) {
                    val placement = row.getString("placement")?.let(SessionPlacement::parse) ?: SessionPlacement.of(row.getString("payload"))
                    val solveSlots = if (solve) Json.decodeFromString<ResourceBudget>(row.getString("budget")).parallel else 0
                    sessions[sessionId] = jobId to runningNode(
                        row.getString("node_id"),
                        row.getString("allocation_id"),
                        placement,
                        solveSlots,
                        executing,
                    )
                } else if (executing > 0) {
                    sessions[sessionId] = existing.first to existing.second.copy(executing = existing.second.executing + executing)
                }
            }
            sessions.values.groupBy({ it.first }, { it.second })
        }
    }

    /** The coordinator chooses the credential before persisting intent; a retry must supply identical inputs. */
    fun createSession(id: String, jobId: Long, executionClass: ExecutionClass, release: String, budget: ResourceBudget,
                      token: String, payload: String, at: Long = now(), manifest: String? = null, expectedSessionVcpus: Int? = null,
                      replacingSolve: String? = null, expectedPreparationRetry: Long? = null): ExecutionSession = store.executionTransaction { db ->
        require(id.matches(Regex("[a-z0-9-]{1,64}")))
        require(release.isNotBlank() && token.length >= 32)
        val job = store.jobHeader(jobId) ?: error("missing experiment")
        require(job.backend == Backend.NOMAD && !job.cancelRequested && job.status.isActive)
        val nomadId = "lab-$jobId-$executionClass-$id-1"
        db.session(id)?.let { old ->
            require(old.jobId == jobId && old.executionClass == executionClass && old.release == release && old.budget == budget)
            require(db.sqlRows("SELECT token_hash FROM execution_sessions WHERE id = ?", id) { it.getString(1) }.single() == digest(token))
            require(db.sqlRows("SELECT payload FROM execution_outbox WHERE id = ?", "$id:submit") { it.getString(1) }.single() == payload)
            return@executionTransaction old
        }
        check(job.preparedAdmissionHold == null) { "job is awaiting a prepared admission decision" }
        check(expectedSessionVcpus == null || job.sessionVcpus == expectedSessionVcpus) { "job width changed during admission" }
        check(replacingSolve == null || !db.solveWidthChanged(jobId, replacingSolve)) { "job width changed before replacement" }
        check(replacingSolve == null || !hasLiveSession(db, jobId, ExecutionClass.SOLVE)) { "a live solve session already exists" }
        val placement = SessionPlacement.of(payload)
        if (executionClass == ExecutionClass.PREPARE) {
            val prepIter = placement.preparationIteration
            if (prepIter == null) {
                check(db.pendingPreparationRetry(jobId)?.event == expectedPreparationRetry) { "preparation retry changed during admission" }
                check(expectedPreparationRetry == null || !job.paused) { "job paused during preparation retry" }
                check(!db.hasLivePrimaryPreparation(jobId)) { "a live primary preparation session already exists" }
            } else {
                check(isSupplementalPreparation(prepIter)) { "invalid supplemental preparation iteration $prepIter" }
                check(job.setupDone) { "supplemental preparation requires primary preparation first" }
                check(!db.isPreparationCommitted(jobId, prepIter)) { "supplemental preparation $prepIter already committed" }
                check(!db.hasLiveSupplementalPreparation(jobId, prepIter)) { "a live supplemental preparation for $prepIter already exists" }
            }
        }
        val pool = placement.pool
        if (pool is WorkerPool.Native) {
            val limit = pool.limits
            if (limit == null) check(!nativeOwnedByAnother(db, jobId)) { "native execution is reserved by another experiment" }
            else {
                val held = nativeReservation(db, NativeCpu.of(executionClass, pool.buildsApart))
                check(held.first + budget.cpuMillis <= limit.first && held.second + budget.memoryMiB <= limit.second) { "native CPU or memory budget exhausted" }
            }
            if (executionClass == ExecutionClass.SOLVE && job.nativeWidthCapped) {
                val jobNativeCpu = nativeSolveReservation(db, jobId)
                val jobLimit = maxOf(MIN_SOLVE_CPU_MILLIS.toLong(), Math.multiplyExact(job.sessionVcpus.toLong(), 1000L))
                check(jobNativeCpu == 0L || jobNativeCpu + budget.cpuMillis <= jobLimit) {
                    "job native CPU budget exhausted"
                }
            }
        }
        db.sqlUpdate("INSERT INTO execution_sessions (id, job_id, generation, execution_class, release, budget, nomad_job_id, desired, token_hash, created_at) VALUES (?, ?, 1, ?, ?, ?, ?, 'run', ?, ?)",
            id, jobId, executionClass.stored, release, Json.encodeToString(budget), nomadId, digest(token), at)
        db.sqlUpdate("INSERT INTO execution_outbox (id, job_id, session_id, operation, payload) VALUES (?, ?, ?, 'submit', ?)", "$id:submit", jobId, id, payload)
        db.sqlUpdate("UPDATE execution_sessions SET placement = ?, cpu_enforcement = ?, preparation_slots = ? WHERE id = ?",
            placement.json(), placement.enforcement?.stored, placement.preparationSlots, id)
        if (manifest != null) db.sqlUpdate("INSERT INTO execution_manifests (session_id, manifest) VALUES (?, ?)", id, db.splitManifest(manifest))
        db.event(jobId, id, "session-created", at)
        db.session(id)!!
    }

    private fun Tx.bindableSession(id: String, token: String, allocation: String, node: String, release: String): ExecutionSession {
        val s = authenticate(id, token)
        require(allocation.isNotBlank() && node.isNotBlank() && release == s.release)
        if (s.allocation != null && (s.allocation != allocation || s.node != node)) throw ExecutionFenced("allocation superseded")
        return s
    }

    /** Check the binding fence without binding a worker during a transient Nomad disconnect. */
    internal fun checkBinding(id: String, token: String, allocation: String, node: String, release: String) {
        store.executionRead { it.bindableSession(id, token, allocation, node, release) }
    }

    /** Call only after authenticating the allocation against Nomad's job/task identity. Never rebind a live session. */
    fun bind(id: String, token: String, allocation: String, node: String, release: String, at: Long = now()): ExecutionSession = store.executionTransaction { db ->
        val s = db.bindableSession(id, token, allocation, node, release)
        db.sqlUpdate("UPDATE execution_sessions SET allocation_id = ?, node_id = ?, observed_at = ? WHERE id = ?", allocation, node, at, id)
        db.sqlUpdate("UPDATE jobs SET status = 'RUNNING', started_at = COALESCE(started_at, ?), running_since = COALESCE(running_since, ?) WHERE id = ?", at, at, s.jobId)
        db.session(id)!!
    }

    /**
     * [waitWhenHeld]: the worker understands [SolveAdmissionHeld] and keeps its session and warm workspaces through
     * journal pressure. Older workers, which exit on any declined claim, retain the drain below.
     *
     * A worker that names its claim ([claimId]) runs several attempts at once: each new name takes the session's next
     * whole row when its free case slots hold all of that row's arms (any row when nothing else runs), so a slot that
     * one row frees is refilled without waiting for the others; a repeated name returns the attempt it took. Without a
     * name the session runs one attempt at a time, of whole rows that fill its slots, as older workers expect.
     * [newRows] false only replays existing attempts. With [drainWhenIdle], an idle yielding session drains atomically
     * inside the claim transaction (recording [drainReason] when given) so no concurrent claim can take a row first.
     */
    fun claim(id: String, token: String, allocation: String, at: Long = now(), leaseMs: Long = LEASE_MS, allowNewSolve: () -> Boolean = { true },
              waitWhenHeld: Boolean = false, claimId: String? = null, newRows: Boolean = true,
              drainWhenIdle: Boolean = false, drainReason: String? = null): IterationClaim? {
        require(claimId == null || CLAIM_ID.matches(claimId)) { "invalid claim name" }
        return store.executionTransaction { db ->
            db.expireAll(at)
            require(leaseMs in 1..LEASE_MS)
            val session = db.authenticate(id, token, allocation)
            val job = store.jobHeader(session.jobId)!!
            if (job.runRemainingMs(at)?.let { it <= 0 } == true) {
                db.failRunDeadline(session.jobId, at)
                return@executionTransaction null
            }
            if (job.paused || session.desired != Desired.RUN) return@executionTransaction null
            // An HTTP retry of a claim returns the existing ownership, never a second attempt for the same request.
            val running = db.sqlRows("SELECT * FROM iteration_attempts WHERE session_id = ? AND state IN $ACTIVE_ATTEMPTS ORDER BY generation DESC, started_at DESC", id) { attemptRow(it) }
            val replay = if (claimId == null) running.firstOrNull() else running.firstOrNull { it.claim == claimId }
            if (replay != null) {
                // Claim tokens are derived from the scoped session secret; only their digest is persisted.
                val claimToken = claimToken(token, replay.iteration, replay.generation)
                return@executionTransaction IterationClaim(AttemptOwner(id, allocation, replay.iteration, replay.generation, claimToken), replay.indices, replay.leaseUntil, replay.parallel, claimId)
            }
            if (!newRows) {
                if (drainWhenIdle && running.isEmpty()) {
                    val updated = db.sqlUpdate(
                        "UPDATE execution_sessions SET desired = 'drain', observation = COALESCE(?, observation) WHERE id = ? AND desired = 'run'",
                        drainReason, id,
                    )
                    if (updated == 1 && drainReason != null) db.event(session.jobId, id, "yield:$drainReason", at)
                }
                return@executionTransaction null
            }
            // Replay above keeps ownership valid even if pressure arrived after the claim response was lost.
            // The decision and idle retirement share the claim transaction: no concurrent request can own a row
            // between an external hasActiveAttempt check and a drain. The callback must read a cached hint only,
            // never filesystem/journal locks while holding this transaction. Old workers exit normally on null/HTTP204.
            if (session.executionClass == ExecutionClass.SOLVE && !allowNewSolve()) {
                // Nothing is written: the session stays RUN and bound, and its worker asks again shortly.
                if (waitWhenHeld) throw SolveAdmissionHeld()
                db.sqlUpdate("UPDATE execution_sessions SET desired = 'drain', observation = 'journal-pressure' WHERE id = ? AND desired = 'run'", id)
                db.event(session.jobId, id, "held:journal-pressure", at)
                return@executionTransaction null
            }
            if (session.executionClass == ExecutionClass.PREPARE) {
                if (running.isNotEmpty()) return@executionTransaction null
                val iteration = db.sessionPlacement(id).preparationIteration ?: PREPARATION
                if (iteration == PREPARATION && job.setupDone) return@executionTransaction null
                if (db.isPreparationCommitted(session.jobId, iteration)) return@executionTransaction null
                val generation = db.sqlRows(
                    "SELECT COALESCE(MAX(generation), 0) + 1 FROM iteration_attempts WHERE job_id = ? AND (iteration_id = ? OR iteration_id GLOB ?)",
                    session.jobId, PREPARATION, "$PREPARATION:*"
                ) { it.getInt(1) }.single()
                val claimToken = claimToken(token, iteration, generation)
                db.sqlUpdate("INSERT INTO iteration_attempts (job_id, iteration_id, generation, session_id, allocation_id, token_hash, lease_until, state, indices, started_at, parallel_limit) VALUES (?, ?, ?, ?, ?, ?, ?, 'claimed', '[]', ?, 1)",
                    session.jobId, iteration, generation, id, allocation, digest(claimToken), at + leaseMs, at)
                db.event(session.jobId, id, "claimed:$iteration:$generation", at)
                return@executionTransaction IterationClaim(AttemptOwner(id, allocation, iteration, generation, claimToken), emptyList(), at + leaseMs)
            }
            val rowsFree = db.iterations(session.jobId).entries.filter { (_, rows) -> rows.all { it.status == "QUEUED" && it.host == null } }
            if (rowsFree.isEmpty()) return@executionTransaction null
            val placement = Json.parseToJsonElement(db.sqlRows("SELECT payload FROM execution_outbox WHERE id = ?", "$id:submit") { it.getString(1) }.single()).jsonObject
            val perHost = placement["Meta"]?.jsonObject?.get("lab_per_host_parallel")?.jsonPrimitive?.intOrNull
            val heldParallel = if (perHost == null) 0 else db.sqlRows("SELECT COALESCE(SUM(a.parallel_limit), 0) FROM iteration_attempts a JOIN execution_sessions s ON s.id = a.session_id WHERE a.job_id = ? AND s.node_id = ? AND a.state IN $ACTIVE_ATTEMPTS", session.jobId, session.node) { it.getInt(1) }.single()
            val free = session.budget.parallel - running.sumOf { it.parallel }
            val slots = minOf(free, perHost?.let { (it - heldParallel).coerceAtLeast(0) } ?: free)
            if (slots <= 0) return@executionTransaction null
            // Whole rows only: every arm of a row runs here, in this one attempt, and a lost attempt gives all its rows
            // back. A named claim takes the next row alone, once the free slots hold all its arms or nothing else runs;
            // an unnamed one takes rows until they fill the slots. One row keeps its own key. With simultaneous arms
            // every claimed arm starts at once: no row is taken unless the free slots hold all of it.
            val simultaneous = job.experiment.simultaneousArms == true
            val rows = mutableListOf(rowsFree.first())
            if ((simultaneous || claimId != null && running.isNotEmpty()) && rows.single().value.size > slots) return@executionTransaction null
            if (claimId == null) for (row in rowsFree.drop(1)) {
                val taken = rows.sumOf { it.value.size }
                if (taken >= slots || simultaneous && taken + row.value.size > slots) break
                rows += row
            }
            val iteration = rows.singleOrNull()?.key ?: rows.map { it.key }.let { keys ->
                "${keys.first()}+${keys.size - 1}~${digest(keys.joinToString(",")).take(12)}"
            }
            val generation = db.sqlRows("SELECT COALESCE(MAX(generation), 0) + 1 FROM iteration_attempts WHERE job_id = ? AND iteration_id = ?", session.jobId, iteration) { it.getInt(1) }.single()
            val claimToken = claimToken(token, iteration, generation)
            val indices = rows.flatMap { row -> row.value.map { it.index } }
            val parallel = minOf(slots, indices.size)
            db.sqlUpdate("INSERT INTO iteration_attempts (job_id, iteration_id, generation, session_id, allocation_id, token_hash, lease_until, state, indices, started_at, parallel_limit, claim_id) VALUES (?, ?, ?, ?, ?, ?, ?, 'claimed', ?, ?, ?, ?)",
                session.jobId, iteration, generation, id, allocation, digest(claimToken), at + leaseMs, Json.encodeToString(indices), at, parallel, claimId)
            for (index in indices) db.sqlUpdate("UPDATE commands SET host = ? WHERE job_id = ? AND idx = ?", session.node, session.jobId, index)
            db.event(session.jobId, id, "claimed:$iteration:$generation", at)
            IterationClaim(AttemptOwner(id, allocation, iteration, generation, claimToken), indices, at + leaseMs, parallel, claimId)
        }
    }

    fun renew(owner: AttemptOwner, at: Long = now(), leaseMs: Long = LEASE_MS): Long = store.executionTransaction { db ->
        require(leaseMs in 1..LEASE_MS)
        val a = db.attempt(owner, at)
        db.sqlUpdate("UPDATE iteration_attempts SET lease_until = ? WHERE job_id = ? AND iteration_id = ? AND generation = ?", at + leaseMs, a.jobId, owner.iteration, owner.generation)
        at + leaseMs
    }

    fun remainingRunMs(session: String, at: Long = now()): Long? = store.executionRead { db ->
        val job = store.jobHeader(requireNotNull(db.session(session)).jobId) ?: throw ExecutionFenced("missing experiment")
        job.runRemainingMs(at)
    }

    private fun Job.runRemainingMs(at: Long): Long? = experiment.let(Experiments::runTimeoutSec)?.let { it * 1000 - deadlineElapsedMs(at) }

    fun runTimedOut(owner: AttemptOwner, at: Long = now()) = store.executionTransaction { db ->
        val prior = db.findAttempt(owner) ?: throw ExecutionFenced("unknown attempt")
        if (store.jobHeader(prior.jobId)?.error == RunDeadlineExceeded.ERROR) return@executionTransaction
        val attempt = db.attempt(owner, at)
        require(store.jobHeader(attempt.jobId)?.experiment?.let(Experiments::runTimeoutSec) != null)
        db.failRunDeadline(attempt.jobId, at)
    }

    fun expireRunDeadlines(at: Long = now()) = store.executionTransaction { db ->
        store.activeJobs().filter { it.backend == Backend.NOMAD }.forEach { job ->
            val remaining = job.runRemainingMs(at)
            // A timed-out receipt fails its job atomically in commit(). Retained receipts cannot
            // exhaust the fresh allowance granted by an explicit retry.
            if (remaining != null && remaining <= 0) db.failRunDeadline(job.id, at)
        }
    }

    private fun Tx.failRunDeadline(job: Long, at: Long) {
        stopWork(job, "run-timeout", at)
        sqlUpdate("UPDATE jobs SET status = 'FAILED', error = ?, finished_at = ?, run_ms = run_ms + COALESCE(? - running_since, 0), running_since = NULL, local = 0, paused = 0, prepared_admission_hold = NULL WHERE id = ? AND status IN ('QUEUED', 'RUNNING')",
            RunDeadlineExceeded.ERROR, at, at, job)
        event(job, null, "profile-run-timeout", at)
    }

    fun phase(owner: AttemptOwner, phase: String, at: Long = now()) = store.executionTransaction { db ->
        val next = AttemptState.of(phase)
        require(next in setOf(AttemptState.PREPARING, AttemptState.EXECUTING, AttemptState.UPLOADING))
        val a = db.attempt(owner, at)
        require(next >= a.state) { "phase cannot go backwards" }
        db.sqlUpdate("UPDATE iteration_attempts SET state = ? WHERE job_id = ? AND iteration_id = ? AND generation = ?", next.stored, a.jobId, owner.iteration, owner.generation)
        db.event(a.jobId, owner.session, "phase:$phase:${owner.iteration}:${owner.generation}", at)
    }

    fun preparationProgress(owner: AttemptOwner, progress: PreparationProgress, at: Long = now()) = store.executionTransaction { db ->
        val attempt = db.attempt(owner, at)
        require(attempt.state == AttemptState.PREPARING) { "staging progress outside preparing phase" }
        val prior = db.sqlRows("SELECT preparation_progress FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND generation = ?",
            attempt.jobId, owner.iteration, owner.generation) { it.getString(1)?.let { value -> Json.decodeFromString<PreparationProgress>(value) } }.single()
        // A final snapshot can race the background reporter. Never replace it with an older observation.
        if (prior != null && prior.elapsedMs > progress.elapsedMs) return@executionTransaction
        db.sqlUpdate("UPDATE iteration_attempts SET preparation_progress = ?, preparation_updated_at = ?, preparation_caches = ? WHERE job_id = ? AND iteration_id = ? AND generation = ?",
            // Keep the original JSON shape readable by an older coordinator after rollback.
            Json.encodeToString(progress.copy(caches = emptyMap())), at, Json.encodeToString(progress.caches), attempt.jobId, owner.iteration, owner.generation)
        if (prior?.stage != progress.stage) {
            val detail = if (isPreparationIteration(attempt.iteration)) "${attempt.iteration}:${progress.stage}:${owner.generation}"
                else "solve-staging:${progress.stage}:${owner.iteration}:${owner.generation}"
            db.event(attempt.jobId, owner.session, detail, at)
        }
    }

    /** Keep failure observations independently of progress JSON so an older coordinator can still read progress. */
    fun preparationDiagnostics(owner: AttemptOwner, diagnostics: PreparationDiagnostics, at: Long = now()) = store.executionTransaction { db ->
        val attempt = db.attempt(owner, at)
        require(isPreparationIteration(attempt.iteration) && attempt.state == AttemptState.PREPARING)
        require(diagnostics.budget == db.session(owner.session)!!.budget) { "diagnostic budget differs from reservation" }
        val prior = db.sqlRows("SELECT preparation_diagnostics FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND generation = ?",
            attempt.jobId, owner.iteration, owner.generation) { it.getString(1)?.let { value -> Json.decodeFromString<PreparationDiagnostics>(value) } }.single()
        if (prior != null && (prior.elapsedMs > diagnostics.elapsedMs ||
            prior.elapsedMs == diagnostics.elapsedMs && prior.sequence >= diagnostics.sequence)) return@executionTransaction
        db.sqlUpdate("UPDATE iteration_attempts SET preparation_diagnostics = ?, preparation_progress = COALESCE(preparation_progress, ?), preparation_updated_at = COALESCE(preparation_updated_at, ?) WHERE job_id = ? AND iteration_id = ? AND generation = ?",
            Json.encodeToString(diagnostics), Json.encodeToString(PreparationProgress(diagnostics.stage, diagnostics.elapsedMs, 0, emptyMap())),
            at, attempt.jobId, owner.iteration, owner.generation)
    }

    /** A source/build error is permanent work failure, not another infrastructure revocation.
     *  A supplemental platform preparation failure rejects only that platform so the already-prepared job keeps running. */
    fun rejectBuild(owner: AttemptOwner, detail: String, at: Long = now()) = store.executionTransaction { db ->
        val reason = "source-build: " + detail.take(16_384)
        val prior = db.findAttempt(owner) ?: throw ExecutionFenced("unknown attempt")
        if (store.jobHeader(prior.jobId)?.let { it.status == Status.FAILED && it.error == reason } == true) return@executionTransaction
        val attempt = db.attempt(owner, at)
        require(attempt.state in setOf(AttemptState.CLAIMED, AttemptState.PREPARING) ||
            (isPreparationIteration(attempt.iteration) && attempt.state == AttemptState.UPLOADING)) { "build failure outside preparation" }
        if (isSupplementalPreparation(attempt.iteration)) {
            db.rejectSupplementalPreparation(attempt.jobId, owner.session, attempt.iteration, detail, at)
            return@executionTransaction
        }
        db.stopWork(attempt.jobId, "source-build-failed", at)
        db.sqlUpdate("UPDATE jobs SET status = 'FAILED', error = ?, finished_at = ?, run_ms = run_ms + COALESCE(? - running_since, 0), running_since = NULL, local = 0, paused = 0 WHERE id = ? AND status IN ('QUEUED', 'RUNNING')", reason, at, at, attempt.jobId)
        db.event(attempt.jobId, owner.session, "source-build-failed", at)
    }

    /** Count reproducible coordinator errors, never worker/node losses. Durable across replacement and restart. */
    internal fun preparationError(owner: AttemptOwner, fingerprint: String, at: Long = now()): Int = store.executionTransaction { db ->
        val attempt = db.attempt(owner, at)
        require(isPreparationIteration(attempt.iteration) && attempt.state == AttemptState.PREPARING)
        val event = "preparation-error:$fingerprint"
        db.event(attempt.jobId, owner.session, event, at)
        db.countSinceRetry(attempt.jobId, event)
    }

    /** Called only with positive Nomad evidence of a worker's nonzero, unsignalled process exit. */
    internal fun preparationExited(id: String, code: Int, at: Long = now()): PreparationExitFailure? = store.executionTransaction { db ->
        val session = db.session(id) ?: return@executionTransaction null
        if (session.executionClass != ExecutionClass.PREPARE || session.desired != Desired.RUN) return@executionTransaction null
        val iteration = db.sessionPlacement(id).preparationIteration ?: PREPARATION
        if (db.isPreparationCommitted(session.jobId, iteration)) return@executionTransaction null
        val progress = db.sqlRows("SELECT preparation_progress FROM iteration_attempts WHERE session_id = ? AND state IN $ACTIVE_ATTEMPTS", id) {
            it.getString(1)?.let { value -> Json.decodeFromString<PreparationProgress>(value) }
        }
        val stage = progress.singleOrNull()?.stage ?: if (progress.isNotEmpty()) "unreported" else if (session.allocation == null) "registration" else "claim"
        val fingerprint = digest("${session.release}:$iteration:$stage:$code")
        val detail = "preparation-worker-exit:$fingerprint:exit=$code,stage=$stage,release=${session.release}"
        if (db.sqlRows("SELECT 1 FROM execution_events WHERE session_id = ? AND detail = ?", id, detail) { true }.isEmpty())
            db.event(session.jobId, id, detail, at)
        val count = db.countSinceRetry(session.jobId, detail)
        // The worker reports what ended it before exiting; carry it into the failure, which is all the job log shows.
        val error = db.sqlRows("""SELECT json_extract(preparation_diagnostics, '$.error') FROM iteration_attempts
            WHERE job_id = ? AND iteration_id = ? AND json_extract(preparation_diagnostics, '$.error') IS NOT NULL
            ORDER BY generation DESC LIMIT 1""", session.jobId, iteration) { it.getString(1) }.singleOrNull()
        if (count >= 3) {
            val message = "Nomad preparation stopped after $count worker exits without acceptance at stage $stage (exit $code, release ${session.release})" +
                if (error != null) ": $error" else "; inspect the worker log and retry after fixing the cause"
            if (isSupplementalPreparation(iteration)) db.rejectSupplementalPreparation(session.jobId, id, iteration, message, at)
            else db.failActive(session.jobId, message, at)
        }
        PreparationExitFailure(count, stage, session.release)
    }

    /** Startup evidence survives replacement/restart; only a proven executable failure spends this budget. */
    internal fun workerStartupFailed(id: String, fingerprint: String?, diagnostic: String, at: Long = now()): Int = store.executionTransaction { db ->
        val session = db.session(id) ?: return@executionTransaction 0
        if (session.desired != Desired.RUN || session.allocation != null) return@executionTransaction 0
        if (db.sqlRows("SELECT 1 FROM execution_events WHERE session_id = ? AND detail GLOB 'worker-startup:*'", id) { true }.isEmpty())
            db.event(session.jobId, id, "worker-startup:${diagnostic.take(8192)}", at)
        if (fingerprint == null) return@executionTransaction 0
        val key = "worker-startup-failure:$fingerprint"
        if (db.sqlRows("SELECT 1 FROM execution_events WHERE session_id = ? AND detail = ?", id, key) { true }.isEmpty())
            db.event(session.jobId, id, key, at)
        val count = db.countSinceRetry(session.jobId, key)
        if (count >= 3) {
            val prepIter = if (session.executionClass == ExecutionClass.PREPARE) db.sessionPlacement(id).preparationIteration else null
            val message = "Nomad worker startup stopped after $count identical executable launch failures; fix the worker runtime and retry: ${diagnostic.take(8192)}"
            if (prepIter != null && isSupplementalPreparation(prepIter)) db.rejectSupplementalPreparation(session.jobId, id, prepIter, message, at)
            else db.failActive(session.jobId, message, at)
        }
        count
    }

    fun caseStarted(owner: AttemptOwner, index: Int, at: Long = now()) = store.executionTransaction { db ->
        val a = db.attempt(owner, at); require(index in a.indices && a.state == AttemptState.EXECUTING) { "case start outside executing iteration" }
        db.sqlUpdate("UPDATE commands SET status = 'RUNNING', started_at = COALESCE(started_at, ?) WHERE job_id = ? AND idx = ?", at, a.jobId, index)
        db.event(a.jobId, owner.session, "case-start:$index:${owner.generation}", at)
    }

    /**
     * Artifacts must have been checksum-verified before this transaction. A lost acknowledgement is idempotent: a retry
     * must offer what [offered] was, the result as the worker sent it, when the coordinator accepts it as [result].
     */
    internal fun commit(owner: AttemptOwner, result: IterationResult, at: Long = now(),
                        projectRecord: (ExecutionCaseResult) -> String? = { it.record },
                        benchSelections: List<BenchSelectionEntry> = emptyList(), offered: IterationResult = result): Boolean = store.executionTransaction { db ->
        val a = db.findAttempt(owner) ?: throw ExecutionFenced("unknown attempt")
        if (a.state == AttemptState.COMMITTED) {
            if (!a.accepts(offered)) throw ExecutionFenced("result differs from accepted manifest")
            return@executionTransaction true
        }
        db.attempt(owner, at)
        val job = store.jobHeader(a.jobId)!!
        if (job.runRemainingMs(at)?.let { it <= 0 } == true) throw RunDeadlineExceeded()
        require(isPreparationIteration(a.iteration) == (result.preparation != null))
        require(!result.runTimedOut || job.experiment.let(Experiments::runTimeoutSec) != null)
        require(a.state == AttemptState.UPLOADING) { "attempt is not uploading" }
        require(result.cases.map { it.index }.sorted() == a.indices.sorted()) { "all arms must be committed together, exactly once" }
        val node = db.session(owner.session)!!.node!!
        for (case in result.cases) {
            case.record?.let { Json.parseToJsonElement(it) }
            val record = projectRecord(case)
            record?.let { Json.parseToJsonElement(it) }
            db.sqlUpdate("UPDATE commands SET status = ?, exit_code = ?, started_at = ?, finished_at = ?, phase = NULL, host = ?, cmd = COALESCE(?, cmd) WHERE job_id = ? AND idx = ?",
                if (case.exitCode == 0) "DONE" else "FAILED", case.exitCode, case.startedAt, case.finishedAt, node, case.command, a.jobId, case.index)
            db.sqlUpdate("UPDATE cases SET record = ?, lab_check = NULL WHERE job_id = ? AND idx = ?", record?.let(store.plans::storedRecord), a.jobId, case.index)
        }
        // The case records went to `cases` above: the attempt keeps the rest of the result and the digest of all it was offered.
        val whole = Json.encodeToString(offered)
        val stored = if (result === offered && result.cases.none { it.record != null }) whole else Json.encodeToString(slim(result))
        db.sqlUpdate("UPDATE iteration_attempts SET state = 'committed', result = ?, result_sha256 = ?, finished_at = ? WHERE job_id = ? AND iteration_id = ? AND generation = ?",
            db.splitResult(stored), digest(whole), at, a.jobId, owner.iteration, owner.generation)
        db.event(a.jobId, owner.session, "committed:${owner.iteration}:${owner.generation}", at)
        // The newest acceptance owns a key: its inputs are the likeliest to remain, and the older job may be deleted.
        for (entry in benchSelections) db.sqlUpdate("INSERT OR REPLACE INTO bench_selections (selection_key, job_id, entry, created_at) VALUES (?, ?, ?, ?)",
            entry.key, a.jobId, Json.encodeToString(entry), at)
        if (result.runTimedOut) db.failRunDeadline(a.jobId, at)
        true
    }

    /**
     * Accepted planner outputs under [keys], for the preparing attempt [owner]. Primary key lookups only. A key is a
     * digest of the repository and plan inputs ([com.eignex.lab.execution.BenchSelections]), so it names one plan.
     */
    fun benchSelections(owner: AttemptOwner, keys: List<String>, at: Long = now()): List<BenchSelectionEntry> = store.executionRead { db ->
        val attempt = db.attempt(owner, at)
        require(isPreparationIteration(attempt.iteration) && attempt.state == AttemptState.PREPARING)
        // Supplemental platform preparations always plan natively for their target platform rather than reusing another platform's cached selection.
        if (attempt.iteration != PREPARATION) return@executionRead emptyList()
        keys.flatMap { key ->
            db.sqlRows("SELECT entry FROM bench_selections WHERE selection_key = ?", key) {
                Json.decodeFromString<BenchSelectionEntry>(it.getString(1))
            }
        }
    }

    /** The case count of each accepted planner output under [keys] that exists; JSON is measured in place, not decoded. */
    fun acceptedSelectionCases(keys: List<String>): Map<String, Int> = store.executionRead { db ->
        keys.flatMap { key ->
            db.sqlRows("SELECT json_array_length(entry, '$.plan.cases') FROM bench_selections WHERE selection_key = ?", key) { key to it.getInt(1) }
        }.toMap()
    }

    /** Retire this credential before allowing a replacement session. Completed attempts remain accepted. */
    fun loseSession(id: String, reason: String, at: Long = now(), termination: AllocationTerminationReceipt? = null) = store.executionTransaction { db ->
        db.session(id)?.takeIf { it.desired != Desired.STOP }?.let { s ->
            termination?.let { db.event(s.jobId, id, "allocation-termination:${Json.encodeToString(it)}", it.observedAt) }
            db.sqlUpdate("UPDATE execution_sessions SET desired = 'stop', observation = ? WHERE id = ?", reason.take(1024), id)
            db.sqlRows("SELECT * FROM iteration_attempts WHERE session_id = ? AND state IN $ACTIVE_ATTEMPTS", id, map = ::attemptRow)
                .forEach { db.invalidate(it, "lost", at) }
            db.stopIntent(s)
            db.event(s.jobId, id, "lost:${reason.take(1024)}", at)
            db.pauseClockIfStopped(s.jobId, at)
        }
    }

    fun loseUnallocatedSession(id: String, reason: String, at: Long = now(), termination: AllocationTerminationReceipt? = null): Boolean = store.executionTransaction { db ->
        val s = db.session(id) ?: return@executionTransaction false
        if (s.desired == Desired.STOP || s.allocation != null) return@executionTransaction false
        termination?.let { db.event(s.jobId, id, "allocation-termination:${Json.encodeToString(it)}", it.observedAt) }
        db.retireUnbound(s, reason, at)
        true
    }

    /** One pending solve placement move per job and cooldown. Check history and retire the batch under the bind lock. */
    internal fun moveUnallocatedSolves(job: Long, ids: List<String>, reason: String, cooldownMs: Long, at: Long): Boolean =
        store.executionTransaction { db ->
            val recent = db.sqlRows("""
                SELECT 1 FROM execution_events WHERE job_id = ? AND detail = ? AND at BETWEEN ? AND ? LIMIT 1
            """, job, "lost:$reason", at - cooldownMs, at) { true }
            if (recent.isNotEmpty()) return@executionTransaction false
            val pending = ids.mapNotNull { db.session(it) }.filter {
                it.jobId == job && it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN && it.allocation == null
            }
            pending.forEach { db.retireUnbound(it, reason, at) }
            pending.isNotEmpty()
        }

    /** One pending preparation placement move per job and cooldown. Check history and retire under the bind lock. */
    internal fun moveUnallocatedPreparation(job: Long, id: String, reason: String, cooldownMs: Long, at: Long): Boolean =
        store.executionTransaction { db ->
            if (cooldownMs > 0 && db.sqlRows("""
                SELECT 1 FROM execution_events WHERE job_id = ? AND detail = ? AND at BETWEEN ? AND ? LIMIT 1
            """, job, "lost:$reason", at - cooldownMs, at) { true }.isNotEmpty()) return@executionTransaction false
            val pending = db.session(id)?.takeIf {
                it.jobId == job && it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN && it.allocation == null
            } ?: return@executionTransaction false
            db.retireUnbound(pending, reason, at)
            true
        }

    internal fun resizeSolves(db: Tx, job: Long, at: Long) {
        // Queue admission can rebuild solve manifests only for jobs with a committed preparation.
        if (db.sqlRows("SELECT 1 FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND state = 'committed'",
                job, PREPARATION) { true }.isEmpty()) return
        db.event(job, null, SOLVE_WIDTH_CHANGED, at)
        val pending = db.sqlRows("""SELECT $SESSION_COLUMNS FROM execution_sessions
            WHERE job_id = ? AND execution_class = 'solve' AND desired != 'stop' AND allocation_id IS NULL""", job, map = ::sessionRow)
        for (session in pending) db.retireUnbound(session, SOLVE_WIDTH_CHANGED, at)
    }

    /** A stopped solve can also carry an old budget, even if it retired before the resize. */
    internal fun solveWidthChanged(session: ExecutionSession): Boolean =
        store.executionRead { it.solveWidthChanged(session.jobId, session.id) }

    private fun Tx.solveWidthChanged(job: Long, session: String): Boolean =
        sqlRows("""SELECT 1 FROM execution_events WHERE job_id = ? AND detail = ? AND id > COALESCE(
            (SELECT MAX(id) FROM execution_events WHERE job_id = ? AND session_id = ? AND detail = 'session-created'), 0)
            LIMIT 1""", job, SOLVE_WIDTH_CHANGED, job, session) { true }.isNotEmpty()

    private fun Tx.retireUnbound(session: ExecutionSession, reason: String, at: Long) {
        sqlUpdate("UPDATE execution_sessions SET desired = 'stop', observation = ? WHERE id = ?", reason.take(1024), session.id)
        stopIntent(session)
        event(session.jobId, session.id, "lost:${reason.take(1024)}", at)
        pauseClockIfStopped(session.jobId, at)
    }

    private fun Tx.pauseClockIfStopped(jobId: Long, at: Long) {
        sqlUpdate("UPDATE jobs SET run_ms = run_ms + MAX(COALESCE(? - running_since, 0), 0), running_since = NULL WHERE id = ? AND backend = 'nomad' AND status = 'RUNNING' AND NOT EXISTS (SELECT 1 FROM execution_sessions WHERE job_id = ? AND desired != 'stop')", at, jobId, jobId)
    }

    fun expire(at: Long = now()) = store.executionTransaction { db -> db.expireAll(at) }

    private fun Tx.expireAll(at: Long) {
        sqlRows("SELECT DISTINCT job_id FROM iteration_attempts WHERE state IN $ACTIVE_ATTEMPTS AND lease_until <= ?", at) { it.getLong(1) }
            .forEach { expire(it, at) }
    }

    fun intents(): List<ExecutionIntent> = store.executionRead { db ->
        db.sqlRows("SELECT * FROM execution_outbox WHERE acknowledged = 0 ORDER BY rowid") {
            ExecutionIntent(it.getString("id"), it.getLong("job_id"), it.getString("session_id"), IntentOp.of(it.getString("operation")), it.getString("payload"), false)
        }
    }
    /** Fence a refused submission and acknowledge it together so restart cannot strand an unbound session. */
    internal fun abandon(intent: ExecutionIntent, reason: String, at: Long = now()) = store.executionTransaction { db ->
        db.event(intent.jobId, intent.session, "intent-abandoned:${intent.operation}: $reason", at)
        if (intent.operation == IntentOp.SUBMIT) {
            val session = db.session(intent.session)
            if (session?.desired == Desired.RUN && session.allocation == null) {
                db.failActive(intent.jobId, "Nomad submission refused: $reason", at)
                // No submission was confirmed. A different job may own the colliding Nomad id.
                db.sqlUpdate("UPDATE execution_outbox SET acknowledged = 1 WHERE id = ?", "${session.id}:stop")
            }
        }
        db.sqlUpdate("UPDATE execution_outbox SET acknowledged = 1 WHERE id = ?", intent.id)
    }

    fun acknowledge(id: String) = store.executionTransaction { it.sqlUpdate("UPDATE execution_outbox SET acknowledged = 1 WHERE id = ?", id) }

    /** Record [detail] in [jobId]'s execution log, for [session] when given. */
    fun note(jobId: Long, session: String?, detail: String, at: Long = now()) = store.executionTransaction { it.event(jobId, session, detail, at) }

    fun credential(id: String, token: String, allocation: String? = null): ExecutionSession = store.executionRead { db ->
        val (s, hash) = db.sqlRows("SELECT $SESSION_COLUMNS, token_hash FROM execution_sessions WHERE id = ?", id) { row ->
            sessionRow(row) to row.getString("token_hash")
        }.singleOrNull() ?: throw ExecutionFenced("unknown session")
        if (!MessageDigest.isEqual(hash.toByteArray(), digest(token).toByteArray()) || (allocation != null && s.allocation != null && s.allocation != allocation)) throw ExecutionFenced("invalid session credential")
        s
    }
    fun authorize(owner: AttemptOwner, at: Long = now()): Long = store.executionRead { db -> db.attempt(owner, at).jobId }
    /** A short, diagnostic-only window after deadline fencing. Never renews or accepts an attempt. */
    internal fun authorizeDeadlineDiagnostics(owner: AttemptOwner, at: Long = now()): Pair<Long, List<Int>> = store.executionTransaction { db ->
        val attempt = db.findAttempt(owner) ?: throw ExecutionFenced("unknown diagnostic attempt")
        // The worker may notice expiry before the reconciliation pass. Apply the same deadline fence first.
        if (attempt.state.isActive && store.jobHeader(attempt.jobId)?.runRemainingMs(at)?.let { it <= 0 } == true)
            db.failRunDeadline(attempt.jobId, at)
        val ended = db.sqlRows("SELECT state, finished_at FROM iteration_attempts WHERE session_id = ? AND iteration_id = ? AND generation = ?",
            owner.session, owner.iteration, owner.generation) { it.getString(1) to it.getLong(2) }.single()
        if (ended.first != "run-timeout" || at > ended.second + 120_000 || db.session(owner.session)?.allocation != owner.allocation)
            throw ExecutionFenced("deadline diagnostics expired or ineligible")
        attempt.jobId to attempt.indices
    }
    internal fun authorizeCommit(owner: AttemptOwner, result: IterationResult, at: Long = now()): Long = store.executionRead { db ->
        val attempt = db.findAttempt(owner) ?: throw ExecutionFenced("unknown attempt")
        if (attempt.state == AttemptState.COMMITTED) {
            if (!attempt.accepts(result)) throw ExecutionFenced("result differs from accepted manifest")
        } else db.attempt(owner, at)
        attempt.jobId
    }

    /**
     * Fence a commit before performing expensive transfer expansion, regional verification, or prepared-tree validation.
     * Returns `true` when [owner] was already committed with an identical [result] (idempotent retry), `false` when the
     * attempt is still active and authorized to commit, or throws [ExecutionFenced].
     */
    internal fun checkCommitAuthorized(owner: AttemptOwner, result: IterationResult, at: Long = now()): Boolean = store.executionRead { db ->
        val attempt = db.findAttempt(owner) ?: throw ExecutionFenced("unknown attempt")
        if (attempt.state == AttemptState.COMMITTED) {
            if (!attempt.accepts(result)) throw ExecutionFenced("result differs from accepted manifest")
            true
        } else {
            db.attempt(owner, at)
            false
        }
    }

    /**
     * Fence a preparation commit before validating trees/artifacts, returning `true` when already committed so retries
     * skip active-lease checks and disk tree validation while still verifying the normalized manifest digest.
     */
    internal fun checkPreparationCommitAuthorized(owner: AttemptOwner, at: Long = now()): Boolean = store.executionRead { db ->
        val attempt = db.findAttempt(owner) ?: throw ExecutionFenced("unknown attempt")
        if (attempt.state == AttemptState.COMMITTED) true
        else {
            db.attempt(owner, at)
            false
        }
    }
    internal fun authorizePreparationCommit(owner: AttemptOwner, at: Long = now()): Long = store.executionRead { db ->
        val attempt = db.findAttempt(owner) ?: throw ExecutionFenced("unknown attempt")
        require(isPreparationIteration(attempt.iteration)) { "artifact commit is only for preparation attempts" }
        if (attempt.state != AttemptState.COMMITTED) {
            db.attempt(owner, at)
            require(attempt.state == AttemptState.UPLOADING) { "attempt is not uploading" }
        }
        attempt.jobId
    }
    private fun readRawManifest(id: String): String = store.executionRead { db ->
        require(db.sqlRows("SELECT 1 FROM execution_sessions WHERE id = ?", id) { true }.isNotEmpty()) { "unknown session $id" }
        val text = db.sqlRows("SELECT manifest FROM execution_manifests WHERE session_id = ?", id) { it.getString(1) }.singleOrNull()
            // Not yet moved ([moveManifests]).
            ?: db.sqlRows("SELECT manifest FROM execution_sessions WHERE id = ?", id) { it.getString(1) }.single()
        requireNotNull(text) { "session $id: its manifest was dropped after its job was done" }
    }

    private fun loadPartsOutsideLock(shas: Collection<String>): Map<String, String> {
        if (shas.isEmpty()) return emptyMap()
        return store.executionRead { db -> db.loadManifestParts(shas) }
    }

    fun manifest(id: String): WorkManifest {
        val text = readRawManifest(id)
        val spans = findTopLevelPartRefs(text)
        val joined = if (spans.isEmpty()) text else {
            val parts = loadPartsOutsideLock(spans.map { it.sha })
            splicePartRefs(text, spans, parts) { _, sha -> error("manifest part $sha is missing") }
        }
        return Json.decodeFromString(joined)
    }

    /** Lightweight session manifest metadata without joining large `cases` or `sharedInputs` parts; cached by immutable session ID. */
    internal fun manifestSummary(id: String): ManifestSummary {
        manifestStubCache.get(id)?.let { return it }
        val text = readRawManifest(id)
        val raw = summaryJson.decodeFromString(RawManifestStub.serializer(), text)
        val inlineCases = raw.cases?.let { array ->
            summarizeCasesFromJson(Json.encodeToString(JsonArray.serializer(), array), raw.experiment.simultaneousArms)
        }
        val summary = ManifestSummary(
            session = raw.session,
            release = raw.release,
            experiment = raw.experiment,
            arms = raw.arms,
            budget = raw.budget,
            schemaVersion = raw.schemaVersion,
            preparationTimeoutSec = raw.preparationTimeoutSec,
            hasReusableBuilds = raw.reusableBuildsPartRef != null || (raw.reusableBuilds != null && raw.reusableBuilds !is JsonNull),
            hasBenchReplay = raw.benchReplay != null && raw.benchReplay !is JsonNull,
            bundlesPartRef = raw.bundlesPartRef,
            inlineBundles = raw.bundles,
            casesPartRef = raw.casesPartRef,
            inlineCasesSummary = inlineCases,
        )
        return manifestStubCache.put(id, summary)
    }

    internal fun manifestBundles(summary: ManifestSummary): List<BundleSummary> {
        summary.inlineBundles?.let { return it }
        val sha = summary.bundlesPartRef ?: return emptyList()
        return bundleSummariesBySha(sha)
    }

    private fun bundleSummariesBySha(sha: String): List<BundleSummary> {
        bundleSummaryCache.get(sha)?.let { return it }
        val part = store.executionRead { db ->
            db.sqlRows("SELECT part FROM manifest_parts WHERE sha = ?", sha) { it.getString(1) }.singleOrNull()
        } ?: return emptyList()
        val decoded = summaryJson.decodeFromString(ListSerializer(BundleSummary.serializer()), part)
        return bundleSummaryCache.put(sha, decoded)
    }

    internal fun manifestPlacementTags(id: String): NodeSelector? {
        val summary = manifestSummary(id)
        if (summary.preparationTimeoutSec == null) return summary.experiment.nodeTags
        return manifestBundles(summary).firstOrNull()?.build?.preparation?.selector(summary.experiment.nodeTags)
            ?: summary.experiment.nodeTags
    }

    internal fun manifestDemand(id: String): Pair<ResourceBudget, NodeSelector?> {
        val summary = manifestSummary(id)
        val tags = if (summary.preparationTimeoutSec == null) summary.experiment.nodeTags
        else manifestBundles(summary).firstOrNull()?.build?.preparation?.selector(summary.experiment.nodeTags)
            ?: summary.experiment.nodeTags
        return summary.budget to tags
    }

    internal fun manifestCasesSummary(summary: ManifestSummary, includeRowWidth: Boolean = false): CasesSummary {
        summary.inlineCasesSummary?.let { return it }
        val sha = summary.casesPartRef ?: return CasesSummary(null, 1)
        val key = sha to includeRowWidth
        casesSummaryCache.get(key)?.let { return it }
        if (!includeRowWidth) {
            casesSummaryCache.get(sha to true)?.let { return it }
        }
        val part = store.executionRead { db ->
            db.sqlRows("SELECT part FROM manifest_parts WHERE sha = ?", sha) { it.getString(1) }.singleOrNull()
        } ?: error("manifest part $sha is missing")
        val computed = summarizeCasesFromJson(part, includeRowWidth)
        return casesSummaryCache.put(key, computed)
    }

    internal fun isBenchSession(id: String): Boolean = manifestSummary(id).experiment.isBench

    /** All bundles referenced by session [id]'s manifest (`inputCorpus`, `sourceInputs`, and `bundles`), without joining `cases` or `sharedInputs`. */
    internal fun sessionBundles(id: String): List<WorkerBundle> {
        val text = readRawManifest(id)
        val stub = summaryJson.decodeFromString(RawManifestInputsStub.serializer(), text)
        val bundles = stub.bundles ?: stub.bundlesPartRef?.let { ref ->
            val part = store.executionRead { db ->
                db.sqlRows("SELECT part FROM manifest_parts WHERE sha = ?", ref) { it.getString(1) }.singleOrNull()
            } ?: error("manifest part $ref is missing")
            Json.decodeFromString(ListSerializer(WorkerBundle.serializer()), part)
        }.orEmpty()
        return buildList {
            stub.inputCorpus?.let(::add)
            stub.sourceInputs?.let(::add)
            addAll(bundles)
        }
    }

    /** Find the bundle with [sha] in session [id]'s manifest without joining its `cases` or `sharedInputs` parts. */
    internal fun sessionBundle(id: String, sha: String): WorkerBundle? =
        sessionBundles(id).firstOrNull { it.sha256 == sha }

    /** Whether session [id]'s frozen contract requests external adapter resource receipts. */
    fun adapterResources(id: String): Boolean = store.executionRead { db ->
        db.sqlRows("""SELECT CASE WHEN json_valid(manifest) THEN COALESCE(json_extract(manifest, '$.experiment.bench.adapterResources'), 0) ELSE 0 END
            FROM (SELECT COALESCE(m.manifest, s.manifest) AS manifest FROM execution_sessions s
                  LEFT JOIN execution_manifests m ON m.session_id = s.id WHERE s.id = ?)""", id) {
            it.getInt(1) != 0
        }.single()
    }

    fun drain(id: String) = store.executionTransaction { db -> db.sqlUpdate("UPDATE execution_sessions SET desired = 'drain' WHERE id = ? AND desired = 'run'", id) }

    private fun decodeResultOutsideLock(text: String): IterationResult {
        val spans = findPreparationPartRefs(text)
        val joined = if (spans.isEmpty()) text else {
            val parts = loadPartsOutsideLock(spans.map { it.sha })
            splicePartRefs(text, spans, parts) { _, _ -> "[]" }
        }
        return Json.decodeFromString(joined)
    }

    fun accepted(jobId: Long): List<Pair<String, IterationResult>> {
        val raw = store.executionRead { db ->
            db.sqlRows("SELECT iteration_id, result FROM iteration_attempts WHERE job_id = ? AND state = 'committed' ORDER BY iteration_id", jobId) {
                it.getString(1) to it.getString(2)
            }
        }
        return raw.map { (iteration, text) -> iteration to decodeResultOutsideLock(text) }
    }
    /** All sessions before this boundary have stopped. A retry may add new sessions with fresh outputs.
     * Event order survives clock changes and distinguishes retries within the same millisecond. */
    internal fun markTrimmed(job: Long) = note(job, null, "outputs-trimmed")

    private fun Tx.trimmedSessions(job: Long): Set<String> = sqlRows("""
        SELECT session_id FROM execution_events WHERE job_id = ? AND detail = 'session-created'
        AND id < (SELECT MAX(id) FROM execution_events WHERE job_id = ? AND detail = 'outputs-trimmed')
    """, job, job) { it.getString(1) }.toSet()

    internal fun preparationTrimmed(job: Long, iteration: String = PREPARATION): Boolean = store.executionRead { db ->
        val trimmed = db.trimmedSessions(job)
        trimmed.isNotEmpty() && db.sqlRows("""SELECT session_id FROM iteration_attempts
            WHERE job_id = ? AND iteration_id = ? AND state = 'committed'""", job, iteration) {
            it.getString(1) in trimmed
        }.singleOrNull() == true
    }

    /** Invalidate cached names on both new commits and retention changes. */
    fun acceptedArtifactVersion(jobId: Long): Int = store.executionRead { db ->
        db.sqlRows("""SELECT (SELECT COUNT(*) FROM iteration_attempts WHERE job_id = ? AND state = 'committed') +
            (SELECT COUNT(*) FROM execution_events WHERE job_id = ? AND detail = 'outputs-trimmed')""",
            jobId, jobId) { it.getInt(1) }.single()
    }
    /** Read accepted logical names without decoding their potentially large case records and preparations. */
    fun acceptedArtifacts(jobId: Long): Map<String, String> = acceptedArtifacts(jobId) { sha, _ -> sha }

    internal fun <T> acceptedArtifacts(jobId: Long, value: (sha: String, trimmed: Boolean) -> T): Map<String, T> = store.executionRead { db ->
        val trimmed = db.trimmedSessions(jobId)
        db.sqlRows("""SELECT attempt.iteration_id, artifact.key, artifact.value, attempt.session_id FROM iteration_attempts attempt,
            json_each(CASE WHEN json_valid(attempt.result) THEN attempt.result ELSE '{}' END, '$.artifacts') artifact
            WHERE attempt.job_id = ? AND attempt.state = 'committed' AND artifact.type = 'text'
            ORDER BY attempt.iteration_id""", jobId) {
            preparationArtifactName(it.getString(1), it.getString(2)) to value(it.getString(3), it.getString(4) in trimmed)
        }.toMap()
    }
    /** The accepted outputs held in the regional result store, by sha256 to the size each result declared and the coordinator checked. */
    fun acceptedRegionalBlobs(jobId: Long): Map<String, Long> = store.executionRead { db ->
        db.sqlRows("""SELECT blob.key, blob.value FROM iteration_attempts attempt,
            json_each(CASE WHEN json_valid(attempt.result) THEN attempt.result ELSE '{}' END, '$.regionalBlobs') blob
            WHERE attempt.job_id = ? AND attempt.state = 'committed' AND blob.type = 'integer'""", jobId) { it.getString(1) to it.getLong(2) }.toMap()
    }
    /** The job's accepted result of [iteration], read alone: results are large, and most readers want one of them. */
    fun accepted(jobId: Long, iteration: String): IterationResult? {
        val raw = store.executionRead { db ->
            db.sqlRows("SELECT result FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND state = 'committed'", jobId, iteration) {
                it.getString(1)
            }.singleOrNull()
        } ?: return null
        return decodeResultOutsideLock(raw)
    }
    /** The job's accepted preparation, the one iteration whose result carries one. */
    fun acceptedPreparation(jobId: Long): PreparationResult? = accepted(jobId, PREPARATION)?.preparation
    /** Every committed preparation of [jobId]: primary first, followed by any supplemental platform preparations. */
    fun acceptedPreparations(jobId: Long): List<Pair<String, PreparationResult>> {
        val raw = store.executionRead { db ->
            db.sqlRows("""SELECT iteration_id, result FROM iteration_attempts
                WHERE job_id = ? AND (iteration_id = ? OR iteration_id LIKE ?) AND state = 'committed'
                ORDER BY CASE WHEN iteration_id = ? THEN 0 ELSE 1 END, iteration_id""",
                jobId, PREPARATION, "$PREPARATION:%", PREPARATION) { row ->
                row.getString(1) to row.getString(2)
            }
        }
        return raw.map { (iteration, text) -> iteration to requireNotNull(decodeResultOutsideLock(text).preparation) }
    }

    /**
     * Lightweight metadata for every committed preparation of [jobId] (primary first), cached by immutable
     * `(jobId, iteration, generation)` so hot scheduling and placement paths never re-read tens of megabytes of
     * selections or plans.
     */
    internal fun acceptedPreparationSummaries(jobId: Long): List<PreparationSummary> {
        val headers = store.executionRead { db ->
            db.sqlRows("""SELECT iteration_id, generation FROM iteration_attempts
                WHERE job_id = ? AND (iteration_id = ? OR iteration_id LIKE ?) AND state = 'committed'
                ORDER BY CASE WHEN iteration_id = ? THEN 0 ELSE 1 END, iteration_id""",
                jobId, PREPARATION, "$PREPARATION:%", PREPARATION) { row ->
                row.getString(1) to row.getInt(2)
            }
        }
        if (headers.isEmpty()) return emptyList()
        return headers.map { (iteration, generation) ->
            val key = Triple(jobId, iteration, generation)
            prepSummaryCache.get(key) ?: run {
                val raw = store.executionRead { db ->
                    db.sqlRows("""SELECT result FROM iteration_attempts
                        WHERE job_id = ? AND iteration_id = ? AND generation = ? AND state = 'committed'""",
                        jobId, iteration, generation) { it.getString(1) }.single()
                }
                val prep = requireNotNull(summaryJson.decodeFromString(RawPreparationSummaryEnvelope.serializer(), raw).preparation)
                val bundles = prep.bundles ?: prep.bundlesPartRef?.let(::bundleSummariesBySha).orEmpty()
                val plans = prep.armPlans.values.ifEmpty { listOfNotNull(prep.benchPlan) }
                val resources = BenchCases.resourcesOrNull(
                    plans.asSequence().flatMap { plan -> plan.cases.asSequence().map { it.id to it.resources } },
                )
                prepSummaryCache.put(key, PreparationSummary(iteration, generation, bundles, prep.artifacts, prep.builds, resources))
            }
        }
    }

    /**
     * The primary committed preparation's `sharedInputs`, cached by `(jobId, generation)` so per-case source checks
     * never re-read or re-parse the full preparation payload on every case.
     */
    internal fun acceptedPreparationSharedInputs(jobId: Long): List<SharedInput> {
        val generation = store.executionRead { db ->
            db.sqlRows("SELECT generation FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND state = 'committed'",
                jobId, PREPARATION) { it.getInt(1) }.singleOrNull()
        } ?: return emptyList()
        val key = jobId to generation
        prepSharedInputsCache.get(key)?.let { return it }
        val raw = store.executionRead { db ->
            db.sqlRows("SELECT result FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND generation = ? AND state = 'committed'",
                jobId, PREPARATION, generation) { it.getString(1) }.single()
        }
        val inputs = summaryJson.decodeFromString(RawSharedInputsEnvelope.serializer(), raw).preparation?.sharedInputs.orEmpty()
        return prepSharedInputsCache.put(key, inputs)
    }

    internal fun acceptedPreparationManifestSummary(jobId: Long): Pair<ManifestSummary, List<BundleSummary>> {
        val session = store.executionRead { db ->
            db.sqlRows("SELECT session_id FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND state = 'committed'",
                jobId, PREPARATION) { it.getString(1) }.single()
        }
        val summary = manifestSummary(session)
        return summary to manifestBundles(summary)
    }
    internal fun isPreparationCommitted(jobId: Long, iteration: String = PREPARATION): Boolean =
        store.executionRead { it.isPreparationCommitted(jobId, iteration) }

    private fun Tx.isPreparationCommitted(jobId: Long, iteration: String): Boolean =
        sqlRows("SELECT 1 FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND state = 'committed'", jobId, iteration) { true }.isNotEmpty()

    private fun Tx.hasLiveSupplementalPreparation(jobId: Long, iteration: String): Boolean =
        sqlRows("SELECT id FROM execution_sessions WHERE job_id = ? AND execution_class = 'prepare' AND desired != 'stop'", jobId) { it.getString(1) }
            .any { sessionPlacement(it).preparationIteration == iteration }

    private fun Tx.rejectSupplementalPreparation(jobId: Long, sessionId: String, iteration: String, detail: String, at: Long) {
        session(sessionId)?.takeIf { it.desired != Desired.STOP }?.let { s ->
            sqlUpdate("UPDATE execution_sessions SET desired = 'stop', observation = ? WHERE id = ?", "supplemental-preparation-failed", sessionId)
            sqlRows("SELECT * FROM iteration_attempts WHERE session_id = ? AND state IN $ACTIVE_ATTEMPTS", sessionId, map = ::attemptRow)
                .forEach { invalidate(it, "rejected", at) }
            stopIntent(s)
        }
        event(jobId, sessionId, "$SUPPLEMENTAL_REJECTED_PREFIX$iteration:${detail.take(512)}", at)
    }

    /** Supplemental platform preparation iterations rejected since the last manual retry. */
    internal fun rejectedSupplementalPreparations(jobId: Long): Set<String> = store.executionRead { db ->
        db.sqlRows("""SELECT detail FROM execution_events WHERE job_id = ? AND detail LIKE ?
            AND id > COALESCE((SELECT MAX(id) FROM execution_events WHERE job_id = ? AND detail = 'manual-retry'), 0)""",
            jobId, "$SUPPLEMENTAL_REJECTED_PREFIX%", jobId) { row ->
            val rest = row.getString(1).removePrefix(SUPPLEMENTAL_REJECTED_PREFIX)
            // Format: preparation:<os>:<arch>:<detail>
            val parts = rest.split(':')
            if (parts.size >= 3) "${parts[0]}:${parts[1]}:${parts[2]}" else null
        }.filterNotNull().toSet()
    }

    internal fun acceptedPreparationManifest(jobId: Long): WorkManifest {
        val session = store.executionRead { db ->
            db.sqlRows("SELECT session_id FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND state = 'committed'",
                jobId, PREPARATION) { it.getString(1) }.single()
        }
        return manifest(session)
    }

    /** A manual retry with no new session hands the frozen preparation back to normal queue admission. */
    internal fun pendingPreparationRetry(jobId: Long): PreparationRetry? = store.executionRead { it.pendingPreparationRetry(jobId) }

    private fun Tx.pendingPreparationRetry(jobId: Long): PreparationRetry? = sqlRows("""
        SELECT retry.id, previous.session_id FROM execution_events retry
        JOIN execution_events previous ON previous.id = (
            SELECT MAX(e.id) FROM execution_events e WHERE e.job_id = retry.job_id AND e.detail = 'session-created')
        JOIN execution_sessions s ON s.id = previous.session_id AND s.execution_class = 'prepare'
        WHERE retry.job_id = ?
            AND (retry.detail IN ('manual-retry', 'lost:placement-native-capacity', 'lost:placement-warm-capacity', 'lost:placement-quota-alternative', 'lost:placement-spot-alternative')
                OR (retry.detail = 'lost:priority' AND s.cpu_enforcement = ?))
            AND retry.id > previous.id
            AND EXISTS (SELECT 1 FROM execution_queue_recipes q WHERE q.job_id = retry.job_id)
            AND (EXISTS (SELECT 1 FROM execution_manifests m WHERE m.session_id = s.id) OR s.manifest IS NOT NULL)
            AND NOT EXISTS (SELECT 1 FROM execution_sessions live WHERE live.job_id = retry.job_id AND live.desired != 'stop')
            AND NOT EXISTS (SELECT 1 FROM iteration_attempts a WHERE a.job_id = retry.job_id AND a.iteration_id = ? AND a.state = 'committed')
        ORDER BY retry.id DESC LIMIT 1
    """, jobId, CpuEnforcement.HARD_QUOTA.stored, PREPARATION) { PreparationRetry(it.getLong(1), it.getString(2)) }.singleOrNull()
    /** Each accepted iteration's case indices, without reading its result. */
    fun acceptedIndices(jobId: Long): List<Pair<String, List<Int>>> = store.executionRead { db ->
        db.sqlRows("SELECT iteration_id, indices FROM iteration_attempts WHERE job_id = ? AND state = 'committed' ORDER BY iteration_id", jobId) {
            it.getString(1) to Json.decodeFromString<List<Int>>(it.getString(2))
        }
    }
    fun submission(id: String): String = store.executionRead { db -> db.sqlRows("SELECT payload FROM execution_outbox WHERE id = ?", "$id:submit") { it.getString(1) }.single() }
    fun hasActiveAttempt(session: String): Boolean = store.executionRead { db -> db.sqlRows("SELECT 1 FROM iteration_attempts WHERE session_id = ? AND state IN $ACTIVE_ATTEMPTS", session) { true }.isNotEmpty() }
    internal fun retryIn(db: Tx, job: Long, at: Long) { db.event(job, null, "manual-retry", at) }
    /** Diagnostic loss count since manual retry; infrastructure losses never exhaust the experiment. */
    fun failureCount(job: Long): Int = store.executionRead { db -> db.sqlRows("""SELECT COUNT(*) FROM execution_events
        WHERE job_id = ? AND detail GLOB 'lost:infrastructure:*' AND id > COALESCE(
            (SELECT MAX(id) FROM execution_events WHERE job_id = ? AND detail = 'manual-retry'), 0)""", job, job) { it.getInt(1) }.single() }
    /**
     * Jobs with accepted work not yet projected or checked. With [endedSince], only active jobs and those that ended
     * since then: an ended job gains no work until a retry makes it active again, and the scan of every job's cases
     * is what makes the full form slow.
     */
    fun pendingProjectionJobs(endedSince: Long? = null): List<Long> = store.executionRead { db -> db.sqlRows("""
        SELECT j.id FROM jobs j
        WHERE j.backend = 'nomad' AND (? IS NULL OR j.status IN ('QUEUED', 'RUNNING') OR j.finished_at >= ?) AND EXISTS (SELECT 1 FROM iteration_attempts a WHERE a.job_id = j.id AND a.state = 'committed') AND (
          EXISTS (SELECT 1 FROM iteration_attempts a WHERE a.job_id = j.id AND a.state = 'committed'
            AND NOT EXISTS (SELECT 1 FROM execution_ingestion i WHERE i.job_id = a.job_id AND i.iteration_id = a.iteration_id))
          OR EXISTS (SELECT 1 FROM commands c WHERE c.job_id = j.id AND c.status IN ('DONE', 'FAILED')
            AND NOT EXISTS (SELECT 1 FROM execution_checks e WHERE e.job_id = c.job_id AND e.idx = c.idx)))
        ORDER BY j.id
    """.trimIndent(), endedSince, endedSince) { it.getLong(1) } }
    fun ingested(job: Long): Set<String> = store.executionRead { db -> db.sqlRows("SELECT iteration_id FROM execution_ingestion WHERE job_id = ?", job) { it.getString(1) }.toSet() }
    fun markIngested(job: Long, iteration: String) = store.executionTransaction { db -> db.sqlUpdate("INSERT OR IGNORE INTO execution_ingestion (job_id, iteration_id) VALUES (?, ?)", job, iteration) }
    private val lastObserved = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    fun observed(id: String, detail: String, at: Long = now()) {
        val truncated = detail.take(2048)
        val prior = lastObserved[id]
        if (prior != null && prior.first == truncated && at - prior.second in 0 until OBSERVED_REFRESH_MS) return
        val changed = store.executionTransaction { db ->
            db.sqlUpdate(
                "UPDATE execution_sessions SET observation = ?, observed_at = ? WHERE id = ? AND desired != 'stop' AND (observation IS NOT ? OR observed_at IS NULL OR observed_at <= ?)",
                truncated, at, id, truncated, at - OBSERVED_REFRESH_MS,
            )
        }
        if (changed > 0 || prior == null) {
            if (lastObserved.size > 4096) lastObserved.clear()
            lastObserved[id] = truncated to at
        }
    }
    fun checkComplete(job: Long, index: Int, detail: String) = store.executionTransaction { db ->
        db.sqlUpdate("INSERT OR REPLACE INTO execution_checks (job_id, idx, detail) VALUES (?, ?, ?)", job, index, detail.take(1024))
    }

    fun checkCompleteBatch(job: Long, checks: List<Pair<Int, String>>) {
        if (checks.isEmpty()) return
        store.executionTransaction { db ->
            for ((index, detail) in checks) {
                db.sqlUpdate("INSERT OR REPLACE INTO execution_checks (job_id, idx, detail) VALUES (?, ?, ?)", job, index, detail.take(1024))
            }
        }
    }
    fun pauseClock(job: Long) = store.executionTransaction { db ->
        db.pauseClockIfStopped(job, now())
    }
    /** Hold only before the first solve, while the evaluated width and the user's pause still match. */
    internal fun holdPreparedAdmission(job: Long, hold: PreparedAdmissionHold, message: String, expectedSessionVcpus: Int) =
        store.executionTransaction { db ->
            val held = db.sqlUpdate("""UPDATE jobs SET paused = 1, error = ?, prepared_admission_hold = ?
                WHERE id = ? AND backend = 'nomad' AND status IN ('QUEUED', 'RUNNING')
                AND paused = 0 AND cancel_requested = 0 AND session_vcpus = ?
                AND EXISTS (SELECT 1 FROM iteration_attempts WHERE job_id = ? AND iteration_id = ? AND state = 'committed')
                AND NOT EXISTS (SELECT 1 FROM execution_sessions WHERE job_id = ? AND execution_class = 'solve')""",
                message, Json.encodeToString(hold), job, expectedSessionVcpus, job, PREPARATION, job)
            if (held == 1) db.event(job, null, "admission-held:$message", now())
        }

    fun failIfActive(job: Long, error: String, expectedSessionVcpus: Int? = null) =
        store.executionTransaction { db -> db.failActive(job, error, now(), expectedSessionVcpus) }

    private fun Tx.failActive(job: Long, error: String, at: Long, expectedSessionVcpus: Int? = null) {
        val changed = sqlUpdate("""UPDATE jobs SET status = 'FAILED', error = ?, finished_at = ?,
            run_ms = run_ms + COALESCE(? - running_since, 0), running_since = NULL, local = 0, paused = 0, prepared_admission_hold = NULL
            WHERE id = ? AND backend = 'nomad' AND status IN ('QUEUED', 'RUNNING') AND cancel_requested = 0
            AND (? IS NULL OR session_vcpus = ?)""", error, at, at, job, expectedSessionVcpus, expectedSessionVcpus)
        if (changed == 0) return
        stopWork(job, "failed", at)
        event(job, null, "failed:${error.take(1024)}", at)
    }
    fun finishIfComplete(job: Long): Boolean = store.executionTransaction { db ->
        val at = now()
        val finished = db.sqlUpdate("UPDATE jobs SET status = 'DONE', finished_at = ?, run_ms = run_ms + COALESCE(? - running_since, 0), running_since = NULL, local = 0, paused = 0 WHERE id = ? AND backend = 'nomad' AND status IN ('QUEUED', 'RUNNING') AND cancel_requested = 0 AND EXISTS (SELECT 1 FROM commands WHERE job_id = ?) AND NOT EXISTS (SELECT 1 FROM commands c WHERE c.job_id = ? AND (c.status NOT IN ('DONE', 'FAILED') OR NOT EXISTS (SELECT 1 FROM execution_checks e WHERE e.job_id = c.job_id AND e.idx = c.idx))) AND NOT EXISTS (SELECT 1 FROM iteration_attempts a WHERE a.job_id = ? AND a.state = 'committed' AND NOT EXISTS (SELECT 1 FROM execution_ingestion i WHERE i.job_id = a.job_id AND i.iteration_id = a.iteration_id))", at, at, job, job, job, job) == 1
        if (finished) {
            // Stop every remaining live session and enqueue its STOP outbox intent in the same transaction so a crash
            // right after completion cannot leave non-STOP sessions on a DONE job.
            db.sqlRows("SELECT $SESSION_COLUMNS FROM execution_sessions WHERE job_id = ? AND desired != 'stop'", job, map = ::sessionRow).forEach { s ->
                db.sqlUpdate("UPDATE execution_sessions SET desired = 'stop', observation = 'completed' WHERE id = ?", s.id)
                db.sqlRows("SELECT * FROM iteration_attempts WHERE session_id = ? AND state IN $ACTIVE_ATTEMPTS", s.id, map = ::attemptRow)
                    .forEach { db.invalidate(it, "lost", at) }
                db.stopIntent(s)
                db.event(s.jobId, s.id, "lost:completed", at)
            }
        }
        finished
    }
    fun preparationSelection(owner: AttemptOwner, requestHash: String? = null): List<List<Problem>>? = store.executionRead { db ->
        val attempt = db.attempt(owner, now())
        require(isPreparationIteration(attempt.iteration) && attempt.state == AttemptState.PREPARING)
        db.sqlRows("SELECT request_hash, selected FROM execution_selections WHERE job_id = ? AND generation = ?", attempt.jobId, owner.generation) {
            if (requestHash != null && it.getString(1) != requestHash) throw ExecutionFenced("selection request changed")
            Json.decodeFromString<List<List<Problem>>>(it.getString(2))
        }.singleOrNull()
    }
    fun approvePreparationSelection(owner: AttemptOwner, requestHash: String, selected: List<List<Problem>>): List<List<Problem>> = store.executionTransaction { db ->
        val attempt = db.attempt(owner, now())
        require(isPreparationIteration(attempt.iteration) && attempt.state == AttemptState.PREPARING)
        val prior = db.sqlRows("SELECT request_hash, selected FROM execution_selections WHERE job_id = ? AND generation = ?", attempt.jobId, owner.generation) {
            if (it.getString(1) != requestHash) throw ExecutionFenced("selection request changed")
            Json.decodeFromString<List<List<Problem>>>(it.getString(2))
        }.singleOrNull()
        if (prior != null) return@executionTransaction prior
        db.sqlUpdate("INSERT INTO execution_selections (job_id, generation, request_hash, selected) VALUES (?, ?, ?, ?)", attempt.jobId, owner.generation, requestHash, Json.encodeToString(selected))
        db.event(attempt.jobId, owner.session, "selection-approved:${selected.sumOf { it.size }}", now())
        selected
    }
    fun acceptedPreparationSelection(owner: AttemptOwner): List<List<Problem>> = store.executionRead { db ->
        val attempt = db.findAttempt(owner) ?: throw ExecutionFenced("unknown preparation attempt")
        db.sqlRows("SELECT selected FROM execution_selections WHERE job_id = ? AND generation = ?", attempt.jobId, owner.generation) {
            Json.decodeFromString<List<List<Problem>>>(it.getString(1))
        }.singleOrNull() ?: throw ExecutionFenced("preparation selection was not approved")
    }

    /** The native worker's held CPU (mCPU), of the sessions [cpu] counts, and memory (MiB), of every session. */
    fun nativeReservation(cpu: NativeCpu = NativeCpu.ALL): Pair<Long, Long> = store.executionRead { db -> nativeReservation(db, cpu) }

    // Only active jobs' sessions hold the Mac: an ended job's session left unstopped (its stop not yet observed) must not
    // keep every other job off it.
    private fun nativeReservation(db: Tx, cpu: NativeCpu): Pair<Long, Long> =
        db.sqlRows("""SELECT COALESCE(SUM(CASE WHEN ? = 'ALL' OR ? = (CASE s.execution_class WHEN 'solve' THEN 'SOLVES' ELSE 'BUILDS' END)
                THEN json_extract(s.budget, '$.cpuMillis') ELSE 0 END),0), COALESCE(SUM(json_extract(s.budget, '$.memoryMiB')),0)
            FROM execution_sessions s JOIN jobs j ON j.id = s.job_id
            WHERE s.desired != 'stop' AND s.cpu_enforcement = ? AND j.status IN ('QUEUED', 'RUNNING')""".trimIndent(), cpu.name, cpu.name, CpuEnforcement.ADVISORY_NATIVE.stored) {
            it.getLong(1) to it.getLong(2)
        }.single()
    fun nativeOwnedByAnother(job: Long): Boolean = store.executionRead { db -> nativeOwnedByAnother(db, job) }

    private fun nativeOwnedByAnother(db: Tx, job: Long): Boolean =
        db.sqlRows("SELECT 1 FROM execution_sessions s JOIN jobs j ON j.id = s.job_id WHERE s.job_id != ? AND s.desired != 'stop' AND s.cpu_enforcement = ? AND j.status IN ('QUEUED', 'RUNNING') LIMIT 1",
            job, CpuEnforcement.ADVISORY_NATIVE.stored) { true }.isNotEmpty()

    private fun hasLiveSession(db: Tx, job: Long, executionClass: ExecutionClass): Boolean =
        db.sqlRows("SELECT 1 FROM execution_sessions WHERE job_id = ? AND execution_class = ? AND desired != 'stop' LIMIT 1",
            job, executionClass.stored) { true }.isNotEmpty()

    private fun Tx.hasLivePrimaryPreparation(job: Long): Boolean =
        sqlRows("""SELECT 1 FROM execution_sessions
            WHERE job_id = ? AND execution_class = 'prepare' AND desired != 'stop'
              AND (placement IS NULL OR COALESCE(json_extract(placement, '$.preparationIteration'), '') = '')
            LIMIT 1""", job) { true }.isNotEmpty()

    private fun nativeSolveReservation(db: Tx, job: Long): Long =
        db.sqlRows("""SELECT COALESCE(SUM(json_extract(budget, '$.cpuMillis')), 0)
            FROM execution_sessions WHERE job_id = ? AND execution_class = ? AND desired != 'stop' AND cpu_enforcement = ?""",
            job, ExecutionClass.SOLVE.stored, CpuEnforcement.ADVISORY_NATIVE.stored) { it.getLong(1) }.single()

    internal fun storedQueueRecipe(job: Long): NomadQueueSettings? = store.executionRead { db ->
        db.sqlRows("SELECT settings FROM execution_queue_recipes WHERE job_id = ?", job) { it.getString(1) }
            .singleOrNull()?.let { Json.decodeFromString(it) }
    }

    fun queueRecipe(job: Long, proposed: NomadQueueSettings): NomadQueueSettings {
        storedQueueRecipe(job)?.let { return it }
        return store.executionTransaction { db ->
            val prior = db.sqlRows("SELECT settings FROM execution_queue_recipes WHERE job_id = ?", job) { it.getString(1) }.singleOrNull()
            if (prior != null) return@executionTransaction Json.decodeFromString(prior)
            require(store.jobHeader(job)?.backend == Backend.NOMAD)
            db.sqlUpdate("INSERT INTO execution_queue_recipes (job_id, settings) VALUES (?, ?)", job, Json.encodeToString(proposed))
            proposed
        }
    }

    fun pendingDomainCompletion(): List<Long> = store.executionRead { db ->
        db.sqlRows("SELECT j.id FROM jobs j WHERE j.backend = 'nomad' AND j.origin = 'scheduled' AND j.bench = 1 AND j.status IN ('DONE', 'FAILED') AND NOT EXISTS (SELECT 1 FROM execution_events e WHERE e.job_id = j.id AND e.detail = 'domain-completed') ORDER BY j.id LIMIT 100") { it.getLong(1) }
    }
    fun domainCompleted(job: Long) = store.executionTransaction { db -> db.event(job, null, "domain-completed", now()) }

    fun checksComplete(job: Long): Set<Int> = store.executionRead { db -> db.sqlRows("SELECT idx FROM execution_checks WHERE job_id = ?", job) { it.getInt(1) }.toSet() }

    /** Whether [jobId]'s execution began: its recipe was frozen for admission, or a session was opened for it. */
    internal fun started(db: Tx, jobId: Long): Boolean =
        db.sqlRows("SELECT 1 FROM execution_queue_recipes WHERE job_id = ? UNION ALL SELECT 1 FROM execution_sessions WHERE job_id = ? LIMIT 1",
            jobId, jobId) { true }.isNotEmpty()

    /** Whether a session of [jobId] may still run: one not told to stop, or whose stop Nomad has not acknowledged. */
    internal fun unstopped(db: Tx, jobId: Long): Boolean =
        db.sqlRows("""SELECT 1 FROM execution_sessions s WHERE s.job_id = ? AND (s.desired != 'stop' OR NOT EXISTS (
            SELECT 1 FROM execution_outbox o WHERE o.id = s.id || ':stop' AND o.acknowledged = 1)) LIMIT 1""", jobId) { true }.isNotEmpty()

    internal fun cancelIn(db: Tx, jobId: Long, at: Long) {
        db.stopWork(jobId, "cancelled", at)
        db.sqlUpdate("UPDATE jobs SET status = 'CANCELLED', cancel_requested = 1, finished_at = ?, run_ms = run_ms + COALESCE(? - running_since, 0), " +
            "running_since = NULL, local = 0, paused = 0, error = CASE WHEN prepared_admission_hold IS NULL THEN error ELSE NULL END, " +
            "prepared_admission_hold = NULL WHERE id = ?", at, at, jobId)
        db.event(jobId, null, "cancelled", at)
    }

    /** End [job]'s work: its active attempts become [attemptState], every session of it is told to stop, and its
     *  unfinished commands are cancelled. */
    private fun Tx.stopWork(job: Long, attemptState: String, at: Long) {
        sqlRows("SELECT * FROM iteration_attempts WHERE job_id = ? AND state IN $ACTIVE_ATTEMPTS", job, map = ::attemptRow)
            .forEach { invalidate(it, attemptState, at) }
        sqlRows("SELECT $SESSION_COLUMNS FROM execution_sessions WHERE job_id = ?", job, map = ::sessionRow).forEach { s ->
            sqlUpdate("UPDATE execution_sessions SET desired = 'stop' WHERE id = ?", s.id)
            stopIntent(s)
        }
        sqlUpdate("UPDATE commands SET status = 'CANCELLED', host = NULL WHERE job_id = ? AND status IN ('QUEUED', 'RUNNING')", job)
    }

    private fun Tx.stopIntent(s: ExecutionSession) {
        sqlUpdate("INSERT OR IGNORE INTO execution_outbox (id, job_id, session_id, operation, payload) VALUES (?, ?, ?, 'stop', ?)", "${s.id}:stop", s.jobId, s.id, s.nomadJobId)
    }
    private fun Tx.session(id: String) = sqlRows("SELECT $SESSION_COLUMNS FROM execution_sessions WHERE id = ?", id, map = ::sessionRow).singleOrNull()
    private fun Tx.authenticate(id: String, token: String, allocation: String? = null): ExecutionSession {
        val s = session(id) ?: throw ExecutionFenced("unknown session")
        val hash = sqlRows("SELECT token_hash FROM execution_sessions WHERE id = ?", id) { it.getString(1) }.single()
        if (!MessageDigest.isEqual(hash.toByteArray(), digest(token).toByteArray())) throw ExecutionFenced("invalid credential")
        if (s.desired == Desired.STOP || (allocation != null && s.allocation != allocation)) throw ExecutionFenced("session fenced")
        val job = store.jobHeader(s.jobId)!!
        if (job.backend != Backend.NOMAD || job.cancelRequested || job.status.isTerminal) throw ExecutionFenced("experiment fenced")
        return s
    }
    private fun Tx.findAttempt(o: AttemptOwner): Attempt? {
        val a = sqlRows("SELECT * FROM iteration_attempts WHERE session_id = ? AND allocation_id = ? AND iteration_id = ? AND generation = ?", o.session, o.allocation, o.iteration, o.generation, map = ::attemptRow).singleOrNull() ?: return null
        if (!MessageDigest.isEqual(a.tokenHash.toByteArray(), digest(o.token).toByteArray())) throw ExecutionFenced("invalid attempt credential")
        return a
    }
    private fun Tx.attempt(o: AttemptOwner, at: Long): Attempt {
        val a = findAttempt(o) ?: throw ExecutionFenced("unknown attempt")
        val s = session(o.session) ?: throw ExecutionFenced("unknown session")
        val job = store.jobHeader(a.jobId)!!
        if (s.desired == Desired.STOP || s.allocation != o.allocation || !a.state.isActive || a.leaseUntil <= at || job.cancelRequested || job.backend != Backend.NOMAD || job.status !in setOf(Status.RUNNING, Status.QUEUED)) throw ExecutionFenced("attempt fenced")
        return a
    }
    private fun Tx.expire(jobId: Long, at: Long) {
        var stoppedAny = false
        sqlRows("SELECT DISTINCT session_id FROM iteration_attempts WHERE job_id = ? AND state IN $ACTIVE_ATTEMPTS AND lease_until <= ?", jobId, at) { it.getString(1) }
            .forEach { id ->
                // The worker that let one lease lapse is lost: every row it still holds goes back whole, whether or not
                // that attempt's own lease has run out yet.
                sqlRows("SELECT * FROM iteration_attempts WHERE session_id = ? AND state IN $ACTIVE_ATTEMPTS", id, map = ::attemptRow)
                    .forEach { invalidate(it, "lost", at) }
                // Expired credentials cannot bind again and fetch a fresh iteration.
                val s = session(id)!!
                sqlUpdate("UPDATE execution_sessions SET desired = 'stop', observation = 'lease-expired' WHERE id = ?", id)
                event(jobId, id, "lost:infrastructure:lease-expired", at)
                stopIntent(s)
                stoppedAny = true
            }
        if (stoppedAny) pauseClockIfStopped(jobId, at)
    }
    private fun Tx.invalidate(a: Attempt, state: String, at: Long) {
        sqlUpdate("UPDATE iteration_attempts SET state = ?, finished_at = ? WHERE job_id = ? AND iteration_id = ? AND generation = ?", state, at, a.jobId, a.iteration, a.generation)
        for (index in a.indices) {
            sqlUpdate("UPDATE commands SET status = 'QUEUED', host = NULL, exit_code = NULL, started_at = NULL, finished_at = NULL, phase = NULL WHERE job_id = ? AND idx = ?", a.jobId, index)
            sqlUpdate("UPDATE cases SET record = NULL, lab_check = NULL, stdout = NULL WHERE job_id = ? AND idx = ?", a.jobId, index)
        }
        event(a.jobId, a.session, "$state:${a.iteration}:${a.generation}", at)
    }
    private data class IterationRow(val index: Int, val status: String, val host: String?, val key: String)
    private fun Tx.iterations(jobId: Long): Map<String, List<IterationRow>> = sqlRows(
        "SELECT m.idx, m.status, m.host, c.problem_idx, c.seed, c.repeat FROM commands m LEFT JOIN cases c ON c.job_id = m.job_id AND c.idx = m.idx WHERE m.job_id = ? ORDER BY m.idx", jobId,
    ) { r ->
        val key = if (r.getObject("problem_idx") == null) "command:${r.getInt("idx")}" else "${r.getInt("problem_idx")}:${r.getObject("seed") ?: "none"}:${r.getInt("repeat")}"
        IterationRow(r.getInt("idx"), r.getString("status"), r.getString("host"), key)
    }.groupBy { it.key }
    /** How many [detail] events [job] logged since its last manual retry. */
    private fun Tx.countSinceRetry(job: Long, detail: String): Int =
        sqlRows("""SELECT COUNT(*) FROM execution_events WHERE job_id = ? AND detail = ? AND id > COALESCE(
            (SELECT MAX(id) FROM execution_events WHERE job_id = ? AND detail = 'manual-retry'), 0)""",
            job, detail, job) { it.getInt(1) }.single()
    private fun Tx.event(job: Long, session: String?, detail: String, at: Long) =sqlUpdate("INSERT INTO execution_events (job_id, session_id, detail, at) VALUES (?, ?, ?, ?)", job, session, detail, at)

    companion object {
        private const val SOLVE_WIDTH_CHANGED = "solve-width-changed"
        private const val SUPPLEMENTAL_REJECTED_PREFIX = "supplemental-preparation-rejected:"
        private const val OBSERVED_REFRESH_MS = 30_000L
        const val LEASE_MS = 90_000L
        /** The iteration id of a job's preparation: the one accepted result that carries a [PreparationResult]. */
        const val PREPARATION = "preparation"
        private val SUPPLEMENTAL_PREPARATION = Regex("^preparation:[a-z0-9]+:[a-z0-9_]+$")
        internal fun platformPreparation(os: String, arch: String): String = "$PREPARATION:$os:$arch".also {
            require(isSupplementalPreparation(it)) { "invalid platform preparation id $it" }
        }
        internal fun isSupplementalPreparation(iteration: String): Boolean = SUPPLEMENTAL_PREPARATION.matches(iteration)
        internal fun isPreparationIteration(iteration: String): Boolean = iteration == PREPARATION || isSupplementalPreparation(iteration)
        /** Logical and projected path for an artifact of [iteration]; supplemental preparations namespace `preparation/`. */
        internal fun preparationArtifactName(iteration: String, name: String): String =
            if (isSupplementalPreparation(iteration) && name.startsWith("preparation/")) {
                "preparation/${iteration.removePrefix("$PREPARATION:").replace(':', '-')}/${name.removePrefix("preparation/")}"
            } else name
        private val ACTIVE_ATTEMPTS = AttemptState.ACTIVE_SQL
        /** What a worker may name a claim ([claim]): a random hex string of its choosing. */
        internal val CLAIM_ID = Regex("[0-9a-f]{16,64}")
        private val random = SecureRandom()
        fun token(): String = ByteArray(32).also(random::nextBytes).hex()
        internal fun digest(value: String) = sha256Hex(value)
        private fun claimToken(secret: String, iteration: String, generation: Int): String {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
            return mac.doFinal("$iteration:$generation".toByteArray()).hex()
        }
        /** What [sessionRow] reads. Sessions are scanned on every coordinator pass; `SELECT *` would also read each manifest. */
        private const val SESSION_COLUMNS = "id, job_id, generation, execution_class, release, budget, nomad_job_id, desired, allocation_id, node_id"
        private fun sessionRow(r: ResultSet) = ExecutionSession(r.getString("id"), r.getLong("job_id"), r.getInt("generation"), ExecutionClass.of(r.getString("execution_class")), r.getString("release"), Json.decodeFromString(r.getString("budget")), r.getString("nomad_job_id"), Desired.of(r.getString("desired")), r.getString("allocation_id"), r.getString("node_id"))
        private data class Attempt(val jobId: Long, val iteration: String, val generation: Int, val session: String, val indices: List<Int>, val state: AttemptState, val leaseUntil: Long, val tokenHash: String, val result: String?, val parallel: Int, val resultSha256: String? = null, val claim: String? = null) {
            /** Whether [offered] is the result this attempt committed: by the digest of the whole result once it was kept
             *  slim, by the result itself before. */
            fun accepts(offered: IterationResult): Boolean = Json.encodeToString(offered).let { whole ->
                if (resultSha256 != null) digest(whole) == resultSha256 else result == whole
            }
        }
        private fun attemptRow(r: ResultSet) = Attempt(r.getLong("job_id"), r.getString("iteration_id"), r.getInt("generation"), r.getString("session_id"), Json.decodeFromString<List<Int>>(r.getString("indices")), AttemptState.of(r.getString("state")), r.getLong("lease_until"), r.getString("token_hash"), r.getString("result"), r.getInt("parallel_limit"), r.getString("result_sha256"), r.getString("claim_id"))
        /** [result] as a committed attempt keeps it: without its case records, which `cases` keeps. */
        internal fun slim(result: IterationResult) = result.copy(cases = result.cases.map { it.copy(record = null) })
    }
}

