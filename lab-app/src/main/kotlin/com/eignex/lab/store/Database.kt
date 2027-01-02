package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.util.Properties
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The lab's SQLite database: one writer connection, whose transactions are IMMEDIATE and nest, and a bounded pool of
 * read-only WAL connections whose reads see committed snapshots concurrently without waiting for the writer or each
 * other.
 *
 * Every use of the writer happens under [lock], which callers may share (the [Store] passes itself, so its own
 * synchronized methods and these transactions exclude one another). A read on a thread that holds [lock] reads from
 * the writer instead, so it sees that thread's uncommitted writes and never waits for a lock its own thread holds.
 */
class Database(
    private val file: Path,
    private val busyTimeoutMs: Long = BUSY_TIMEOUT_MS,
    private val lock: Any = Any(),
    private val readPoolSize: Int = DEFAULT_READ_POOL_SIZE,
) : AutoCloseable {
    init { require(readPoolSize >= 1) { "readPoolSize must be at least 1" } }

    /** Present while a [Store.vacuum] runs: a write in any process waits for it to end instead of failing after
     *  [busyTimeoutMs] ([waitWhileBusy]). Refreshed periodically while vacuum runs so a hard kill cannot stall writers
     *  beyond [VACUUM_MAX_MS]. */
    internal val vacuumMarker: Path = file.resolveSibling("${file.fileName}-vacuum")

    internal val writer: Connection = DriverManager.getConnection(
        "jdbc:sqlite:$file",
        Properties().apply { setProperty("transaction_mode", "IMMEDIATE") },
    ).apply {
        org.sqlite.BusyHandler.setHandler(this, waitWhileBusy())
        // Switching a new database to WAL answers SQLITE_BUSY at once, without the busy handler, while another
        // process opening it holds a lock; so does a migration's BEGIN in a few lock orders. Both are retried.
        retryingBusy {
            createStatement().use {
                it.execute("PRAGMA journal_mode=WAL")
                // NORMAL is SQLite's recommended WAL durability mode: crash-safe against DB corruption while avoiding
                // per-transaction F_FULLFSYNC stalls on every lease/heartbeat write.
                it.execute("PRAGMA synchronous=NORMAL")
                // A checkpointed write-ahead log is cut back to this, so one large write, a vacuum's, does not keep its size.
                it.execute("PRAGMA journal_size_limit=$WAL_LIMIT_BYTES")
            }
        }
        retryingBusy { Schema.migrate(this) }
    }

    private class ActiveRead(val connection: Connection, var depth: Int)

    private val poolLock = Any()
    private val readers = ArrayBlockingQueue<Connection>(readPoolSize)
    private val allReaders = ArrayList<Connection>(readPoolSize)
    @Volatile private var closed = false
    private val activeRead = ThreadLocal<ActiveRead>()
    private var writeDepth = 0

    /** Connection for the current thread: writer while holding [lock], else the thread's pooled snapshot reader, else writer. */
    internal fun currentConnection(): Connection =
        if (Thread.holdsLock(lock)) writer else activeRead.get()?.connection ?: writer

    /** Run [block] in one IMMEDIATE transaction on the writer; a write inside another joins it. */
    fun <T> write(block: (Connection) -> T): T = synchronized(lock) {
        if (writeDepth > 0) return block(writer)
        // Issue explicit SQL rather than toggling JDBC autoCommit: sqlite-jdbc flips its internal autoCommit flag to
        // false before BEGIN IMMEDIATE runs, so a SQLITE_BUSY failure leaves autoCommit=false with no active transaction.
        writer.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        writeDepth++
        try {
            block(writer).also { writer.createStatement().use { s -> s.execute("COMMIT") } }
        } catch (e: Throwable) {
            runCatching { writer.createStatement().use { s -> s.execute("ROLLBACK") } }.onFailure(e::addSuppressed)
            throw e
        } finally {
            writeDepth--
        }
    }

    /**
     * Run [block] against one committed snapshot from the read-only WAL connection pool, without waiting for writes or
     * other readers; on a thread that holds [lock], against the writer instead.
     */
    fun <T> read(block: (Connection) -> T): T {
        if (Thread.holdsLock(lock)) return block(writer)
        val existing = activeRead.get()
        if (existing != null) {
            existing.depth++
            return try {
                block(existing.connection)
            } finally {
                existing.depth--
            }
        }
        val reader = borrowReader()
        var started = false
        var healthy = false
        try {
            reader.createStatement().use { it.execute("BEGIN DEFERRED") }
            started = true
            activeRead.set(ActiveRead(reader, 1))
            return block(reader)
        } finally {
            activeRead.remove()
            if (started) {
                try {
                    reader.createStatement().use { s -> s.execute("ROLLBACK") }
                    healthy = !reader.isClosed
                } catch (_: Throwable) {
                    healthy = false
                }
            }
            if (healthy) returnReader(reader) else discardReader(reader)
        }
    }

    /** Non-blocking WAL checkpoint so the write-ahead log stays bounded without stalling active readers or writers. */
    fun checkpointPassive() = synchronized(lock) {
        if (closed || writeDepth > 0) return@synchronized
        writer.createStatement().use { s ->
            if (s.execute("PRAGMA wal_checkpoint(PASSIVE)")) {
                s.resultSet?.use { r -> while (r.next()) {} }
            }
        }
    }

    private fun openReader(): Connection = DriverManager.getConnection("jdbc:sqlite:$file").apply {
        org.sqlite.BusyHandler.setHandler(this, waitWhileBusy())
        createStatement().use { it.execute("PRAGMA query_only=1") }
    }

    private fun borrowReader(): Connection {
        readers.poll()?.let { return it }
        while (true) {
            synchronized(poolLock) {
                check(!closed) { "database is closed" }
                readers.poll()?.let { return it }
                if (allReaders.size < readPoolSize) {
                    return openReader().also { allReaders += it }
                }
            }
            val borrowed = readers.poll(100L, TimeUnit.MILLISECONDS) ?: continue
            if (closed) {
                try { borrowed.close() } catch (_: Throwable) {}
                error("database is closed")
            }
            return borrowed
        }
    }

    private fun returnReader(reader: Connection) {
        if (closed) {
            discardReader(reader)
            return
        }
        if (!readers.offer(reader)) {
            discardReader(reader)
            return
        }
        if (closed && readers.remove(reader)) {
            discardReader(reader)
        }
    }

    /** Evict a reader whose transaction could not be cleanly rolled back, releasing its WAL snapshot and pool slot. */
    private fun discardReader(reader: Connection) {
        synchronized(poolLock) { allReaders.remove(reader) }
        try { reader.close() } catch (_: Throwable) {}
    }

    private fun retryingBusy(action: () -> Unit) {
        val until = System.currentTimeMillis() + busyTimeoutMs
        while (true) {
            try {
                return action()
            } catch (e: java.sql.SQLException) {
                if (e.errorCode != SQLITE_BUSY || System.currentTimeMillis() >= until) throw e
                Thread.sleep(BUSY_SLEEP_MS)
            }
        }
    }

    override fun close() {
        closed = true
        synchronized(poolLock) {
            readers.clear()
            for (reader in allReaders) {
                try { reader.close() } catch (_: Throwable) {}
            }
            allReaders.clear()
        }
        synchronized(lock) { writer.close() }
    }

    /**
     * SQLite's busy handler: retry a locked database for [busyTimeoutMs], as `busy_timeout` would, and for as long as
     * a vacuum runs, as told by [vacuumMarker]. A marker older than [VACUUM_MAX_MS] (when not heartbeated) is left
     * over from a vacuum that died and is ignored.
     */
    private fun waitWhileBusy() = object : org.sqlite.BusyHandler() {
        private var since = 0L

        override fun callback(tries: Int): Int {
            val now = System.currentTimeMillis()
            if (tries == 0) since = now
            val vacuuming = runCatching { now - Files.getLastModifiedTime(vacuumMarker).toMillis() < VACUUM_MAX_MS }.getOrDefault(false)
            if (now - since >= busyTimeoutMs && !vacuuming) return 0
            Thread.sleep(minOf(tries + 1L, BUSY_SLEEP_MS))
            return 1
        }
    }

    companion object {
        /** How long a write waits for a locked database, unless a vacuum holds it ([Store.vacuum]). */
        const val BUSY_TIMEOUT_MS = 10_000L
        /** Default bounded pool size for concurrent WAL read-only connections per process. */
        const val DEFAULT_READ_POOL_SIZE = 8
        private const val BUSY_SLEEP_MS = 20L
        private const val SQLITE_BUSY = 5

        /** Stale threshold for an un-heartbeated vacuum marker left behind by a crashed process. */
        private const val VACUUM_MAX_MS = 5 * 60_000L

        /** What a checkpointed write-ahead log is cut back to. */
        private const val WAL_LIMIT_BYTES = 64L shl 20
    }
}

