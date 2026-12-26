package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What an experiment was planned into (`arms`, `problems`, `cases`) and what its cases recorded, provenances kept once. */
class PlanRepository internal constructor(db: Database, lock: Any) : Repository(db, lock) {
    internal fun planRows(jobId: Long, arms: List<PlannedArm>, problems: List<Problem>, cases: List<Case>, commands: List<CaseCommand>) {
        arms.forEachIndexed { index, planned ->
            update(
                "INSERT INTO arms (job_id, idx, label, arm, sha) VALUES (?, ?, ?, ?, ?)",
                jobId, index, planned.arm.label, Json.encodeToString(planned.arm), planned.sha,
            )
        }
        connection.sqlBatch(
            "INSERT INTO problems (job_id, idx, problem) VALUES (?, ?, ?)",
            problems.mapIndexed { index, problem -> listOf(jobId, index, Json.encodeToString(problem)) },
        )
        connection.sqlBatch(
            "INSERT INTO cases (job_id, idx, problem_idx, arm_idx, seed, repeat) VALUES (?, ?, ?, ?, ?, ?)",
            cases.mapIndexed { index, case -> listOf(jobId, index, case.problem, case.arm, case.seed, case.repeat) },
        )
        insertCommands(jobId, commands)
    }

    fun arms(jobId: Long): List<PlannedArm> = reading {
        rows("SELECT arm, sha FROM arms WHERE job_id = ? ORDER BY idx", jobId) { r ->
            PlannedArm(Json.decodeFromString(r.getString(1)), r.getString(2))
        }
    }

    /** Which of [ids] planned solver workloads (legacy recipes or `solver-v1` benches), checked in one lookup. */
    fun solverJobIds(ids: Collection<Long>): Set<Long> = reading {
        val distinct = ids.distinct()
        if (distinct.isEmpty()) return@reading emptySet()
        rows(
            "SELECT job_id FROM problems WHERE idx = 0 AND job_id IN (${distinct.joinToString(",") { "?" }}) AND (" +
                "json_extract(problem, '$.benchCase') IS NULL OR " +
                "json_extract(problem, '$.benchCase.attributes.recordSchema') = 'solver-v1')",
            *distinct.toTypedArray(),
        ) { it.getLong(1) }.toSet()
    }

    /** The problem and arm of case [index] of [jobId]. */
    fun caseOf(jobId: Long, index: Int): Pair<Problem, Arm>? = reading {
        rows(
            """SELECT p.problem, a.arm FROM cases c
               JOIN problems p ON p.job_id = c.job_id AND p.idx = c.problem_idx
               JOIN arms a ON a.job_id = c.job_id AND a.idx = c.arm_idx
               WHERE c.job_id = ? AND c.idx = ?""",
            jobId, index,
        ) { r -> Json.decodeFromString<Problem>(r.getString(1)) to Json.decodeFromString<Arm>(r.getString(2)) }.firstOrNull()
    }

    /**
     * Each case of [jobId], in order, as its arm's label and its process's peak resident memory in KiB, null when its
     * record holds none: `labExecution.resources.maxRssKiB` ([com.eignex.lab.worker.ComparisonExecution]). SQLite reads
     * the one field, so no record is parsed here.
     */
    fun peakMemory(jobId: Long): List<Pair<String, Long?>> = reading {
        rows(
            """SELECT a.label, CASE WHEN json_valid(c.record) THEN
                 CASE WHEN json_type(c.record, '$.labExecution.resources.maxRssKiB') = 'integer'
                 THEN json_extract(c.record, '$.labExecution.resources.maxRssKiB') END END AS peak
               FROM cases c JOIN arms a ON a.job_id = c.job_id AND a.idx = c.arm_idx
               WHERE c.job_id = ? ORDER BY c.idx""",
            jobId,
        ) { r -> r.getString(1) to r.longOrNull("peak")?.takeIf { it > 0 } }
    }

    /** The solver commit case [index] of [jobId] ran: the one its arm was planned at. */
    fun caseSha(jobId: Long, index: Int): String? = reading {
        rows(
            """SELECT a.sha FROM cases c JOIN arms a ON a.job_id = c.job_id AND a.idx = c.arm_idx
               WHERE c.job_id = ? AND c.idx = ?""",
            jobId, index,
        ) { it.getString(1) }.firstOrNull()
    }

    /** [record] as it is stored ([StoredRecords.compact]), its provenance kept once in `provenances`. In a transaction. */
    internal fun storedRecord(record: String): String {
        provenanceMutation.incrementAndGet()
        val compacted = StoredRecords.compact(record)
        val provenance = compacted?.provenance
        if (provenance != null) keepProvenance(provenance.first, provenance.second)
        else extractProvenanceRef(compacted?.text ?: record)?.let(::touchProvenance)
        return compacted?.text ?: record
    }

