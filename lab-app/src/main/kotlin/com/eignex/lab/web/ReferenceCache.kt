package com.eignex.lab.web

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*

/** Reference catalog coverage and conflicts, refreshed after the stored reference rows change. */
internal class ReferenceCache(private val store: Store) : AutoCloseable {
    private class Kept(val version: Long?, val value: Tables)

    private class Tables(val coverage: List<ReferenceCoverage>, val conflicts: List<Disagreement>)

    @Volatile private var tables: Kept? = null

    private val refreshing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val background = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "reference-refresh").apply { isDaemon = true }
    }

    private fun version() = store.references.stamp()

    private fun later(key: String, work: () -> Unit) {
        if (!refreshing.add(key)) return
        background.execute {
            try {
                work()
            } catch (e: Exception) {
                println("reference refresh of $key failed: ${e.message}")
            } finally {
                refreshing.remove(key)
            }
        }
    }

    private fun computeTables(version: Long?) = Kept(version, Tables(store.references.coverage(), store.references.conflicts())).also { tables = it }

    /** The tables, served stale while recomputed; computed once, by one caller, when none is kept yet. */
    private fun tables(): Tables {
        val version = version()
        val kept = tables ?: synchronized(cold) { tables ?: computeTables(version) }
        if (kept.version != version) later("tables") { computeTables(version()) }
        return kept.value
    }

    private val cold = Any()

    fun coverage(): List<ReferenceCoverage> = tables().coverage

    fun conflicts(): List<Disagreement> = tables().conflicts

    /** The default page's reads, computed before anyone asks so the first load after a restart is quick too. */
    fun warm() = later("warm") {
        computeTables(version())
    }

    /** Stop the background recomputes; one under way is interrupted. */
    override fun close() {
        background.shutdownNow()
    }
}
