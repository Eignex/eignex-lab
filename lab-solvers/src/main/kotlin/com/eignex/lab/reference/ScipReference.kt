package com.eignex.lab.reference

import kotlin.math.abs

/**
 * MPS reference adapter for SCIP in the [IMAGE] container. Streams the model through
 * `/dev/stdin` and drives `read`/`optimize`/`quit` in batch mode. Containers have
 * memory limits, a deadline watchdog and label-based cleanup. Rows use `reference/scip.csv`.
 */
object ScipReference {
    const val IMAGE = "eignex-lab-scip:latest"

    /** Label on every reference container, so stragglers can be reaped (`docker kill --filter label`). */
    const val CONTAINER_LABEL = "eignex-lab-scip-ref"

    /** SCIP's own memory limit in MB, in addition to the shared Docker ceiling. */
    private const val MEMORY_LIMIT_MB = "6000"
    private const val DOCKER_INSPECT_WAIT_MS = 5_000L

    /** Threshold below SCIP's `infinity` (1e20); a reported bound at or beyond it means SCIP has none. */
    private const val SCIP_INFINITY = 1e19

    private val docker = DockerReference(IMAGE, CONTAINER_LABEL, "scip")

    internal fun containerName(): String = docker.containerName()

    /** SCIP's tolerances and gap limit, its defaults: recorded with every row and part of its cache identity. */
    internal const val OPTIONS = "numerics/feastol=1e-06,numerics/epsilon=1e-09,limits/gap=0"

    /** Policy tag for SCIP OPB rows: floating-point proofs are dropped and solutions verified in exact BigInteger. */
    const val OPB_VERSION = "scip-opb-bigint-checked-v1"

    /** The image a result came from, by id, so a rebuilt SCIP never replays an older build's results. */
    private val image: String by lazy { ReferenceIdentity.image(IMAGE, DOCKER_INSPECT_WAIT_MS).executable }

    /** What a cached result depends on: the image, options and native result interpretation. */
    fun identity(build: String = image): String = "$IMAGE@$build|$OPTIONS|${MpsReference.VERSION}"

    /** Solve [instance] (an MPS instance) with SCIP under [budget], single-threaded. Uses a native `scip`
     *  binary when present (or configured via `LAB_SCIP`), else the [IMAGE] container. The instance is piped on
     *  stdin and read as MPS; SCIP's objective sense (from the model's `OBJSENSE`) orients the reported
     *  bound. Its native solution and completion claims are retained unchecked. */
    fun run(instance: Instance, budget: Budget, binary: String? = null): ReferenceResult {
        val started = System.nanoTime()
        val native = resolveNative(binary)
        val text = CorpusFiles.readText(instance.model)
        val maximize = MpsReference.maximize(text)
        val (stdout, elapsedMs, cmd, version, extraStats) = if (native != null) {
            val identity = ReferenceIdentity.native(native.path, budget.timeoutMillis)
            val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(remaining > 0) { "SCIP identity exhausted the reference case budget" }
            val timeoutSec = (remaining / 1000).coerceAtLeast(1)
            val cmd = listOf(
                identity.executable,
                "-c", "set limits time $timeoutSec",
                "-c", "set limits memory $MEMORY_LIMIT_MB",
                "-c", "read /dev/stdin mps",
                "-c", "optimize",
                "-c", "display solution",
                "-c", "quit",
            )
            val (out, elapsed) = NativeReference.exec(cmd, remaining) { it.write(text) }
            NativeRun(out, elapsed, cmd, "${identity.stats.getValue("referenceVersion")}|$OPTIONS|${MpsReference.VERSION}", identity.stats)
        } else {
            val timeoutSec = (budget.timeoutMillis / 1000).coerceAtLeast(1)
            val name = containerName()
            val cmd = docker.command(name, arguments = listOf(
                "-c", "set limits time $timeoutSec",
                "-c", "set limits memory $MEMORY_LIMIT_MB",
                "-c", "read /dev/stdin mps",
                "-c", "optimize",
                "-c", "display solution",
                "-c", "quit",
            ), interactive = true)
            val run = docker.exec(cmd, name, budget.timeoutMillis) { it.write(text) }
            NativeRun(run.stdout, run.elapsedMs, cmd, identity(), emptyMap())
        }
        val claim = parseClaim(stdout)
        val reported = lines(stdout).lastOrNull { it.startsWith("SCIP Status") }
            ?.let { mapOf("solverStatus" to it.substringAfter(':').trim()) }.orEmpty()
        return MpsReference.result(claim, maximize, elapsedMs, stdout, cmd.joinToString(" "),
            version, OPTIONS, extraStats + reported)
    }

