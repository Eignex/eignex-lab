package com.eignex.lab.reference

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** SCIP's native readers for standalone LP and AMPL NL sources. */
internal object ScipSourceReference {
    private const val VERSION = "scip-lp-nl-native-report-1"
    private const val INFINITY = 1e20
    private val controls = mapOf(
        "numerics/feastol" to "1e-8",
        "numerics/epsilon" to "1e-9",
        "numerics/infinity" to "1e20",
        "limits/absgap" to "1e-7",
        "limits/gap" to "0",
    )

    fun run(
        instance: Instance,
        budget: Budget,
        processors: Int,
        seed: Long,
        modelSha256: String?,
        binary: String? = null,
    ): ReferenceSolve.Run {
        val started = System.nanoTime()
        require(instance.data == null && instance.includeDirs.isEmpty()) { "SCIP LP and NL take a single model file" }
        val nl = instance.format == Format.AMPL_NL
        val digest = modelSha256 ?: CorpusFiles.sha256(instance.model)
        val nlShape = AtomicReference<NlHeader>()
        val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
        check(remaining > 0) { "SCIP source preparation exhausted the reference case budget" }
        val native = ScipReference.resolveNative(binary)
        val identity = if (native != null) ReferenceIdentity.native(native.path, remaining)
            else ReferenceIdentity.image(ScipReference.IMAGE, remaining)
        val solveMillis = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
        check(solveMillis > 0) { "SCIP identity lookup exhausted the reference case budget" }
        val baseOptions = controls + mapOf(
            "randomization/randomseedshift" to Math.floorMod(seed, Int.MAX_VALUE.toLong()).toString(),
            "limits/memory" to "6000",
            "write/printzeros" to "TRUE",
        )
        val options: Map<String, String>
        val (command, run) = if (native != null) {
            val stageDir = Files.createTempDirectory("scip-source").toFile()
            val staged = File(stageDir, if (nl) "model.nl" else "model.lp")
            try {
                val hash = MessageDigest.getInstance("SHA-256")
                DigestOutputStream(staged.outputStream().buffered(), hash).use { output ->
                    CorpusFiles.open(instance.model).use { input ->
                        if (nl) nlShape.set(copyNl(input.buffered(), output))
                        else input.copyTo(output)
                    }
                }
                check(HexFormat.of().formatHex(hash.digest()) == digest) { "SCIP staged source SHA-256 mismatch" }
                val afterStageMillis = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
                check(afterStageMillis > 0) { "SCIP source staging exhausted the reference case budget" }
                options = baseOptions + ("limits/time" to (afterStageMillis / 1000.0).toString())
                val commands = options.map { (key, value) -> "set ${key.replace('/', ' ')} $value" } +
                    listOf("read ${staged.absolutePath}", "display problem", "optimize", "display solution", "quit")
                val cmd = listOf(identity.executable) + commands.flatMap { listOf("-c", it) }
                val proc = NativeReference.execProcess(cmd, afterStageMillis)
                cmd to DockerReference.Run(proc.stdout, proc.stderr, proc.exitCode, proc.elapsedMs, proc.timedOut)
            } finally {
                stageDir.deleteRecursively()
            }
        } else {
            val docker = DockerReference(identity.executable, ScipReference.CONTAINER_LABEL, "scip")
            val name = ScipReference.containerName()
            val path = if (nl) "/tmp/model.nl" else "/tmp/model.lp"
            options = baseOptions + ("limits/time" to (solveMillis / 1000.0).toString())
            val commands = options.map { (key, value) -> "set ${key.replace('/', ' ')} $value" } +
                listOf("read $path", "display problem", "optimize", "display solution", "quit")
            // AMPL/MP needs a seekable file. Stage only the exact bytes supplied by the lab and no .col/.row sidecars.
            val cmd = docker.command(name, interactive = true, cpus = processors, entrypoint = "/bin/sh",
                arguments = listOf("-ec", STAGE_MODEL, "scip", path, digest) + commands.flatMap { listOf("-c", it) })
            val exec = docker.execBytes(cmd, name, solveMillis, errorTailChars = 2_000) { output ->
                CorpusFiles.open(instance.model).use { input ->
                    if (nl) {
                        output.buffered().use { buffered -> nlShape.set(copyNl(input.buffered(), buffered)) }
                    } else input.copyTo(output)
                }
            }
            cmd to exec
        }
        val header = nlShape.get()
        val optimize = !nl || (header?.objectives ?: 0) > 0
        check(!nl || header != null || "SCIP Status" !in run.stdout) { "cannot identify the AMPL NL input coordinates" }
        val policy = controls.entries.joinToString(",") { "${it.key}=${it.value}" }
        val evidence = identity.stats + mapOf(
            "referenceVersion" to "${identity.stats.getValue("referenceVersion")}|$policy|$VERSION",
            "options" to options.entries.joinToString(",") { "${it.key}=${it.value}" },
        )
        return reported(run, command.joinToString(" "), optimize, header?.variables, evidence) { names ->
            declaredLpNames(instance.model, digest, names)
        }
    }

