package com.eignex.lab.reference

/**
 * SMT-LIB reference adapter for native OpenSMT, with hard timeout enforcement via [NativeReference.execProcess]
 * and [Z3Reference.parse]. Rows use solver key `opensmt`.
 */
object OpenSmtReference {
    /** The opensmt executable, from `PATH` by default; override with `LAB_OPENSMT=/path/to/opensmt`. */
    private val BINARY = System.getenv("LAB_OPENSMT") ?: "opensmt"

    fun run(instance: Instance, budget: Budget, binary: String = BINARY): ReferenceResult {
        val started = System.nanoTime()
        // OpenSMT prints its version banner to stderr.
        val identity = ReferenceIdentity.native(binary, budget.timeoutMillis) { stdout, stderr ->
            (stdout.ifBlank { stderr }).lineSequence().map(String::trim).firstOrNull { it.isNotEmpty() }.orEmpty()
        }
        return CorpusFiles.withPlainFile(instance.model) { file ->
            val expectedQueries = SmtLibScript.countCheckSats(file)
            val incremental = expectedQueries > 1
            val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(remaining > 0) { "opensmt identity exhausted the reference case budget" }
            val cmd = listOf(identity.executable, file.absolutePath)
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
            val versionTag = if (incremental) "opensmt-incremental-v1" else "opensmt-reference-v1"
            result.copy(stats = result.stats + identity.stats +
                ("referenceVersion" to "${identity.stats.getValue("referenceVersion")}|$versionTag"))
        }
    }
}
