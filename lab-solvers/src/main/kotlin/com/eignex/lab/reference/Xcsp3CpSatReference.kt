package com.eignex.lab.reference

import com.eignex.lab.checker.*

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files

/**
 * XCSP3 reference adapter for CPMpy and OR-Tools cp-sat, using the bundled Python runtime when present
 * (`/opt/xcsp3-cpsat`, or `LAB_XCSP3_PYTHON` + `LAB_XCSP3_SOLVE`) and otherwise the [IMAGE] container.
 * Returns a [ReferenceResult] scored like any other reference.
 */
object Xcsp3CpSatReference {
    const val IMAGE = "eignex-lab-xcsp3-cpsat:source-preserving-v2"
    const val VERSION = "xcsp3-source-preserving-v2"

    /** Label on every reference container, so stragglers can be reaped (`docker kill --filter label`). */
    const val CONTAINER_LABEL = "eignex-lab-xcsp3-ref"

    private const val DEFAULT_NATIVE_PYTHON = "/opt/xcsp3-cpsat/bin/python"
    private const val DEFAULT_NATIVE_SOLVE = "/opt/xcsp3-cpsat/solve.py"
    private const val DOCKER_INSPECT_WAIT_MS = 5_000L

    private val json = Json { ignoreUnknownKeys = true }

    private val docker = DockerReference(IMAGE, CONTAINER_LABEL, "xcsp3 cp-sat")

    /** The container's one-line JSON verdict (`images/xcsp3-cpsat/solve.py` in eignex-lab). */
    @Serializable
    private data class Verdict(
        val exit: String,
        val version: String = "",
        val runtime: Double? = null,
        val objective: Double? = null,
        val maximize: Boolean? = null,
        val error: String? = null,
        val exactObjective: String? = null,
        val seed: Long? = null,
        val workers: Int? = null,
        val cpModelPresolve: Boolean? = null,
    )

    private val image: String by lazy { ReferenceIdentity.image(IMAGE, DOCKER_INSPECT_WAIT_MS).executable }

    fun identity(build: String = image): String = "$IMAGE@$build|$VERSION"

    /** Solve [instance]'s XCSP3 `.xml` with cp-sat under [budget], pinning cp-sat to [workers] search workers
     *  (the sweep parallelizes across instances, so 1 keeps each solve from fanning out to every core).
     *  The objective sense (`maximize`), unknowable without parsing the model, is carried back in `stats["maximize"]`.
     *  A compressed instance is staged as a decompressed copy, since `solve.py` reads a plain file. */
    fun run(
        instance: Instance,
        budget: Budget,
        workers: Int,
        seed: Long,
        nativePython: String? = null,
        nativeSolve: String? = null,
    ): ReferenceResult = CorpusFiles.withPlainFile(instance.model) { run(it, budget, workers, seed, nativePython, nativeSolve) }

    private fun run(
        xml: File,
        budget: Budget,
        workers: Int,
        seed: Long,
        nativePython: String?,
        nativeSolve: String?,
    ): ReferenceResult {
        val native = resolveNative(nativePython, nativeSolve)
        if (native != null) {
            val started = System.nanoTime()
            val (python, script) = native
            val id = nativeIdentity(python, script, budget.timeoutMillis)
            val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(remaining > 0) { "xcsp3 cp-sat identity exhausted the reference case budget" }
            val timeoutSec = (remaining / 1000).coerceAtLeast(1)
            val cmd = listOf(python.path, script.path, xml.absolutePath, timeoutSec.toString(), workers.toString(), seed.toString())
            val proc = NativeReference.execProcess(cmd, remaining)
            return parse(cmd, proc.stdout, id, proc.stderr, proc.exitCode, proc.timedOut).copy(elapsedMs = proc.elapsedMs)
        }
        val timeoutSec = (budget.timeoutMillis / 1000).coerceAtLeast(1)
        val name = docker.containerName()
        val cmd = docker.command(name, arguments = listOf(
            "/in/${xml.name}",
            timeoutSec.toString(),
            workers.toString(),
            seed.toString(),
        ), cpus = workers, mounts = listOf("${xml.parentFile.absolutePath}:/in:ro"))
        val run = docker.exec(cmd, name, budget.timeoutMillis)
        return parse(cmd, run.stdout, identity(), run.stderr, run.exit, run.timedOut).copy(elapsedMs = run.elapsedMs)
    }

    private fun resolveNative(pythonOverride: String?, solveOverride: String?): Pair<File, File>? {
        val envPy = pythonOverride ?: System.getenv("LAB_XCSP3_PYTHON")?.takeIf { it.isNotBlank() }
        val envSolve = solveOverride ?: System.getenv("LAB_XCSP3_SOLVE")?.takeIf { it.isNotBlank() }
        if (envPy != null || envSolve != null) {
            val py = resolvePython(envPy ?: DEFAULT_NATIVE_PYTHON, required = true)!!
            val script = File(envSolve ?: DEFAULT_NATIVE_SOLVE).canonicalFile
            check(script.isFile) { "xcsp3 solve script not found: $script" }
            return py to script
        }
        val py = resolvePython(DEFAULT_NATIVE_PYTHON, required = false) ?: return null
        val script = File(DEFAULT_NATIVE_SOLVE).canonicalFile.takeIf { it.isFile } ?: return null
        return py to script
    }

