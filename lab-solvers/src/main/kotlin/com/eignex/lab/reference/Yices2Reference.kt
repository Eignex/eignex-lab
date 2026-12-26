package com.eignex.lab.reference

/**
 * SMT-LIB reference adapter for native Yices2 (`yices-smt2`), with `--timeout` (plus `--incremental` on
 * multi-query scripts) and [Z3Reference.parse]. Rows use solver key `yices2`.
 */
object Yices2Reference {
    /** The yices-smt2 executable, from `PATH` by default; override with `LAB_YICES2=/path/to/yices-smt2`. */
    private val BINARY = System.getenv("LAB_YICES2") ?: "yices-smt2"

    fun run(instance: Instance, budget: Budget, binary: String = BINARY): ReferenceResult {
        val started = System.nanoTime()
        val identity = ReferenceIdentity.native(binary, budget.timeoutMillis)
        return CorpusFiles.withPlainFile(instance.model) { file ->
            val expectedQueries = SmtLibScript.countCheckSats(file)
            val incrementalFlag = expectedQueries > 1 || SmtLibScript.hasStackCommands(file)
            val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(remaining > 0) { "yices2 identity exhausted the reference case budget" }
            val timeoutSec = ((remaining + 999) / 1000).coerceAtLeast(1)
            val cmd = buildList {
                add(identity.executable)
                if (incrementalFlag) add("--incremental")
                add("--timeout=$timeoutSec")
                add(file.absolutePath)
            }
            val proc = NativeReference.execProcess(cmd, remaining)
            val result = Z3Reference.parse(
                stdout = proc.stdout,
                elapsedMs = (System.nanoTime() - started) / 1_000_000,
                cmd = cmd,
                stderr = proc.stderr,
                exitCode = proc.exitCode,
                killed = proc.timedOut,
                expectedQueries = expectedQueries,
            )
            val versionTag = when {
                expectedQueries > 1 -> "--incremental|yices2-incremental-v1"
                incrementalFlag -> "--incremental|yices2-reference-v1"
                else -> "yices2-reference-v1"
            }
            result.copy(stats = result.stats + identity.stats +
                ("referenceVersion" to "${identity.stats.getValue("referenceVersion")}|$versionTag"))
        }
    }
}
