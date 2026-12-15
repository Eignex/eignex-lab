package com.eignex.lab.reference

import kotlin.math.abs

/** SCIP's native readers for standalone LP and AMPL NL sources. */
internal object ScipSourceReference {
    private const val VERSION = "scip-lp-nl-native-report-1"
    private const val INFINITY = 1e20
    private const val HEADER_BYTES = 4096
    private val containers = DockerReference(ScipReference.IMAGE, ScipReference.CONTAINER_LABEL, "scip")
    private val controls = mapOf(
        "numerics/feastol" to "1e-7",
        "numerics/epsilon" to "1e-9",
        "numerics/infinity" to "1e20",
        "limits/absgap" to "0",
        "limits/gap" to "0",
    )

    fun run(instance: Instance, budget: Budget, processors: Int, seed: Long): ReferenceSolve.Run {
        val started = System.nanoTime()
        require(instance.data == null && instance.includeDirs.isEmpty()) { "SCIP LP and NL take a single model file" }
        val nl = instance.format == Format.AMPL_NL
        val header = if (nl) CorpusFiles.open(instance.model).use { nlHeader(it.readNBytes(HEADER_BYTES)) } else null
        val optimize = !nl || (header?.objectives ?: 0) > 0
        val digest = CorpusFiles.sha256(instance.model)
        val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
        check(remaining > 0) { "SCIP source preparation exhausted the reference case budget" }
        val identity = ReferenceIdentity.image(ScipReference.IMAGE, remaining)
        val docker = DockerReference(identity.executable, ScipReference.CONTAINER_LABEL, "scip")
        val name = containers.containerName()
        val path = if (nl) "/tmp/model.nl" else "/tmp/model.lp"
        val solveMillis = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
        check(solveMillis > 0) { "SCIP image lookup exhausted the reference case budget" }
        val options = controls + mapOf(
            "randomization/randomseedshift" to Math.floorMod(seed, Int.MAX_VALUE.toLong()).toString(),
            "limits/time" to (solveMillis / 1000.0).toString(),
            "limits/memory" to "6000",
            "write/printzeros" to "TRUE",
        )
        val commands = options.map { (key, value) -> "set ${key.replace('/', ' ')} $value" } +
            listOf("read $path", "display problem", "optimize", "display solution", "quit")
        // AMPL/MP needs a seekable file. Stage only the exact bytes supplied by the lab and no .col/.row sidecars.
        val command = docker.command(name, interactive = true, cpus = processors, entrypoint = "/bin/sh",
            arguments = listOf("-ec", STAGE_MODEL, "scip", path, digest) + commands.flatMap { listOf("-c", it) })
        val run = docker.execBytes(command, name, solveMillis, errorTailChars = 2_000) { output ->
            CorpusFiles.open(instance.model).use { it.copyTo(output) }
        }
        check(!nl || header != null || "SCIP Status" !in run.stdout) { "cannot identify the AMPL NL input coordinates" }
        val policy = controls.entries.joinToString(",") { "${it.key}=${it.value}" }
        return reported(run, command.joinToString(" "), optimize, header?.variables, identity.stats + mapOf(
            "referenceVersion" to "${identity.stats.getValue("referenceVersion")}|$policy|$VERSION",
            "options" to options.entries.joinToString(",") { "${it.key}=${it.value}" },
        ))
    }

    internal data class NlHeader(val variables: Int, val objectives: Int)

    /** Both text and binary NL start with the same ASCII count lines. SCIP decodes the body. */
    internal fun nlHeader(prefix: ByteArray): NlHeader? {
        val lines = prefix.toString(Charsets.ISO_8859_1).lineSequence().iterator()
        if (!lines.hasNext() || lines.next().firstOrNull() !in setOf('g', 'b') || !lines.hasNext()) return null
        val counts = lines.next().substringBefore('#').trim().split(Regex("\\s+"), limit = 4)
        val variables = counts.getOrNull(0)?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val objectives = counts.getOrNull(2)?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return NlHeader(variables, objectives)
    }

