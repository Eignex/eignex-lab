package com.eignex.lab.reference

/**
 * Pseudo-Boolean (OPB) reference adapter for native RoundingSat (with SoPlex + GMP).
 * Reuses [ClaspReference.parse] for standard `s <STATUS>` and `o <cost>` output.
 * Rows use solver key `roundingsat`.
 */
object RoundingSatReference {
    /** The roundingsat executable, from `PATH` by default; override with `LAB_ROUNDINGSAT=/path/to/roundingsat`. */
    private val BINARY = System.getenv("LAB_ROUNDINGSAT") ?: "roundingsat"

    fun run(instance: Instance, budget: Budget, binary: String = BINARY): ReferenceResult {
        require(instance.format == Format.OPB) { "roundingsat solves OPB, not ${instance.format}" }
        val started = System.nanoTime()
        val identity = ReferenceIdentity.native(
            requested = binary,
            timeoutMs = budget.timeoutMillis,
            versionArgs = listOf("--help"),
            parseVersion = ::parseVersion,
        )
        return CorpusFiles.withPlainFile(instance.model) { file ->
            val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(remaining > 0) { "roundingsat identity exhausted the reference case budget" }
            val timeoutSec = ((remaining + 999) / 1000).coerceAtLeast(1)
            val cmd = listOf(identity.executable, "--print-sol=0", "--time-limit=$timeoutSec", file.absolutePath)
            val proc = NativeReference.execProcess(cmd, remaining)
            val result = ClaspReference.parse(proc.stdout, (System.nanoTime() - started) / 1_000_000, cmd)
            val commit = proc.stdout.lineSequence().map(String::trim)
                .firstOrNull { it.startsWith("c commit ") }?.removePrefix("c commit ")?.trim()
            val unsupported = (proc.stdout + "\n" + proc.stderr).lineSequence().map(String::trim)
                .firstOrNull { it.startsWith("Error:") && "non-linear" in it.lowercase() }
            val extra = buildMap {
                putAll(identity.stats)
                put("referenceVersion", "${identity.stats.getValue("referenceVersion")}|--print-sol=0|roundingsat-reference-v1")
                put("referenceExitCode", proc.exitCode.toString())
                put("referenceWatchdogKilled", proc.timedOut.toString())
                commit?.takeIf { it.isNotEmpty() }?.let { put("referenceCommit", it) }
                unsupported?.let { put("unsupported", it) }
            }
            result.copy(stats = result.stats + extra)
        }
    }

    internal fun parseVersion(stdout: String, stderr: String): String {
        val text = stdout.ifBlank { stderr }
        return if (USAGE_LINE.containsMatchIn(text)) "RoundingSat 2" else ""
    }

    private val USAGE_LINE = Regex("""(?i)usage:\s*\S*roundingsat\b""")
}
