package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

/** Keeping the database small: compacting stored case records ([StoredRecords]) and VACUUM. */
class MaintenanceRepository internal constructor(private val db: Database, lock: Any, private val plans: PlanRepository) : Repository(db, lock) {
    internal val vacuumMarker: Path get() = db.vacuumMarker

    /** The compaction's progress ([DbCompaction]): where it is, or a fresh state before it started. */
    fun compaction(): Compaction = reading {
        connection.prepareStatement("SELECT state FROM compaction WHERE id = 0").use { statement ->
            // A state saved before compaction versions decodes as version 1; a database without one starts at the current.
            statement.executeQuery().use { r -> if (r.next()) Json.decodeFromString<Compaction>(r.getString(1)) else Compaction(version = StoredRecords.VERSION) }
        }
    }

    private fun saveCompaction(state: Compaction) = update(
        "INSERT INTO compaction (id, state) VALUES (0, ?) ON CONFLICT (id) DO UPDATE SET state = excluded.state",
        Json.encodeToString(state),
    )

    /** Go over every record again for compaction [version], keeping the last vacuum's outcome. */
    fun restartCompaction(version: Int): Compaction = synchronized(lock) {
        transaction { compaction().let { Compaction(vacuum = it.vacuum, vacuumAt = it.vacuumAt, version = version) }.also(::saveCompaction) }
    }

    /** Start the compaction: count the cases it has to go over. */
    fun startCompaction(): Compaction = synchronized(lock) {
        transaction {
            val total = connection.prepareStatement("SELECT count(*) FROM cases WHERE record IS NOT NULL OR lab_check IS NOT NULL").use { s ->
                s.executeQuery().use { r -> r.next(); r.getInt(1) }
            }
            compaction().copy(total = total, startedAt = now()).also(::saveCompaction)
        }
    }

    /**
     * Compact the next [limit] stored case records and checks after the compaction's cursor ([StoredRecords.compact],
     * [StoredChecks.compact]) and move the cursor past them, in one transaction. The rows are read and compacted outside
     * the store's lock, and a row that changed meanwhile is left as its writer stored it, compacted. Once a batch finds
     * fewer than [limit], the compaction is done: every record written since it started was written compacted.
     */
    fun compactBatch(limit: Int): Compaction {
        val cursor = compaction().cursor
        val rows = reading {
            connection.prepareStatement(
                "SELECT rowid, record, lab_check FROM cases WHERE rowid > ? AND (record IS NOT NULL OR lab_check IS NOT NULL) ORDER BY rowid LIMIT ?",
            ).use { s ->
                s.setLong(1, cursor)
                s.setInt(2, limit)
                s.executeQuery().use { r ->
                    generateSequence { if (r.next()) Triple(r.getLong(1), r.getString(2), r.getString(3)) else null }.toList()
                }
            }
        }
        val compacted = rows.map { (rowid, text, check) ->
            val rec = text?.let { StoredRecords.compact(it) }
            val chk = check?.let { StoredChecks.compact(it) }
            CompactedRow(rowid, text, check, rec, chk)
        }
        return synchronized(lock) {
            transaction {
                var state = compaction()
                for (row in compacted) {
                    if (row.record == null && row.check == null) continue
                    row.record?.provenance?.let { (sha, json) -> plans.keepProvenance(sha, json) }
                    val newRecord = row.record?.text ?: row.oldRecord
                    val newCheck = row.check ?: row.oldCheck
                    val updated = update(
                        "UPDATE cases SET record = ?, lab_check = ? WHERE rowid = ? AND record IS ? AND lab_check IS ?",
                        newRecord, newCheck, row.rowid, row.oldRecord, row.oldCheck,
                    )
                    if (updated == 1) {
                        var before = 0L
                        var after = 0L
                        if (row.record != null && row.oldRecord != null) {
                            before += utf8Length(row.oldRecord)
                            after += utf8Length(row.record.text)
                        }
                        if (row.check != null && row.oldCheck != null) {
                            before += utf8Length(row.oldCheck)
                            after += utf8Length(row.check)
                        }
                        state = state.copy(changed = state.changed + 1, bytesBefore = state.bytesBefore + before,
                            bytesAfter = state.bytesAfter + after)
                    }
                }
                state = state.copy(cursor = rows.lastOrNull()?.first ?: state.cursor, scanned = state.scanned + rows.size,
                    migratedAt = if (rows.size < limit) now() else null)
                saveCompaction(state)
                state
            }
        }
    }

