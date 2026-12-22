package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/*
 * What is done to a job across its own tables and its execution ([ExecutionStore]), each in one write transaction:
 * the store's job tables know nothing of the execution tables, and the execution sees a job only through the store.
 */

/** Change the session width and fence unbound solves sized from the old value in the same transaction. */
fun Store.setSessionVcpus(jobId: Long, sessionVcpus: Int): Boolean = executionTransaction { db ->
    val (current, backend) = db.sqlRows("SELECT session_vcpus, backend FROM jobs WHERE id = ?", jobId) {
        it.getInt(1) to Backend.of(it.getString(2))
    }.singleOrNull() ?: return@executionTransaction false
    if (current != sessionVcpus) {
        db.sqlUpdate("UPDATE jobs SET session_vcpus = ? WHERE id = ?", sessionVcpus, jobId)
        if (backend == Backend.NOMAD) execution.resizeSolves(db, jobId, now())
    }
    true
}

/**
 * Resume a paused job after any outstanding admission decision. Width and confirmation are checked under the same
 * write lock as clearing the pause. The original preparation manifest keeps the submitted recipe.
 * Returns a refusal message, or null on success.
 */
fun Store.resume(jobId: Long, confirmHours: Boolean = false): String? = executionTransaction { db ->
    val (sessionVcpus, message, hold) = db.sqlRows("""SELECT session_vcpus, error, prepared_admission_hold FROM jobs
        WHERE id = ? AND status IN ('QUEUED', 'RUNNING') AND cancel_requested = 0""", jobId) { row ->
        Triple(row.getInt(1), row.getString(2), row.getString(3)?.let { Json.decodeFromString<PreparedAdmissionHold>(it) })
    }.singleOrNull() ?: return@executionTransaction "no unfinished job"
    if (confirmHours && hold != PreparedAdmissionHold.Hours)
        return@executionTransaction "the job is not awaiting experiment-hours confirmation"
    when (hold) {
        PreparedAdmissionHold.Hours -> if (!confirmHours) return@executionTransaction checkNotNull(message)
        is PreparedAdmissionHold.Width -> if (sessionVcpus < hold.minSessionVcpus) return@executionTransaction checkNotNull(message)
        null -> Unit
    }
    db.sqlUpdate("""UPDATE jobs SET paused = 0, prepared_admission_hold = NULL,
        error = CASE WHEN prepared_admission_hold IS NOT NULL THEN NULL ELSE error END,
        experiment = CASE WHEN ? THEN json_set(experiment, '$.confirm', json('true')) ELSE experiment END WHERE id = ?""",
        confirmHours, jobId)
    if (hold != null) execution.note(jobId, null, if (confirmHours) "admission-hours-confirmed" else "admission-width-corrected:$sessionVcpus")
    null
}

/** Cancel job [jobId]: one Nomad runs is cancelled with its execution; a legacy one queued is cancelled, a running one asked to stop. */
fun Store.requestCancel(jobId: Long): CancelOutcome = executionTransaction { db ->
    val job = job(jobId) ?: return@executionTransaction CancelOutcome.MISSING
    if (job.backend == Backend.NOMAD && job.status.isActive) {
        execution.cancelIn(db, jobId, now())
        return@executionTransaction CancelOutcome.CANCELLED
    }
    when (job.status) {
        Status.QUEUED -> {
            db.sqlUpdate("UPDATE jobs SET status = ?, cancel_requested = 1, finished_at = ? WHERE id = ?", Status.CANCELLED.name, now(), jobId)
            db.sqlUpdate("UPDATE commands SET status = ? WHERE job_id = ? AND status = ?", Status.CANCELLED.name, jobId, Status.QUEUED.name)
            CancelOutcome.CANCELLED
        }
        Status.RUNNING -> {
            db.sqlUpdate("UPDATE jobs SET cancel_requested = 1 WHERE id = ?", jobId)
            CancelOutcome.REQUESTED
        }
        else -> CancelOutcome.FINISHED
    }
}

/**
 * Put a failed or cancelled job back in the queue: its error is cleared, its unfinished cases are queued again
 * and its finished ones kept, and its whole-run limit counts again from now. Its worktree is gone, so the runner sets it up afresh, planning it only if it never
 * was. False when there is no such job or it did not fail or get cancelled.
 */
fun Store.retry(jobId: Long, host: HostPlacement? = null): Boolean = executionTransaction { db ->
    val reopened = db.sqlUpdate(
        // A retry grants the whole-run limit afresh; run_ms itself keeps the job's full cost.
        "UPDATE jobs SET status = ?, error = NULL, finished_at = NULL, cancel_requested = 0, paused = 0, running_since = NULL, deadline_from_ms = run_ms, " +
            "prepared_admission_hold = NULL WHERE id = ? AND backend = 'nomad' AND status IN (?, ?)",
        Status.QUEUED.name, jobId, Status.FAILED.name, Status.CANCELLED.name,
    ) == 1
    if (reopened) {
        // Publish any new placement in the same transaction that makes this job visible to admission.
        if (host != null) check(place(jobId, host)) { "retry placement changed before admission" }
        execution.retryIn(db, jobId, now())
        db.sqlUpdate(
            "UPDATE commands SET status = ?, started_at = NULL WHERE job_id = ? AND status IN (?, ?)",
            Status.QUEUED.name, jobId, Status.CANCELLED.name, Status.RUNNING.name,
        )
    }
    reopened
}

/**
 * Place a queued experiment that has not been planned on [host] (`lab`, `aws` or `auto`): what [Placement] decides,
 * or an operator updates its tags. [placed], when given, is the replacement spec. Admission freezes the recipe
 * before source publication ([ExecutionStore.started]), so checking it in the same write transaction also fences a
 * concurrent coordinator in another process.
 */
fun Store.place(jobId: Long, host: HostPlacement, placed: ExperimentSpec? = null): Boolean = executionTransaction { db ->
    val job = job(jobId) ?: return@executionTransaction false
    val spec = placed ?: job.experiment
    if (job.status != Status.QUEUED || job.planned || execution.started(db, jobId)) return@executionTransaction false
    val moved = spec.copy(host = host)
    db.sqlUpdate("UPDATE jobs SET experiment = ?, host = ? WHERE id = ? AND status = 'QUEUED' AND NOT EXISTS (SELECT 1 FROM commands WHERE job_id = ?)",
        Json.encodeToString(moved), moved.host.stored, jobId, jobId) == 1
}

/**
 * Forget an ended job: its row and, by the database's own cascade ([Schema.JOB_TABLES]), everything recorded for it.
 * False when there is no such job, it has not ended, since the runner may still be writing it, or a session of it may
 * still run ([ExecutionStore.unstopped]).
 */
fun Store.deleteJob(id: Long): Boolean = executionTransaction { db ->
    !execution.unstopped(db, id) &&
        db.sqlUpdate("DELETE FROM jobs WHERE id = ? AND status NOT IN (?, ?)", id, Status.QUEUED.name, Status.RUNNING.name) == 1
}
