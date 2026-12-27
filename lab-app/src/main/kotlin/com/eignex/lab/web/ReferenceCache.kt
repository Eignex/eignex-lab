package com.eignex.lab.web

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*

import io.ktor.http.Parameters

/**
 * The reference page's reads, kept between loads: the coverage and conflict tables scan every reference row, and a
 * scoreboard scores a Klause run's cases against them. Once a reference row changes, a job finishes, or a check
 * updates, a kept read is still served and recomputed on one background thread, so a page load never waits on a
 * recompute it already has an answer for. A scoreboard of a run still active is not cached.
 */
internal class ReferenceCache(private val store: Store) : AutoCloseable {
    private class Kept<T>(val version: String, val value: T)

    private class Tables(val coverage: List<ReferenceCoverage>, val conflicts: List<Disagreement>)

    @Volatile private var tables: Kept<Tables>? = null

    private val boards = Lru<String, Kept<ScoreboardView>>(BOARDS)
    private val inputs = Lru<String, Kept<ScoreInputs>>(INPUTS)
    private val inFlightBoards = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<ScoreboardView>>()
    private val inFlightInputs = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<ScoreInputs>>()

    private val refreshing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val background = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "reference-refresh").apply { isDaemon = true }
    }

    private fun tableVersion() = store.references.stamp().toString()

    private fun boardVersion() =
        "${store.references.stamp()}/${store.references.featureRevision()}/${store.lastFinished()}/${store.plans.checkRevision()}"

    private fun later(key: String, work: () -> Unit) {
        if (!refreshing.add(key)) return
        background.execute {
            try {
                work()
            } catch (e: Exception) {
                println("reference refresh of $key failed: ${e.message}")
            } finally {
                refreshing.remove(key)
            }
        }
    }

    private fun computeTables(version: String) =
        Kept(version, Tables(store.references.coverage(), store.references.conflicts())).also { tables = it }

    /** The tables, served stale while recomputed; computed once, by one caller, when none is kept yet. */
    private fun tables(): Tables {
        val version = tableVersion()
        val kept = tables ?: synchronized(cold) { tables ?: computeTables(version) }
        if (kept.version != version) later("tables") { computeTables(tableVersion()) }
        return kept.value
    }

    private val cold = Any()

    fun coverage(): List<ReferenceCoverage> = tables().coverage

    fun conflicts(): List<Disagreement> = tables().conflicts

    /**
     * [scoreboardView] of [params], kept per the parameters a scoreboard reads ([SCOREBOARD_PARAMS]) and served stale
     * while it is recomputed: the reference search's own parameters on the same page do not make another board.
     * Evicts and recomputes live if the requested or cached job has become active (e.g. retried) or was deleted.
     */
    fun scoreboard(params: Parameters): ScoreboardView {
        val key = params.entries().filter { it.key in SCOREBOARD_PARAMS }.sortedBy { it.key }
            .joinToString("&") { (k, v) -> "$k=${v.joinToString(",")}" }
        val version = boardVersion()
        val requestedJob = params["job"]?.toLongOrNull()
        if (requestedJob != null && store.jobStatus(requestedJob)?.isActive == true) {
            boards.remove(key)
            return board(key, params, version)
        }
        val kept = boards[key]
        if (kept != null) {
            val keptJob = kept.value.job
            if (keptJob != null) {
                val status = store.jobStatus(keptJob.id)
                if (status == null || status.isActive || status != keptJob.status) {
                    boards.remove(key)
                    return board(key, params, version)
                }
            }
            if (kept.version != version) later("board $key") { board(key, params, boardVersion()) }
            return kept.value
        }
        return singleFlight(inFlightBoards, "$key@$version") {
            boards[key]?.takeIf { it.version == version && it.value.job?.status?.isActive != true }?.value
                ?: board(key, params, version)
        }
    }

    /** A finished run's [ScoreInputs], kept until references or checks move: changing grouping or filters only regroups. */
    private fun inputs(job: Job, label: String?): ScoreInputs {
        if (job.status.isActive) return scoreInputs(store, job.id, label)
        val key = "${job.id}/$label/${job.finishedAt}"
        val stamp = boardVersion()
        inputs[key]?.takeIf { it.version == stamp }?.let { return it.value }
        return singleFlight(inFlightInputs, "$key@$stamp") {
            inputs[key]?.takeIf { it.version == stamp }?.value
                ?: scoreInputs(store, job.id, label).also { inputs[key] = Kept(stamp, it) }
        }
    }

    private fun <T> singleFlight(
        inFlight: java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<T>>,
        flightKey: String,
        compute: () -> T,
    ): T {
        val created = java.util.concurrent.CompletableFuture<T>()
        val existing = inFlight.putIfAbsent(flightKey, created)
        if (existing != null) {
            return try {
                existing.get()
            } catch (failure: java.util.concurrent.ExecutionException) {
                throw failure.cause ?: failure
            }
        }
        return try {
            val value = compute()
            created.complete(value)
            value
        } catch (failure: Throwable) {
            created.completeExceptionally(failure)
            throw failure
        } finally {
            inFlight.remove(flightKey, created)
        }
    }

    private fun board(key: String, params: Parameters, version: String): ScoreboardView =
        scoreboardView(store, params, ::inputs).also { view ->
            if (view.job?.status?.isActive == true) boards.remove(key)
            else boards[key] = Kept(version, view)
        }

    /** The default page's reads, computed before anyone asks so the first load after a restart is quick too. */
    fun warm() = later("warm") {
        computeTables(tableVersion())
        board("", Parameters.Empty, boardVersion())
    }

    /** Stop the background recomputes; one under way is interrupted. */
    override fun close() {
        background.shutdownNow()
    }

    private companion object {
        const val BOARDS = 64
        const val INPUTS = 8

        /** The parameters [scoreboardView] reads. */
        val SCOREBOARD_PARAMS =
            setOf("job", "arm", "by", "scoring", "group", "against") + Dimension.entries.map { it.name.lowercase() }
    }
}

