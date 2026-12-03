package com.eignex.lab.web

import com.eignex.lab.analysis.Outcome
import com.eignex.lab.analysis.SourceValidation

import com.eignex.lab.bench.BenchStatus
import com.eignex.lab.domain.CaseResult
import com.eignex.lab.domain.RecordedHost
import com.eignex.lab.domain.Status
import com.eignex.lab.execution.BenchRuns
import kotlinx.serialization.Serializable

/** A result row in the submitted arm order, even when the worker ran the candidate first. */
@Serializable
internal data class PairedResult(
    val workload: String,
    val seed: Long?,
    val repeat: Int,
    val paired: Boolean,
    val host: String?,
    val baseline: String,
    val candidate: String,
)

internal fun pairedResults(labels: List<String>, cases: List<CaseResult>): List<PairedResult> {
    require(labels.size == 2) { "paired results require exactly two arms" }
    return cases.groupBy { Triple(it.problem, it.seed, it.repeat) }.map { (key, row) ->
        val (problem, seed, repeat) = key
        val baseline = row.singleOrNull { it.arm == labels[0] }
        val candidate = row.singleOrNull { it.arm == labels[1] }
        val paired = baseline?.origin?.attempt != null && candidate != null && baseline.origin == candidate.origin &&
            baseline.host != null && baseline.host != RecordedHost.UnknownCloud && baseline.host == candidate.host &&
            baseline.status.isTerminal && candidate.status.isTerminal
        PairedResult(problem.benchCase?.id ?: listOf(problem.suite, problem.problem).filter(String::isNotEmpty).joinToString("/"),
            seed, repeat, paired, baseline?.host?.text?.takeIf { paired }, caseOutcome(baseline), caseOutcome(candidate))
    }
}

private fun caseOutcome(case: CaseResult?): String {
    if (case == null) return "missing"
    val bench = case.record?.let(BenchRuns::result)
    if (case.status != Status.DONE) return case.status.name.lowercase() +
        (bench?.message?.takeIf { case.status == Status.FAILED }?.let { ": $it" }.orEmpty())
    if (bench?.status == BenchStatus.SKIPPED) return "skipped: ${bench.message}"
    val outcome = Outcome.of(case.record) ?: return if (bench == null) "no result" else "done"
    if (outcome.error) return "solver error"
    outcome.loadError?.let { return "load error: $it" }
    outcome.unsupported?.let { return "unsupported: $it" }
    if (SourceValidation.rejects(outcome.sourceValidation)) return "rejected by checker"
    return listOfNotNull(
        when (outcome.feasible) {
            null -> "undecided"
            false -> "infeasible"
            true -> if (outcome.optimize && outcome.proven) "optimum" else "feasible"
        },
        outcome.objective?.let { "objective=$it" },
        (outcome.timeToBestMs ?: outcome.solveTimeMs ?: outcome.elapsedMs)?.let { "${it}ms" },
    ).joinToString(" ")
}
