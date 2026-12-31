package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Batched rewrites and pruning of stored execution rows, which the runner drives without long write-lock stalls. */
class ExecutionMaintenance internal constructor(private val store: Store) {

    /** Whether a one-time legacy maintenance backfill named [key] has already completed on this database. */
    fun isBackfillDone(key: String): Boolean = store.executionRead { db ->
        db.sqlRows("SELECT 1 FROM maintenance_state WHERE key = ?", key) { true }.isNotEmpty()
    }

    /** Record that one-time legacy maintenance backfill [key] has completed. */
    fun markBackfillDone(key: String) {
        store.executionTransaction { db ->
            db.sqlUpdate("INSERT OR REPLACE INTO maintenance_state (key, value) VALUES (?, 'done')", key)
        }
    }

    /**
     * Split at most [batch] committed preparations that still store [PREPARATION_PARTS] inline, after rowid [after].
     * Reads through `attempt_committed_preparation` and parses outside the write lock, taking a short write transaction
     * only for rows that actually changed. Returns the last rowid looked at, null once none is left.
     */
    fun splitPreparationResults(after: Long, batch: Int = 10): Long? {
        val rows = store.executionRead { db ->
            db.sqlRows(
                COMMITTED_PREPARATION_SCAN_SQL,
                after, batch,
            ) { AttemptKeyRow(it.getLong(1), it.getLong(2), it.getString(3), it.getInt(4), it.getString(5)) }
        }
        val updates = rows.mapNotNull { row ->
            val text = row.result ?: return@mapNotNull null
            val split = prepareSplitResult(text) ?: return@mapNotNull null
            Triple(row, text, split)
        }
        if (updates.isNotEmpty()) {
            store.executionTransaction { db ->
                for ((row, oldText, split) in updates) {
                    db.storeManifestParts(split.second)
                    db.sqlUpdate(
                        "UPDATE iteration_attempts SET result = ? WHERE job_id = ? AND iteration_id = ? AND generation = ? AND state = 'committed' AND result IS ?",
                        split.first, row.jobId, row.iterationId, row.generation, oldText,
                    )
                }
            }
        }
        return rows.lastOrNull()?.rowid
    }

    /**
     * Split at most [batch] session manifests stored whole, after rowid [after]. Parses outside the write lock and
     * writes only rows that changed. Returns the last rowid looked at, null once none is left.
     */
    fun splitManifests(after: Long, batch: Int = 5): Long? {
        val rows = store.executionRead { db ->
            db.sqlRows("SELECT rowid, session_id, manifest FROM execution_manifests WHERE rowid > ? ORDER BY rowid LIMIT ?", after, batch) {
                Triple(it.getLong(1), it.getString(2), it.getString(3))
            }
        }
        val updates = rows.mapNotNull { (_, sessionId, text) ->
            val split = prepareSplitManifest(text) ?: return@mapNotNull null
            Triple(sessionId, text, split)
        }
        if (updates.isNotEmpty()) {
            store.executionTransaction { db ->
                for ((sessionId, oldText, split) in updates) {
                    db.storeManifestParts(split.second)
                    db.sqlUpdate("UPDATE execution_manifests SET manifest = ? WHERE session_id = ? AND manifest IS ?",
                        split.first, sessionId, oldText)
                }
            }
        }
        return rows.lastOrNull()?.first
    }