internal class ScoreboardView(
    /** The latest finished run of each Klause schedule. */
    val scheduledRuns: List<Job>,
    /** Recent finished Klause runs beyond [scheduledRuns]. */
    val recentRuns: List<Job>,
    val job: Job?,
    val arms: List<String>,
    val arm: String?,
    val by: Dimension,
    val filters: Map<Dimension, String>,
    val scoring: Scoring,
    /** Every value each dimension takes over the run's problems, for the filters. */
    val options: Map<Dimension, List<String>>,
    val board: Board?,
    /** A cell's problems, when one was opened: its group and reference solver, and the problems worst first. */
    val cell: Pair<String, String>?,
    val problems: List<ScoreProblem>,
    /** The arm's solver solution claims by how far each was checked against its source ([WitnessCheck]). */
    val witnesses: Map<WitnessCheck, Int> = emptyMap(),
) {
    /** All runs listed in the run picker, scheduled first then recent. */
    val runs: List<Job> get() = scheduledRuns + recentRuns
}

/** What a scoreboard of one arm of a run reads: its cases, and their problems' reference rows and features. */
internal class ScoreInputs(
    val cases: List<CaseResult>,
    val references: Map<ProblemKey, List<Reference>>,
    val features: Map<ProblemKey, ProblemFeatures>,
)

internal fun scoreInputs(store: Store, job: Long, label: String?): ScoreInputs {
    val cases = OptimumClaims.qualify(store, store.plans.scoringCases(job)).filter { it.arm == label }
    val keys = cases.map { it.problem.referenceKey }.distinct()
    val features = Scoreboard.mergedFeatures(cases, store.references.features(keys))
    return ScoreInputs(cases, References.matching(store.references.current(keys), cases), features)
}

/** Whether [spec] is an uninstrumented solver experiment (not analysis, profile, script, instrumented, or reference-only). */
private fun isCandidateSpec(spec: ExperimentSpec): Boolean =
    !spec.isAnalysis && !spec.isProfile && !spec.isScript && !spec.instrumented &&
        Experiments.arms(spec).any { it.values["backend"] != REFERENCE_BACKEND }

/**
 * Latest finished run of each Klause schedule plus recent finished Klause jobs, excluding non-solver benchmarks
 * (jobs whose workloads are neither legacy recipes nor `solver-v1` benches) and confirmation reruns.
 */
internal fun candidateRuns(store: Store): Pair<List<Job>, List<Job>> {
    val schedules = store.schedules.all().filter { schedule ->
        !schedule.experiment.isAnalysis && !schedule.experiment.isProfile && !schedule.experiment.isScript &&
            !schedule.experiment.instrumented &&
            Experiments.arms(schedule.experiment).none { it.values["backend"] == REFERENCE_BACKEND }
    }
    val scheduledIds = schedules.mapNotNull { store.lastDoneOfSeries(it.name) }
    val scheduledRaw = store.jobsByIds(scheduledIds)
    val scheduledSet = scheduledRaw.mapTo(HashSet()) { it.id }
    val recentRaw = store.jobs(limit = RECENT_SCAN, withCommands = false).filter { job ->
        job.status == Status.DONE &&
            job.id !in scheduledSet &&
            job.origin !is JobOrigin.Confirmation &&
            isCandidateSpec(job.experiment)
    }
    val solverIds = store.plans.solverJobIds((scheduledRaw + recentRaw).map { it.id })
    val scheduled = scheduledRaw.filter { it.id in solverIds }.sortedByDescending { it.finishedAt ?: it.id }
    val recent = recentRaw.filter { it.id in solverIds }.take(RECENT_LIMIT)
    return scheduled to recent
}