    /**
     * Whether a build provenance is kept under [sha]. Reads from the snapshot pool when its `touched_at` is already
     * fresh; only when stale acquires the write lock to re-verify presence and refresh `touched_at` atomically.
     */
    fun hasProvenance(sha: String): Boolean {
        val at = now()
        val touchedAt = reading {
            rows("SELECT touched_at FROM provenances WHERE sha = ?", sha) { it.getLong(1) }.firstOrNull()
        } ?: return false
        if (touchedAt >= at - PROVENANCE_TOUCH_INTERVAL_MS) return true
        return synchronized(lock) {
            transaction { update("UPDATE provenances SET touched_at = ? WHERE sha = ?", at, sha) > 0 }
        }
    }

    /** The build provenance kept under [sha], as a record's `buildProvenanceRef` names it; null when none is. */
    fun provenanceOf(sha: String): JsonElement? = reading { provenance(sha) }

    /** Keep build provenance [json] under [sha], the sha256 of [json], as a worker sends it ahead of the records naming it. */
    fun putProvenance(sha: String, json: String) {
        require(sha256Hex(json) == sha && recordOf(json) is JsonObject) { "build provenance differs from its sha256" }
        synchronized(lock) { transaction { keepProvenance(sha, json) } }
    }

    /** Case [index]'s whole record, final witness and provenance and all: what a source check reads. */
    fun caseRecordText(jobId: Long, index: Int): String? = reading {
        rows("SELECT record FROM cases WHERE job_id = ? AND idx = ?", jobId, index) { it.getString(1) }.firstOrNull()?.let { text ->
            if (!StoredRecords.needsInflate(text)) text
            else StoredRecords.inflate(recordOf(text), ::provenance)?.toString() ?: text
        }
    }

    /** The build provenance kept under [sha], parsed, its shared parts back in place; the most recently read are kept
     *  ([PROVENANCES]). */
    private fun provenance(sha: String): JsonElement? = synchronized(provenances) { provenances[sha] }
        ?: rows("SELECT provenance FROM provenances WHERE sha = ?", sha) { recordOf(it.getString(1)) }.firstOrNull()
            ?.let(::joinParts)?.also { resolved -> synchronized(provenances) { provenances[sha] = resolved } }

    /** [provenance] with each `<key>PartRef` replaced by the part it names, in its place; a missing part stays a reference. */
    private fun joinParts(provenance: JsonElement): JsonElement {
        if (provenance !is JsonObject || provenance.keys.none { it.endsWith(PART_REF) }) return provenance
        val joined = LinkedHashMap<String, JsonElement>(provenance.size)
        for ((key, value) in provenance) {
            val part = if (key.endsWith(PART_REF)) (value as? JsonPrimitive)?.content?.let(::part) else null
            if (part != null) joined[key.removeSuffix(PART_REF)] = part else joined[key] = value
        }
        return JsonObject(joined)
    }

    private fun part(sha: String): JsonElement? = synchronized(parts) { parts[sha] }
        ?: rows("SELECT part FROM provenance_parts WHERE sha = ?", sha) { recordOf(it.getString(1)) }.firstOrNull()
            ?.also { resolved -> synchronized(parts) { parts[sha] = resolved } }

