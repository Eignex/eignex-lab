package com.eignex.lab.execution

import com.eignex.lab.util.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.analysis.*
import com.eignex.lab.checker.*
import com.eignex.lab.reference.*
import com.eignex.lab.capacity.*


import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import com.eignex.lab.domain.REFERENCE_BACKEND
import com.eignex.lab.execution.SharedCheckInputUnavailable
import com.eignex.lab.execution.SharedInputs
import com.eignex.lab.store.Store
import com.eignex.lab.util.size

/** The lab's checkers as this machine provisions them: one adapter per format, the sources from its own corpus. */
object Checkers {
    private val adapters: Map<String, (DataPaths) -> FormatChecker> = linkedMapOf(
        "MINIZINC" to { MiniZincChecker() },
        "XCSP3" to { Xcsp3Checker() },
        "SMTLIB" to { paths -> SmtChecker(Dolmen(dir(paths))::binary) },
        "DIMACS" to { DimacsChecker() },
        "OPB" to { paths -> PbChecker("OPB", VeriPb(dir(paths))::binary) },
        "WCNF" to { paths -> PbChecker("WCNF", VeriPb(dir(paths))::binary) },
        "MPS" to { paths -> MpsChecker(Solchecker(dir(paths))::binary) },
    )

    /** Registered formats, available without provisioning or running checker tools. */
    val formats: Set<String> get() = adapters.keys

    fun covers(format: String): Boolean = formats.any { it.equals(format, ignoreCase = true) }

    fun of(paths: DataPaths): SourceChecker {
        return SourceChecker(
        adapters = adapters.values.map { it(paths) },
        locator = SourceLocator(paths.corpusDir.toFile(), fixtures = fixtures(paths), problemPaths = { problem, revision ->
            if (revision == null) problem else {
                fun path(value: String): String = if (value.startsWith("lab-source/") || value.startsWith("lab-corpus/"))
                    portablePath(value, paths.jobDir(revision.job).resolve("nomad/prepared-source/${revision.sha}").takeIf(java.nio.file.Files::exists) ?: paths.worktree(revision.job), paths.jobDir(revision.job).resolve("nomad/prepared-corpus")).toString() else value
                problem.copy(model = problem.model?.let(::path), data = problem.data?.let(::path), includeDirs = problem.includeDirs.map(::path))
            }
        }),
        workRoot = dir(paths).resolve("tmp"),
    )
    }

    /** Repository files read at a case's commit: from its job's worktree of that commit, else from the lab's mirror.
     *  A planned path under the lab's or a cloud node's worktrees is a repository path. */
    fun fixtures(paths: DataPaths): RepositoryFixtures = RepositoryFixtures(
        mirror = paths.mirror.toFile(),
        mirrorFor = { revision -> checkerMirror(paths, revision.repository).toFile() },
        worktrees = { (job, sha) ->
            val own = paths.worktree(job).toFile()
            listOf(paths.jobDir(job).resolve("nomad/prepared-source/$sha").toFile(), own, own.resolveSibling("$job@${sha.take(SHA_DIR)}"))
        },
        worktreeRoots = listOf(paths.worktree(0).parent.toString(), "/home/ubuntu/work"),
    )

    /** Where the lab keeps its checker binaries (`$LAB_DATA/checkers`), and only those: scratch inputs go under `tmp`
     *  and are deleted after each check. */
    fun dir(paths: DataPaths): File = paths.dataDir.resolve("checkers").toFile()

    /** How much of a commit names a job's worktree of it beside its own (`<job>@<sha>`), as the runner builds it. */
    private const val SHA_DIR = 12
}

/** Missing repository fields in pre-adapter records used the original checker mirror. */
internal fun checkerRepository(spec: ExperimentSpec?): String? = spec?.let {
    it.repository.takeUnless { repository -> !it.isBench && repository == Repositories.DEFAULT }
}

internal fun checkerMirror(paths: DataPaths, repository: String?): java.nio.file.Path {
    if (repository == null) return paths.mirror
    val mirror = Repositories.mirror(paths, repository)
    // Old Klause checks used repo.git, including records that explicitly named the repository.
    return if (repository == "Eignex/klause" && !java.nio.file.Files.exists(mirror)) paths.mirror else mirror
}

/** What a recheck job ([CaseChecks.recheck]) did, written as `recheck.json` in its directory. */
@Serializable
data class RecheckResult(val job: Long, val cases: Int, val checked: Int, val states: Map<String, Int>, val policies: List<String>,
                         val outcomes: List<RecheckCaseResult> = emptyList())

/** An explicit recheck outcome, including cases for which no replacement receipt could be produced. */
@Serializable
data class RecheckCaseResult(val index: Int, val state: String, val reason: String, val policy: String? = null,
                             val receiptWritten: Boolean = false)

/**
 * Runs the lab's source checks: the coordinator's check of each finished case that asked for validation ([check]), and
 * a recheck job's over an ended job's records, without rerunning the benchmark ([recheck]).
 */