    internal data class NlHeader(val variables: Int, val objectives: Int)

    /** Retain the count fields without buffering arbitrary comments or decoding bytes in the NL body. */
    internal fun copyNl(input: InputStream, output: OutputStream): NlHeader? {
        var format = 0
        copyLine(input, output) { if (format == 0) format = it }
        val counts = IntArray(3)
        var count = 0
        var value: Int? = null
        var valid = true
        copyLine(input, output) { byte ->
            if (valid && count < counts.size) {
                when (byte.toChar()) {
                    in '0'..'9' -> {
                        val digit = byte - '0'.code
                        val prefix = value ?: 0
                        if (prefix > (Int.MAX_VALUE - digit) / 10) valid = false
                        else value = prefix * 10 + digit
                    }
                    ' ', '\t', '\r', '\u000b', '\u000c', '#' -> {
                        value?.let { counts[count++] = it }
                        value = null
                        if (byte == '#'.code && count < counts.size) valid = false
                    }
                    else -> valid = false
                }
            }
        }
        if (count < counts.size) value?.let { counts[count++] = it }
        input.copyTo(output)
        return NlHeader(counts[0], counts[2]).takeIf { valid && count == counts.size && format.toChar() in setOf('g', 'b') }
    }

    private fun copyLine(input: InputStream, output: OutputStream, capture: (Int) -> Unit) {
        while (true) {
            val byte = input.read()
            if (byte < 0) return
            output.write(byte)
            if (byte == '\n'.code) return
            capture(byte)
        }
    }