    internal fun reported(
        run: DockerReference.Run, command: String, optimize: Boolean, nlVariables: Int?, evidence: Map<String, String>,
    ): ReferenceSolve.Run {
        val stdout = run.stdout
        val lines = stdout.lineSequence().map(String::trim).toList()
        val native = lines.lastOrNull { it.startsWith("SCIP Status") }?.substringAfter(':')?.trim()
        val maximize = lines.firstOrNull { it.startsWith("Sense ") }?.substringAfter(':')?.trim() == "maximize"
        val rejected = lines.firstOrNull { it.startsWith("error reading file <") || it.startsWith("no reader for input file <") }
        val claim = ScipReference.parseClaim(stdout, infinity = INFINITY)
        val status = when {
            rejected != null -> "unsupported"
            run.timedOut -> "limit"
            native == null || run.exit != 0 -> "error"
            "[unbounded]" in native -> "unbounded"
            "[infeasible or unbounded]" in native -> "infeasible-or-unbounded"
            else -> claim.status.name.lowercase()
        }
        val assignment = claim.assignment?.takeIf { status !in setOf("error", "unsupported", "infeasible") }
            ?.let { point -> if (nlVariables == null) point else nlAssignment(point, nlVariables) }
        val feasible = when {
            status == "infeasible" -> false
            status == "optimal" || assignment != null -> true
            else -> null
        }
        // An unbounded SCIP run can still print a finite point. Its objective is separate from the infinite bound.
        val incumbent = lines.lastOrNull { it.startsWith("objective value:") }?.substringAfter(':')?.trim()
            ?.toDoubleOrNull()?.takeIf { abs(it) < INFINITY }
        val stats = evidence + buildMap {
            put("claimedStatus", status)
            native?.let { put("solverStatus", it) }
            if (status in setOf("unbounded", "infeasible-or-unbounded")) put("optimizationStatus", status)
            if (run.timedOut) put("watchdogTimeout", "true")
            claim.primal?.let { put("claimedPrimal", it.toString()) }
            claim.dual?.let { put("dualBound", it.toString()) }
            claim.gap?.let { put("gap", it.toString()) }
            lines.lastOrNull { it.startsWith("Solving Time (sec)") }?.substringAfter(':')?.trim()
                ?.let { put("solveTime", it) }
            if (rejected != null) {
                put("unsupported", run.stderr.lineSequence().firstOrNull { "ERROR:" in it }
                    ?.substringAfter("ERROR:")?.trim() ?: rejected)
            } else if (status == "error") {
                put("loadError", "SCIP did not complete its solve command (exit ${run.exit})")
            }
        }
        val raw = if (run.stderr.isBlank()) stdout else "$stdout\nSCIP stderr:\n${run.stderr}"
        val result = ReferenceResult(feasible = feasible, objective = (incumbent ?: claim.primal).takeIf { optimize && feasible == true },
            timeToBestMs = null, proven = status == "optimal" || status == "infeasible", stats = stats,
            rawOutput = raw, command = command, elapsedMs = run.elapsedMs,
            assignment = assignment?.entries?.joinToString("\n", postfix = "\n") { "${it.key} ${it.value}" })
        return ReferenceSolve.Run("scip", result, optimize, maximize = optimize && maximize)
    }

    /** Without a .col sidecar, SCIP names each input ordinal xN, bN or iN according to its declared type. */
    private fun nlAssignment(point: Map<String, Double>, variables: Int): Map<String, Double> =
        point.entries.mapNotNull { (name, value) ->
            val ordinal = name.takeIf { it.firstOrNull() in setOf('x', 'b', 'i') }?.drop(1)?.toIntOrNull()
            if (ordinal != null && ordinal in 0 until variables) ordinal to value else null
        }.sortedBy { it.first }.associate { (ordinal, value) -> "x$ordinal" to value }

    private const val STAGE_MODEL = """cat > "$1"; printf '%s  %s\n' "$2" "$1" | sha256sum -c --status; shift 2; exec scip "$@""""
}
