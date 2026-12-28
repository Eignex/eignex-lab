package com.eignex.lab.checker

import com.eignex.lab.reference.CorpusFiles
import com.eignex.lab.reference.MiniZincIdentity
import com.eignex.lab.reference.MiniZincReference
import kotlinx.serialization.json.*
import java.io.File

/**
 * Check existence of a completion of the reported model outputs. Gecode receives only a satisfaction problem,
 * never the original optimisation task. This policy does not certify the producer's hidden coordinates.
 */
class MiniZincChecker(private val timeoutMs: Long = 30_000) : FormatChecker {
    override val format = "MINIZINC"
    override val policy = Policies.MINIZINC
    override val checker = "MiniZinc / Gecode residual completion"

    override fun check(case: CheckCase, work: File): Verdict {
        val start = System.nanoTime()
        fun remaining() = timeoutMs - (System.nanoTime() - start) / 1_000_000
        val stats = case.record["stats"] as? JsonObject
        if (stats?.get("finalWitnessLevel") != JsonPrimitive("model") || stats["floatApproximation"]?.jsonPrimitive?.content == "true") {
            return Verdict(LabCheck.UNSUPPORTED, "requires a discrete, model-level MiniZinc witness")
        }
        val seed = (case.record["compilerIdentity"] as? JsonObject)?.get("randomSeed")
        if (seed != null && seed.jsonPrimitive.content.toIntOrNull() != MiniZincReference.RANDOM_SEED) {
            return Verdict(LabCheck.UNSUPPORTED, "the recorded model uses a different compiler seed")
        }
        val hashes = case.record["sourceHashes"] as? JsonObject
        fun snapshot(file: File, key: String, extension: String): File? {
            val copy = File(work, "original.$extension")
            CorpusFiles.open(file).use { input ->
                copy.outputStream().use { output -> input.copyTo(output) }
            }
            return copy.takeIf { hashes?.get(key) == JsonPrimitive(sha256(copy)) }
        }
        val model = snapshot(case.sources.model, "model", "mzn")
            ?: return Verdict(LabCheck.NOT_RUN, "missing or changed MiniZinc model digest")
        val sources = mutableListOf(model)
        val data = case.sources.data
        if (data != null) {
            val extension = if (data.name.removeSuffix(".zst").endsWith(".json")) "json" else "dzn"
            sources += snapshot(data, "data", extension)
                ?: return Verdict(LabCheck.NOT_RUN, "missing or changed MiniZinc data digest")
        } else if (hashes?.containsKey("data") == true) return Verdict(LabCheck.NOT_RUN, "missing MiniZinc data file")

        if (remaining() <= 0) return Verdict(LabCheck.UNKNOWN, "MiniZinc check exceeded its deadline")
        val identity = try {
            MiniZincIdentity.capture("org.gecode.gecode", remaining())
        } catch (e: IllegalStateException) {
            val state = if (remaining() <= 0) LabCheck.UNKNOWN else LabCheck.NOT_RUN
            return Verdict(state, e.message ?: "MiniZinc identity unavailable")
        }
        val backend = identity.backend
        if (identity.solver != "org.gecode.gecode" || backend == null) {
            return Verdict(LabCheck.UNSUPPORTED, "requires an external Gecode FlatZinc backend")
        }
        val receipts = Json.decodeFromString<List<ToolResourceReceipt>>(identity.stats.getValue("referenceIdentityResources")).toMutableList()
        val inputs = mutableListOf<CheckedInput>()
        fun verdict(state: String, reason: String, result: ToolRun? = null) =
            Verdict(state, reason, identity.stats.getValue("referenceVersion"), identity.stats.getValue("referenceSolverSha256"),
                diagnostic = result?.tail(), resourceReceipts = receipts, inputs = inputs)

        fun derived(name: String, text: String): File = File(work, name).apply {
            writeText(text)
            inputs += CheckedInput(canonicalPath, sha256(this), text)
        }

        fun run(command: List<String>, files: List<File>): ToolRun {
            val budget = remaining()
            if (budget <= 0) return ToolRun(null, "", "", true, 0)
            val result = BoundedToolProcess.run(command, work, ToolLimits((budget + 999) / 1000, budget),
                inputs = files + File(command.first()))
            result.resources?.let(receipts::add)
            return result
        }

        fun failure(result: ToolRun, binary: File): Verdict? {
            if (result.timedOut || remaining() <= 0) return verdict(LabCheck.UNKNOWN, "MiniZinc completion timed out", result)
            val receipt = result.resources
            val key = if (binary == backend) "referenceSolverSha256" else "referenceCompilerSha256"
            if (receipt?.qualified() != true || receipt.inputFiles[binary.canonicalPath] != identity.stats[key]) {
                return verdict(LabCheck.NOT_RUN, "incomplete MiniZinc execution or changed tool identity", result)
            }
            if (result.exit != 0) return verdict(LabCheck.UNKNOWN, "${binary.name} could not check this instance: ${result.tail()}", result)
            return null
        }

        val compiler = listOf(identity.binary.path, "--solver", identity.solver,
            "--random-seed", MiniZincReference.RANDOM_SEED.toString())
        val paths = sources.map { it.absolutePath }
        val inspection = run(compiler + "--model-interface-only" + paths, sources)
        failure(inspection, identity.binary)?.let { return it }
        val completion = try {
            MiniZincCompletion.bind(case, Json.parseToJsonElement(inspection.stdout).jsonObject)
        } catch (e: IllegalArgumentException) {
            return verdict(LabCheck.UNSUPPORTED, e.message ?: "unsupported MiniZinc interface")
        }

        val restricted = sources + listOfNotNull(derived("fixed.dzn", completion.data),
            completion.objectiveConstraint?.let { derived("claim.mzn", it) })
        val flat = File(work, "compiled.fzn")
        val compile = compiler + listOf("-c", "--no-half-reifications", "--no-output-ozn",
            "--output-fzn-to-file", flat.absolutePath) + restricted.map { it.absolutePath }
        val compiled = run(compile, restricted)
        failure(compiled, identity.binary)?.let { return it }
        if (!flat.isFile || flat.length() >= checkNotNull(compiled.resources).fileLimitBytes) {
            return verdict(LabCheck.NOT_RUN, "missing or truncated residual FlatZinc", compiled)
        }
        val residual = completion.residual(flat.readText())
            ?: return verdict(LabCheck.UNSUPPORTED, "unsupported residual FlatZinc goal or arithmetic", compiled)

        val pinned = derived("residual.fzn", residual)
        val result = run(listOf(backend.path, "-p", "1", "-n", "1", pinned.absolutePath), listOf(pinned))
        failure(result, backend)?.let { return it }
        val claim = completion.objective?.let { " at objective $it" }.orEmpty()
        return when (result.stdout.trim()) {
            "----------", "----------\n==========" -> verdict(LabCheck.VALID, "Gecode found a completion of all model outputs$claim", result)
            "=====UNSATISFIABLE=====" -> verdict(LabCheck.INVALID, "Gecode proved no completion of the model outputs exists$claim", result)
            else -> verdict(LabCheck.UNKNOWN, "Gecode did not establish a completion or infeasibility", result)
        }
    }
}