class CaseChecks(
    private val store: Store,
    checker: () -> SourceChecker,
    private val log: (Long, String) -> Unit,
) {
    private val checker by lazy(checker)

    /** Check case [index] of [jobId], a case of [problem], from its whole stored record, and keep the verdict. */
    fun check(jobId: Long, index: Int, problem: Problem): LabCheck? {
        if (!checker.covers(problem.format)) {
            if (!Format.LP.name.equals(problem.format, ignoreCase = true) &&
                !Format.AMPL_NL.name.equals(problem.format, ignoreCase = true)) return null
            return LabCheck(policy = ReferenceCase.REPORTED_RESULT_POLICY, state = LabCheck.UNSUPPORTED,
                reason = "no independent source checker is registered for format ${problem.format}", checker = "none")
                .also { store.plans.caseCheck(jobId, index, it.json()) }
        }
        val text = store.plans.caseRecordText(jobId, index) ?: return null
        val record = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
        return checkRecord(jobId, index, problem, record)
    }

    private data class JobContext(
        val repository: String?,
        val inputs: List<com.eignex.lab.domain.SharedInput>,
        val armShas: Map<String, String>?,
    )

    private fun checkRecord(jobId: Long, index: Int, problem: Problem, record: JsonObject, context: JobContext? = null, arm: String? = null): LabCheck? {
        val sha = if (context?.armShas != null && arm != null) context.armShas[arm] else store.plans.caseSha(jobId, index)
        val repository = if (context != null) context.repository else checkerRepository(store.jobHeader(jobId)?.experiment)
        val revision = sha?.let { Revision(jobId, it, repository) }
        val inputs = context?.inputs ?: store.execution.acceptedPreparationSharedInputs(jobId)
        val lease = if (inputs.isNotEmpty()) try {
            val required = (listOfNotNull(problem.model, problem.data) + problem.includeDirs)
                .filter { it.startsWith("lab-corpus/") }.map { it.removePrefix("lab-corpus/") }
            checkNotNull(SharedInputs.environment()) { "LAB_SHARED_INPUT_ROOT is not set in this service's environment" }
                .acquire(inputs, required = required)
        } catch (failure: Exception) { throw SharedCheckInputUnavailable(failure) } else null
        // The leased view holds the declared corpus files whether or not the job's `nomad/prepared-corpus` link survived.
        val located = lease?.let { problem.corpusIn(it.directory) } ?: problem
        val check = lease.use { checker.check(located, record, revision) } ?: return null
        store.plans.caseCheck(jobId, index, check.json())
        log(jobId, "case $index: ${check.policy}: ${check.state}: ${check.reason}")
        return check
    }

    /**
     * Account for every completed case of ended job [target], whether or not it asked for validation. Supported
     * claims get replacement receipts; unsupported, skipped and failed attempts retain earlier receipts and get
     * explicit outcomes in the recheck report. MiniZinc can search for residual completions. Stops early when [cancelled].
     */
    fun recheck(target: Long, cancelled: () -> Boolean): RecheckResult {
        val cases = store.plans.casePlan(target).filter { it.status == Status.DONE }
        val context = JobContext(
            repository = checkerRepository(store.jobHeader(target)?.experiment),
            inputs = store.execution.acceptedPreparationSharedInputs(target),
            armShas = store.plans.arms(target).associate { it.arm.label to it.sha },
        )
        val states = sortedMapOf<String, Int>()
        val policies = sortedSetOf<String>()
        val outcomes = mutableListOf<RecheckCaseResult>()
        var checked = 0
        for (case in cases) {
            if (cancelled()) break
            val outcome = try {
                recheckCase(target, case, context)
            } catch (failure: Exception) {
                if (failure is InterruptedException) throw failure
                RecheckCaseResult(case.index, LabCheck.NOT_RUN,
                    "source check failed: ${failure.message ?: failure::class.simpleName}".take(500))
            }
            outcomes += outcome
            if (outcome.receiptWritten) checked++
            states.merge(outcome.state, 1, Int::plus)
            outcome.policy?.let { policies += it }
            log(target, "case ${case.index}: recheck ${outcome.state}: ${outcome.reason}")
        }
        return RecheckResult(target, cases.size, checked, states, policies.toList(), outcomes)
    }

    private fun recheckCase(target: Long, case: CaseResult, context: JobContext): RecheckCaseResult {
        fun result(state: String, reason: String) = RecheckCaseResult(case.index, state, reason)
        if (!checker.covers(case.problem.format)) return result(LabCheck.UNSUPPORTED,
            "no independent source checker is registered for format ${case.problem.format.ifBlank { "(unspecified)" }}")
        val text = store.plans.caseRecordText(target, case.index)
            ?: return result(LabCheck.NOT_RUN, "the completed case has no retained record")
        val record = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: return result(LabCheck.NOT_RUN, "the retained record is not a JSON object")
        val check = checkRecord(target, case.index, case.problem, record, context, case.arm)
            ?: return result("skipped", "the retained record has no Klause solution claim to check")
        return RecheckCaseResult(case.index, check.state, check.reason, check.policy, receiptWritten = true)
    }

    companion object {
        /** What a recheck job writes in its directory. */
        const val RESULT = "recheck.json"

        /** Why ended job [job]'s records cannot be checked again, or null when they can. */
        fun refusal(job: Job?): String? {
            if (job == null) return "no such job"
            val spec = job.experiment
            if (spec.isAnalysis) return "job ${job.id} is an analysis or recheck job itself; name the job it checked (${spec.work.analysis?.job})"
            if (job.status.isActive) return "job ${job.id} is ${job.status.name.lowercase()}: check it again once it has ended"
            return null
        }
    }
}

/** [this] with its `lab-corpus/` model, data and include paths under [corpus]; other paths as they are. */
internal fun Problem.corpusIn(corpus: java.nio.file.Path): Problem {
    fun path(value: String): String = if (value.startsWith("lab-corpus/")) portablePath(value, corpus, corpus).toString() else value
    return copy(model = model?.let(::path), data = data?.let(::path), includeDirs = includeDirs.map(::path))
}