    /**
     * Drop `manifest_parts` no kept manifest or committed preparation names any more, returning how many went.
     *
     * Scans references in one read-only WAL snapshot (using `attempt_committed_preparation` and non-DOM part-ref
     * scanning, zero write lock), then deletes unreferenced candidates in bounded batches while re-checking any
     * manifests or preparations created/committed concurrently since the snapshot so live sessions are never broken.
     */
    fun dropUnusedManifestParts(batch: Int = 50): Int {
        val snapshotStartedAt = System.currentTimeMillis()
        var maxManifestRowid = 0L
        var maxPrepRowid = 0L
        val candidates = store.executionRead { db ->
            val allShas = db.sqlRows("SELECT sha FROM manifest_parts") { it.getString(1) }
            if (allShas.isEmpty()) return@executionRead emptyList()
            val referenced = HashSet<String>()
            var mCursor = 0L
            while (true) {
                val chunk = db.sqlRows(
                    "SELECT rowid, manifest FROM execution_manifests WHERE rowid > ? ORDER BY rowid LIMIT ?",
                    mCursor, SCAN_BATCH,
                ) { it.getLong(1) to it.getString(2) }
                if (chunk.isEmpty()) break
                for ((rowid, manifest) in chunk) {
                    if (rowid > maxManifestRowid) maxManifestRowid = rowid
                    findTopLevelPartRefs(manifest).forEach { referenced += it.sha }
                }
                mCursor = chunk.last().first
                if (chunk.size < SCAN_BATCH) break
            }
            var pCursor = 0L
            while (true) {
                val chunk = db.sqlRows(
                    COMMITTED_PREPARATION_RESULT_SCAN_SQL,
                    pCursor, SCAN_BATCH,
                ) { it.getLong(1) to it.getString(2) }
                if (chunk.isEmpty()) break
                for ((rowid, result) in chunk) {
                    if (rowid > maxPrepRowid) maxPrepRowid = rowid
                    if (result != null) findPreparationPartRefs(result).forEach { referenced += it.sha }
                }
                pCursor = chunk.last().first
                if (chunk.size < SCAN_BATCH) break
            }
            allShas.filter { it !in referenced }
        }
        if (candidates.isEmpty()) return 0
        val recentCutoff = snapshotStartedAt - RECENT_FINISH_GRACE_MS
        var deleted = 0
        for (chunk in candidates.chunked(batch.coerceAtLeast(1))) {
            deleted += store.executionTransaction { db ->
                val newlyReferenced = HashSet<String>()
                for (manifest in db.sqlRows("SELECT manifest FROM execution_manifests WHERE rowid > ?", maxManifestRowid) { it.getString(1) }) {
                    findTopLevelPartRefs(manifest).forEach { newlyReferenced += it.sha }
                }
                for (manifest in db.sqlRows(
                    """SELECT m.manifest FROM execution_manifests m
                        JOIN execution_sessions s ON s.id = m.session_id
                        JOIN jobs j ON j.id = s.job_id
                        WHERE j.status IN ('QUEUED', 'RUNNING')""",
                ) { it.getString(1) }) {
                    findTopLevelPartRefs(manifest).forEach { newlyReferenced += it.sha }
                }
                for (result in db.sqlRows(
                    COMMITTED_PREPARATION_RECHECK_SQL,
                    maxPrepRowid,
                ) { it.getString(1) }) {
                    if (result != null) findPreparationPartRefs(result).forEach { newlyReferenced += it.sha }
                }
                for (result in db.sqlRows(
                    """SELECT a.result FROM jobs j
                        JOIN iteration_attempts a ON a.job_id = j.id
                        WHERE (j.status IN ('QUEUED', 'RUNNING') OR j.finished_at >= ?)
                          AND a.state = 'committed'
                          AND (a.iteration_id = '${ExecutionStore.PREPARATION}' OR a.iteration_id GLOB '${ExecutionStore.PREPARATION}:*')
                          AND a.result IS NOT NULL""",
                    recentCutoff,
                ) { it.getString(1) }) {
                    findPreparationPartRefs(result).forEach { newlyReferenced += it.sha }
                }
                val toDelete = chunk.filter { it !in newlyReferenced }
                if (toDelete.isEmpty()) 0
                else {
                    val marks = toDelete.joinToString(",") { "?" }
                    db.sqlUpdate("DELETE FROM manifest_parts WHERE sha IN ($marks)", *toDelete.toTypedArray())
                }
            }
        }
        return deleted
    }

