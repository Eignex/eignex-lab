package com.eignex.lab.reference

import com.eignex.lab.checker.*

import com.eignex.lab.checker.sha256
import com.eignex.lab.util.sha256Hex
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class MiniZincIdentity(val binary: File, val solver: String, val stats: Map<String, String>) {
    /** The configured external FlatZinc executable, if this backend is not built in. */
    internal val backend: File? get() =
        backendPath(Json.parseToJsonElement(stats.getValue("referenceSolverConfiguration")) as JsonObject)
            ?.let(ReferenceIdentity::executable)

    companion object {
        private fun backendPath(configuration: JsonObject): String? {
            val extra = configuration["extraInfo"] as? JsonObject
            return listOf(extra, configuration).firstNotNullOfOrNull {
                (it?.get("executable") as? JsonPrimitive)?.takeIf { value -> value.isString }?.content?.takeIf(String::isNotBlank)
            }
        }

        fun capture(requested: String, timeoutMs: Long): MiniZincIdentity {
            val binary = ReferenceIdentity.executable(System.getenv("LAB_MINIZINC") ?: "minizinc")
            val work = Files.createTempDirectory("minizinc-identity").toFile()
            val started = System.nanoTime()
            val receipts = ArrayList<ToolResourceReceipt>()
            fun query(vararg arguments: String): String {
                val remaining = timeoutMs - (System.nanoTime() - started) / 1_000_000
                check(remaining > 0) { "MiniZinc identity exceeded its preparation allowance" }
                val limit = minOf(remaining, 5_000)
                val run = BoundedToolProcess.run(listOf(binary.path) + arguments, work, ToolLimits((limit + 999) / 1000, limit),
                    inputs = listOf(binary))
                check(run.exit == 0 && run.resources?.qualified() == true) { "MiniZinc identity query failed: ${run.tail()}" }
                receipts += checkNotNull(run.resources)
                return run.stdout.trim()
            }
            return try {
                val version = query("--version")
                val configuration = Json.parseToJsonElement(query("--solver-json", requested)) as JsonObject
                val stats = describe(version, sha256(binary), configuration) +
                    ("referenceIdentityResources" to Json.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(ToolResourceReceipt.serializer()), receipts))
                MiniZincIdentity(binary, stats.getValue("referenceSolverId"), stats)
            } finally {
                work.deleteRecursively()
            }
        }

        fun describe(version: String, compilerHash: String, configuration: JsonObject,
                              hash: (File) -> String = ::sha256): Map<String, String> {
            fun field(name: String) = (configuration[name] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            val id = field("id")
            val solverVersion = field("version")
            require(version.isNotBlank() && id.isNotBlank() && solverVersion.isNotBlank() &&
                solverVersion.lowercase() !in setOf("unknown", "null", "unavailable")) {
                "MiniZinc and selected reference solver must report their versions"
            }
            val backend = backendPath(configuration)
            val backendHash = backend?.let { hash(ReferenceIdentity.executable(it)) } ?: compilerHash
            val configHash = sha256Hex(configuration.toString().toByteArray())
            return mapOf(
                "referenceVersion" to "$version|sha256=$compilerHash|solver=$id|version=$solverVersion|sha256=$backendHash|config=$configHash|minizinc-reference-v1",
                "referenceCompilerSha256" to compilerHash,
                "referenceSolverId" to id,
                "referenceSolverVersion" to solverVersion,
                "referenceSolverSha256" to backendHash,
                "referenceSolverConfiguration" to configuration.toString(),
            )
        }
    }
}
