package com.eignex.lab.reference

import java.io.File
import java.nio.file.Files

/**
 * SMT-LIB reference adapter for native OpenSMT, with strict wall-clock deadline enforcement via
 * [NativeReference.execProcess] and [Z3Reference.parse]. Rows use solver key `opensmt`.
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
        return CorpusFiles.withPlainFile(instance.model) { plain ->
            withSmt2Suffix(plain) { file ->
                val expectedQueries = SmtLibScript.countCheckSats(file)
                val incremental = expectedQueries > 1
                val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
                check(remaining > 0) { "opensmt identity exhausted the reference case budget" }
                val cmd = listOf(identity.executable, file.absolutePath)
                // OpenSMT has no CLI timeout option; enforce the exact remaining budget as a strict deadline.
                val proc = NativeReference.execProcess(cmd, remaining, strictTimeout = true)
                val killed = proc.timedOut || proc.elapsedMs > remaining
                val result = Z3Reference.parse(
                    stdout = proc.stdout,
                    elapsedMs = (System.nanoTime() - started) / 1_000_000,
                    cmd = cmd,
                    stderr = proc.stderr,
                    exitCode = proc.exitCode,
                    killed = killed,
                    expectedQueries = expectedQueries,
                )
                val versionTag = if (incremental) "opensmt-incremental-v1" else "opensmt-reference-v1"
                result.copy(stats = result.stats + identity.stats +
                    ("referenceVersion" to "${identity.stats.getValue("referenceVersion")}|$versionTag"))
            }
        }
    }

    /** OpenSMT 2.9 dispatches SMT-LIB2 parsing only when the filename ends in lowercase `.smt2`. */
    private fun <T> withSmt2Suffix(file: File, block: (File) -> T): T {
        if (file.name.endsWith(".smt2")) return block(file)
        val stageDir = Files.createTempDirectory("opensmt-input").toFile()
        try {
            val staged = File(stageDir, "model.smt2")
            file.copyTo(staged)
            return block(staged)
        } finally {
            stageDir.deleteRecursively()
        }
    }
}