    internal fun reported(
        run: DockerReference.Run, command: String, optimize: Boolean, nlVariables: Int?, evidence: Map<String, String>,
        declaredLpNames: (Set<String>) -> Set<String> = { emptySet() },
    ): ReferenceSolve.Run {
        val stdout = run.stdout
        val lines = stdout.lineSequence().map(String::trim).toList()
        val native = lines.lastOrNull { it.startsWith("SCIP Status") }?.substringAfter(':')?.trim()
        val sense = lines.firstOrNull { it.startsWith("Sense ") }?.substringAfter(':')?.trim()
        val readFailure = lines.firstOrNull { it.startsWith("error reading file <") || it.startsWith("no reader for input file <") }
        val rejected = if (readFailure != null) {
            run.stderr.lineSequence().firstOrNull { "ERROR:" in it }?.substringAfter("ERROR:")?.trim() ?: readFailure
        } else if (nlVariables == null) {
            lpNameConflict(lines, run.stderr)
        } else null
        val claim = ScipReference.parseClaim(stdout, infinity = INFINITY, uniqueNames = true)
        val status = when {
            rejected != null -> "unsupported"
            run.timedOut -> "limit"
            native == null || run.exit != 0 || (optimize && sense !in setOf("maximize", "minimize")) -> "error"
            "[unbounded]" in native -> "unbounded"
            "[infeasible or unbounded]" in native -> "infeasible-or-unbounded"
            else -> claim.status.name.lowercase()
        }
        val assignment = claim.assignment?.takeIf { status !in setOf("error", "unsupported", "infeasible") }
            ?.let { point -> if (nlVariables == null) lpAssignment(point, lines, declaredLpNames) else nlAssignment(point, nlVariables) }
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
                put("unsupported", rejected)
            } else if (status == "error") {
                put("loadError", run.stderr.trim().takeIf { it.isNotEmpty() }?.take(500)
                    ?: "SCIP did not report complete solve metadata (exit ${run.exit})")
            }
        }
        val result = ReferenceResult(feasible = feasible, objective = (incumbent ?: claim.primal).takeIf { optimize && feasible == true },
            timeToBestMs = null, proven = status == "optimal" || status == "infeasible", stats = stats,
            rawOutput = stdout, command = command, elapsedMs = run.elapsedMs,
            assignment = assignment?.entries?.joinToString("\n", postfix = "\n") { "${it.key} ${it.value}" })
        return ReferenceSolve.Run("scip", result, optimize, maximize = optimize && sense == "maximize")
    }

    private fun lpNameConflict(lines: List<String>, stderr: String): String? {
        val warning = stderr.lineSequence().firstOrNull { it.startsWith("WARNING: The same variable name ") }
        if (warning != null) return warning.removePrefix("WARNING: ")
        val names = lines.asSequence().dropWhile { it != "VARIABLES" }.drop(1)
            .map { cipVariable.find(it)?.groupValues?.get(1) }.takeWhile { it != null }.filterNotNull()
        val seen = mutableSetOf<String>()
        return names.firstOrNull { !seen.add(it) }?.let { "SCIP mapped several LP variables to the name <$it>" }
    }

    private fun lpAssignment(
        point: Map<String, Double>, lines: List<String>, declaredNames: (Set<String>) -> Set<String>,
    ): Map<String, Double> {
        val auxiliary = lines.mapNotNull { line ->
            indicatorSlack.find(line)?.groupValues?.get(1)
                ?: "quadobjvar".takeIf { line.startsWith("[nonlinear] <quadobj>:") && "<quadobjvar>" in line }
        }.toSet().intersect(point.keys)
        if (auxiliary.isEmpty()) return point
        return point - (auxiliary - declaredNames(auxiliary))
    }

    /** A native auxiliary name can also occur in an LP as a genuine column. Preserve such source names. */
    internal fun declaredLpNames(model: File, expectedSha256: String, candidates: Set<String>): Set<String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val declared = mutableSetOf<String>()
        DigestInputStream(CorpusFiles.open(model), digest).bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.substringBefore('\\')
                lpTokens.findAll(line).forEach { token ->
                    if (token.value in candidates && !line.substring(token.range.last + 1).trimStart().startsWith(':')) {
                        declared += token.value
                    }
                }
            }
        }
        check(HexFormat.of().formatHex(digest.digest()) == expectedSha256) { "LP source changed while identifying its columns" }
        return declared
    }

    /** Without a .col sidecar, SCIP names each input ordinal xN, bN or iN according to its declared type. */
    private fun nlAssignment(point: Map<String, Double>, variables: Int): Map<String, Double>? =
        point.entries.mapNotNull { (name, value) ->
            val ordinal = name.takeIf { it.firstOrNull() in setOf('x', 'b', 'i') }?.drop(1)?.toIntOrNull()
            if (ordinal != null && ordinal in 0 until variables) ordinal to value else null
        }.sortedBy { it.first }.associate { (ordinal, value) -> "x$ordinal" to value }
            .takeIf { it.size == variables }

    private val cipVariable = Regex("""^\[[^]]+] <(.+)>: obj=""")
    private val indicatorSlack = Regex("""^\[indicator\].* -> <([^>]*)> = 0 \(<""")
    private val lpTokens = Regex("""(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?|[^\s+\-:<>=\[\]*^]+""")
    private const val STAGE_MODEL = """cat > "$1"; printf '%s  %s\n' "$2" "$1" | sha256sum -c --status ||
        { echo 'SCIP staged source SHA-256 mismatch' >&2; exit 1; }; shift 2; exec scip "$@""""
}