/**
 * One open transaction or snapshot, as the code outside the store sees it: statements to run in it, and nothing that
 * could commit, roll back, close or reconfigure the connection under the store's feet.
 */
class Tx internal constructor(private val connection: Connection) {
    /** Run [sql] with [values] bound in order; how many rows it changed. */
    fun sqlUpdate(sql: String, vararg values: Any?): Int = connection.sqlUpdate(sql, *values)

    /** The rows [sql] with [values] bound in order returns, each read by [map]. */
    fun <T> sqlRows(sql: String, vararg values: Any?, map: (ResultSet) -> T): List<T> = connection.sqlRows(sql, *values, map = map)

    /** Run the INSERT [sql] with [values] bound in order; the row id it generated. */
    fun sqlInsert(sql: String, vararg values: Any?): Long = connection.sqlInsert(sql, *values)
}

/** Run the INSERT [sql] with [values] bound in order; the row id it generated. */
internal fun Connection.sqlInsert(sql: String, vararg values: Any?): Long = timed(sql) {
    prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).use { s ->
        s.bind(values)
        s.executeUpdate()
        s.generatedKeys.use { keys -> keys.next(); keys.getLong(1) }
    }
}

/** Run [sql] with [values] bound in order; how many rows it changed. */
internal fun Connection.sqlUpdate(sql: String, vararg values: Any?): Int = timed(sql) {
    prepareStatement(sql).use { s -> s.bind(values); s.executeUpdate() }
}