    private val parts = object : LinkedHashMap<String, JsonElement>(PROVENANCES, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JsonElement>) = size > PROVENANCES
    }

    /**
     * [json] as a provenance is stored: its [SHARED_PARTS] kept once each in `provenance_parts` under their sha256 and
     * named as `<key>PartRef` in their place. In a transaction. A provenance without them is stored as it is.
     */
    private fun splitParts(json: String): String {
        val parsed = recordOf(json) as? JsonObject ?: return json
        if (SHARED_PARTS.none { parsed[it] is JsonObject || parsed[it] is JsonArray }) return json
        val stored = LinkedHashMap<String, JsonElement>(parsed.size)
        for ((key, value) in parsed) {
            if (key in SHARED_PARTS && (value is JsonObject || value is JsonArray)) {
                val text = Json.encodeToString(JsonElement.serializer(), value)
                val sha = sha256Hex(text)
                update("INSERT OR IGNORE INTO provenance_parts (sha, part) VALUES (?, ?)", sha, text)
                stored[key + PART_REF] = JsonPrimitive(sha)
            } else stored[key] = value
        }
        return Json.encodeToString(JsonElement.serializer(), JsonObject(stored))
    }

    /**
     * Split at most [batch] provenances stored whole, after rowid [after] ([splitParts]); returns the last rowid looked
     * at, null once none is left. Call again with it until null.
     */
    fun splitProvenances(after: Long, batch: Int = 50): Long? = synchronized(lock) {
        transaction {
            val stored = rows("SELECT rowid, provenance FROM provenances WHERE rowid > ? ORDER BY rowid LIMIT ?", after, batch) { r ->
                r.getLong(1) to r.getString(2)
            }
            for ((rowid, text) in stored) {
                val split = splitParts(text)
                if (split != text) update("UPDATE provenances SET provenance = ? WHERE rowid = ?", split, rowid)
            }
            stored.lastOrNull()?.first
        }
    }

    private val provenances = object : LinkedHashMap<String, JsonElement>(PROVENANCES, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JsonElement>) = size > PROVENANCES
    }

    /**
     * Drop orphaned build provenances no kept case record names any more, returning how many went. Scans `cases` in
     * read-only chunks outside the write lock and skips if any case still carries an inline `buildProvenance` object
     * awaiting compaction.
     *
     * When [graceMs] is null (strict idle mode), deletes only while [idle] holds, neither another connection
     * (`PRAGMA data_version`) nor this repository's provenance writers mutated the database since the scan began, and
     * no job or live execution session is active.
     *
     * When [graceMs] is given (non-idle mode), deletes unreferenced rows whose `touched_at` is strictly older than
     * `scanStartedAt - graceMs` (rechecked atomically inside the `DELETE` transaction), so running jobs whose workers
     * recently confirmed or stored a provenance stay protected without requiring the fleet to go idle.
     */
    fun dropUnusedProvenances(
        idle: () -> Boolean,
        batch: Int = 500,
        graceMs: Long? = null,
        clock: () -> Long = ::now,
    ): Int {
        if (!idle()) return 0
        val startMutation = provenanceMutation.get()
        val scanStartedAt = clock()
        val cutoff = graceMs?.let { scanStartedAt - it }
        val (watermark, startDataVersion) = synchronized(lock) {
            val provMax = rows("SELECT COALESCE(MAX(rowid), 0) FROM provenances") { it.getLong(1) }.firstOrNull() ?: 0L
            val dataVer = rows("PRAGMA data_version") { it.getLong(1) }.firstOrNull() ?: 0L
            provMax to dataVer
        }
        if (watermark == 0L) return 0
        val referenced = HashSet<String>()
        var cursor = 0L
        while (true) {
            if (!idle() || (cutoff == null && provenanceMutation.get() != startMutation)) return 0
            val chunk = reading {
                rows(
                    """SELECT rowid, json_extract(record, '$.buildProvenanceRef'),
                              CASE WHEN json_valid(record) AND json_type(record, '$.buildProvenance') = 'object' THEN 1 ELSE 0 END
                       FROM cases WHERE rowid > ? AND record IS NOT NULL ORDER BY rowid LIMIT ?""",
                    cursor, PROVENANCE_SCAN_BATCH,
                ) { r -> Triple(r.getLong(1), r.getString(2), r.getInt(3) != 0) }
            }
            if (chunk.isEmpty()) break
            for ((_, sha, inline) in chunk) {
                if (inline) return 0 // Wait until DbCompaction finishes migrating inline provenances.
                if (sha != null) referenced += sha
            }
            cursor = chunk.last().first
        }
        val orphans = mutableListOf<String>()
        cursor = 0L
        while (true) {
            if (!idle() || (cutoff == null && provenanceMutation.get() != startMutation)) return 0
            val chunk = reading {
                if (cutoff == null) {
                    rows(
                        "SELECT rowid, sha FROM provenances WHERE rowid > ? AND rowid <= ? ORDER BY rowid LIMIT ?",
                        cursor, watermark, PROVENANCE_SCAN_BATCH,
                    ) { r -> r.getLong(1) to r.getString(2) }
                } else {
                    rows(
                        "SELECT rowid, sha FROM provenances WHERE rowid > ? AND rowid <= ? AND touched_at < ? ORDER BY rowid LIMIT ?",
                        cursor, watermark, cutoff, PROVENANCE_SCAN_BATCH,
                    ) { r -> r.getLong(1) to r.getString(2) }
                }
            }
            if (chunk.isEmpty()) break
            for ((_, sha) in chunk) if (sha !in referenced) orphans += sha
            cursor = chunk.last().first
        }
        var dropped = 0
        for (group in orphans.chunked(batch)) {
            if (!idle()) break
            val deleted = synchronized(lock) {
                transaction {
                    if (cutoff == null) {
                        val dataVer = rows("PRAGMA data_version") { it.getLong(1) }.firstOrNull() ?: -1L
                        val active = provenanceMutation.get() != startMutation ||
                            dataVer != startDataVersion ||
                            rows("SELECT 1 FROM jobs WHERE status = 'RUNNING' LIMIT 1") { 1 }.isNotEmpty() ||
                            rows("SELECT 1 FROM execution_sessions WHERE desired != 'stop' LIMIT 1") { 1 }.isNotEmpty()
                        if (active) return@transaction -1
                    }
                    var count = 0
                    for (sha in group) {
                        val removed = if (cutoff == null) update("DELETE FROM provenances WHERE sha = ?", sha)
                        else update("DELETE FROM provenances WHERE sha = ? AND touched_at < ?", sha, cutoff)
                        if (removed > 0) {
                            synchronized(provenances) { provenances.remove(sha) }
                            count++
                        }
                    }
                    count
                }
            }
            if (deleted < 0) break
            dropped += deleted
        }
        return dropped
    }

    /** Drop provenance parts no kept provenance names any more; how many went. */
    fun dropUnusedProvenanceParts(): Int = synchronized(lock) {
        transaction {
            val dropped = update(
                """DELETE FROM provenance_parts WHERE sha NOT IN (
                    SELECT value FROM provenances p, json_each(p.provenance)
                    WHERE json_valid(p.provenance) AND key LIKE '%$PART_REF')""",
            )
            if (dropped > 0) synchronized(parts) { parts.clear() }
            dropped
        }
    }

    /**
     * Keep the lab's verdict on case [index]'s solution claim ([com.eignex.lab.checker.LabCheck]), as JSON, replacing
     * any earlier one. Every reader of the case sees it as its record's `labCheck` ([withLabCheck]). Database triggers
     * mark already-indexed problems dirty in `problem_evidence_dirty` for incremental O(1) refresh on the next read.
     */
    fun caseCheck(jobId: Long, index: Int, check: String) {
        val stored = StoredChecks.compact(check) ?: check
        val updated = synchronized(lock) { update("UPDATE cases SET lab_check = ? WHERE job_id = ? AND idx = ?", stored, jobId, index) }
        if (updated != 0) {
            synchronized(scoring) { scoring.remove(jobId) }
        }
    }

    /**
     * Materialized checked evidence rows for ([collection], [problem]), served directly from `problem_evidence` once
     * indexed and clean. Dirty rows (from new checks, record compaction, or status transitions) are refreshed
     * incrementally by primary key; unindexed legacy problems are lazily scanned once across checked `DONE` cases.
     */
    internal fun problemEvidence(
        collection: String,
        problem: String,
        extract: (Problem, Status, JsonElement?, Long, Int) -> StoredProblemEvidence?,
    ): List<StoredProblemEvidence> {
        val snapshot = reading {
            val rev = rows("SELECT revision FROM check_revisions WHERE job_id = 0") { it.getLong(1) }.firstOrNull() ?: 0L
            val indexed = rows("SELECT 1 FROM problem_evidence_indexed WHERE collection = ? AND problem = ?", collection, problem) { 1 }.isNotEmpty()
            if (indexed) {
                val dirty = rows(
                    "SELECT job_id, case_idx FROM problem_evidence_dirty WHERE collection = ? AND problem = ?",
                    collection, problem,
                ) { it.getLong(1) to it.getInt(2) }
                val stored = readStoredEvidenceLocked(collection, problem)
                if (dirty.isEmpty()) return@reading EvidenceSnapshot(rev, indexed = true, dirty = emptyList(), rows = stored, refreshed = emptyMap())
                val dirtySet = dirty.toSet()
                val refreshed = LinkedHashMap<Pair<Long, Int>, StoredProblemEvidence?>(dirty.size)
                for ((jobId, caseIdx) in dirty) {
                    val row = rows(
                        """SELECT p.problem, $OPTIMUM_EVIDENCE_RECORD, c.lab_check, m.status
                           FROM cases c
                           JOIN problems p ON p.job_id = c.job_id AND p.idx = c.problem_idx
                           JOIN commands m ON m.job_id = c.job_id AND m.idx = c.idx
                           WHERE c.job_id = ? AND c.idx = ?""",
                        jobId, caseIdx,
                    ) { r ->
                        val storedProblem = runCatching { Json.decodeFromString<Problem>(r.getString(1)) }.getOrNull() ?: return@rows null
                        val status = runCatching { Status.valueOf(r.getString(4)) }.getOrNull() ?: return@rows null
                        val record = withLabCheck(r.getString(2)?.let(::recordOf), r.getString(3)?.let(StoredChecks::inflate))
                        extract(storedProblem, status, record, jobId, caseIdx)
                    }.firstOrNull()
                    refreshed[jobId to caseIdx] = row
                }
                val merged = stored.filterNot { (it.jobId to it.caseIdx) in dirtySet } + refreshed.values.filterNotNull()
                return@reading EvidenceSnapshot(rev, indexed = true, dirty = dirty, rows = merged, refreshed = refreshed)
            }
            val computed = rows(
                """SELECT p.problem, c.job_id, c.idx, $OPTIMUM_EVIDENCE_RECORD, c.lab_check
                   FROM problems p
                   JOIN cases c ON c.job_id = p.job_id AND c.problem_idx = p.idx
                   JOIN commands m ON m.job_id = c.job_id AND m.idx = c.idx
                   WHERE json_extract(p.problem, '$.collection') = ?
                     AND COALESCE(json_extract(p.problem, '$.benchCase.attributes.problem'), json_extract(p.problem, '$.problem')) = ?
                     AND m.status = 'DONE' AND c.lab_check IS NOT NULL""",
                collection, problem,
            ) { r ->
                val storedProblem = runCatching { Json.decodeFromString<Problem>(r.getString(1)) }.getOrNull() ?: return@rows null
                val record = withLabCheck(r.getString(4)?.let(::recordOf), r.getString(5)?.let(StoredChecks::inflate))
                extract(storedProblem, Status.DONE, record, r.getLong(2), r.getInt(3))
            }.filterNotNull()
            EvidenceSnapshot(rev, indexed = false, dirty = emptyList(), rows = computed, refreshed = emptyMap())
        }
        if (snapshot.indexed && snapshot.dirty.isNotEmpty()) {
            flushDirtyProblemEvidence(collection, problem, snapshot.revision, snapshot.refreshed)
        } else if (!snapshot.indexed) {
            cacheProblemEvidence(collection, problem, snapshot.revision, snapshot.rows)
        }
        return snapshot.rows
    }

    /** Materialized clean evidence rows for ([collection], [problem]), or null if unindexed or dirty. */
    internal fun readProblemEvidence(collection: String, problem: String): List<StoredProblemEvidence>? = reading {
        val indexed = rows("SELECT 1 FROM problem_evidence_indexed WHERE collection = ? AND problem = ?", collection, problem) { 1 }.isNotEmpty()
        if (!indexed) return@reading null
        val dirty = rows("SELECT 1 FROM problem_evidence_dirty WHERE collection = ? AND problem = ? LIMIT 1", collection, problem) { 1 }.isNotEmpty()
        if (dirty) return@reading null
        readStoredEvidenceLocked(collection, problem)
    }

    private fun readStoredEvidenceLocked(collection: String, problem: String): List<StoredProblemEvidence> = rows(
        "SELECT job_id, case_idx, scope_json, objective, witness_sha256, checker_policy FROM problem_evidence WHERE collection = ? AND problem = ?",
        collection, problem,
    ) { r ->
        StoredProblemEvidence(r.getLong(1), r.getInt(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6))
    }

    private class EvidenceSnapshot(
        val revision: Long,
        val indexed: Boolean,
        val dirty: List<Pair<Long, Int>>,
        val rows: List<StoredProblemEvidence>,
        val refreshed: Map<Pair<Long, Int>, StoredProblemEvidence?>,
    )

    private fun flushDirtyProblemEvidence(
        collection: String,
        problem: String,
        expectedRevision: Long,
        refreshed: Map<Pair<Long, Int>, StoredProblemEvidence?>,
    ) {
        try {
            synchronized(lock) {
                transaction {
                    val currentRevision = rows("SELECT revision FROM check_revisions WHERE job_id = 0") { it.getLong(1) }.firstOrNull() ?: 0L
                    if (currentRevision != expectedRevision) return@transaction
                    connection.sqlPrepared(
                        """INSERT OR REPLACE INTO problem_evidence (collection, problem, job_id, case_idx, scope_json, objective, witness_sha256, checker_policy)
                           VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                    ) { upsert ->
                        for ((key, row) in refreshed) {
                            if (row != null) {
                                upsert.update(collection, problem, row.jobId, row.caseIdx, row.scopeJson, row.objective, row.witnessSha256, row.checkerPolicy)
                            } else {
                                update("DELETE FROM problem_evidence WHERE job_id = ? AND case_idx = ?", key.first, key.second)
                            }
                            update("DELETE FROM problem_evidence_dirty WHERE job_id = ? AND case_idx = ?", key.first, key.second)
                        }
                    }
                }
            }
        } catch (_: java.sql.SQLException) {
            // Read-only database or transient lock contention: caller still holds the freshly computed evidence.
        }
    }

    /** Persist lazily-scanned evidence for ([collection], [problem]) iff `check_revisions` did not advance concurrently. */
    private fun cacheProblemEvidence(
        collection: String,
        problem: String,
        expectedRevision: Long,
        points: List<StoredProblemEvidence>,
    ) {
        try {
            synchronized(lock) {
                transaction {
                    val currentRevision = rows("SELECT revision FROM check_revisions WHERE job_id = 0") { it.getLong(1) }.firstOrNull() ?: 0L
                    if (currentRevision != expectedRevision) return@transaction
                    val alreadyIndexed = rows("SELECT 1 FROM problem_evidence_indexed WHERE collection = ? AND problem = ?", collection, problem) { 1 }.isNotEmpty()
                    if (alreadyIndexed) return@transaction
                    update("DELETE FROM problem_evidence WHERE collection = ? AND problem = ?", collection, problem)
                    connection.sqlPrepared(
                        """INSERT OR REPLACE INTO problem_evidence (collection, problem, job_id, case_idx, scope_json, objective, witness_sha256, checker_policy)
                           VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                    ) { upsert ->
                        for (point in points) {
                            upsert.update(collection, problem, point.jobId, point.caseIdx, point.scopeJson, point.objective, point.witnessSha256, point.checkerPolicy)
                        }
                    }
                    update("DELETE FROM problem_evidence_dirty WHERE collection = ? AND problem = ?", collection, problem)
                    update("INSERT OR IGNORE INTO problem_evidence_indexed (collection, problem) VALUES (?, ?)", collection, problem)
                }
            }
        } catch (_: java.sql.SQLException) {
            // Read-only database or transient lock contention: caller still holds the freshly computed evidence.
        }
    }

    internal fun caseRevision(jobId: Long): Long = checkRevision(jobId)

    /** A changed point check can contradict a claim in another job. */
    internal fun checkRevision(): Long = checkRevision(0)

    private fun checkRevision(jobId: Long): Long = reading {
        rows("SELECT revision FROM check_revisions WHERE job_id = ?", jobId) { it.getLong(1) }.firstOrNull() ?: 0
    }

    /** [cases] without their records: what rendering a case's command for the host that runs it reads ([CasePlan]). */
    fun casePlan(jobId: Long): List<CaseResult> = reading {
        casesWith("NULL", jobId)
    }

    /** Distinct active `(problem, seed, repeat)` rows of [jobId], counted in SQL without decoding `Problem` JSON. */
    internal fun pendingRowCount(jobId: Long): Int = reading {
        rows(
            """SELECT COUNT(*) FROM (
                 SELECT 1 FROM cases c
                 JOIN commands m ON m.job_id = c.job_id AND m.idx = c.idx
                 WHERE c.job_id = ? AND m.status IN ('QUEUED', 'RUNNING')
                 GROUP BY c.problem_idx, c.seed, c.repeat
               )""",
            jobId,
        ) { it.getInt(1) }.single()
    }

    /** Widest `(problem, seed, repeat)` row of [jobId], or null when [jobId] has no planned cases yet. */
    internal fun maxRowWidth(jobId: Long): Int? = reading {
        rows(
            """SELECT MAX(cnt) FROM (
                 SELECT COUNT(*) AS cnt FROM cases WHERE job_id = ? GROUP BY problem_idx, seed, repeat
               )""",
            jobId,
        ) { it.intOrNull("MAX(cnt)") }.firstOrNull()
    }

    /** Every case of an experiment in command order, with its problem, arm, status and record. */
    fun cases(jobId: Long): List<CaseResult> = reading {
        casesWith("c.record", jobId, whole = true)
    }

    /** Cases for `/experiments/{id}/cases.csv`: keeps every CSV stat (including historical compacted extra stats) and
     *  witnesses for optimum qualification, while omitting build provenance and duplicate bench details. */
    fun csvCases(jobId: Long): List<CaseResult> = reading {
        casesWith(CSV_RECORD, jobId).map { case ->
            val inflated = StoredRecords.inflateExtraStats(case.record)
            if (inflated === case.record) case else case.copy(record = inflated)
        }
    }

    /** Page summaries and bench metrics, with witnesses for optimum assessment but without inflating build
     * provenance or the bench envelope's duplicate solver details. Full records remain available in exports.
     * Like scoring cases, terminal cases are final until retry or recheck. Bound this cache by input size as well as
     * job count: retained witnesses can be much larger than scoring records. Guard every lookup with database state
     * so a retry or recheck in another process is visible too. */
    fun pageCases(jobId: Long): List<CaseResult> {
        val state = jobState(jobId) ?: return emptyList()
        val revision = caseRevision(jobId)
        if (!state.first.isActive) synchronized(pages) {
            pages[jobId]?.takeIf { it.state == state && it.revision == revision }?.let { return it.cases }
        }
        synchronized(pages) { pages.remove(jobId)?.let { pageWeight -= it.weight } }
        var weight = 0L
        val cases = reading { casesWith(OPTIMUM_EVIDENCE_RECORD, jobId, weigh = { weight += it }) }
        if (!state.first.isActive && weight <= PAGE_CHARACTERS &&
            jobState(jobId) == state && caseRevision(jobId) == revision) {
            synchronized(pages) {
                pages.remove(jobId)?.let { pageWeight -= it.weight }
                while (pages.isNotEmpty() && (pages.size >= PAGE_JOBS || pageWeight + weight > PAGE_CHARACTERS)) {
                    val oldest = pages.entries.iterator()
                    pageWeight -= oldest.next().value.weight
                    oldest.remove()
                }
                pages[jobId] = PageCases(state, revision, cases, weight)
                pageWeight += weight
            }
        }
        return cases
    }

    private data class PageCases(val state: Pair<Status, Long?>, val revision: Long, val cases: List<CaseResult>, val weight: Long)
    private val pages = LinkedHashMap<Long, PageCases>(PAGE_JOBS, LOAD_FACTOR, true)
    private var pageWeight = 0L

    /**
     * At most [limit] of [cases], whole, from case index [from] on. A large job's records, final witnesses included,
     * can run to megabytes each, so an export reads them a page at a time instead of all at once.
     */
    fun cases(jobId: Long, from: Int, limit: Int): List<CaseResult> = reading {
        casesWith("c.record", jobId, from, limit, whole = true)
    }

    /**
     * [cases] with each record cut to the fields result summaries read: its stats only [SCORING_STATS], and none of its
     * build provenance, final witness or attribution. A record runs to tens of kilobytes, nearly all of it provenance,
     * so SQLite cuts it before it is parsed here. A finished job's are kept between calls ([SCORING_JOBS] of them), its
     * cases being final until a recheck changes their revision or a retry changes the job's finish time.
     */
    fun scoringCases(jobId: Long): List<CaseResult> {
        val (status, finishedAt) = jobState(jobId) ?: return emptyList()
        val final = !status.isActive
        val revision = caseRevision(jobId)
        if (final) synchronized(scoring) {
            scoring[jobId]?.takeIf { it.first == finishedAt && it.second == revision }?.let { return it.third }
        }
        val cases = reading { casesWith(SCORING_RECORD, jobId) }
        if (final && caseRevision(jobId) == revision) synchronized(scoring) { scoring[jobId] = Triple(finishedAt, revision, cases) }
        return cases
    }

    private val scoring = object : LinkedHashMap<Long, Triple<Long?, Long, List<CaseResult>>>(SCORING_JOBS, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Triple<Long?, Long, List<CaseResult>>>) = size > SCORING_JOBS
    }

    private fun jobState(jobId: Long): Pair<Status, Long?>? = reading {
        rows("SELECT status, finished_at FROM jobs WHERE id = ?", jobId) { r ->
            Status.valueOf(r.getString(1)) to r.longOrNull("finished_at")
        }.firstOrNull()
    }

    /** The cases of [jobId] with [record] as each one's record; a [whole] one gets its provenance back ([StoredRecords.inflate]). */
    private fun casesWith(record: String, jobId: Long, from: Int = 0, limit: Int = -1, whole: Boolean = false, weigh: ((Long) -> Unit)? = null): List<CaseResult> = reading {
        val includeOrigin = record != "NULL"
        val sql = if (includeOrigin) {
            """WITH accepted AS (
                 SELECT i.value AS idx, json_array(t.session_id, t.allocation_id, t.iteration_id, t.generation) AS attempt,
                        row_number() OVER (PARTITION BY i.value ORDER BY t.generation DESC) AS rn
                 FROM iteration_attempts t, json_each(t.indices) i
                 WHERE t.job_id = ? AND t.state = 'committed'
               )
               SELECT c.idx, m.status, p.problem, a.label, c.seed, $record AS record, c.repeat, $INSTRUMENTED, c.lab_check, $CASE_HOST, $LAB_DEBUG, c.stdout, accepted.attempt FROM cases c
               JOIN commands m ON m.job_id = c.job_id AND m.idx = c.idx
               JOIN problems p ON p.job_id = c.job_id AND p.idx = c.problem_idx
               JOIN arms a ON a.job_id = c.job_id AND a.idx = c.arm_idx
               JOIN jobs j ON j.id = c.job_id
               LEFT JOIN accepted ON accepted.idx = c.idx AND accepted.rn = 1
               WHERE c.job_id = ? AND c.idx >= ? ORDER BY c.idx LIMIT ?"""
        } else {
            """SELECT c.idx, m.status, p.problem, a.label, c.seed, NULL AS record, c.repeat, $INSTRUMENTED, c.lab_check, $CASE_HOST, $LAB_DEBUG, c.stdout, NULL AS attempt FROM cases c
               JOIN commands m ON m.job_id = c.job_id AND m.idx = c.idx
               JOIN problems p ON p.job_id = c.job_id AND p.idx = c.problem_idx
               JOIN arms a ON a.job_id = c.job_id AND a.idx = c.arm_idx
               JOIN jobs j ON j.id = c.job_id
               WHERE c.job_id = ? AND c.idx >= ? ORDER BY c.idx LIMIT ?"""
        }
        val args: Array<Any?> = if (includeOrigin) arrayOf(jobId, jobId, from, limit) else arrayOf(jobId, from, limit)
        rows(sql, *args) { rows ->
            val problem = rows.getString(3)
            val text = rows.getString(6)
            val check = rows.getString(9)?.let(StoredChecks::inflate)
            val stdout = rows.getString(12)
            // Include metadata and a per-case allowance, even for cases with no record yet.
            weigh?.invoke(problem.length.toLong() + (text?.length ?: 0) + (check?.length ?: 0) + (stdout?.length ?: 0) + 1024)
            CaseResult(
                rows.getInt(1), Status.valueOf(rows.getString(2)), Json.decodeFromString(problem),
                rows.getString(4), rows.longOrNull("seed"),
                withLabCheck(text?.let(::recordOf)?.let { if (whole) StoredRecords.inflate(it, ::provenance) else it },
                    check),
                rows.getInt(7), rows.getInt(8) != 0, rows.getString(10)?.let(RecordedHost::of), rows.getObject(11)?.let { rows.getInt(11) != 0 },
                stdout?.let { Json.decodeFromString(ListSerializer(CaseFile.serializer()), it) }.orEmpty(),
                if (!includeOrigin) null else CaseOrigin(jobId, rows.getString(13)),
            )
        }
    }

    private val provenanceMutation = java.util.concurrent.atomic.AtomicLong()

    /** Keep provenance [json] under [sha], the sha256 of [json] itself, its shared parts kept once ([splitParts]). */
    internal fun keepProvenance(sha: String, json: String): Int {
        provenanceMutation.incrementAndGet()
        val at = now()
        val inserted = update("INSERT OR IGNORE INTO provenances (sha, provenance, touched_at) VALUES (?, ?, ?)", sha, splitParts(json), at)
        if (inserted == 0) touchProvenance(sha, at)
        return inserted
    }

    private fun touchProvenance(sha: String, at: Long = now()) {
        update("UPDATE provenances SET touched_at = ? WHERE sha = ? AND touched_at < ?", at, sha, at - PROVENANCE_TOUCH_INTERVAL_MS)
    }

    private fun extractProvenanceRef(record: String): String? {
        if (StoredRecords.PROVENANCE_REF !in record) return null
        val obj = recordOf(record) as? JsonObject ?: return null
        return (obj[StoredRecords.PROVENANCE_REF] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    internal fun insertCommands(jobId: Long, commands: List<CaseCommand>) = connection.sqlBatch(
        "INSERT INTO commands (job_id, idx, cmd, timeout_sec, status, cores) VALUES (?, ?, ?, ?, ?, ?)",
        commands.mapIndexed { index, command -> listOf(jobId, index, command.cmd, command.timeoutSec, Status.QUEUED.name, command.cores) },
    )
}

/** Provenance keys whose values repeat across thousands of provenances, kept once each ([PlanRepository.keepProvenance]). */
private val SHARED_PARTS = setOf("harness", "runtime", "distribution")
private const val PART_REF = "PartRef"
private const val PROVENANCE_SCAN_BATCH = 2000
private const val PROVENANCE_TOUCH_INTERVAL_MS = 3_600_000L

private const val PAGE_JOBS = 8
private const val PAGE_CHARACTERS = 16L * 1024 * 1024

/** One materialized checked optimum-claim evidence point stored in `problem_evidence`. */
internal data class StoredProblemEvidence(
    val jobId: Long,
    val caseIdx: Int,
    val scopeJson: String,
    val objective: String,
    val witnessSha256: String,
    val checkerPolicy: String,
)
