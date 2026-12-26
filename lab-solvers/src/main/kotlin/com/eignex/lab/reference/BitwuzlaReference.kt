package com.eignex.lab.reference

/**
 * SMT-LIB reference adapter for native Bitwuzla (`--time-limit` in milliseconds) using [Z3Reference.parse].
 * Rows use solver key `bitwuzla`.
 */
object BitwuzlaReference {
    /** The bitwuzla executable, from `PATH` by default; override with `LAB_BITWUZLA=/path/to/bitwuzla`. */
    private val BINARY = System.getenv("LAB_BITWUZLA") ?: "bitwuzla"

    fun run(instance: Instance, budget: Budget, binary: String = BINARY): ReferenceResult {
        val started = System.nanoTime()
        val identity = ReferenceIdentity.native(binary, budget.timeoutMillis)
        return CorpusFiles.withPlainFile(instance.model) { file ->
            val expectedQueries = SmtLibScript.countCheckSats(file)
            val incremental = expectedQueries > 1
            val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(remaining > 0) { "bitwuzla identity exhausted the reference case budget" }
            val cmd = listOf(identity.executable, "--time-limit", remaining.toString(), file.absolutePath)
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
            val versionTag = if (incremental) "bitwuzla-incremental-v1" else "bitwuzla-reference-v1"
            result.copy(stats = result.stats + identity.stats +
                ("referenceVersion" to "${identity.stats.getValue("referenceVersion")}|$versionTag"))
        }
    }
}
