package com.eignex.lab.reference

/**
 * MaxSAT (WCNF) and Pseudo-Boolean (OPB) reference adapter for native UWrMaxSat (single-threaded,
 * CaDiCaL + MaxPre). Reuses [ClaspReference.parse] for standard `s <STATUS>` and `o <cost>` output.
 * Rows use solver key `uwrmaxsat`.
 */
object UwrMaxSatReference {
    /** The uwrmaxsat executable, from `PATH` by default; override with `LAB_UWRMAXSAT=/path/to/uwrmaxsat`. */
    private val BINARY = System.getenv("LAB_UWRMAXSAT") ?: "uwrmaxsat"

    fun run(instance: Instance, budget: Budget, binary: String = BINARY): ReferenceResult {
        require(instance.format == Format.WCNF || instance.format == Format.OPB) {
            "uwrmaxsat solves WCNF or OPB, not ${instance.format}"
        }
        val started = System.nanoTime()
        val identity = ReferenceIdentity.native(
            requested = binary,
            timeoutMs = budget.timeoutMillis,
            versionArgs = listOf("-h"),
            parseVersion = ::parseVersion,
        )
        return CorpusFiles.withPlainFile(instance.model) { file ->
            val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(remaining > 0) { "uwrmaxsat identity exhausted the reference case budget" }
            val timeoutSec = ((remaining + 999) / 1000).coerceAtLeast(1)
            val cmd = buildList {
                add(identity.executable)
                add("-v0")
                add("-no-model")
                add("-cpu-lim=$timeoutSec")
                if (instance.format == Format.WCNF) add("-m")
                add(file.absolutePath)
            }
            val proc = NativeReference.execProcess(cmd, remaining)
            val result = ClaspReference.parse(proc.stdout, (System.nanoTime() - started) / 1_000_000, cmd)
            val modeFlag = if (instance.format == Format.WCNF) "-v0,-no-model,-m" else "-v0,-no-model"
            result.copy(stats = result.stats + identity.stats + mapOf(
                "referenceVersion" to "${identity.stats.getValue("referenceVersion")}|$modeFlag|uwrmaxsat-reference-v1",
                "referenceExitCode" to proc.exitCode.toString(),
                "referenceWatchdogKilled" to proc.timedOut.toString(),
            ))
        }
    }

    internal fun parseVersion(stdout: String, stderr: String): String {
        val text = stdout.ifBlank { stderr }
        return text.lineSequence()
            .map { it.trim().removePrefix("c ").trim() }
            .firstOrNull { it.startsWith("UWrMaxSat version ") }
            ?.substringBefore(" -- ")
            ?.trim()
            .orEmpty()
    }
}
