package com.eignex.lab.worker

import com.eignex.lab.bench.BenchProtocol
import com.eignex.lab.bench.BenchResult
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/**
 * Case records as a cloud worker sends them to a coordinator that takes them compact. The coordinator names [COMPACT] in
 * its registration reply's [HEADER]; only then does a worker send them so.
 *
 * A record goes as the lab stores it ([StoredRecords.compact]): its build provenance, the same for every case of one arm
 * at one commit, as its `buildProvenanceRef`, sent ahead once per session and sha256 (`PUT provenances/<sha>`), and its
 * bench envelope without the `details` that repeat the record. The producer record in its stats stays whole. The
 * coordinator puts both back ([inflate]) before it reads the record, so everything after sees the record the worker had.
 *
 * A bench case's `out/result.json`, the adapter result the record was built from, is not sent when the record holds all
 * of it ([derives]): the coordinator writes it from the record ([resultFile]) as that case's artifact. Its content is the
 * adapter's; its bytes are the lab-bench writer's, which an adapter written with another may not match.
 */
internal object RecordTransfer {
    const val HEADER = "X-Lab-Accept-Records"
    const val COMPACT = "compact"
    /** Also listed in [HEADER]: the coordinator takes each case's peak resident memory ([ExecutionCaseResult.maxRssKiB]), which
     *  a worker otherwise leaves out, an older coordinator refusing a result with a field it does not know. */
    const val PEAK_MEMORY = "peak-memory"
    /** The most a build provenance sent ahead of its records may be. */
    const val PROVENANCE_BYTES = 4 * 1024 * 1024

    /** Whether a registration reply's [HEADER] lists [token], [COMPACT] unless named. */
    fun accepted(header: String?, token: String = COMPACT): Boolean = header.orEmpty().split(',').any { it.trim().equals(token, ignoreCase = true) }

    /** The name of case [index]'s adapter result among its artifacts. */
    fun resultName(index: Int) = "cases/$index/out/result.json"

    /**
     * [record] compacted for transfer, with the provenance it refers to, or null when it goes whole: nothing to compact,
     * or a compacted record that would not [inflate] back to [record].
     */
    fun compact(record: String): StoredRecords.Compacted? {
        val compacted = StoredRecords.compact(record, trimProducer = false) ?: return null
        val provenance = compacted.provenance?.let { (sha, json) -> sha to recordOf(json) }
        val inflated = StoredRecords.inflate(recordOf(compacted.text)) { sha -> provenance?.takeIf { it.first == sha }?.second }
        return compacted.takeIf { inflated != null && inflated == recordOf(record) }
    }

    /**
     * Compact [record] whole again, its provenance by [provenance]. Refused when the record is not a JSON object, or
     * names a provenance the coordinator does not keep.
     */
    fun inflate(record: String, provenance: (String) -> JsonElement?): String {
        val compact = requireNotNull(recordOf(record) as? JsonObject) { "a compact record must be a JSON object" }
        (compact[StoredRecords.PROVENANCE_REF] as? JsonPrimitive)?.content?.let { sha ->
            require(SHA256.matches(sha) && provenance(sha) != null) { "compact record names an unknown build provenance" }
        }
        return requireNotNull(StoredRecords.inflate(compact, provenance)).toString()
    }

    /**
     * The adapter result [record] was built from ([com.eignex.lab.execution.BenchRuns.record]): its bench envelope, as
     * the lab-bench writer writes it. Null when the record has no envelope that reads as a bench result.
     */
    fun resultFile(record: String): ByteArray? = runCatching {
        val parsed = BenchProtocol.json.parseToJsonElement(record) as JsonObject
        val envelope = parsed[StoredRecords.BENCH] ?: parsed
        val result = BenchProtocol.json.decodeFromJsonElement(BenchResult.serializer(), envelope)
        (BenchProtocol.json.encodeToString(BenchResult.serializer(), result) + "\n").toByteArray()
    }.getOrNull()

    /** Whether [file], a case's adapter result of at most an inline output's size, holds what [resultFile] writes from [record]. */
    fun derives(record: String, file: Path): Boolean = runCatching {
        if (!Files.isRegularFile(file) || Files.size(file) > INLINE_BYTES) return false
        val derived = resultFile(record) ?: return false
        recordOf(Files.readString(file)).let { it != null && it == recordOf(String(derived)) }
    }.getOrDefault(false)
}