    /** Move at most [batch] manifests still in their session rows to `execution_manifests`; how many moved. Call again
     *  until it returns 0. */
    fun moveManifests(batch: Int = 5): Int = store.executionTransaction { db ->
        val ids = db.sqlRows("SELECT id FROM execution_sessions WHERE manifest IS NOT NULL LIMIT ?", batch) { it.getString(1) }
        for (id in ids) {
            db.sqlRows("SELECT manifest FROM execution_sessions WHERE id = ?", id) { it.getString(1) }.singleOrNull()?.let { manifest ->
                db.sqlUpdate("INSERT OR IGNORE INTO execution_manifests (session_id, manifest) VALUES (?, ?)", id, db.splitManifest(manifest))
            }
            db.sqlUpdate("UPDATE execution_sessions SET manifest = NULL WHERE id = ?", id)
        }
        ids.size
    }

    /**
     * Drop the manifests, often megabytes each, of stopped sessions of jobs done before [doneBefore], at most [batch]
     * sessions; how many went. Delegates to [dropEndedManifests] leaving failed and cancelled jobs untouched.
     */
    fun dropDoneManifests(doneBefore: Long, batch: Int = 5): Int =
        dropEndedManifests(doneBefore = doneBefore, cancelledBefore = null, failedBefore = null, batch = batch)

    /**
     * Drop stopped sessions' manifests for ended jobs past their age cutoff: all stopped sessions of `DONE` jobs
     * finished before [doneBefore], and non-essential stopped sessions of `CANCELLED` (before [cancelledBefore]) and
     * `FAILED` (before [failedBefore]) jobs — always preserving the committed `preparation` session manifest and each
     * job's latest `session-created` session manifest so manual retries keep working. Returns how many rows went.
     */
    fun dropEndedManifests(
        doneBefore: Long?,
        cancelledBefore: Long? = null,
        failedBefore: Long? = null,
        batch: Int = 5,
    ): Int = store.executionTransaction { db ->
        var dropped = 0
        if (doneBefore != null) {
            dropped += db.sqlUpdate("""DELETE FROM execution_manifests WHERE session_id IN (
                SELECT s.id FROM execution_manifests m JOIN execution_sessions s ON s.id = m.session_id JOIN jobs j ON j.id = s.job_id
                WHERE s.desired = 'stop' AND j.status = 'DONE' AND j.finished_at < ? LIMIT ?)""", doneBefore, batch)
        }
        val left = batch - dropped
        if (left > 0 && (cancelledBefore != null || failedBefore != null)) {
            dropped += db.sqlUpdate("""DELETE FROM execution_manifests WHERE session_id IN (
                SELECT s.id FROM execution_manifests m
                JOIN execution_sessions s ON s.id = m.session_id
                JOIN jobs j ON j.id = s.job_id
                WHERE s.desired = 'stop'
                  AND ((? IS NOT NULL AND j.status = 'CANCELLED' AND j.finished_at < ?)
                    OR (? IS NOT NULL AND j.status = 'FAILED' AND j.finished_at < ?))
                  AND NOT EXISTS (
                    SELECT 1 FROM iteration_attempts a
                    WHERE a.job_id = j.id AND a.session_id = m.session_id
                      AND a.iteration_id = '${ExecutionStore.PREPARATION}' AND a.state = 'committed')
                  AND NOT EXISTS (
                    SELECT 1 FROM execution_events e
                    WHERE e.job_id = j.id AND e.session_id = m.session_id AND e.detail = 'session-created'
                      AND s.execution_class = 'prepare'
                      AND NOT EXISTS (
                        SELECT 1 FROM iteration_attempts a2
                        WHERE a2.job_id = j.id AND a2.iteration_id = '${ExecutionStore.PREPARATION}' AND a2.state = 'committed')
                      AND e.id = (SELECT MAX(e2.id) FROM execution_events e2 WHERE e2.job_id = j.id AND e2.detail = 'session-created'))
                LIMIT ?)""", cancelledBefore, cancelledBefore, failedBefore, failedBefore, left)
        }
        dropped
    }

