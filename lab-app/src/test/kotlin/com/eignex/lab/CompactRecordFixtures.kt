package com.eignex.lab

import com.eignex.lab.bench.BenchProtocol
import com.eignex.lab.bench.BenchResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** A build provenance of a few tens of kilobytes, as one arm at one commit records it in every case. */
internal fun buildProvenance(commit: String = "a".repeat(40)): JsonObject = buildJsonObject {
    put("commit", commit)
    putJsonObject("harness") { put("classpath", "lib/solver.jar:".repeat(2_000)) }
}

/**
 * A solver-v1 case's `out/result.json` as the lab-bench writer writes it, and the record the lab builds from it
 * ([com.eignex.lab.execution.BenchRuns.record]): its domain record with the envelope, details and all, as `labBench`.
 */
internal fun solverResult(caseId: String, objective: Int, provenance: JsonObject = buildProvenance()): Pair<String, String> {
    val domain = buildJsonObject {
        put("status", "SAT")
        put("objective", objective)
        put("buildProvenance", provenance)
        putJsonObject("stats") {
            put("nodes", objective * 10)
            put("sourceValidationProducerRecordJson", """{"timeToBestMs":5,"witness":"${"1 ".repeat(100)}"}""")
        }
    }
    val result = BenchResult(caseId, details = domain)
    val file = BenchProtocol.json.encodeToString(BenchResult.serializer(), result) + "\n"
    val record = JsonObject(domain + ("labBench" to BenchProtocol.json.encodeToJsonElement(BenchResult.serializer(), result))).toString()
    return record to file
}
