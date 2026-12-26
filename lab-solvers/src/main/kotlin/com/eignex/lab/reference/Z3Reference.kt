package com.eignex.lab.reference

import com.eignex.lab.checker.*
import com.eignex.lab.domain.IncrementalTranscript

import java.nio.file.Files
import kotlinx.serialization.json.Json

object Z3Reference {
    private val binary by lazy { ReferenceIdentity.executable(System.getenv("LAB_Z3") ?: "z3") }
    private val memoryMb = (System.getenv("LAB_Z3_MEMORY_MB") ?: "2048").toInt().also {
        require(it > 0) { "z3 memory limit must be positive" }
    }
    private const val EXIT_WAIT_MS = 5_000L
    private const val POLICY = "smt-reference-v4"
    private const val POLICY_INCREMENTAL = "smt-incremental-v1"
    private val resourceJson = Json { encodeDefaults = true }
    private val options = listOf("-model", "sat.threads=1", "parallel.enable=false", "pp.decimal=false")
    private val incrementalOptions = listOf("sat.threads=1", "parallel.enable=false", "pp.decimal=false")

    private val build by lazy { ReferenceIdentity.native(binary.path, EXIT_WAIT_MS).stats.getValue("referenceVersion") }

    fun identity(incremental: Boolean = false): String {
        val opts = if (incremental) incrementalOptions else options
        val policy = if (incremental) POLICY_INCREMENTAL else POLICY
        return "$build|memoryMb=$memoryMb|${opts.joinToString(",")}|$policy"
    }

    fun run(instance: Instance, budget: Budget): ReferenceResult =
        CorpusFiles.withPlainFile(instance.model) { file ->
            val expectedQueries = SmtLibScript.countCheckSats(file)
            val incremental = expectedQueries > 1
            val identity = identity(incremental)
            val runOptions = if (incremental) incrementalOptions else options
            val cmd = listOf(
                binary.path, "-T:${(budget.timeoutMillis / 1000).coerceAtLeast(1)}", "-memory:$memoryMb", "-smt2",
            ) + runOptions + "-file:${file.absolutePath}"
            val work = Files.createTempDirectory("z3-reference").toFile()
            try {
                val limits = ToolLimits((budget.timeoutMillis / 1000 + if (budget.timeoutMillis % 1000 == 0L) 0 else 1).coerceAtLeast(1),
                    Math.addExact(budget.timeoutMillis, 5_000L))
                val run = BoundedToolProcess.run(cmd, work, limits, inputs = listOf(file))
                val receipt = checkNotNull(run.resources)
                val qualified = if (incremental) receipt.qualifiedPrefix() else receipt.qualified()
                parse(run.stdout, run.elapsedMs, receipt.command, run.stderr, run.exit ?: 137, run.timedOut,
                    resourcesQualified = qualified, expectedQueries = expectedQueries).let { result ->
                    result.copy(stats = result.stats + mapOf(
                        "referenceVersion" to identity,
                        "referenceBinary" to binary.path,
                        "referenceModelFormat" to if (incremental) "none" else "root-obj-requested",
                        "referenceValidation" to "solver-reported",
                        "referenceResourceReceipt" to resourceJson.encodeToString(ToolResourceReceipt.serializer(), receipt),
                        "referenceResourceQualified" to qualified.toString(),
                    ))
                }
            } finally {
                work.deleteRecursively()
            }
        }

    internal fun stderrTimedOut(stderr: String): Boolean {
        val lower = stderr.lowercase()
        return "interrupted by timeout" in lower || "time limit" in lower || "timed out" in lower
    }

    fun parse(
        stdout: String,
        elapsedMs: Long,
        cmd: List<String>,
        stderr: String = "",
        exitCode: Int = 0,
        killed: Boolean = false,
        resourcesQualified: Boolean = true,
        expectedQueries: Int? = null,
    ): ReferenceResult {
        val parsed = SmtLibScript.parseOutput(stdout)
        val timedOut = killed || parsed.hasTimeout || stderrTimedOut(stderr)
        val isIncremental = (expectedQueries != null && expectedQueries > 1) || parsed.responses.size > 1
        if (isIncremental) {
            return parseIncremental(stdout, elapsedMs, cmd, stderr, exitCode, killed, timedOut, resourcesQualified, parsed, expectedQueries)
        }
        val verdict = parsed.responses.lastOrNull()
        val status = when {
            timedOut -> "timeout"
            !resourcesQualified -> "resource-rejected"
            parsed.hasError -> "error"
            stderr.isNotBlank() -> "error"
            exitCode != 0 && verdict != "unknown" -> "error"
            else -> verdict ?: "error"
        }
        val feasible = when (status) {
            "sat" -> true
            "unsat" -> false
            else -> null
        }
        val timeMs = elapsedMs.takeIf { feasible == true }
        return ReferenceResult(
            feasible = feasible,
            objective = null,
            elapsedMs = elapsedMs,
            timeToBestMs = timeMs,
            timeToFirstFeasibleMs = timeMs,
            proven = feasible != null,
            stats = buildMap {
                put("solveTime", (elapsedMs / 1000.0).toString())
                put("maximize", "false")
                put("referenceStatus", status)
                put("referenceExitCode", exitCode.toString())
                put("referenceWatchdogKilled", killed.toString())
                put("referenceStderr", stderr)
                if (status == "error") put("referenceError", "solver output or exit did not establish a verdict")
                if (status == "resource-rejected") put("referenceError", "SMT tool resource envelope was incomplete or exceeded")
            },
            rawOutput = stdout,
            command = cmd.joinToString(" "),
        )
    }