    /**
     * Drop dead `execution_selections` rows (which can be tens of megabytes each): any row belonging to an ended job or
     * to a preparation generation with no active attempt. Returns how many rows went.
     */
    fun dropDeadSelections(batch: Int = 5): Int = store.executionTransaction { db ->
        db.sqlUpdate("""DELETE FROM execution_selections WHERE rowid IN (
            SELECT es.rowid FROM execution_selections es
            LEFT JOIN jobs j ON j.id = es.job_id
            WHERE j.id IS NULL
               OR j.status NOT IN ('QUEUED', 'RUNNING')
               OR NOT EXISTS (
                 SELECT 1 FROM iteration_attempts a
                 WHERE a.job_id = es.job_id AND a.generation = es.generation
                   AND a.state IN ('claimed', 'preparing', 'executing', 'uploading'))
            LIMIT ?)""", batch)
    }

    /**
     * Slim at most [batch] committed attempts that still carry their case records, after rowid [after]: each keeps its
     * result without the records, already in `cases`, and the digest of the whole result it was committed with. Reads
     * and encodes outside the write lock so steady-state calls take zero write locks. Returns the last rowid looked at,
     * null once none is left.
     */
    fun slimAcceptedResults(after: Long, batch: Int = 20): Long? {
        val rows = store.executionRead { db ->
            db.sqlRows(
                "SELECT rowid, job_id, iteration_id, generation, result FROM iteration_attempts WHERE rowid > ? AND state = 'committed' AND result_sha256 IS NULL ORDER BY rowid LIMIT ?",
                after, batch,
            ) { AttemptKeyRow(it.getLong(1), it.getLong(2), it.getString(3), it.getInt(4), it.getString(5)) }
        }
        if (rows.isEmpty()) return null
        val updates = rows.map { row ->
            val slimmed = row.result?.let { runCatching { Json.encodeToString(ExecutionStore.slim(Json.decodeFromString<IterationResult>(it))) }.getOrNull() } ?: row.result
            Triple(row, slimmed, row.result?.let(ExecutionStore::digest))
        }
        store.executionTransaction { db ->
            for ((row, slimmed, digest) in updates) {
                db.sqlUpdate(
                    "UPDATE iteration_attempts SET result = ?, result_sha256 = ? WHERE job_id = ? AND iteration_id = ? AND generation = ? AND state = 'committed' AND result_sha256 IS NULL AND result IS ?",
                    slimmed, digest, row.jobId, row.iterationId, row.generation, row.result,
                )
            }
        }
        return rows.last().rowid
    }

