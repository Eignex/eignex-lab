package com.eignex.lab.reference

import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import kotlin.math.max

/**
 * AMPL `.nl` MINLP reference adapter for native SHOT 2.0 (Supporting Hyperplane Optimization Toolkit).
 * Stages the exact verified `.nl` bytes into a private temp directory, requests an OSrL result file, and
 * records primal/dual bounds, status, and ordinal assignments (`x0 ...`). Rows use solver key `shot`.
 */
object ShotReference {
    private const val VERSION = "shot-nl-native-report-1"
    private const val INFINITY = 1e100
    private val controls = linkedMapOf(
        "Termination.ObjectiveGap.Absolute" to "1e-7",
        "Termination.ObjectiveGap.Relative" to "0",
        "Output.File.LogLevel" to "0",
    )

    fun run(
        instance: Instance,
        budget: Budget,
        processors: Int = 1,
        seed: Long = ReferenceSolve.DEFAULT_SEED,
        modelSha256: String? = null,
        binary: String? = null,
    ): ReferenceSolve.Run {
        require(instance.format == Format.AMPL_NL) { "SHOT solves AMPL_NL (.nl), not ${instance.format}" }
        require(instance.data == null && instance.includeDirs.isEmpty()) { "SHOT AMPL NL takes a single model file" }
        val started = System.nanoTime()
        val digest = modelSha256 ?: CorpusFiles.sha256(instance.model)
        val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
        check(remaining > 0) { "SHOT preparation exhausted the reference case budget" }
        val requested = resolveBinary(binary)
        val identity = ReferenceIdentity.native(
            requested = requested,
            timeoutMs = remaining,
            versionArgs = listOf("--help"),
            hashTarget = { exe -> File(exe.parentFile, "SHOTpy_bin/SHOT").takeIf { it.isFile } ?: exe },
            parseVersion = ::parseVersion,
        )
        val stageDir = Files.createTempDirectory("shot-source").toFile()
        val staged = File(stageDir, "model.nl")
        val osrl = File(stageDir, "result.osrl")
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            val header = DigestOutputStream(staged.outputStream().buffered(), hash).use { output ->
                CorpusFiles.open(instance.model).use { input ->
                    ScipSourceReference.copyNl(input.buffered(), output)
                }
            }
            check(HexFormat.of().formatHex(hash.digest()) == digest) { "SHOT staged source SHA-256 mismatch" }
            val afterStageMillis = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
            check(afterStageMillis > 0) { "SHOT source staging exhausted the reference case budget" }
            val options = controls + linkedMapOf(
                "Dual.MIP.NumberOfThreads" to processors.coerceAtLeast(1).toString(),
                "Dual.MIP.RandomSeed" to Math.floorMod(seed, Int.MAX_VALUE.toLong()).toString(),
                "Termination.TimeLimit" to (afterStageMillis / 1000.0).toString(),
            )
            val cmd = listOf(identity.executable, staged.absolutePath) +
                options.map { (k, v) -> "$k=$v" } +
                listOf("--osrl", osrl.absolutePath)
            val proc = NativeReference.execProcess(cmd, afterStageMillis, directory = stageDir)
            val optimize = (header?.objectives ?: 0) > 0
            val policy = controls.entries.joinToString(",") { "${it.key}=${it.value}" }
            val evidence = identity.stats + mapOf(
                "referenceVersion" to "${identity.stats.getValue("referenceVersion")}|$policy|$VERSION",
                "options" to options.entries.joinToString(",") { "${it.key}=${it.value}" },
            )
            return reported(
                stdout = proc.stdout,
                stderr = proc.stderr,
                exitCode = proc.exitCode,
                elapsedMs = proc.elapsedMs,
                timedOut = proc.timedOut,
                osrlXml = osrl.takeIf { it.isFile }?.readText(),
                command = cmd.joinToString(" "),
                optimize = optimize,
                nlVariables = header?.variables,
                evidence = evidence,
            )
        } finally {
            stageDir.deleteRecursively()
        }
    }

    internal fun parseVersion(stdout: String, stderr: String): String {
        val text = stdout.ifBlank { stderr }
        val line = text.lineSequence().map(String::trim)
            .firstOrNull { it.startsWith("Version:") }
            ?: return ""
        return "SHOT $line"
    }

    internal fun reported(
        stdout: String,
        stderr: String,
        exitCode: Int,
        elapsedMs: Long,
        timedOut: Boolean,
        osrlXml: String?,
        command: String,
        optimize: Boolean,
        nlVariables: Int?,
        evidence: Map<String, String>,
    ): ReferenceSolve.Run {
        val lines = stdout.lineSequence().map(String::trim).toList()
        val parsedOsrl = osrlXml?.let(::parseOsrl)
        val direction = lines.firstOrNull { it.startsWith("Objective function direction:") }
            ?.substringAfter(':')?.trim()?.lowercase()
        val maximize = optimize && direction?.startsWith("maximize") == true
        val bounds = parseBounds(lines)
        val primal = (parsedOsrl?.objective ?: bounds.primal)?.takeIf { it.isFinite() && abs(it) < INFINITY }
        val dual = bounds.dual?.takeIf { it.isFinite() && abs(it) < INFINITY }
        val osrlStatus = parsedOsrl?.status?.lowercase()
        val stdoutInfeasible = lines.any { it.equals("Problem is infeasible.", ignoreCase = true) }
        val stdoutUnbounded = lines.any { it.equals("Problem is unbounded.", ignoreCase = true) }
        val stdoutGlobalOpt = lines.any { it.equals("Globally optimal primal solution found.", ignoreCase = true) }
        val status = when {
            timedOut -> "limit"
            osrlStatus == "infeasible" || stdoutInfeasible -> "infeasible"
            osrlStatus == "unbounded" || stdoutUnbounded -> "unbounded"
            osrlStatus == "globallyoptimal" || stdoutGlobalOpt -> "optimal"
            primal != null -> "limit"
            exitCode != 0 -> "error"
            else -> "unknown"
        }
        // Match MpsReference.result's stricter 1e-9 relative closure tolerance so gap-limited optima stay unproven.
        val closed = primal != null && dual != null &&
            abs(primal - dual) <= max(1e-6, 1e-9 * max(abs(primal), abs(dual)))
        val assignment = parsedOsrl?.variables
            ?.takeIf { status !in setOf("error", "infeasible") && (nlVariables == null || it.size == nlVariables) }
            ?.entries?.sortedBy { it.key }
            ?.joinToString("\n", postfix = "\n") { (idx, value) -> "x$idx $value" }
        val feasible = when {
            status == "infeasible" -> false
            status == "optimal" || primal != null || assignment != null -> true
            else -> null
        }
        val proven = status == "infeasible" || (status == "optimal" && feasible == true && (!optimize || closed))
        val solveTime = lines.lastOrNull { it.startsWith("Total solution time:") }
            ?.substringAfter(':')?.trim()?.toDoubleOrNull()?.toString()
            ?: (elapsedMs / 1000.0).toString()
        val stats = evidence + buildMap {
            put("claimedStatus", status)
            put("validation", "unchecked")
            put("solveTime", solveTime)
            put("maximize", maximize.toString())
            osrlStatus?.let { put("solverStatus", it) }
            if (status == "unbounded") put("optimizationStatus", "unbounded")
            if (timedOut) put("watchdogTimeout", "true")
            primal?.let { put("claimedPrimal", it.toString()) }
            dual?.let { put("dualBound", it.toString()) }
            if (status == "optimal" && optimize && !closed) put("proof", "gap-limited: reported primal and dual bounds differ")
            if (status == "error") {
                val reason = stderr.trim().takeIf { it.isNotEmpty() }?.take(500)
                    ?: "SHOT exited with code $exitCode without a verdict"
                put("loadError", reason)
                put("referenceError", reason)
            }
        }
        val result = ReferenceResult(
            feasible = feasible,
            objective = primal.takeIf { optimize && feasible == true },
            elapsedMs = elapsedMs,
            timeToBestMs = elapsedMs.takeIf { feasible == true },
            timeToFirstFeasibleMs = elapsedMs.takeIf { feasible == true },
            proven = proven,
            stats = stats,
            rawOutput = stdout,
            command = command,
            assignment = assignment,
        )
        return ReferenceSolve.Run("shot", result, optimize, maximize)
    }

    private data class Bounds(val primal: Double? = null, val dual: Double? = null)

    private fun parseBounds(lines: List<String>): Bounds {
        val line = lines.lastOrNull { it.startsWith("Objective bound (") } ?: return Bounds()
        val m = BOUNDS_LINE.find(line) ?: return Bounds()
        val order = m.groupValues[1].lowercase()
        val first = m.groupValues[2].trim().toDoubleOrNull()
        val second = m.groupValues[3].trim().toDoubleOrNull()
        return if (order.startsWith("dual")) Bounds(primal = second, dual = first)
        else Bounds(primal = first, dual = second)
    }

    internal data class OsrlSolution(
        val status: String?,
        val objective: Double?,
        val variables: Map<Int, Double>?,
    )

    internal fun parseOsrl(xml: String): OsrlSolution? = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        val doc = factory.newDocumentBuilder().parse(xml.byteInputStream())
        val opt = doc.getElementsByTagName("optimization").item(0) as? Element ?: return null
        val sol = opt.getElementsByTagName("solution").item(0) as? Element ?: return OsrlSolution(null, null, null)
        val status = (sol.getElementsByTagName("status").item(0) as? Element)?.getAttribute("type")?.takeIf { it.isNotBlank() }
        val objNode = sol.getElementsByTagName("obj").item(0)
        val objective = objNode?.textContent?.trim()?.toDoubleOrNull()
        val varNodes = sol.getElementsByTagName("var")
        val vars = LinkedHashMap<Int, Double>(varNodes.length)
        for (i in 0 until varNodes.length) {
            val el = varNodes.item(i) as? Element ?: continue
            val idx = el.getAttribute("idx").toIntOrNull() ?: continue
            val value = el.textContent.trim().toDoubleOrNull() ?: continue
            vars[idx] = value
        }
        OsrlSolution(status, objective, vars.takeIf { it.isNotEmpty() })
    }.getOrNull()

    private fun resolveBinary(override: String?): String {
        val explicit = override ?: System.getenv("LAB_SHOT")?.takeIf { it.isNotBlank() }
        if (explicit != null) return explicit
        return ReferenceIdentity.findExecutable("SHOT")?.path
            ?: ReferenceIdentity.findExecutable("shot")?.path
            ?: "SHOT"
    }

    private val BOUNDS_LINE = Regex("""\[(dual,\s*primal|primal,\s*dual)]:\s*\[([^,\]]+),\s*([^\]]+)]""", RegexOption.IGNORE_CASE)
}
