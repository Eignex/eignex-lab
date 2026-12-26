package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64

/**
 * How a case record is kept in the database, as against how every reader sees it. A record's build provenance, tens of
 * kilobytes that are the same for every case of one arm at one commit, is kept once in the `provenances` table, keyed
 * by the sha256 of its compact JSON, and the record holds that key as its `buildProvenanceRef`, where the provenance
 * was. A reader of whole records gets the provenance back in its place ([inflate]), so it reads as the record written.
 * The producer record an MPS or SMT check keeps in `stats.sourceValidationProducerRecordJson` is kept cut to its
 * `timeToBestMs`, the one field the lab reads ([Outcome.withdrawn]); the whole one stays in the case's record file in
 * its job directory. Nothing else changes: the final witness, the stats scoring and the checks read, and the source
 * hashes are kept as they are.
 */
internal object StoredRecords {
    const val PROVENANCE = "buildProvenance"
    const val PROVENANCE_REF = "buildProvenanceRef"
    const val PRODUCER_RECORD = "sourceValidationProducerRecordJson"
    private const val TIME_TO_BEST = "timeToBestMs"
    /** A solver record's bench envelope, whose `details` is the domain record the top level already holds. */
    const val BENCH = "labBench"
    private const val DETAILS = "details"
    /** Stored in place of an envelope's `details`: the top-level keys the lab added after the bench wrote them. */
    const val DETAILS_OMITTED = "detailsOmitted"
    /** Top-level key holding base64-encoded zstd of the non-scoring `stats` keys, restored transparently on [inflate]. */
    const val EXTRA_STATS = "labStatsZstd"
    /** Stats keys SQL queries read directly from `cases.record`; kept plain inside `stats`. */
    private val INLINE_STATS = SCORING_STATS.toSet() + setOf("labDebug", "labMeasurement", PRODUCER_RECORD)
    private const val EXTRA_STATS_MIN_BYTES = 1024
    /** The version of [compact] a stored record has been through; [Compaction.version] runs the pass again below it. */
    const val VERSION = 3

    /** Whether stored [text] carries any compacted field that [inflate] expands back. */
    fun needsInflate(text: String): Boolean = PROVENANCE_REF in text || DETAILS_OMITTED in text || EXTRA_STATS in text

    /** A record as stored, and the provenance it refers to as its sha256 and compact JSON, when it has one. */
    data class Compacted(val text: String, val provenance: Pair<String, String>?)

    /**
     * Record [text] as it is to be stored, or null when it is stored as it is: one already compacted, one with neither
     * a provenance nor a producer record nor compressible extra stats to cut, or one that is not a JSON object. Each
     * key keeps its place. Without [trimProducer] the producer record stays whole and extra stats stay plain, so
     * [inflate] gives back the record itself and wire-transfer records stay compatible with older coordinators.
     */
    fun compact(text: String, trimProducer: Boolean = true, compressStats: Boolean = trimProducer): Compacted? {
        val record = recordOf(text) as? JsonObject ?: return null
        var provenance: Pair<String, String>? = null
        var changed = false
        val stored = LinkedHashMap<String, JsonElement>(record.size)
        for ((key, value) in record) {
            when {
                key == PROVENANCE && value is JsonObject -> {
                    val json = Json.encodeToString(JsonElement.serializer(), value)
                    val sha = sha256Hex(json)
                    provenance = sha to json
                    stored[PROVENANCE_REF] = JsonPrimitive(sha)
                    changed = true
                }
                key == "stats" && value is JsonObject && trimProducer -> {
                    val stats = trimmed(value)
                    if (stats !== value) changed = true
                    stored[key] = stats
                }
                else -> stored[key] = value
            }
        }
        // A solver record's envelope repeats the whole domain record as its details, often most of the record's bytes.
        // Kept once: the envelope names the top-level keys the lab added since, and [inflate] puts the details back.
        // Run before compressing extra stats so `details.stats` still matches `stored["stats"]`.
        (stored[BENCH] as? JsonObject)?.let { bench -> withoutDetails(bench, stored, trimProducer)?.let { stored[BENCH] = it; changed = true } }
        if (compressStats && EXTRA_STATS !in stored) {
            (stored["stats"] as? JsonObject)?.let { stats ->
                val inline = LinkedHashMap<String, JsonElement>()
                val extra = LinkedHashMap<String, JsonElement>()
                for ((k, v) in stats) if (k in INLINE_STATS) inline[k] = v else extra[k] = v
                if (extra.isNotEmpty()) {
                    val raw = Json.encodeToString(JsonElement.serializer(), JsonObject(extra)).toByteArray(Charsets.UTF_8)
                    if (raw.size in EXTRA_STATS_MIN_BYTES..ZSTD_MAX_DECODED_BYTES) {
                        val encoded = compressZstdBase64(raw)
                        if (encoded.length + EXTRA_STATS.length + 6 < raw.size) {
                            stored["stats"] = JsonObject(inline)
                            stored[EXTRA_STATS] = JsonPrimitive(encoded)
                            changed = true
                        }
                    }
                }
            }
        }
        if (!changed) return null
        return Compacted(Json.encodeToString(JsonElement.serializer(), JsonObject(stored)), provenance)
    }

