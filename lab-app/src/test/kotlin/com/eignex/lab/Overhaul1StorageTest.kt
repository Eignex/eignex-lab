package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class Overhaul1StorageTest {
    private val root = testDir("overhaul1-storage")

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun `pooled WAL readers execute concurrently and support nested reads without deadlock`() {
        val db = Database(root.resolve("pool.db"), readPoolSize = 4)
        try {
            db.write { it.sqlUpdate("CREATE TABLE items (id INTEGER PRIMARY KEY)") }
            db.write { it.sqlUpdate("INSERT INTO items (id) VALUES (1), (2), (3)") }

            // Four readers meet at a barrier inside db.read; a single reader lock would deadlock here.
            val barrier = CyclicBarrier(4)
            val executor = Executors.newFixedThreadPool(4)
            try {
                val futures = (1..4).map {
                    executor.submit<Int> {
                        db.read { conn ->
                            barrier.await(5, TimeUnit.SECONDS)
                            conn.sqlRows("SELECT COUNT(*) FROM items") { r -> r.getInt(1) }.single()
                        }
                    }
                }
                for (future in futures) assertEquals(3, future.get(10, TimeUnit.SECONDS))
            } finally {
                executor.shutdownNow()
            }

            // Nested reads on a pool of size 1 must reuse the thread's borrowed connection.
            Database(root.resolve("single.db"), readPoolSize = 1).use { single ->
                single.write { it.sqlUpdate("CREATE TABLE t (x INT)") }
                val value = single.read {
                    single.read { conn -> conn.sqlRows("SELECT 42") { it.getInt(1) }.single() }
                }
                assertEquals(42, value)
                single.checkpointPassive()
            }
        } finally {
            db.close()
        }
    }

    @Test fun `pooled WAL reader is evicted and replaced when rollback fails`() {
        Database(root.resolve("evict.db"), readPoolSize = 1).use { db ->
            db.write { it.sqlUpdate("CREATE TABLE items (id INTEGER PRIMARY KEY)") }
            db.write { it.sqlUpdate("INSERT INTO items (id) VALUES (42)") }

            // Hold the single pool slot on one thread, let a second thread block in borrowReader, then break the
            // borrowed connection so ROLLBACK throws; the reader must be evicted and the waiter must open a fresh one.
            val borrowed = CountDownLatch(1)
            val release = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val first = executor.submit<Unit> {
                    db.read { conn ->
                        borrowed.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        conn.close()
                    }
                }
                assertTrue(borrowed.await(5, TimeUnit.SECONDS))
                val waiter = executor.submit<Int> {
                    db.read { conn -> conn.sqlRows("SELECT id FROM items") { it.getInt(1) }.single() }
                }
                // Give the waiter a moment to enter borrowReader before discarding the sole reader.
                Thread.sleep(50)
                release.countDown()
                first.get(5, TimeUnit.SECONDS)
                assertEquals(42, waiter.get(5, TimeUnit.SECONDS))
            } finally {
                executor.shutdownNow()
            }

            // Leaving the reader outside a transaction (so ROLLBACK throws) must also evict it without poisoning the pool.
            db.read { conn -> conn.createStatement().use { it.execute("COMMIT") } }
            assertEquals(42, db.read { conn -> conn.sqlRows("SELECT id FROM items") { it.getInt(1) }.single() })
        }
    }

    @Test fun `read-only repository methods do not block behind the store writer lock`() {
        val store = Store(root.resolve("nonblocking.db"))
        val spec = ExperimentSpec("read-isolation")
        val jobId = store.create("read-isolation", "main", emptyList(), experiment = spec)
        val target = NomadQueueTarget(NomadBatchJob("native", NomadPlatform.MAC, "native", NomadCpuCapacity(8000, 8),
            ResourceBudget(8000, 8192), listOf("/releases/fixture/bin/eignex-lab", "worker")), setOf("arch:arm64"))
        val queueSettings = NomadQueueSettings("rel", "http://127.0.0.1:8091", listOf(target))
        store.execution.queueRecipe(jobId, queueSettings)
        val provJson = """{"compiler":"kotlinc"}"""
        val provSha = sha256Hex(provJson)
        store.plans.putProvenance(provSha, provJson)

        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            synchronized(store) {
                locked.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }.apply { start() }
        try {
            assertTrue(locked.await(5, TimeUnit.SECONDS))
            val reader = Executors.newSingleThreadExecutor()
            try {
                reader.submit {
                    assertEquals(emptyList(), store.references.coverage())
                    assertNull(store.references.stamp())
                    assertEquals(emptyMap(), store.references.features(listOf(ProblemKey("c", "p"))))
                    assertTrue(store.plans.hasProvenance(provSha))
                    assertNotNull(store.plans.provenanceOf(provSha))
                    assertNull(store.plans.caseRecordText(jobId, 0))
                    assertNotNull(store.maintenance.compaction())
                    assertTrue(store.maintenance.database().pageSize > 0)
                    assertEquals(emptyList(), store.execution.intents())
                    assertEquals(0L to 0L, store.execution.nativeReservation())
                    assertEquals(queueSettings, store.execution.queueRecipe(jobId, queueSettings))
                }.get(5, TimeUnit.SECONDS)
            } finally {
                reader.shutdownNow()
            }
        } finally {
            release.countDown()
            holder.join(5_000)
        }
    }

    @Test fun `schema 31 indexes trend point invalidation and clears schedule last_job on delete`() {
        val store = Store(root.resolve("schema31.db"))
        val spec = ExperimentSpec("sweep")
        val sched = store.schedules.create("sweep", "main", spec, 3600)
        val job1 = store.create("sweep", "main", emptyList(), experiment = spec)
        val job2 = store.create("sweep", "main", emptyList(), experiment = spec)
        store.schedules.ran(sched, "a".repeat(40), job1)
        store.finish(job1, Status.DONE)
        store.finish(job2, Status.DONE)

        val p1 = ProblemKey("sat", "p1")
        val p2 = ProblemKey("sat", "p2")
        store.trendPoints.save(job1, StoredTrendPoint("v1", null, 1L, "run1", setOf(p1)))
        store.trendPoints.save(job2, StoredTrendPoint("v1", null, 1L, "run2", setOf(p2)))

        // Updating features for p1 invalidates only job1 via trend_point_problems.
        store.references.putFeatures(listOf(ProblemFeatures("sat", "p1", listOf("t1"), null, null)))
        assertNull(store.trendPoints.load(listOf(job1))[job1])
        assertNotNull(store.trendPoints.load(listOf(job2))[job2])

        // Active hold blocks deleteJob when respectHolds = true.
        val hold = store.holds.take(job1, 60_000L)
        assertFalse(store.deleteJob(job1, respectHolds = true))
        assertTrue(store.holds.release(job1, hold.id))
        assertTrue(store.deleteJob(job1, respectHolds = true))
        // Deleting job1 clears schedules.last_job so job1 is no longer referenced.
        assertFalse(store.isJobReferenced(job1))
        assertNull(store.schedules.all().single { it.id == sched }.lastJob)
    }

    @Test fun `result journal ignores macOS metadata files and recovers cleanly when cap is reduced`() {
        val journalDir = Files.createDirectories(root.resolve("journal"))
        val externalDir = root.resolve("external")
        val external = LocalArtifactStore(externalDir)
        val data = ByteArray(16 * 1024) { (it % 251).toByte() }
        val sha = sha256Hex(data)

        ResultJournal(journalDir, external, maxBytes = 64L * 1024, start = false).use { j ->
            j.putAll(1L, mapOf(sha to data))
        }
        // Stray macOS Finder / AppleDouble metadata files must not break recovery.
        Files.writeString(journalDir.resolve(".DS_Store"), "finder")
        Files.writeString(journalDir.resolve("._1-pack.zip"), "appledouble")

        // Reopen with a smaller cap than the already-recovered pending batch (24 KiB < 8 KiB base + ~20 KiB batch).
        ResultJournal(journalDir, external, maxBytes = 24L * 1024, start = false).use { recovered ->
            assertFalse(recovered.allowsNewSolve(), "recovered over-cap journal must hold new solve admission")
            assertTrue(recovered.drainOne())
            assertTrue(recovered.allowsNewSolve())
        }
    }
}