    /**
     * Solve an OPB instance with native `scip` (or the [IMAGE] container fallback).
     *
     * Floating-point SCIP proofs (optimality, infeasibility and dual bounds) are never trusted on exact integer
     * OPB models and are always dropped; any reported solution is verified against the OPB model in exact
     * [java.math.BigInteger] arithmetic before recording `feasible = true`.
     */
    fun runOpb(instance: Instance, budget: Budget, binary: String? = null): ReferenceResult {
        require(instance.format == Format.OPB) { "SCIP OPB solves OPB, not ${instance.format}" }
        val started = System.nanoTime()
        val native = resolveNative(binary)
        val (stdout, elapsedMs, cmd, version, extraStats) = if (native != null) {
            val identity = ReferenceIdentity.native(native.path, budget.timeoutMillis)
            val stageDir = java.nio.file.Files.createTempDirectory("scip-opb").toFile()
            val staged = java.io.File(stageDir, "model.opb")
            try {
                CorpusFiles.open(instance.model).use { input -> staged.outputStream().use { input.copyTo(it) } }
                val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
                check(remaining > 0) { "SCIP OPB staging exhausted the reference case budget" }
                val timeoutSec = ((remaining + 999) / 1000).coerceAtLeast(1)
                val cmd = listOf(
                    identity.executable,
                    "-c", "set limits time $timeoutSec",
                    "-c", "set limits memory $MEMORY_LIMIT_MB",
                    "-c", "read ${staged.absolutePath}",
                    "-c", "optimize",
                    "-c", "display solution",
                    "-c", "quit",
                )
                val (out, elapsed) = NativeReference.exec(cmd, remaining)
                NativeRun(out, elapsed, cmd, "${identity.stats.getValue("referenceVersion")}|$OPTIONS|$OPB_VERSION", identity.stats)
            } finally {
                stageDir.deleteRecursively()
            }
        } else {
            val text = CorpusFiles.readText(instance.model)
            val timeoutSec = ((budget.timeoutMillis + 999) / 1000).coerceAtLeast(1)
            val name = containerName()
            val cmd = docker.command(name, arguments = listOf(
                "-c", "set limits time $timeoutSec",
                "-c", "set limits memory $MEMORY_LIMIT_MB",
                "-c", "read /dev/stdin opb",
                "-c", "optimize",
                "-c", "display solution",
                "-c", "quit",
            ), interactive = true)
            val run = docker.exec(cmd, name, budget.timeoutMillis) { it.write(text) }
            NativeRun(run.stdout, run.elapsedMs, cmd, "$IMAGE@$image|$OPTIONS|$OPB_VERSION", emptyMap())
        }
        val claim = parseClaim(stdout, uniqueNames = true)
        val reported = lines(stdout).lastOrNull { it.startsWith("SCIP Status") }
            ?.let { mapOf("solverStatus" to it.substringAfter(':').trim()) }.orEmpty()
        val verification = if (claim.status != MpsReference.Status.INFEASIBLE && claim.assignment != null) {
            OpbVerifier.verify(instance.model, claim.assignment)
        } else {
            null
        }
        return opbResult(claim, verification, elapsedMs, stdout, cmd.joinToString(" "), version, extraStats + reported)
    }