    /**
     * Prune heavy committed `iteration_attempts.result` payloads for one eligible `DONE` job, returning 1 when a job
     * was pruned and 0 when none is due (or interrupted before finishing).
     *
     * Two stages, tracked by `jobs.results_pruned` via the `jobs_done_prunable` partial index:
     * - Stage 1 (`finished_at < doneBefore`): strip `cases` from solve attempts (keeping `artifacts` / `regionalBlobs`
     *   for downloads) and strip `selections`, `features`, `selectionCache`, `sharedSourceInputs`, `sourceInputs` (plus
     *   `benchPlan` / `armPlans` / `benchDescriptor` / `corpus` when the job is not replay-protected) from preparation
     *   attempts, splitting `sharedInputs` into `manifest_parts` so `CaseChecks.recheck` and `CorpusRestore` keep working.
     * - Stage 2 (`finished_at < artifactsBefore`, unheld and not replay-protected): null solve `result` and also drop
     *   preparation `bundles` / `bundlesPartRef` / `artifacts` / `builds` so `dropUnusedManifestParts` can reclaim
     *   `manifest_parts`, keeping only `sharedInputsPartRef` when non-empty.
     *
     * Only `DONE` jobs whose committed attempts are all ingested (`execution_ingestion`) are touched; `FAILED` and
     * `CANCELLED` jobs stay intact for retries. All reads and JSON rewrites happen outside the write lock in chunks of
     * [rowBatch].
     */
    fun pruneEndedResults(
        doneBefore: Long,
        artifactsBefore: Long? = null,
        now: Long = System.currentTimeMillis(),
        rowBatch: Int = 500,
        pauseMs: Long = 0L,
        idle: () -> Boolean = { true },
        aroundArtifactPrune: (Long, () -> Int) -> Int = { _, prune -> prune() },
    ): Int {
        if (!idle()) return 0
        if (artifactsBefore != null) {
            var afterFinished = Long.MIN_VALUE
            var afterId = Long.MIN_VALUE
            while (idle()) {
                val batch = store.executionRead { db ->
                    val replayProtected = db.replayProtectedJobIds()
                    val excludeReplay = if (replayProtected.isEmpty()) "" else " AND j.id NOT IN (${replayProtected.joinToString(",") { "?" }})"
                    val args = (listOf<Any>(artifactsBefore, now, afterFinished, afterFinished, afterId) + replayProtected).toTypedArray()
                    db.sqlRows(
                        """SELECT j.id, j.finished_at FROM jobs j
                            WHERE j.status = 'DONE' AND j.finished_at IS NOT NULL AND j.results_pruned < 2
                              AND j.finished_at < ?
                              AND NOT EXISTS (SELECT 1 FROM holds h WHERE h.job_id = j.id AND h.expires_at > ?)
                              AND NOT EXISTS (
                                  SELECT 1 FROM iteration_attempts a
                                  WHERE a.job_id = j.id AND a.state = 'committed'
                                    AND NOT EXISTS (SELECT 1 FROM execution_ingestion i WHERE i.job_id = a.job_id AND i.iteration_id = a.iteration_id)
                              )
                              AND (j.finished_at > ? OR (j.finished_at = ? AND j.id > ?))$excludeReplay
                            ORDER BY j.finished_at ASC, j.id ASC LIMIT 32""",
                        *args,
                    ) { it.getLong(1) to it.getLong(2) }
                }
                if (batch.isEmpty()) break
                for ((jobId, finishedAt) in batch) {
                    if (!idle()) return 0
                    val pruned = aroundArtifactPrune(jobId) {
                        pruneTarget(PruneTarget(jobId, stage = PRUNE_STAGE_ARTIFACTS, replayProtected = false), now, rowBatch, pauseMs, idle)
                    }
                    if (pruned > 0) return pruned
                    afterFinished = finishedAt
                    afterId = jobId
                }
            }
        }
        val stage1 = store.executionRead { db ->
            val replayProtected = db.replayProtectedJobIds()
            val id = db.sqlRows(
                """SELECT j.id FROM jobs j
                    WHERE j.status = 'DONE' AND j.finished_at IS NOT NULL AND j.results_pruned < 2
                      AND j.results_pruned = 0
                      AND j.finished_at < ?
                      AND NOT EXISTS (
                          SELECT 1 FROM iteration_attempts a
                          WHERE a.job_id = j.id AND a.state = 'committed'
                            AND NOT EXISTS (SELECT 1 FROM execution_ingestion i WHERE i.job_id = a.job_id AND i.iteration_id = a.iteration_id)
                      )
                    ORDER BY j.finished_at ASC LIMIT 1""",
                doneBefore,
            ) { it.getLong(1) }.firstOrNull()
            id?.let { PruneTarget(it, stage = PRUNE_STAGE_METADATA, replayProtected = it in replayProtected) }
        } ?: return 0
        return pruneTarget(stage1, now, rowBatch, pauseMs, idle)
    }

