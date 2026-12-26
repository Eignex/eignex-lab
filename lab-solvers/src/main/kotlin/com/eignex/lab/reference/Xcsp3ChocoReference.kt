package com.eignex.lab.reference

import com.eignex.lab.checker.sha256
import java.io.File

/**
 * XCSP3 reference adapter for native Choco-solver (`org.chocosolver.parser.xcsp.ChocoXCSP`, with LCG enabled).
 * Preserves the full XCSP3 `<instantiation>` witness block so [Witness.xcsp3] retains it for independent checking.
 * Rows use solver key `choco`.
 */
object Xcsp3ChocoReference {
    private const val DEFAULT_JAR = "/opt/choco/choco-solver-6.0.5-light.jar"
    private const val POLICY = "xcsp3-choco-v1"
    private val JVM_ARGS = listOf("-server", "-Xss64M", "-Xms256M", "-Xmx2G")

    fun run(
        instance: Instance,
        budget: Budget,
        workers: Int = 1,
        seed: Long = ReferenceSolve.DEFAULT_SEED,
        javaBinary: String? = null,
        jarPath: String? = null,
    ): ReferenceResult {
        require(instance.format == Format.XCSP3) { "Choco XCSP3 solves XCSP3, not ${instance.format}" }
        val started = System.nanoTime()
        val java = ReferenceIdentity.executable(javaBinary ?: System.getenv("LAB_JAVA")?.takeIf { it.isNotBlank() } ?: "java")
        val jar = resolveJar(jarPath)
        val jarHash = sha256(jar)
        return CorpusFiles.withPlainFile(instance.model) { xml ->
            val (optimize, maximize) = solveKind(xml)
            val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(remaining > 0) { "Choco XCSP3 preparation exhausted the reference case budget" }
            val timeoutSec = ((remaining + 999) / 1000).coerceAtLeast(1)
            val cmd = listOf(java.path) + JVM_ARGS + listOf(
                "-cp", jar.path,
                "org.chocosolver.parser.xcsp.ChocoXCSP",
                xml.absolutePath,
                "-limit=[${timeoutSec}s]",
                "-lcg",
                "-p", workers.coerceAtLeast(1).toString(),
                "-seed", seed.toString(),
                "-lvl", "COMPET",
            )
            val proc = NativeReference.execProcess(cmd, remaining)
            check(jarHash == sha256(jar)) { "$jar changed during Choco XCSP3 solve" }
            val version = jarVersion(jar) ?: bannerVersion(proc.stdout)
                ?: error("Choco XCSP3 did not report its version (jar=${jar.name})")
            val identity = "Choco-solver $version|sha256=$jarHash|-lcg|$POLICY"
            parse(
                stdout = proc.stdout,
                stderr = proc.stderr,
                exitCode = proc.exitCode,
                timedOut = proc.timedOut,
                elapsedMs = (System.nanoTime() - started) / 1_000_000,
                cmd = cmd,
                optimize = optimize,
                maximize = maximize,
                identity = identity,
                jarHash = jarHash,
                jarPath = jar.path,
                version = version,
            )
        }
    }

    internal fun parse(
        stdout: String,
        stderr: String,
        exitCode: Int,
        timedOut: Boolean,
        elapsedMs: Long,
        cmd: List<String>,
        optimize: Boolean,
        maximize: Boolean,
        identity: String,
        jarHash: String = "",
        jarPath: String = "",
        version: String = "",
    ): ReferenceResult {
        val lines = stdout.lineSequence().map(String::trim).toList()
        val status = lines.lastOrNull { it.startsWith("s ") }?.removePrefix("s ")?.trim()
        val bestObjective = lines.filter { it.startsWith("o ") }
            .mapNotNull { it.removePrefix("o ").trim().substringBefore(' ').let(ExactObjective::parse) }
            .lastOrNull()
        val rawFeasible = when (status) {
            "OPTIMUM FOUND", "SATISFIABLE" -> true
            "UNSATISFIABLE" -> false
            else -> null
        }
        val witnessPresent = rawFeasible != true || Witness.xcsp3(stdout) != null
        val feasible = if (witnessPresent) rawFeasible else null
        val proven = when {
            feasible == null -> false
            status == "OPTIMUM FOUND" || status == "UNSATISFIABLE" -> true
            status == "SATISFIABLE" -> !optimize && bestObjective == null
            else -> false
        }
        val timeMs = elapsedMs.takeIf { feasible == true }
        val stats = buildMap {
            put("solveTime", (elapsedMs / 1000.0).toString())
            put("maximize", maximize.toString())
            put("referenceVersion", identity)
            if (version.isNotEmpty()) put("referenceSolverVersion", "Choco-solver $version")
            if (jarHash.isNotEmpty()) put("referenceSolverSha256", jarHash)
            if (jarPath.isNotEmpty()) put("referenceBinary", jarPath)
            put("referenceExitCode", exitCode.toString())
            put("referenceWatchdogKilled", timedOut.toString())
            if (stderr.isNotBlank()) put("referenceStderr", stderr.take(2000))
            if (!witnessPresent) put("error", "choco xcsp3: complete source witness is missing")
        }
        return ReferenceResult(
            feasible = feasible,
            objective = bestObjective?.approximate().takeIf { feasible == true && optimize },
            exactObjective = bestObjective?.toString().takeIf { feasible == true && optimize },
            elapsedMs = elapsedMs,
            timeToBestMs = timeMs,
            timeToFirstFeasibleMs = timeMs,
            proven = proven,
            stats = stats,
            rawOutput = stdout,
            command = cmd.joinToString(" "),
        )
    }

    /** Stream-scan the XCSP3 XML for `<minimize` / `<maximize` without loading the whole file into memory. */
    internal fun solveKind(xml: File): Pair<Boolean, Boolean> {
        var inObjectives = false
        xml.bufferedReader().useLines { lines ->
            for (line in lines) {
                if ("<objectives" in line) inObjectives = true
                if (inObjectives) {
                    if (MAXIMIZE_TAG.containsMatchIn(line)) return true to true
                    if (MINIMIZE_TAG.containsMatchIn(line)) return true to false
                    if ("</objectives>" in line) return false to false
                }
            }
        }
        return false to false
    }

    private fun resolveJar(override: String?): File {
        val requested = override ?: System.getenv("LAB_CHOCO_JAR")?.takeIf { it.isNotBlank() } ?: DEFAULT_JAR
        val file = File(requested).canonicalFile
        check(file.isFile) { "Choco XCSP3 JAR not found: $file" }
        return file
    }

    private fun jarVersion(jar: File): String? =
        JAR_VERSION.find(jar.name)?.groupValues?.get(1)

    private fun bannerVersion(stdout: String): String? =
        BANNER_VERSION.find(stdout)?.groupValues?.get(1)

    private val JAR_VERSION = Regex("""choco-(?:solver|parsers)-([0-9]+(?:\.[0-9]+)+)""")
    private val BANNER_VERSION = Regex("""Choco-solver[^(]*\(([0-9]+(?:\.[0-9]+)+)""")
    private val MAXIMIZE_TAG = Regex("""<maximize\b""")
    private val MINIMIZE_TAG = Regex("""<minimize\b""")
}