    private fun opbResult(
        claim: MpsReference.Claim,
        verification: OpbVerifier.Result?,
        elapsedMs: Long,
        stdout: String,
        command: String,
        version: String,
        reported: Map<String, String>,
    ): ReferenceResult {
        val valid = verification as? OpbVerifier.Result.Valid
        val feasible = if (valid != null) true else null
        val exactObj = valid?.exactObjective
        val maximize = valid?.maximize ?: false
        val stats = buildMap {
            putAll(reported)
            put("solveTime", (elapsedMs / 1000.0).toString())
            put("maximize", maximize.toString())
            put("referenceVersion", version)
            put("options", OPTIONS)
            put("claimedStatus", claim.status.name.lowercase())
            claim.primal?.let { put("claimedPrimal", it.toString()) }
            if (claim.status == MpsReference.Status.OPTIMAL || claim.status == MpsReference.Status.INFEASIBLE) {
                put("proof", "dropped: floating-point SCIP proofs are not trusted on OPB")
            }
            when (verification) {
                is OpbVerifier.Result.Valid -> {
                    put("validation", "valid")
                    put("validationMethod", "opb-bigint")
                }
                is OpbVerifier.Result.Invalid -> {
                    put("validation", "invalid")
                    put("validationMethod", "opb-bigint")
                    put("validationReason", verification.reason.take(300))
                }
                is OpbVerifier.Result.Unparseable -> {
                    put("validation", "unchecked")
                    put("validationMethod", "opb-bigint")
                    put("validationReason", verification.reason.take(300))
                }
                null -> Unit
            }
        }
        val verifiedAssignment = valid?.let {
            if (it.trueVariables.isEmpty()) "" else it.trueVariables.joinToString("\n", postfix = "\n") { name -> "$name 1" }
        }
        return ReferenceResult(
            feasible = feasible,
            objective = exactObj?.toDouble()?.takeIf(Double::isFinite),
            exactObjective = exactObj?.toString(),
            proven = false,
            elapsedMs = elapsedMs,
            timeToBestMs = elapsedMs.takeIf { feasible == true },
            timeToFirstFeasibleMs = elapsedMs.takeIf { feasible == true },
            stats = stats,
            rawOutput = stdout,
            command = command,
            assignment = verifiedAssignment,
        )
    }

    internal fun resolveNative(override: String? = null): java.io.File? {
        val explicit = override ?: System.getenv("LAB_SCIP")?.takeIf { it.isNotBlank() }
        return if (explicit != null) ReferenceIdentity.executable(explicit) else ReferenceIdentity.findExecutable("scip")
    }

    private data class NativeRun(
        val stdout: String,
        val elapsedMs: Long,
        val cmd: List<String>,
        val version: String,
        val stats: Map<String, String>,
    )

    /**
     * SCIP's `optimize` summary reports `SCIP Status : … [optimal solution found] / [infeasible] / …`, a `Primal Bound`
     * (at or beyond infinity when it has none), a `Dual Bound` and a `Gap`; `display solution` then lists the
     * solution's nonzero values after `objective value:`, or says `no solution available`.
     */
    fun parseClaim(stdout: String, infinity: Double = SCIP_INFINITY, uniqueNames: Boolean = false): MpsReference.Claim {
        val lines = lines(stdout)
        val status = lines.lastOrNull { it.startsWith("SCIP Status") }.orEmpty()
        fun bound(name: String) = lines.lastOrNull { it.startsWith(name) }
            ?.substringAfter(":")?.trim()?.substringBefore(' ')?.toDoubleOrNull()?.takeIf { abs(it) < infinity }
        val start = lines.indexOfLast { it.startsWith("objective value:") }
        val assignment = if (start < 0) {
            null
        } else {
            val values = lines.drop(start + 1).map { SOLUTION_LINE.matchEntire(it) }.takeWhile { it != null }.filterNotNull()
            val parsed = values.mapNotNull { match ->
                val (name, value) = match.destructured
                value.toDoubleOrNull()?.let { name to it }
            }
            parsed.toMap().takeIf { parsed.size == values.size && (!uniqueNames || it.size == values.size) }
        }
        return MpsReference.Claim(
            status = when {
                "optimal solution found" in status -> MpsReference.Status.OPTIMAL
                "[infeasible]" in status -> MpsReference.Status.INFEASIBLE
                "limit reached" in status || "interrupted" in status -> MpsReference.Status.LIMIT
                else -> MpsReference.Status.UNKNOWN
            },
            primal = bound("Primal Bound"),
            dual = bound("Dual Bound"),
            gap = lines.lastOrNull { it.startsWith("Gap") }?.substringAfter(":")?.trim()?.substringBefore(' ')
                ?.toDoubleOrNull()?.div(PERCENT),
            assignment = assignment,
        )
    }

    private fun lines(stdout: String) = stdout.lineSequence().map { it.trim() }.toList()

    /** One value `display solution` lists: the variable, its value, and its objective coefficient. */
    private val SOLUTION_LINE = Regex("""(\S+)\s+(\S+)\s+\(obj:[^)]*\)""")
    private const val PERCENT = 100.0
}
