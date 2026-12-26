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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.TimeUnit

/** What submitting an experiment came to ([ExperimentService.submit]). */
sealed interface Submission {
    /** Queued as a new job. */
    data class Queued(val created: Created) : Submission

    /** Refused for what it names: an analysis of captures that are gone, or of a job that has not ended. */
    data class Refused(val reason: String) : Submission

}

/** Submitting experiments: the checks a submission passes, where the lab places it, and queueing it as a job. */
class ExperimentService internal constructor(
    private val config: Config,
    private val store: Store,
    private val placement: PlacementPolicy,
    private val trust: (String) -> Trust,
) {

    /**
     * Queue the experiment [input] describes, with defaults for an analysis ([analysisDefaults]). A malformed or
     * unplaceable one is refused as an [IllegalArgumentException]; one that conflicts with what the lab holds is a
     * [Submission.Refused].
     */
    suspend fun submit(input: JsonObject): Submission {
        // Public placement input is tags only; the lab records its resolved host in the stored recipe.
        val body = analysisDefaults(experimentInput(input))
        val submitted = Json.decodeFromJsonElement(ExperimentSpec.serializer(), body)
        Experiments.requirePlainName(submitted.name)
        return queue(submitted)
    }

    /**
     * Queue, as a new job, the workloads of ended bench job [id]'s cases [indices], or of its failed cases when none are
     * named: its recipe at the same commits with those workloads frozen ([BenchSpec.frozenCases]), every arm of each.
     * The new job plans afresh and is placed like any submission. Null when there is no such job.
     */
    suspend fun rerun(id: Long, indices: List<Int>): Submission? {
        val (job, cases) = withContext(Dispatchers.IO) { store.job(id)?.let { it to store.plans.casePlan(id) } } ?: return null
        if (job.status.isActive) return Submission.Refused("job $id has not ended")
        val original = job.experiment
        val bench = original.work.bench ?: return Submission.Refused("only a bench job's cases can be rerun; resubmit its experiment instead")
        val chosen = if (indices.isEmpty()) cases.filter { it.status == Status.FAILED } else {
            val byIndex = cases.associateBy { it.index }
            indices.distinct().map { requireNotNull(byIndex[it]) { "job $id has no case $it" } }
        }
        val frozen = chosen.mapNotNull { it.problem.benchCase }.distinctBy(BenchCases::key)
        if (frozen.isEmpty()) return Submission.Refused(if (indices.isEmpty()) "job $id has no failed cases" else "those cases name no bench workload")
        // Scheduled runs and confirmations carry '@' and '~' in their names; a rerun is an ordinary job.
        val name = original.name.substringBefore('@').substringBefore('~')
        return queue(original.copy(name = "$name-rerun-$id",
            description = "Reruns ${frozen.size} workload(s) of job $id. ${original.description}".trim())
            .withWork(Work.Bench(bench.copy(frozenCases = frozen, replayJobs = emptyMap()))))
    }

    private fun width(spec: ExperimentSpec): Int =
        Placement.widthLimit(spec, config.workers, staysLocal = Placement.localOnly(spec, JobOrigin.Submitted(spec.name)))

    private suspend fun queue(recipe: ExperimentSpec): Submission {
        // Jobs eligible for the local machine are capped to it; cloud-only tag requests use compatible cloud capacity.
        val submitted = recipe.copy(capped = emptyList())
        val given = if (NodeTags.matches(submitted.nodeTags, config.localNodeTags))
            Experiments.capToLocal(submitted, config.cores, width(submitted)) else submitted
        val origin = JobOrigin.Submitted(given.name)
        val spec = given.copy(host = placement.resolve(given, origin, checked = false))
        requireDescription(spec)
        placement.requireFits(spec)
        val coreLimit = placement.coreLimit(spec)
        val maxVcpus = if (spec.host == Experiments.AWS_HOST) coreLimit else width(spec)
        Experiments.validate(spec, maxVcpus, coreLimit)
        spec.work.analysis?.let { return analysis(spec, it) }
        val arms = Experiments.arms(spec)
        val sessionVcpus = Experiments.defaultSessionVcpus(spec, config.defaultParallel, maxVcpus)
        requireFrozenAdmission(config, spec, origin, sessionVcpus, arms)
        for (ref in arms.map { it.ref }.distinct()) requireRef(ref, Repositories.source(spec.repository), trust(spec.repository))
        val id = withContext(Dispatchers.IO) { store.create(spec.name, arms.first().ref, emptyList(), sessionVcpus, spec.priority, spec) }
        val notes = (if (spec.isProfile) {
            listOf("time limit: ${Experiments.profileLimitText(spec)}, at most ${Experiments.duration(Experiments.PROFILE_MAX_TIMEOUT_MS)}") +
                Experiments.profileCaps(spec).map { "capped: $it" }
        } else emptyList()).plus(spec.capped.map { "capped: $it" }).ifEmpty { null }
        return Submission.Queued(Created(id, notes, PlacementPolicy.note(spec.host), spec.host.word))
    }

    /** An analysis needs its job's captures: refused now, saying why, when they are gone or the job has not ended. */
    private suspend fun analysis(spec: ExperimentSpec, analyze: AnalyzeSpec): Submission {
        val target = analyze.target
        val refusal = withContext(Dispatchers.IO) {
            when (target) {
                is AnalyzeTarget.OfJob -> if (target.kind == AnalyzeTarget.Kind.CHECK) CaseChecks.refusal(store.job(target.job))
                    else CompilationReports.refusal(store.job(target.job), config.jobDir(target.job))
                is AnalyzeTarget.OfArchive -> CaptureArchives.refusal(analyze, config.paths)
            }
        }
        val what = when (target) {
            is AnalyzeTarget.OfJob -> "job ${target.job}"
            is AnalyzeTarget.OfArchive -> "archive ${target.archive}"
        }
        if (refusal != null) return Submission.Refused("cannot analyse $what: $refusal")
        val id = withContext(Dispatchers.IO) { store.create(spec.name, DEFAULT_REF, emptyList(), 1, spec.priority, spec) }
        val note = when (target) {
            is AnalyzeTarget.OfJob -> if (target.kind == AnalyzeTarget.Kind.CHECK) "checks job ${target.job}'s solution claims again on the local machine; no solver runs"
                else "analyses job ${target.job}'s retained captures on the local machine; no solver runs"
            is AnalyzeTarget.OfArchive -> "checks the lab-local archive against its sha256, verifies it and analyses its captures on the local machine; no solver runs"
        }
        return Submission.Queued(Created(id, listOf(note), PlacementPolicy.note(spec.host), spec.host.word))
    }

    /**
     * Fail unless [ref] names a branch or tag on origin, and, for a branch, unless only trusted users pushed to it
     * ([Trust.requireBranch]): a refused branch is refused before it queues. A commit named by its sha is checked when
     * the job is planned, as every commit is, and so is a branch when GitHub cannot be asked now; an origin that does
     * not answer proves nothing, so the ref passes and the runner reports it when it resolves it.
     */
    internal suspend fun requireRef(ref: String, repoUrl: String, trust: Trust) {
        if (!Regex("[A-Za-z0-9._/-]+").matches(ref) || Regex("[0-9a-f]{7,40}").matches(ref)) return
        var branch = false
        val known = withContext(Dispatchers.IO) {
            val process = ProcessBuilder("git", "ls-remote", repoUrl, "refs/heads/$ref", "refs/tags/$ref")
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply { environment()["GIT_TERMINAL_PROMPT"] = "0" }
                .start()
            // Waited on before reading: the answer is a line or two, well inside the pipe buffer, and a hung remote
            // must not hold the request past the timeout.
            if (!process.waitFor(LS_REMOTE_SEC, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                true
            } else {
                val listed = process.inputStream.bufferedReader().readText()
                branch = listed.lines().any { it.endsWith("refs/heads/$ref") }
                process.exitValue() != 0 || listed.isNotBlank()
            }
        }
        require(known) { "unknown ref: $ref (no such branch or tag on origin; is it pushed?)" }
        if (!branch) return
        val refusal = withContext(Dispatchers.IO) { runCatching { trust.requireBranch(ref) }.exceptionOrNull() }
        if (refusal is UntrustedCommit) throw refusal
    }

    private companion object {
        const val LS_REMOTE_SEC = 15L
    }
}

/** An experiment says what it is for, so the queue and the history read as more than names. */
internal fun requireDescription(spec: ExperimentSpec) = require(spec.description.isNotBlank()) {
    "description is required: a sentence or two on what the experiment tests and why, e.g. \"A/B of #2232's " +
        "continuation scheduler against main on the sweep set, to see whether it closes the uf250 gap\""
}

/**
 * [given] with an analysis job's name and description filled in when it gives none, so `{"analyze": {"job": 12}}`, or
 * `{"analyze": {"archive": …, "sha256": …}}`, is a whole submission; any other body as it is.
 */
internal fun analysisDefaults(given: JsonObject): JsonObject {
    // `{"recheck": {"job": N}}` is an analysis of kind `check` ([AnalyzeSpec.CHECK]).
    val body = (given["recheck"] as? JsonObject)?.let { recheck ->
        val job = recheck["job"] ?: return given
        val defaults = mapOf(
            "name" to kotlinx.serialization.json.JsonPrimitive("recheck-$job"),
            "description" to kotlinx.serialization.json.JsonPrimitive("Check job $job's solution claims again with the lab's source checkers"),
        )
        JsonObject(defaults.filterKeys { it !in given } + (given - "recheck") +
            ("analyze" to JsonObject(mapOf("job" to job, "kind" to kotlinx.serialization.json.JsonPrimitive(AnalyzeSpec.CHECK)))))
    } ?: given
    val analyze = body["analyze"] as? JsonObject ?: return body
    val job = (analyze["job"] as? kotlinx.serialization.json.JsonPrimitive)?.content
    val archive = (analyze["archive"] as? kotlinx.serialization.json.JsonPrimitive)?.content
    val sha = (analyze["sha256"] as? kotlinx.serialization.json.JsonPrimitive)?.content
    val defaults = when {
        job != null -> mapOf(
            "name" to kotlinx.serialization.json.JsonPrimitive("analyze-$job"),
            "description" to kotlinx.serialization.json.JsonPrimitive("Rerun the lab's compilation analyser over job $job's retained captures"),
        )
        archive != null -> mapOf(
            "name" to kotlinx.serialization.json.JsonPrimitive("analyze-archive-${sha.orEmpty().take(12)}"),
            "description" to kotlinx.serialization.json.JsonPrimitive("Run the lab's compilation analyser over the captures in the pinned archive " +
                archive.substringAfterLast('/')),
        )
        else -> return body
    }
    return JsonObject(defaults.filterKeys { it !in body } + body)
}