    /** [stats] with its producer record cut to its time to the best solution, or [stats] itself when there is nothing
     *  to cut: no producer record, one already cut, or one that is not a JSON object. */
    private fun trimmed(stats: JsonObject): JsonObject {
        val text = (stats[PRODUCER_RECORD] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return stats
        val producer = recordOf(text) as? JsonObject ?: return stats
        val trimmed = Json.encodeToString(JsonElement.serializer(), JsonObject(producer.filterKeys { it == TIME_TO_BEST }))
        if (trimmed == text) return stats
        return JsonObject(stats + (PRODUCER_RECORD to JsonPrimitive(trimmed)))
    }

    /**
     * [bench] without its `details` when they are the domain record [stored] holds at its top level (with stats cut as
     * [trimmed] cuts them when [trimProducer], and the provenance by its reference), naming the top-level keys the details lack; null
     * when there are no details or they differ, so nothing is lost.
     */
    private fun withoutDetails(bench: JsonObject, stored: Map<String, JsonElement>, trimProducer: Boolean): JsonObject? {
        val details = bench[DETAILS] as? JsonObject ?: return null
        if (DETAILS_OMITTED in bench) return null
        val reference = (stored[PROVENANCE_REF] as? JsonPrimitive)?.content
        for ((key, value) in details) {
            val same = when {
                key == PROVENANCE && value is JsonObject && reference != null ->
                    sha256Hex(Json.encodeToString(JsonElement.serializer(), value)) == reference
                key == "stats" && value is JsonObject && trimProducer -> stored[key] == trimmed(value)
                else -> stored[key] == value
            }
            if (!same || key == BENCH) return null
        }
        val provenanceKey = if (PROVENANCE in details) PROVENANCE_REF else null
        val omitted = stored.keys.filter { it != BENCH && it !in details && it != provenanceKey }
        return JsonObject(bench.filterKeys { it != DETAILS } + (DETAILS_OMITTED to JsonArray(omitted.map(::JsonPrimitive))))
    }

    /** Merge only compressed [EXTRA_STATS] back into `stats` without inflating build provenance or bench details. */
    fun inflateExtraStats(record: JsonElement?): JsonElement? {
        if (record !is JsonObject || EXTRA_STATS !in record) return record
        val extraStats = (record[EXTRA_STATS] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { encoded ->
            runCatching { recordOf(String(decompressZstdBase64(encoded), Charsets.UTF_8)) as? JsonObject }.getOrNull()
        } ?: return record
        val inflated = LinkedHashMap<String, JsonElement>(record.size)
        for ((key, element) in record) when {
            key == EXTRA_STATS -> {}
            key == "stats" && element is JsonObject -> {
                val merged = LinkedHashMap<String, JsonElement>(element.size + extraStats.size)
                merged.putAll(element)
                for ((k, v) in extraStats) merged.putIfAbsent(k, v)
                inflated[key] = JsonObject(merged)
            }
            else -> inflated[key] = element
        }
        if ("stats" !in inflated) inflated["stats"] = extraStats
        return JsonObject(inflated)
    }

    /**
     * [record] as it was written: its provenance back in place of its `buildProvenanceRef`, by [provenance] (kept as the
     * reference when not found), its compressed extra stats merged back into `stats`, and its bench envelope's details
     * back, the top-level record without the keys it names.
     */
    fun inflate(record: JsonElement?, provenance: (String) -> JsonElement?): JsonElement? {
        if (record !is JsonObject) return record
        val extraStats = (record[EXTRA_STATS] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { encoded ->
            runCatching { recordOf(String(decompressZstdBase64(encoded), Charsets.UTF_8)) as? JsonObject }.getOrNull()
        }
        val withProvenance = if (PROVENANCE_REF in record || extraStats != null) {
            val inflated = LinkedHashMap<String, JsonElement>(record.size)
            for ((key, element) in record) when {
                key == PROVENANCE_REF -> {
                    val resolved = (element as? JsonPrimitive)?.content?.let(provenance)
                    if (resolved != null) inflated[PROVENANCE] = resolved else inflated[key] = element
                }
                key == EXTRA_STATS && extraStats != null -> {}
                key == "stats" && element is JsonObject && extraStats != null -> {
                    val merged = LinkedHashMap<String, JsonElement>(element.size + extraStats.size)
                    merged.putAll(element)
                    for ((k, v) in extraStats) merged.putIfAbsent(k, v)
                    inflated[key] = JsonObject(merged)
                }
                else -> inflated[key] = element
            }
            if (extraStats != null && "stats" !in inflated) inflated["stats"] = extraStats
            JsonObject(inflated)
        } else record
        val bench = withProvenance[BENCH] as? JsonObject ?: return withProvenance
        val omitted = (bench[DETAILS_OMITTED] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.toSet() ?: return withProvenance
        val details = JsonObject(withProvenance.filterKeys { it != BENCH && it !in omitted })
        val restored = LinkedHashMap<String, JsonElement>(bench.size)
        for ((key, value) in bench) if (key == DETAILS_OMITTED) restored[DETAILS] = details else restored[key] = value
        return JsonObject(withProvenance + (BENCH to JsonObject(restored)))
    }
}

/**
 * Lossless zstd storage for large `cases.lab_check` verdicts (e.g., VeriPB proof inputs of hundreds of KiB), kept as
 * plain text under [PREFIX] so existing rows remain readable and every reader sees the original JSON via [inflate].
 */
internal object StoredChecks {
    const val PREFIX = "zstd:"
    private const val MIN_BYTES = 2048

    /** [text] compressed under [PREFIX], or null when already compressed, small, above [maxBytes], or not smaller. */
    fun compact(text: String, maxBytes: Int = ZSTD_MAX_DECODED_BYTES): String? {
        if (text.startsWith(PREFIX)) return null
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.size < MIN_BYTES || raw.size > maxBytes) return null
        val encoded = PREFIX + compressZstdBase64(raw)
        return encoded.takeIf { it.length < raw.size }
    }

    /** [text] decompressed when prefixed with [PREFIX], or [text] itself otherwise. */
    fun inflate(text: String): String =
        if (!text.startsWith(PREFIX)) text
        else runCatching { String(decompressZstdBase64(text.removePrefix(PREFIX)), Charsets.UTF_8) }.getOrDefault(text)
}

private const val ZSTD_LEVEL = 3
private const val ZSTD_MAX_DECODED_BYTES = 64 * 1024 * 1024

private fun compressZstdBase64(raw: ByteArray): String {
    val ctx = ZstdCompressCtx().setLevel(ZSTD_LEVEL)
    val compressed = try { ctx.compress(raw) } finally { ctx.close() }
    return Base64.getEncoder().encodeToString(compressed)
}

private fun decompressZstdBase64(encoded: String): ByteArray {
    val compressed = Base64.getDecoder().decode(encoded)
    return ZstdInputStreamNoFinalizer(compressed.inputStream()).use { input ->
        val out = input.readNBytes(ZSTD_MAX_DECODED_BYTES + 1)
        require(out.size <= ZSTD_MAX_DECODED_BYTES) { "decompressed database payload exceeds limit" }
        out
    }
}

/**
 * How far the one-time compaction of the stored case records has come ([DbCompaction]), kept in the database so that a
 * restarted runner resumes it and the API's disk page shows it. [cursor] is the last case row done, by rowid.
 */
@Serializable
data class Compaction(
    val cursor: Long = 0,
    /** Cases with a record when the compaction started. */
    val total: Int? = null,
    val scanned: Int = 0,
    val changed: Int = 0,
    /** The changed records' size before and after, in bytes. */
    val bytesBefore: Long = 0,
    val bytesAfter: Long = 0,
    val startedAt: Long? = null,
    /** When every record had been compacted; null while it runs. */
    val migratedAt: Long? = null,
    /** The [StoredRecords.VERSION] this pass compacts to; a newer one goes over every record again. */
    val version: Int = 1,
    /** What the last vacuum did or why it was skipped, and when. */
    val vacuum: String? = null,
    val vacuumAt: Long? = null,
)

/** The database's file as SQLite counts it, its kept provenances and the compaction's progress, for the disk page. */
@Serializable
data class DatabaseReport(
    val pageSize: Long,
    val pageCount: Long,
    val freelistCount: Long,
    val provenances: Int,
    val compaction: Compaction,
) {
    val bytes: Long get() = pageSize * pageCount
    val freeBytes: Long get() = pageSize * freelistCount

    /** About what the file comes to once vacuumed: its pages in use. */
    val usedBytes: Long get() = pageSize * (pageCount - freelistCount)
}

/**
 * Compacts the case records stored before [StoredRecords] did ([Store.compactBatch]), [BATCH] cases a transaction with
 * a pause between, so the runner and the API stay responsive and the write-ahead log small. It resumes where it was
 * after a restart, and doing a batch again changes nothing. Once every record is done it gives the space back with a
 * VACUUM ([maybeVacuum]), and keeps looking every [VACUUM_CHECK_MIN] minutes for space worth giving back.
 */
class DbCompaction(
    private val store: Store,
    private val freeBytes: () -> Long,
    /** Whether a job is running: a vacuum waits for none to be. */
    private val busy: () -> Boolean,
    private val log: (String) -> Unit = ::println,
    private val pauseMs: Long = PAUSE_MS,
    private val vacuumMinFreeBytes: Long = VACUUM_MIN_FREE_BYTES,
) {
    /** Compact every record not yet done; returns the state once all are. */
    fun migrate(): Compaction {
        var state = store.maintenance.compaction()
        if (state.version < StoredRecords.VERSION) state = store.maintenance.restartCompaction(StoredRecords.VERSION)
        if (state.migratedAt != null) return state
        if (state.startedAt == null) {
            state = store.maintenance.startCompaction()
            log("compacting ${state.total} case records, $BATCH a transaction")
        } else {
            log("resuming the compaction of the case records after ${state.scanned} of ${state.total}")
        }
        var batches = 0
        while (state.migratedAt == null) {
            state = store.maintenance.compactBatch(BATCH)
            if (++batches % LOG_EVERY == 0 || state.migratedAt != null) {
                log("compacted ${state.scanned} of ${state.total} case records: ${state.changed} changed, " +
                    "${(state.bytesBefore - state.bytesAfter) / BYTES_PER_MB} MB smaller")
            }
            if (state.migratedAt == null && pauseMs > 0) Thread.sleep(pauseMs)
        }
        return state
    }

    /**
     * Reclaim free pages back to the filesystem: when `auto_vacuum = INCREMENTAL`, run bounded `incremental_vacuum`
     * steps so space is returned continuously without waiting for zero running jobs or 2x disk headroom; otherwise run
     * a full `VACUUM` once at least [vacuumMinFreeBytes] are free, no job runs, and the disk has twice the vacuumed
     * size free. Returns whether compaction ran.
     */
    fun maybeVacuum(): Boolean {
        val database = store.maintenance.database()
        val autoVacuum = store.maintenance.autoVacuumMode()
        if (autoVacuum == AUTO_VACUUM_INCREMENTAL) {
            if (database.freeBytes < incrementalMinFreeBytes) return false
            val started = System.currentTimeMillis()
            var reclaimedPages = 0L
            for (step in 0 until INCREMENTAL_MAX_STEPS) {
                val dropped = store.maintenance.incrementalVacuum(INCREMENTAL_PAGES)
                reclaimedPages += dropped
                if (dropped == 0L) break
                if (store.maintenance.database().freeBytes < incrementalMinFreeBytes) break
                if (pauseMs > 0) Thread.sleep(pauseMs)
            }
            if (reclaimedPages == 0L) return false
            val after = store.maintenance.database()
            val outcome = "incremental: ${database.bytes / BYTES_PER_MB} MB → ${after.bytes / BYTES_PER_MB} MB " +
                "(${reclaimedPages * database.pageSize / BYTES_PER_MB} MB reclaimed) in ${(System.currentTimeMillis() - started) / MS_PER_S} s"
            log("vacuum $outcome")
            store.maintenance.vacuumOutcome(outcome)
            return true
        }
        if (database.freeBytes < vacuumMinFreeBytes) return false
        val needed = database.usedBytes * VACUUM_SPACE_FACTOR
        val free = freeBytes()
        if (free < needed) {
            val why = "skipped: ${free / BYTES_PER_MB} MB free on disk, ${needed / BYTES_PER_MB} MB needed"
            if (store.maintenance.compaction().vacuum != why) log("vacuum $why")
            store.maintenance.vacuumOutcome(why)
            return false
        }
        if (busy()) return false
        log("vacuuming the database: ${database.bytes / BYTES_PER_MB} MB, ${database.freeBytes / BYTES_PER_MB} MB of it free")
        val started = System.currentTimeMillis()
        val outcome = runCatching { store.maintenance.vacuum() }.fold(
            { "${database.bytes / BYTES_PER_MB} MB → ${store.maintenance.database().bytes / BYTES_PER_MB} MB in ${(System.currentTimeMillis() - started) / MS_PER_S} s" },
            { "failed: ${it.message}" },
        )
        log("vacuum $outcome")
        store.maintenance.vacuumOutcome(outcome)
        return true
    }

    /** [migrate] and then [maybeVacuum] now and every [VACUUM_CHECK_MIN] minutes, on a daemon thread. */
    fun start() {
        Thread({
            runCatching { migrate() }.onFailure { log("compaction failed: ${it.message}"); return@Thread }
            while (true) {
                runCatching { maybeVacuum() }.onFailure { log("vacuum: ${it.message}") }
                Thread.sleep(VACUUM_CHECK_MIN * MS_PER_MIN)
            }
        }, "compact-db").apply { isDaemon = true }.start()
    }

    private val incrementalMinFreeBytes: Long get() = minOf(vacuumMinFreeBytes, INCREMENTAL_MIN_FREE_BYTES)

    internal companion object {
        const val BATCH = 500
        const val PAUSE_MS = 1000L
        const val LOG_EVERY = 20
        const val VACUUM_CHECK_MIN = 15L
        const val VACUUM_MIN_FREE_BYTES = 1L shl 30
        const val VACUUM_SPACE_FACTOR = 2
        const val AUTO_VACUUM_INCREMENTAL = 2
        const val INCREMENTAL_MIN_FREE_BYTES = 256L shl 20
        const val INCREMENTAL_PAGES = 4096
        const val INCREMENTAL_MAX_STEPS = 64
        private const val MS_PER_S = 1000L
        private const val MS_PER_MIN = 60_000L
    }
}