/** Pick the first grouping dimension with real (non-catch-all) values, defaulting to [Dimension.THEME]. */
private fun defaultDimension(options: Map<Dimension, List<String>>): Dimension =
    DEFAULT_DIMENSIONS.firstOrNull { d -> options[d].orEmpty().any { !Scoreboard.isCatchAll(it) } } ?: Dimension.THEME

/**
 * The scoreboard for [params]: `job` (default the latest scheduled or recent Klause run), `arm`, `by`, a filter per
 * dimension named by it, `scoring`, and `group` with `against` to open a cell.
 */
internal fun scoreboardView(
    store: Store,
    params: Parameters,
    inputs: (Job, String?) -> ScoreInputs = { job, label -> scoreInputs(store, job.id, label) },
): ScoreboardView {
    val (scheduledRuns, recentRuns) = candidateRuns(store)
    val job = params["job"]?.toLongOrNull()?.let(store::job)
        ?: scheduledRuns.firstOrNull()
        ?: recentRuns.firstOrNull()
    val explicitBy = params["by"]?.let { v -> Dimension.entries.firstOrNull { it.name.equals(v, ignoreCase = true) } }
    val filters = Dimension.entries.mapNotNull { d ->
        params[d.name.lowercase()]?.takeIf { it.isNotBlank() }?.let { d to it }
    }.toMap()
    val scoring = if (params["scoring"].equals("incomplete", ignoreCase = true)) Scoring.INCOMPLETE else Scoring.COMPLETE
    if (job == null) {
        return ScoreboardView(
            scheduledRuns, recentRuns, null, emptyList(), null, explicitBy ?: Dimension.THEME, filters, scoring,
            emptyMap(), null, null, emptyList(),
        )
    }
    val planned = store.plans.arms(job.id)
    val candidateArms = planned.filter { it.arm.values["backend"] != REFERENCE_BACKEND }.ifEmpty { planned }
    val label = params["arm"]?.takeIf { a -> candidateArms.any { it.arm.label == a } }
        ?: candidateArms.firstOrNull()?.arm?.label
    val arm = candidateArms.firstOrNull { it.arm.label == label }?.arm
        ?: return ScoreboardView(
            scheduledRuns, recentRuns, job, emptyList(), null, explicitBy ?: Dimension.THEME, filters, scoring,
            emptyMap(), null, null, emptyList(),
        )
    val (cases, references, features) = inputs(job, label).let { Triple(it.cases, it.references, it.features) }
    val problems = cases.distinctBy { it.problem.referenceKey }.map { it.problem }
    val options = Dimension.entries.associateWith { d ->
        Scoreboard.sortOptions(
            d,
            problems.flatMap { p ->
                val key = p.referenceKey
                Scoreboard.values(d, p, features[key], references[key].orEmpty())
            }.distinct(),
        )
    }
    val by = explicitBy ?: defaultDimension(options)
    val board = Scoreboard.board(cases, arm, references, features, by, filters, scoring)
    val cell = params["against"]?.takeIf { it.isNotBlank() }?.let { against -> (params["group"]?.takeIf { it.isNotBlank() } ?: "all") to against }
    val opened = cell?.let { (group, against) ->
        Scoreboard.problems(cases, arm, references, features, by, group, against, filters, scoring)
    }.orEmpty()
    val witnesses = cases.mapNotNull { Outcome.of(it.record) }.filter { it.claimedSolution }.mapNotNull { it.witness }
        .groupingBy { it }.eachCount()
    return ScoreboardView(
        scheduledRuns, recentRuns, job, candidateArms.map { it.arm.label }, label, by, filters, scoring,
        options, board, cell, opened, witnesses,
    )
}

private const val RECENT_SCAN = 60
private const val RECENT_LIMIT = 15
private val DEFAULT_DIMENSIONS = listOf(Dimension.THEME, Dimension.FORMAT, Dimension.SUITE)
