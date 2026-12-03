package com.eignex.lab.web

import com.eignex.lab.analysis.OptimumAssessment
import com.eignex.lab.analysis.Outcome
import com.eignex.lab.analysis.SourceValidation
import com.eignex.lab.bench.BenchStatus
import com.eignex.lab.domain.CaseResult
import com.eignex.lab.domain.RecordedHost
import com.eignex.lab.domain.Status
import com.eignex.lab.execution.BenchRuns
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class PairedReport(val baseline: String, val candidate: String, val rows: List<PairedResult>)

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

internal fun pairedResults(labels: List<String>, cases: List<CaseResult>, referenceArms: Set<String> = emptySet()): List<PairedResult> {
    require(labels.size == 2) { "paired results require exactly two arms" }
    return cases.groupBy { Triple(it.problem, it.seed, it.repeat) }.map { (key, row) ->
        val (problem, seed, repeat) = key
        val baseline = row.singleOrNull { it.arm == labels[0] }
        val candidate = row.singleOrNull { it.arm == labels[1] }
        val paired = baseline?.origin?.attempt != null && candidate != null && baseline.origin == candidate.origin &&
            baseline.host != null && baseline.host != RecordedHost.UnknownCloud && baseline.host == candidate.host &&
            baseline.status.isTerminal && candidate.status.isTerminal
        PairedResult(problem.benchCase?.id ?: listOf(problem.suite, problem.problem).filter(String::isNotEmpty).joinToString("/"),
            seed, repeat, paired, baseline?.host?.text?.takeIf { paired },
            caseOutcome(baseline, labels[0] in referenceArms), caseOutcome(candidate, labels[1] in referenceArms))
    }
}

private fun caseOutcome(case: CaseResult?, reference: Boolean): String {
    if (case == null) return "missing"
    val bench = case.record?.let(BenchRuns::result)
    if (case.status != Status.DONE) return case.status.name.lowercase() +
        (bench?.message?.takeIf { case.status == Status.FAILED }?.let { ": $it" }.orEmpty())
    if (bench?.status == BenchStatus.SKIPPED) return "skipped: ${bench.message}"
    val record = case.record as? JsonObject
    val outcome = Outcome.of(record) ?: return if (bench == null) "no result" else "done"
    if (outcome.error) return "solver error"
    outcome.loadError?.let { return "load error: $it" }
    outcome.unsupported?.let { return "unsupported: $it" }
    if (SourceValidation.rejects(outcome.sourceValidation)) return "rejected by checker"
    val objective = if (outcome.feasible == true && record != null) {
        val exact = if (Outcome.withdrawn(record)) (record["stats"] as? JsonObject)?.get("reportedExactObjective")
            else record["exactObjective"]
        (exact as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content ?: outcome.objective?.toString()
    } else null
    val bound = record?.get("optimalityBound")?.takeUnless { it is JsonNull }
    val verdict = when (outcome.feasible) {
        null -> "undecided"
        false -> "infeasible"
        true -> when {
            !outcome.optimize || !outcome.proven -> "feasible"
            bound != null -> "gap-bounded"
            else -> "optimum"
        }
    }
    val timing = when {
        case.instrumented -> "instrumented"
        reference -> outcome.elapsedMs?.let { "elapsed=${it}ms" }
        outcome.timeToBestMs != null -> "best=${outcome.timeToBestMs}ms"
        outcome.solveTimeMs != null -> "solve=${outcome.solveTimeMs}ms"
        outcome.elapsedMs != null -> "elapsed=${outcome.elapsedMs}ms"
        else -> null
    }
    val mapped = record?.get("objectiveMapping") is JsonObject
    val objectiveLabel = if (mapped) "native-objective" else "objective"
    val boundLabel = if (mapped) "source-bound" else "bound"
    val proof = when {
        outcome.optimumAssessment?.state == OptimumAssessment.CONTRADICTED -> "optimality claim contradicted"
        outcome.proven && bound is JsonPrimitive -> "$boundLabel=${bound.content}"
        else -> null
    }
    return listOfNotNull(verdict, objective?.let { "$objectiveLabel=$it" }, proof, timing).joinToString(" ")
}
