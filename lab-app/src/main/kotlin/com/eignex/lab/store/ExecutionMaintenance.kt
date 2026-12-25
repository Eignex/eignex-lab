package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** Batched rewrites of stored execution rows into their current form, which the runner drives a batch at a time. */
class ExecutionMaintenance internal constructor(private val store: Store) {

    /**
     * Split at most [batch] committed preparations stored whole, after rowid [after] ([splitResult]); returns the last
     * rowid looked at, null once none is left. Call again with it until null.
     */
    fun splitPreparationResults(after: Long, batch: Int = 10): Long? = store.executionTransaction { db ->
        val rows = db.sqlRows("SELECT rowid, result FROM iteration_attempts WHERE rowid > ? AND (iteration_id = ? OR iteration_id LIKE ?) AND state = 'committed' ORDER BY rowid LIMIT ?",
            after, ExecutionStore.PREPARATION, "${ExecutionStore.PREPARATION}:%", batch) { it.getLong(1) to it.getString(2) }
        for ((rowid, text) in rows) {
            val split = text?.let { db.splitResult(it) } ?: continue
            if (split != text) db.sqlUpdate("UPDATE iteration_attempts SET result = ? WHERE rowid = ?", split, rowid)
        }
        rows.lastOrNull()?.first
    }

    /**
     * Split at most [batch] session manifests stored whole, after rowid [after] ([splitManifest]); returns the last
     * rowid looked at, null once none is left. Call again with it until null.
     */
    fun splitManifests(after: Long, batch: Int = 5): Long? = store.executionTransaction { db ->
        val rows = db.sqlRows("SELECT rowid, manifest FROM execution_manifests WHERE rowid > ? ORDER BY rowid LIMIT ?", after, batch) {
            it.getLong(1) to it.getString(2)
        }
        for ((rowid, text) in rows) {
            val split = db.splitManifest(text)
            if (split != text) db.sqlUpdate("UPDATE execution_manifests SET manifest = ? WHERE rowid = ?", split, rowid)
        }
        rows.lastOrNull()?.first
    }

    /** Drop the manifest parts no kept manifest names any more; how many went. */
    fun dropUnusedManifestParts(): Int = store.executionTransaction { db ->
        db.sqlUpdate("""DELETE FROM manifest_parts WHERE sha NOT IN (SELECT value FROM execution_manifests m, json_each(m.manifest)
            WHERE json_valid(m.manifest) AND key LIKE '%$MANIFEST_PART_REF')
            AND sha NOT IN (SELECT value FROM iteration_attempts a, json_each(a.result, '$.preparation')
            WHERE (a.iteration_id = '${ExecutionStore.PREPARATION}' OR a.iteration_id LIKE '${ExecutionStore.PREPARATION}:%') AND a.state = 'committed' AND json_valid(a.result) AND key LIKE '%$MANIFEST_PART_REF')""")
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
     * result without the records, already in `cases`, and the digest of the whole result it was committed with. Returns
     * the last rowid looked at, null once none is left. Call again with it until null.
     */
    fun slimAcceptedResults(after: Long, batch: Int = 20): Long? = store.executionTransaction { db ->
        val rows = db.sqlRows("SELECT rowid, result FROM iteration_attempts WHERE rowid > ? AND state = 'committed' AND result_sha256 IS NULL ORDER BY rowid LIMIT ?",
            after, batch) { it.getLong(1) to it.getString(2) }
        for ((rowid, text) in rows) {
            val slimmed = text?.let { runCatching { Json.encodeToString(ExecutionStore.slim(Json.decodeFromString<IterationResult>(it))) }.getOrNull() } ?: text
            db.sqlUpdate("UPDATE iteration_attempts SET result = ?, result_sha256 = ? WHERE rowid = ?", slimmed, text?.let(ExecutionStore::digest), rowid)
        }
        rows.lastOrNull()?.first
    }
}