    private fun pruneTarget(candidate: PruneTarget, now: Long, rowBatch: Int, pauseMs: Long, idle: () -> Boolean): Int {
        var cursor = 0L
        val keepArtifacts = candidate.stage < PRUNE_STAGE_ARTIFACTS
        while (true) {
            if (!idle()) return 0
            val rows = store.executionRead { db ->
                db.sqlRows(
                    """SELECT a.rowid, a.iteration_id, a.generation, a.result, a.result_sha256
                        FROM iteration_attempts a
                        WHERE a.job_id = ? AND a.state = 'committed' AND a.result IS NOT NULL AND a.rowid > ?
                          AND EXISTS (SELECT 1 FROM execution_ingestion i WHERE i.job_id = a.job_id AND i.iteration_id = a.iteration_id)
                        ORDER BY a.rowid LIMIT ?""",
                    candidate.jobId, cursor, rowBatch,
                ) { AttemptPruneRow(it.getLong(1), it.getString(2), it.getInt(3), it.getString(4), it.getString(5)) }
            }
            if (rows.isEmpty()) break
            val updates = rows.mapNotNull { row ->
                val sha = row.sha256 ?: ExecutionStore.digest(row.result)
                val (prunedText, parts) = pruneAttemptResult(
                    iterationId = row.iterationId,
                    text = row.result,
                    keepArtifacts = keepArtifacts,
                    replayProtected = candidate.replayProtected,
                )
                if (prunedText == row.result && row.sha256 != null && parts.isEmpty()) null
                else AttemptPruneUpdate(row.iterationId, row.generation, row.result, prunedText, sha, parts)
            }
            if (updates.isNotEmpty()) {
                val applied = store.executionTransaction { db ->
                    if (!keepArtifacts && db.sqlRows("SELECT 1 FROM holds WHERE job_id = ? AND expires_at > ? LIMIT 1", candidate.jobId, now) { true }.isNotEmpty()) {
                        return@executionTransaction false
                    }
                    for (u in updates) {
                        if (u.parts.isNotEmpty()) db.storeManifestParts(u.parts)
                        db.sqlUpdate(
                            "UPDATE iteration_attempts SET result = ?, result_sha256 = ? WHERE job_id = ? AND iteration_id = ? AND generation = ? AND state = 'committed' AND result IS ?",
                            u.newResult, u.sha256, candidate.jobId, u.iterationId, u.generation, u.oldResult,
                        )
                    }
                    true
                }
                if (!applied) return 0
            }
            cursor = rows.last().rowid
            if (rows.size < rowBatch) break
            if (pauseMs > 0L) Thread.sleep(pauseMs)
        }
        if (!idle()) return 0
        store.executionTransaction { db ->
            db.sqlUpdate(
                "UPDATE jobs SET results_pruned = MAX(results_pruned, ?) WHERE id = ? AND status = 'DONE'",
                candidate.stage, candidate.jobId,
            )
        }
        return 1
    }

    /**
     * Jobs whose preparation `benchPlan` / `armPlans` / `benchDescriptor` / `corpus` / native prepared trees may still
     * be needed by [com.eignex.lab.execution.Confirmations] (latest 2 finished runs per schedule + sweep fingerprint)
     * or by an active (`QUEUED`/`RUNNING`) job's `bench.replayJobs`.
     */
    internal fun replayProtectedJobIds(): Set<Long> = store.executionRead { it.replayProtectedJobIds() }

