package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Schedules (`schedules`): experiments queued again whenever their ref moves ([Schedules]). */
class ScheduleRepository internal constructor(db: Database, lock: Any) : Repository(db, lock) {
    /** Create a schedule with optional fan-out [shards]. */
    fun create(
        name: String,
        ref: String,
        experiment: ExperimentSpec,
        intervalSec: Long,
        shards: List<ScheduleShard> = emptyList(),
    ): Long = synchronized(lock) {
        connection.prepareStatement(
            "INSERT INTO schedules (name, ref, session_vcpus, priority, interval_sec, experiment, shards) VALUES (?, ?, ?, ?, ?, ?, ?)",
            java.sql.Statement.RETURN_GENERATED_KEYS,
        ).use {
            it.setString(1, name)
            it.setString(2, ref)
            it.setInt(3, 0)
            it.setInt(4, experiment.priority)
            it.setLong(5, intervalSec)
            it.setString(6, Json.encodeToString(experiment))
            it.setString(7, Json.encodeToString(shards))
            it.executeUpdate()
            it.generatedKeys.use { keys -> keys.next(); keys.getLong(1) }
        }
    }

    fun all(): List<Schedule> = reading {
        connection.prepareStatement("SELECT * FROM schedules ORDER BY priority DESC, id").use { statement ->
            statement.executeQuery().use { rows ->
                generateSequence {
                    if (!rows.next()) return@generateSequence null
                    // Priority is the experiment's own; the columns copy it for older readers.
                    val experiment = storedExperiment(rows.getString("experiment"))
                    val shardsText = rows.getString("shards")
                    val shards = if (shardsText.isNullOrBlank()) emptyList() else Json.decodeFromString<List<ScheduleShard>>(shardsText)
                    Schedule(
                        rows.getLong("id"), rows.getString("name"), rows.getString("ref"), experiment,
                        experiment.priority,
                        rows.getLong("interval_sec"), rows.getString("last_sha"), rows.longOrNull("last_job"),
                        rows.longOrNull("checked_at"), rows.getInt("launch") == 1, shards,
                    )
                }.toList()
            }
        }
    }

    /** Rename a series without losing its runs, confirmations, cadence or last accepted revision. */
    fun rename(id: Long, name: String): Boolean = synchronized(lock) {
        validateScheduleName(name)
        transaction { renameLocked(id, name) }
    }

    private fun validateScheduleName(name: String) {
        require(name.isNotBlank()) { "name is required" }
        Experiments.requirePlainName(name)
    }

    private fun renameLocked(id: Long, name: String): Boolean {
        val schedules = all()
        val old = schedules.singleOrNull { it.id == id } ?: return false
        require(schedules.none { it.id != id && it.name == name }) { "schedule name already exists" }
        if (old.name == name) return true
        update("UPDATE schedules SET name = ?, experiment = ? WHERE id = ?", name,
            Json.encodeToString(old.experiment.copy(name = name)), id)
        for (suffix in listOf("", "~confirm")) {
            val series = old.name + suffix
            val replacement = name + suffix
            val jobs = connection.sqlRows("SELECT id, name, experiment FROM jobs WHERE series = ? AND origin = ?",
                series, if (suffix.isEmpty()) JobOrigin.SCHEDULED else JobOrigin.CONFIRMATION) {
                Triple(it.getLong(1), it.getString(2), it.getString(3))
            }
            for ((job, before, text) in jobs) {
                val after = if (before.startsWith("$series@") || (suffix.isEmpty() && before.startsWith("$series/"))) {
                    replacement + before.removePrefix(series)
                } else before
                val experiment = text?.let { Json.parseToJsonElement(it).jsonObject }
                update("UPDATE jobs SET name = ?, series = ?, experiment = ? WHERE id = ?", after, replacement,
                    experiment?.let { JsonObject(it + ("name" to JsonPrimitive(after))).toString() }, job)
            }
        }
        return true
    }