    /** Preserve a virtualenv's Python symlink path instead of dereferencing it to the system interpreter. */
    private fun resolvePython(requested: String, required: Boolean): File? {
        val candidate = File(requested).takeIf { it.isAbsolute || it.parent != null }
            ?: System.getenv("PATH").orEmpty().split(File.pathSeparator)
                .map { File(it, requested) }.firstOrNull { it.isFile && it.canExecute() }
        val normalized = candidate?.toPath()?.toAbsolutePath()?.normalize()?.toFile()
        if (normalized != null && normalized.isFile && normalized.canExecute()) return normalized
        if (required) error("xcsp3 python executable not found or not executable: $requested")
        return null
    }

    internal fun nativeIdentity(python: File, script: File, timeoutMs: Long): String {
        val hash = sha256(script)
        val work = Files.createTempDirectory("xcsp3-identity").toFile()
        val versions = try {
            val query = "import importlib.metadata as m; print(','.join(f'{p}={m.version(p)}' for p in ('cpmpy','ortools','pycsp3')))"
            val run = ToolProcess.run(listOf(python.path, "-c", query), work, minOf(timeoutMs, DOCKER_INSPECT_WAIT_MS))
            check(run.exit == 0 && !run.timedOut) { "xcsp3 cp-sat identity query failed: ${run.tail()}" }
            run.stdout.lineSequence().map(String::trim).firstOrNull { it.isNotEmpty() }.orEmpty()
        } finally {
            work.deleteRecursively()
        }
        check(versions.isNotBlank() && '|' !in versions) { "xcsp3 cp-sat did not report valid package versions" }
        check(hash == sha256(script)) { "$script changed during identity capture" }
        return "eignex-lab-xcsp3-cpsat:native|sha256=$hash|$versions|$VERSION"
    }

    fun parse(
        cmd: List<String>,
        stdout: String,
        identity: String,
        error: String = "",
        exit: Int? = 0,
        timedOut: Boolean = false,
    ): ReferenceResult {
        val v = stdout.lineSequence().lastOrNull { exit == 0 && !timedOut && it.trimStart().startsWith("{") }
            ?.let { json.decodeFromString<Verdict>(it) }
        check(v == null || v.version == VERSION) {
            "xcsp3 cp-sat: incompatible importer '${v?.version}'; rebuild $IMAGE from eignex-lab images/xcsp3-cpsat"
        }
        val result = when {
            exit != 0 || timedOut -> undecided(cmd, stdout, "container exit=$exit, watchdog=$timedOut ($error)")
            v == null -> undecided(cmd, stdout, "no JSON verdict ($error)")
            v.exit == "ERROR" -> undecided(cmd, stdout, v.error ?: "unknown")
            v.exit in setOf("OPTIMAL", "FEASIBLE", "UNSATISFIABLE") && v.cpModelPresolve != true ->
                undecided(cmd, stdout, "source-preserving native settings are missing")
            v.exit in setOf("OPTIMAL", "FEASIBLE") && Witness.xcsp3(stdout) == null ->
                undecided(cmd, stdout, "complete source witness cannot be retained")
            v.exit in setOf("OPTIMAL", "FEASIBLE") && v.maximize != null &&
                v.exactObjective?.toBigIntegerOrNull() == null ->
                undecided(cmd, stdout, "exact integer objective is missing")
            else -> decided(cmd, stdout, v)
        }
        return result.copy(stats = result.stats + mapOf("referenceVersion" to identity,
            "referenceExit" to exit.toString(), "referenceTimeout" to timedOut.toString(), "referenceStderr" to error))
    }

    private fun decided(cmd: List<String>, stdout: String, v: Verdict): ReferenceResult {
        val feasible = when (v.exit) {
            "OPTIMAL", "FEASIBLE" -> true
            "UNSATISFIABLE" -> false
            else -> null
        }
        val timeMs = ((v.runtime ?: 0.0) * 1000).toLong()
        return ReferenceResult(
            feasible = feasible,
            objective = v.objective,
            timeToBestMs = timeMs.takeIf { feasible == true },
            timeToFirstFeasibleMs = timeMs.takeIf { feasible == true },
            proven = v.exit == "OPTIMAL" || v.exit == "UNSATISFIABLE",
            stats = mapOf("solveTime" to (v.runtime?.toString() ?: "0"), "maximize" to v.maximize.toString()) +
                listOfNotNull(v.seed?.let { "referenceSeed" to "$it" }, v.workers?.let { "referenceWorkers" to "$it" },
                    v.cpModelPresolve?.let { "cpModelPresolve" to "$it" }).toMap(),
            rawOutput = stdout,
            command = cmd.joinToString(" "),
            exactObjective = v.exactObjective,
        )
    }

    // A container that ran but gave no verdict, from a parse failure, an unsupported constraint or an OOM kill,
    // fails the same way on every run. It is a result, so the bench caches it instead of solving it again.
    private fun undecided(cmd: List<String>, stdout: String, error: String) = ReferenceResult(
        feasible = null,
        objective = null,
        timeToBestMs = null,
        proven = false,
        stats = mapOf("error" to "xcsp3 cp-sat: $error"),
        rawOutput = stdout,
        command = cmd.joinToString(" "),
    )
}