/** The rows [sql] with [values] bound in order returns, each read by [map]. */
internal fun <T> Connection.sqlRows(sql: String, vararg values: Any?, map: (ResultSet) -> T): List<T> = timed(sql) {
    prepareStatement(sql).use { s -> s.bind(values); s.rows(map) }
}

/** Run [sql] once for each of [rows], its values bound in order, as one batch of one prepared statement. */
internal fun Connection.sqlBatch(sql: String, rows: Iterable<List<Any?>>) {
    timed(sql) {
        prepareStatement(sql).use { s ->
            for (row in rows) {
                row.forEachIndexed { i, value -> s.setObject(i + 1, value) }
                s.addBatch()
            }
            s.executeBatch()
        }
    }
}

/**
 * Run [block] with [sql] prepared once, for a loop that runs it for many keys without preparing it again for each;
 * each run is timed on its own ([Prepared]).
 */
internal fun <R> Connection.sqlPrepared(sql: String, block: (Prepared) -> R): R =
    prepareStatement(sql).use { block(Prepared(sql, it)) }

/** One statement [sqlPrepared] prepared, run as often as needed, each run reported as [timed] reports one. */
internal class Prepared(private val sql: String, private val statement: PreparedStatement) {
    /** The rows the statement with [values] bound in order returns, each read by [map]. */
    fun <T> rows(vararg values: Any?, map: (ResultSet) -> T): List<T> = timed(sql) { statement.bind(values); statement.rows(map) }

    /** Run the statement with [values] bound in order; how many rows it changed. */
    fun update(vararg values: Any?): Int = timed(sql) { statement.bind(values); statement.executeUpdate() }
}

private fun PreparedStatement.bind(values: Array<out Any?>) = values.forEachIndexed { i, value -> setObject(i + 1, value) }

private fun <T> PreparedStatement.rows(map: (ResultSet) -> T): List<T> =
    executeQuery().use { r -> buildList { while (r.next()) add(map(r)) } }

/** Longest a statement, rows read included, may take before it is reported; at the lab's scale none should come close. */
internal const val SLOW_QUERY_MS = 100L

/** Run [block], reporting [sql] (never its values: they can carry tokens) when it takes over [SLOW_QUERY_MS]. */
internal inline fun <T> timed(sql: String, block: () -> T): T {
    val started = System.nanoTime()
    try {
        return block()
    } finally {
        val ms = (System.nanoTime() - started) / 1_000_000
        if (ms > SLOW_QUERY_MS) System.err.println("slow query: ${ms}ms ${sql.replace(Regex("\\s+"), " ").trim().take(240)}")
    }
}

/** The names of [table]'s columns. */
internal fun Statement.columns(table: String): Set<String> =
    executeQuery("PRAGMA table_info($table)").use { r -> buildSet { while (r.next()) add(r.getString("name")) } }