    private fun Tx.replayProtectedJobIds(): Set<Long> {
        val protectedIds = HashSet<Long>()
        for (expJson in sqlRows("SELECT experiment FROM jobs WHERE status IN ('QUEUED', 'RUNNING') AND experiment IS NOT NULL") { it.getString(1) }) {
            val spec = runCatching { storedExperiment(expJson) }.getOrNull() ?: continue
            spec.work.bench?.replayJobs?.values?.let(protectedIds::addAll)
        }
        val scheduleNames = sqlRows("SELECT name FROM schedules") { it.getString(1) }
        for (series in scheduleNames) {
            val recent = sqlRows(
                "SELECT id, experiment FROM jobs WHERE series = ? AND status IN ('DONE', 'FAILED') AND experiment IS NOT NULL ORDER BY id DESC LIMIT ?",
                series, CONFIRMATION_LOOKBACK,
            ) { it.getLong(1) to it.getString(2) }
            val byFingerprint = LinkedHashMap<String, MutableList<Long>>()
            for ((id, expJson) in recent) {
                val spec = runCatching { storedExperiment(expJson) }.getOrNull() ?: continue
                if (!spec.isBench || Experiments.arms(spec).any { it.values["backend"] == REFERENCE_BACKEND }) continue
                val bucket = byFingerprint.getOrPut(Experiments.sweepFingerprint(spec)) { ArrayList(2) }
                if (bucket.size < CONFIRMATION_KEEP_PER_SWEEP) bucket += id
            }
            for (ids in byFingerprint.values) protectedIds.addAll(ids)
        }
        return protectedIds
    }

    private data class PruneTarget(val jobId: Long, val stage: Int, val replayProtected: Boolean)
    private data class AttemptKeyRow(val rowid: Long, val jobId: Long, val iterationId: String, val generation: Int, val result: String?)
    private data class AttemptPruneRow(val rowid: Long, val iterationId: String, val generation: Int, val result: String, val sha256: String?)
    private data class AttemptPruneUpdate(val iterationId: String, val generation: Int, val oldResult: String, val newResult: String?, val sha256: String, val parts: List<Pair<String, String>>)