    /**
     * Change schedule [id]: an optional [name] rename, a new [experiment]; a new [intervalSec]; and [nextCheckAt], when
     * its next check is due (epoch ms). Unset fields stay, and all changes apply atomically in one transaction.
     * An experiment that measures something else ([Experiments.fingerprint]) forgets the last commit, so the next check
     * queues it at the ref's commit. Changing a bench worker's width also queues a new run at that revision. Placement
     * or description changes take effect on the next scheduled run. A schedule keeps its phase otherwise, so staggered
     * schedules stay apart. False when there is no such schedule.
     */
    fun update(
        id: Long,
        experiment: ExperimentSpec?,
        intervalSec: Long?,
        nextCheckAt: Long? = null,
        name: String? = null,
        shards: List<ScheduleShard>? = null,
    ): Boolean = synchronized(lock) {
        if (name != null) validateScheduleName(name)
        transaction {
            if (name != null && !renameLocked(id, name)) return@transaction false
            val existing = all().firstOrNull { it.id == id } ?: return@transaction false
            val effectiveExperiment = (experiment ?: existing.experiment).let { if (name == null) it else it.copy(name = name) }
            val effectiveShards = shards ?: existing.shards
            val effectiveInterval = intervalSec ?: existing.intervalSec
            val found = update("UPDATE schedules SET interval_sec = COALESCE(?, interval_sec) WHERE id = ?", intervalSec, id) == 1
            if (found && (experiment != null || shards != null)) {
                // Compared as the schedule runs them ([ValidationRequest.scheduled]), so saving the validation request a
                // schedule already gets queues no extra run.
                val changed = Experiments.fingerprint(ValidationRequest.scheduled(existing.experiment), existing.shards) !=
                    Experiments.fingerprint(ValidationRequest.scheduled(effectiveExperiment), effectiveShards)
                update(
                    "UPDATE schedules SET experiment = ?, shards = ?, session_vcpus = ?, priority = ?" +
                        (if (changed) ", last_sha = NULL" else "") + " WHERE id = ?",
                    Json.encodeToString(effectiveExperiment), Json.encodeToString(effectiveShards), 0,
                    effectiveExperiment.priority, id,
                )
            }
            // A schedule is due one interval after its last check, so its next check sets the last one back by an interval.
            if (found && nextCheckAt != null && effectiveInterval > 0) {
                update("UPDATE schedules SET checked_at = ? - interval_sec * 1000 WHERE id = ?", nextCheckAt, id)
            }
            found
        }
    }

    fun delete(id: Long): Boolean = synchronized(lock) {
        update("DELETE FROM schedules WHERE id = ?", id) == 1
    }

    /** Make schedule [id] due, so the runner checks it at once; false when there is no such schedule. */
    fun checkNow(id: Long): Boolean = synchronized(lock) {
        update("UPDATE schedules SET checked_at = NULL WHERE id = ?", id) == 1
    }

    /**
     * Ask schedule [id] for a run now, at its ref's commit whether or not that commit ran; false when there is none.
     * Its regular checks keep their times, so schedules staggered apart stay apart after a manual launch.
     */
    fun launchNow(id: Long): Boolean = synchronized(lock) {
        update("UPDATE schedules SET launch = 1 WHERE id = ?", id) == 1
    }

    fun checked(id: Long, at: Long) = synchronized(lock) {
        update("UPDATE schedules SET checked_at = ? WHERE id = ?", at, id)
    }

    /** A runner starting or retrying a fetch must preserve a concurrent change to the next check. */
    internal fun moveCheck(schedule: Schedule, at: Long?): Boolean = synchronized(lock) {
        update("UPDATE schedules SET checked_at = ? WHERE id = ? AND checked_at IS ?", at, schedule.id, schedule.checkedAt) == 1
    }

    fun ran(id: Long, sha: String, jobId: Long) =
synchronized(lock) {
                update("UPDATE schedules SET last_sha = ?, last_job = ?, launch = 0 WHERE id = ?", sha, jobId, id)
    }
}
