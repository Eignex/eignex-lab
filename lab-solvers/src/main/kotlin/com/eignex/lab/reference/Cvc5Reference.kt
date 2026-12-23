package com.eignex.lab.reference

/**
 * SMT-LIB reference adapter for native cvc5, with `--tlimit` (plus `--incremental` on multi-query scripts)
 * and [Z3Reference.parse]. Rows use solver key `cvc5`.
 */
object Cvc5Reference {
    /** The cvc5 executable, from `PATH` by default; override with `LAB_CVC5=/path/to/cvc5`. */
    private val BINARY = System.getenv("LAB_CVC5") ?: "cvc5"

    fun run(instance: Instance, budget: Budget, binary: String = BINARY): ReferenceResult {
        val started = System.nanoTime()
        val identity = ReferenceIdentity.native(binary, budget.timeoutMillis)
        return CorpusFiles.withPlainFile(instance.model) { file ->
            val expectedQueries = SmtLibScript.countCheckSats(file)
            val incremental = expectedQueries > 1
            val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(remaining > 0) { "cvc5 identity exhausted the reference case budget" }
            val cmd = buildList {
                add(identity.executable)
                add("--lang=smt2")
                if (incremental) add("--incremental")
                add("--tlimit=$remaining")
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
            val versionTag = if (incremental) "--lang=smt2,--incremental|cvc5-incremental-v1" else "--lang=smt2|cvc5-reference-v1"
            result.copy(stats = result.stats + identity.stats +
                ("referenceVersion" to "${identity.stats.getValue("referenceVersion")}|$versionTag"))
        }
    }
}