    private fun parseIncremental(
        stdout: String,
        elapsedMs: Long,
        cmd: List<String>,
        stderr: String,
        exitCode: Int,
        killed: Boolean,
        timedOut: Boolean,
        resourcesQualified: Boolean,
        parsed: SmtLibScript.ParsedOutput,
        expectedQueries: Int?,
    ): ReferenceResult {
        val stderrError = stderr.isNotBlank() && !timedOut
        val errorStatus = when {
            !resourcesQualified -> "resource-rejected"
            parsed.hasError -> "error"
            stderrError -> "error"
            exitCode != 0 && !timedOut && parsed.responses.none { it == "unknown" } -> "error"
            else -> null
        }
        if (errorStatus != null) {
            return ReferenceResult(
                feasible = null,
                objective = null,
                elapsedMs = elapsedMs,
                timeToBestMs = null,
                timeToFirstFeasibleMs = null,
                proven = false,
                stats = buildMap {
                    put("solveTime", (elapsedMs / 1000.0).toString())
                    put("maximize", "false")
                    put(IncrementalTranscript.STAT_INCREMENTAL, "true")
                    expectedQueries?.takeIf { it > 1 }?.let { put(IncrementalTranscript.STAT_TOTAL_QUERIES, it.toString()) }
                    put("referenceStatus", errorStatus)
                    put("referenceExitCode", exitCode.toString())
                    put("referenceWatchdogKilled", killed.toString())
                    put("referenceStderr", stderr)
                    put("referenceError", if (errorStatus == "resource-rejected")
                        "SMT tool resource envelope was incomplete or exceeded"
                    else "solver output or exit did not establish a valid incremental transcript")
                },
                rawOutput = stdout,
                command = cmd.joinToString(" "),
            )
        }
        val totalQueries = expectedQueries?.takeIf { it > 1 }
        val transcript = IncrementalTranscript(IncrementalTranscript.encode(parsed.responses), totalQueries)
        val status = when {
            timedOut -> "timeout"
            transcript.complete -> "complete"
            transcript.solvedQueries > 0 -> "partial"
            else -> "unknown"
        }
        val feasible = if (transcript.solvedQueries > 0) true else null
        val proven = transcript.complete
        val timeMs = elapsedMs.takeIf { feasible == true }
        return ReferenceResult(
            feasible = feasible,
            objective = null,
            elapsedMs = elapsedMs,
            timeToBestMs = timeMs,
            timeToFirstFeasibleMs = timeMs,
            proven = proven,
            stats = buildMap {
                put("solveTime", (elapsedMs / 1000.0).toString())
                put("maximize", "false")
                put("referenceStatus", status)
                put("referenceExitCode", exitCode.toString())
                put("referenceWatchdogKilled", killed.toString())
                put("referenceStderr", stderr)
                put(IncrementalTranscript.STAT_INCREMENTAL, "true")
                put(IncrementalTranscript.STAT_RESPONSES, transcript.responses)
                put(IncrementalTranscript.STAT_SOLVED_QUERIES, transcript.solvedQueries.toString())
                put(IncrementalTranscript.STAT_ANSWERED_QUERIES, transcript.answeredQueries.toString())
                put(IncrementalTranscript.STAT_SAT_QUERIES, transcript.satQueries.toString())
                put(IncrementalTranscript.STAT_UNSAT_QUERIES, transcript.unsatQueries.toString())
                put(IncrementalTranscript.STAT_UNKNOWN_QUERIES, transcript.unknownQueries.toString())
                totalQueries?.let { put(IncrementalTranscript.STAT_TOTAL_QUERIES, it.toString()) }
            },
            rawOutput = stdout,
            command = cmd.joinToString(" "),
        )
    }
}