    internal companion object {
        const val SLIM_RESULTS_BACKFILL = "slim_accepted_results_v1"
        const val SPLIT_PREPARATIONS_BACKFILL = "split_preparation_results_v2"
        const val PRUNE_STAGE_METADATA = 1
        const val PRUNE_STAGE_ARTIFACTS = 2
        private const val COMMITTED_PREPARATION_WHERE =
            "state = 'committed' AND (iteration_id = '${ExecutionStore.PREPARATION}' OR iteration_id GLOB '${ExecutionStore.PREPARATION}:*')"
        internal const val COMMITTED_PREPARATION_SCAN_SQL =
            "SELECT rowid, job_id, iteration_id, generation, result FROM iteration_attempts WHERE $COMMITTED_PREPARATION_WHERE AND rowid > ? ORDER BY rowid LIMIT ?"
        internal const val COMMITTED_PREPARATION_RESULT_SCAN_SQL =
            "SELECT rowid, result FROM iteration_attempts WHERE $COMMITTED_PREPARATION_WHERE AND rowid > ? ORDER BY rowid LIMIT ?"
        internal const val COMMITTED_PREPARATION_RECHECK_SQL =
            "SELECT result FROM iteration_attempts WHERE $COMMITTED_PREPARATION_WHERE AND rowid > ?"
        private const val SCAN_BATCH = 500
        private const val RECENT_FINISH_GRACE_MS = 60_000L
        private const val CONFIRMATION_LOOKBACK = 50
        private const val CONFIRMATION_KEEP_PER_SWEEP = 2

        /**
         * Rewrite one committed attempt's [text] for pruning, returning `(newTextOrNull, partsToStoreInManifestParts)`.
         * Every non-null returned JSON stays valid for `Json.decodeFromString<IterationResult>`.
         */
        internal fun pruneAttemptResult(
            iterationId: String,
            text: String,
            keepArtifacts: Boolean,
            replayProtected: Boolean,
        ): Pair<String?, List<Pair<String, String>>> {
            if (!ExecutionStore.isPreparationIteration(iterationId)) {
                if (!keepArtifacts) return null to emptyList()
                val obj = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return text to emptyList()
                val kept = LinkedHashMap<String, JsonElement>()
                kept["cases"] = JsonArray(emptyList())
                var hasPayload = false
                (obj["artifacts"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { kept["artifacts"] = it; hasPayload = true }
                (obj["regionalBlobs"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { kept["regionalBlobs"] = it; hasPayload = true }
                if ((obj["runTimedOut"] as? JsonPrimitive)?.booleanOrNull == true) {
                    kept["runTimedOut"] = JsonPrimitive(true)
                    hasPayload = true
                }
                return if (!hasPayload) null to emptyList()
                else Json.encodeToString(JsonElement.serializer(), JsonObject(kept)) to emptyList()
            }
            val obj = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return text to emptyList()
            val prep = obj["preparation"] as? JsonObject ?: return (if (keepArtifacts) text else null) to emptyList()
            val parts = ArrayList<Pair<String, String>>()
            val keptPrep = LinkedHashMap<String, JsonElement>()
            keptPrep["selections"] = JsonArray(emptyList())

            var hasKeptPrepPayload = false
            // Always preserve sharedInputs (deduplicated via manifest_parts) so CaseChecks.recheck and CorpusRestore keep working.
            val sharedInputsRef = prep["sharedInputs$MANIFEST_PART_REF"]
            val sharedInputsInline = prep["sharedInputs"] as? JsonArray
            when {
                sharedInputsRef is JsonPrimitive && sharedInputsRef.isString -> {
                    keptPrep["sharedInputs$MANIFEST_PART_REF"] = sharedInputsRef
                    hasKeptPrepPayload = true
                }
                sharedInputsInline != null && sharedInputsInline.isNotEmpty() -> {
                    val encoded = Json.encodeToString(JsonElement.serializer(), sharedInputsInline)
                    val sha = ExecutionStore.digest(encoded)
                    parts += sha to encoded
                    keptPrep["sharedInputs$MANIFEST_PART_REF"] = JsonPrimitive(sha)
                    hasKeptPrepPayload = true
                }
            }

            if (keepArtifacts) {
                val bundlesRef = prep["bundles$MANIFEST_PART_REF"]
                val bundlesInline = prep["bundles"] as? JsonArray
                when {
                    bundlesRef is JsonPrimitive && bundlesRef.isString -> {
                        keptPrep["bundles$MANIFEST_PART_REF"] = bundlesRef
                        hasKeptPrepPayload = true
                    }
                    bundlesInline != null && bundlesInline.isNotEmpty() -> {
                        val encoded = Json.encodeToString(JsonElement.serializer(), bundlesInline)
                        val sha = ExecutionStore.digest(encoded)
                        parts += sha to encoded
                        keptPrep["bundles$MANIFEST_PART_REF"] = JsonPrimitive(sha)
                        hasKeptPrepPayload = true
                    }
                    else -> keptPrep["bundles"] = JsonArray(emptyList())
                }
                (prep["artifacts"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { keptPrep["artifacts"] = it; hasKeptPrepPayload = true }
                (prep["builds"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { keptPrep["builds"] = it; hasKeptPrepPayload = true }
                if (replayProtected) {
                    for (key in listOf("benchPlan", "armPlans", "benchDescriptor", "corpus")) {
                        val value = prep[key]
                        if (value != null && value !is JsonNull) {
                            keptPrep[key] = value
                            hasKeptPrepPayload = true
                        }
                    }
                }
            } else {
                keptPrep["bundles"] = JsonArray(emptyList())
            }

            val keptTop = LinkedHashMap<String, JsonElement>()
            keptTop["cases"] = JsonArray(emptyList())
            var hasTopPayload = false
            if (keepArtifacts) {
                (obj["artifacts"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { keptTop["artifacts"] = it; hasTopPayload = true }
                (obj["regionalBlobs"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { keptTop["regionalBlobs"] = it; hasTopPayload = true }
            }
            if (!hasKeptPrepPayload && !hasTopPayload) return null to emptyList()
            if (hasKeptPrepPayload) keptTop["preparation"] = JsonObject(keptPrep)
            return Json.encodeToString(JsonElement.serializer(), JsonObject(keptTop)) to parts
        }
    }
}
