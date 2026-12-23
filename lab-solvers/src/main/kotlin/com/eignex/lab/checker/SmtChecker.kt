package com.eignex.lab.checker

import com.eignex.lab.domain.IncrementalTranscript
import com.eignex.lab.reference.*

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * SMT-LIB witnesses, checked by Dolmen's model checking: the original problem with the response `sat` and the model
 * the record kept (its last `( … )` block) on standard input, `--check-model=true --strict=false --time=30s
 * --size=4G`. Exit 0 with no output is a valid model, exit 6 with `E:bad-model` an invalid one, anything else
 * undecided. Only a single-query satisfiable claim without an objective has a model to check: an optimisation claim
 * is unsupported, an incremental (multi-query) script is verdict-compared against reference transcripts only, and an
 * unsat claim has no witness at all; UNSAT and incremental claims are compared with stored reference verdicts instead.
 *
 * Dolmen cannot read algebraic numbers, Z3's `(root-obj p i)`, and leaves such a model undecided (`E:unbound-id`).
 * There is no solver fallback: a checker may evaluate an assignment, but must never solve the source again.
 */
class SmtChecker(
    private val dolmen: () -> File,
    private val timeoutMs: Long = TIMEOUT_MS,
) : FormatChecker {
    override val format = "SMTLIB"
    override val policy = Policies.SMTLIB
    override val checker = "dolmen"

    override fun checkWithoutWitness(record: JsonObject): Verdict? {
        if (isIncrementalRecord(record)) {
            return Verdict(LabCheck.UNSUPPORTED, INCREMENTAL_UNSUPPORTED_REASON)
        }
        return null
    }

    override fun check(case: CheckCase, work: File): Verdict {
        if (isIncrementalRecord(case.record)) {
            return Verdict(LabCheck.UNSUPPORTED, INCREMENTAL_UNSUPPORTED_REASON)
        }
        if (case.optimize || case.field("objective") != null || case.field("exactObjective") != null) {
            return Verdict(LabCheck.UNSUPPORTED, "Dolmen checks a satisfiable claim's model, not an objective; " +
                "UNSAT claims are compared with stored reference verdicts")
        }
        val incrementalSource = CorpusFiles.withPlainFile(case.sources.model) { SmtLibScript.isIncremental(it) }
        if (incrementalSource) {
            return Verdict(LabCheck.UNSUPPORTED, INCREMENTAL_UNSUPPORTED_REASON)
        }
        return dolmen(case, work)
    }

    private fun isIncrementalRecord(record: JsonObject): Boolean {
        val stats = record["stats"] as? JsonObject ?: return false
        fun stat(name: String): String? = (stats[name] as? JsonPrimitive)?.content
        return stat(IncrementalTranscript.STAT_INCREMENTAL) == "true" ||
            IncrementalTranscript.fromStats(::stat) != null
    }

    private fun dolmen(case: CheckCase, work: File): Verdict {
        val binary = dolmen()
        val sha = sha256(binary)
        val response = File(work, "response.rsmt2").apply { writeText("sat\n${case.witness}\n") }
        val args = listOf("--check-model=true", "--strict=false", "--time=30s", "--size=4G", "--report-style=minimal", "--warn=-all")
        val run = CorpusFiles.withPlainFile(case.sources.model) { source ->
            BoundedToolProcess.run(listOf(binary.path) + args + source.path, work, ToolLimits(30, timeoutMs), stdin = response,
                inputs = listOf(source))
        }
        val diagnostic = "command: ${binary.path} ${args.joinToString(" ")} <plain copy of ${case.sources.model.path}> " +
            "< response.rsmt2 (`sat`, then the model)\nexit ${run.exit ?: "none (killed)"} after ${run.elapsedMs} ms; output: ${run.tail()}"
        fun verdict(state: String, reason: String) = Verdict(state, reason, Dolmen.VERSION, sha,
            diagnostic = diagnostic, resourceReceipts = listOfNotNull(run.resources))
        return when {
            run.timedOut -> verdict(LabCheck.NOT_RUN, "Dolmen did not finish within ${timeoutMs / 1000} s")
            run.resources?.qualified() != true -> verdict(LabCheck.NOT_RUN, "Dolmen's resource envelope was incomplete or exceeded")
            run.exit == 0 && run.stdout.isBlank() && run.stderr.isBlank() -> verdict(LabCheck.VALID, "Dolmen accepted the model")
            run.exit == 6 && run.stderr.trim() == "E:bad-model" -> verdict(LabCheck.INVALID, "Dolmen rejected the model (E:bad-model)")
            else -> verdict(LabCheck.UNKNOWN, "Dolmen could not decide (exit ${run.exit}): ${run.tail()}")
        }
    }

    companion object {
        /** Dolmen's own `--time=30s`, and room to start and stop. */
        const val TIMEOUT_MS = 35_000L
        const val INCREMENTAL_UNSUPPORTED_REASON =
            "Incremental (multi-query) SMT-LIB scripts are verdict-compared against reference transcripts; Dolmen model checking applies to single-query SAT models only"
    }
}