    private data class CompactedRow(
        val rowid: Long,
        val oldRecord: String?,
        val oldCheck: String?,
        val record: StoredRecords.Compacted?,
        val check: String?,
    )

    private fun utf8Length(text: String): Long = text.toByteArray(Charsets.UTF_8).size.toLong()

    /** Keep what the last vacuum did, or why it was skipped. */
    fun vacuumOutcome(outcome: String) = synchronized(lock) {
        transaction { saveCompaction(compaction().copy(vacuum = outcome, vacuumAt = now())) }
    }

    /** The database's size and free pages as SQLite counts them, its kept provenances and the compaction's progress. */
    fun database(): DatabaseReport = reading {
        fun pragma(name: String) = connection.createStatement().use { s -> s.executeQuery("PRAGMA $name").use { r -> r.next(); r.getLong(1) } }
        val provenances = connection.prepareStatement("SELECT count(*) FROM provenances").use { s -> s.executeQuery().use { r -> r.next(); r.getInt(1) } }
        DatabaseReport(pragma("page_size"), pragma("page_count"), pragma("freelist_count"), provenances, compaction())
    }

    /** SQLite `auto_vacuum` mode: 0 = NONE, 1 = FULL, 2 = INCREMENTAL. */
    fun autoVacuumMode(): Int = reading {
        connection.createStatement().use { s -> s.executeQuery("PRAGMA auto_vacuum").use { r -> r.next(); r.getInt(1) } }
    }

    /** Reclaim up to [pages] free pages when `auto_vacuum = INCREMENTAL`, returning how many free pages were dropped. */
    fun incrementalVacuum(pages: Int): Long = synchronized(lock) {
        val before = connection.createStatement().use { s -> s.executeQuery("PRAGMA freelist_count").use { r -> r.next(); r.getLong(1) } }
        if (before == 0L) return@synchronized 0L
        connection.createStatement().use { s ->
            // Xerial SQLite JDBC steps Statement.execute() once without finishing a mutating PRAGMA's stepping; drain
            // any ResultSet and loop until the requested pages are reclaimed or no free pages remain.
            var last = before
            var remaining = minOf(pages.toLong(), before)
            while (remaining > 0L) {
                if (s.execute("PRAGMA incremental_vacuum($remaining)")) {
                    s.resultSet?.use { r -> while (r.next()) {} }
                }
                val current = s.executeQuery("PRAGMA freelist_count").use { r -> r.next(); r.getLong(1) }
                val dropped = last - current
                if (dropped <= 0L) break
                remaining -= dropped
                last = current
            }
            s.execute("PRAGMA wal_checkpoint(PASSIVE)")
        }
        val after = connection.createStatement().use { s -> s.executeQuery("PRAGMA freelist_count").use { r -> r.next(); r.getLong(1) } }
        maxOf(0L, before - after)
    }

    /**
     * VACUUM the database, switching `auto_vacuum` to `INCREMENTAL` so later deletions can reclaim space without needing
     * twice the used size free on disk, then checkpoint the write-ahead log it went through and cut it back. It holds
     * the write lock throughout: this store's other callers wait on its lock, and every other process's writes wait
     * while [vacuumMarker] is there ([waitWhileBusy]). Readers in other processes go on reading.
     */
    fun vacuum() = synchronized(lock) {
        Files.writeString(vacuumMarker, "${now()}\n")
        val heartbeat = Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(60_000L)
                    Files.setLastModifiedTime(vacuumMarker, java.nio.file.attribute.FileTime.fromMillis(now()))
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {}
            }
        }, "vacuum-marker-heartbeat").apply { isDaemon = true; start() }
        try {
            connection.createStatement().use { s ->
                s.execute("PRAGMA auto_vacuum = INCREMENTAL")
                s.execute("VACUUM")
                s.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            }
        } finally {
            heartbeat.interrupt()
            try { heartbeat.join(1_000L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            Files.deleteIfExists(vacuumMarker)
        }
    }
}
