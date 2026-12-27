package com.eignex.lab

import com.eignex.lab.util.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.execution.*
import com.eignex.lab.worker.*
import com.eignex.lab.nomad.*
import com.eignex.lab.web.*
import com.eignex.lab.cli.*

import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchemaTest {
    private fun file() = testDir("lab").resolve("lab.db")
    private fun version(file: java.nio.file.Path) = DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
        c.createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { r -> r.next(); r.getInt(1) } }
    }

    @Test
    fun `processes opening one database together apply each step once`() {
        val file = file()
        val start = CountDownLatch(1)
        val failures = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val openers = List(4) { thread { start.await(); runCatching { Store(file) }.onFailure(failures::add) } }
        start.countDown()
        openers.forEach { it.join() }

        assertEquals(emptyList(), failures)
        assertEquals(Schema.version, version(file))
    }

    /** A database as a release at the squashed baseline left it: `schema-21.sql` and version 21. */
    private fun baseline21(file: java.nio.file.Path) {
        val text = requireNotNull(Schema::class.java.getResourceAsStream("schema-21.sql")).bufferedReader().use { it.readText() }
        val statements = text.lines().filterNot { it.startsWith("--") }.joinToString("\n")
            .split(Regex("\n(?=CREATE |INSERT )")).map { it.trim() }.filter { it.isNotEmpty() }
        DriverManager.getConnection("jdbc:sqlite:$file").use { c -> c.createStatement().use { s ->
            statements.forEach(s::execute); s.execute("PRAGMA user_version = 21")
        } }
    }

    private fun activeAttempt(file: java.nio.file.Path, iteration: String, claim: String?) =
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.prepareStatement("INSERT INTO iteration_attempts (job_id, iteration_id, generation, session_id, allocation_id, token_hash, lease_until, state, indices, started_at" +
                (if (claim == null) "" else ", claim_id") + ") VALUES (1, ?, 1, 's', 'a', 'h', 9, 'executing', '[]', 0" + (if (claim == null) "" else ", ?") + ")").use { p ->
                p.setString(1, iteration); if (claim != null) p.setString(2, claim); p.executeUpdate()
            }
        }

    @Test
    fun `step 22 keeps a session's running attempt and lets named claims run side by side`() {
        val file = file()
        baseline21(file)
        activeAttempt(file, "0:none:0", null)
        assertFailsWith<SQLException> { activeAttempt(file, "1:none:0", null) }
        Store(file)
        assertEquals(Schema.version, version(file))
        DriverManager.getConnection("jdbc:sqlite:$file").use { c -> c.createStatement().use { s ->
            s.executeQuery("SELECT iteration_id, state, claim_id FROM iteration_attempts").use { r ->
                assertTrue(r.next()); assertEquals("0:none:0", r.getString(1)); assertEquals("executing", r.getString(2)); assertEquals(null, r.getString(3))
            }
        } }
        // An unnamed attempt is still its session's only one; named ones are one per name.
        assertFailsWith<SQLException> { activeAttempt(file, "1:none:0", null) }
        activeAttempt(file, "1:none:0", "a".repeat(32))
        activeAttempt(file, "2:none:0", "b".repeat(32))
        assertFailsWith<SQLException> { activeAttempt(file, "3:none:0", "b".repeat(32)) }
    }

    @Test
    fun `problem history migration indexes both collection and declared bench identity`() {
        val file = file()
        baseline21(file)
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { s ->
                s.executeUpdate("""INSERT INTO problems VALUES
                    (1, 0, '{"collection":"c","problem":"legacy"}'),
                    (2, 0, '{"collection":"c","problem":"adapter-id","benchCase":{"attributes":{"problem":"declared"}}}'),
                    (3, 0, '{"collection":"other","problem":"declared"}')""")
            }
        }
        Store(file)
        DriverManager.getConnection("jdbc:sqlite:$file").use { c -> c.createStatement().use { s ->
            for ((problem, job) in listOf("legacy" to 1, "declared" to 2)) {
                val query = """SELECT job_id FROM problems p WHERE json_extract(p.problem, '$.collection') = 'c'
                    AND COALESCE(json_extract(p.problem, '$.benchCase.attributes.problem'), json_extract(p.problem, '$.problem')) = '$problem'"""
                val plan = s.executeQuery("EXPLAIN QUERY PLAN $query").use { r ->
                    generateSequence { if (r.next()) r.getString("detail") else null }.joinToString(" ")
                }
                assertTrue("INDEX problems_identity (<expr>=? AND <expr>=?)" in plan, plan)
                s.executeQuery(query).use { r ->
                    assertTrue(r.next()); assertEquals(job, r.getInt(1)); assertTrue(!r.next())
                }
            }
        } }
    }

    @Test
    fun `a database older than the squashed baseline is refused, not half upgraded`() {
        val file = file()
        Store(file)
        DriverManager.getConnection("jdbc:sqlite:$file").use { it.createStatement().use { s -> s.execute("PRAGMA user_version = 20") } }
        assertFailsWith<IllegalStateException> { Store(file) }
        assertEquals(20, version(file))
    }

    @Test
    fun `the database refuses a job state the lab cannot be in`() {
        val file = file()
        val store = Store(file)
        val id = store.create("e", "main", emptyList(), experiment = ExperimentSpec("e"))
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            assertFailsWith<SQLException> { c.createStatement().execute("UPDATE jobs SET status = 'DONE' WHERE id = $id") }
            assertFailsWith<SQLException> { c.createStatement().execute("UPDATE jobs SET finished_at = 5 WHERE id = $id") }
            assertFailsWith<SQLException> { c.createStatement().execute("UPDATE jobs SET status = 'LOST' WHERE id = $id") }
        }
        assertEquals(1, store.finish(id, Status.DONE))
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            assertFailsWith<SQLException> { c.createStatement().execute("UPDATE jobs SET paused = 1 WHERE id = $id") }
        }
    }

    @Test
    fun `a job's status moves only as its lifecycle allows`() {
        val file = file()
        val store = Store(file)
        val done = store.create("done", "main", emptyList(), experiment = ExperimentSpec("done"))
        store.finish(done, Status.DONE)
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            assertFailsWith<SQLException> { c.createStatement().execute("UPDATE jobs SET status = 'CANCELLED' WHERE id = $done") }
            assertFailsWith<SQLException> {
                c.createStatement().execute("UPDATE jobs SET status = 'QUEUED', finished_at = NULL WHERE id = $done")
            }
        }
    }

    @Test
    fun `a command's status moves only as its lifecycle allows`() {
        val file = file()
        val store = Store(file)
        val id = store.create("e", "main", listOf("true" to 1L, "true" to 1L), experiment = ExperimentSpec("e"))
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().execute("UPDATE commands SET status = 'CANCELLED' WHERE job_id = $id AND idx = 0")
            c.createStatement().execute("UPDATE commands SET status = 'DONE' WHERE job_id = $id AND idx = 1")
            assertFailsWith<SQLException> { c.createStatement().execute("UPDATE commands SET status = 'DONE' WHERE job_id = $id AND idx = 0") }
            assertFailsWith<SQLException> { c.createStatement().execute("UPDATE commands SET status = 'RUNNING' WHERE job_id = $id AND idx = 1") }
            c.createStatement().execute("UPDATE commands SET status = 'QUEUED' WHERE job_id = $id")
        }
    }

    @Test
    fun `deleting a job deletes everything recorded for it`() {
        val store = Store(file())
        val id = store.create("e", "main", listOf("true" to 1L), experiment = ExperimentSpec("e"))
        store.holds.take(id, 60_000)
        store.finish(id, Status.DONE)

        assertTrue(store.deleteJob(id))
        store.executionTransaction { db ->
            for (table in Schema.JOB_TABLES) {
                assertEquals(0, db.sqlRows("SELECT COUNT(*) FROM $table WHERE job_id = ?", id) { it.getInt(1) }.single(), table)
            }
        }
    }

    @Test
    fun `step 25 migrates session width columns, stored specs, manifests, holds, and clears trend cache`() {
        val file = file()
        baseline21(file)
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { s ->
                s.execute("ALTER TABLE iteration_attempts ADD COLUMN claim_id TEXT")
                s.execute("DROP INDEX active_session_iteration")
                s.execute("CREATE UNIQUE INDEX active_session_claim ON iteration_attempts (session_id, COALESCE(claim_id, '')) WHERE state IN ('claimed', 'preparing', 'executing', 'uploading')")
                s.execute("DROP INDEX problems_identity")
                s.execute("CREATE INDEX problems_identity ON problems (json_extract(problem, '$.collection'), COALESCE(json_extract(problem, '$.benchCase.attributes.problem'), json_extract(problem, '$.problem')))")
                s.execute("ALTER TABLE jobs ADD COLUMN prepared_admission_hold TEXT")
                s.execute("""INSERT INTO jobs (id, name, ref, status, created_at, parallel, priority, paused, experiment, prepared_admission_hold)
                    VALUES (1, 'old-job', 'main', 'QUEUED', 0, 5, 0, 1,
                    '{"name":"old-job","parallel":5,"bench":{"manifest":"bench.json"}}',
                    '{"type":"width","minVcpus":5}')""")
                s.execute("""INSERT INTO schedules (id, name, ref, parallel, priority, interval_sec, experiment)
                    VALUES (1, 'sweep', 'main', 1, 100, 3600,
                    '{"name":"sweep","parallel":1,"bench":{"manifest":"bench.json"}}')""")
                val sha = "a".repeat(40)
                val arm = PlannedArm(Arm("base", emptyMap()), sha)
                val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("bin/bench", "c".repeat(64), 5)),
                    Repositories.DEFAULT, sha, "linux", "amd64", "test")
                val oldSpec = ExperimentSpec("old-job", bench = BenchSpec("bench.json"))
                val m1 = kotlinx.serialization.json.Json.encodeToString(
                    WorkManifest.serializer(),
                    WorkManifest("s1", "r1", oldSpec, listOf(arm), emptyList(), listOf(bundle), ResourceBudget(2000, 4096, 1), preparationTimeoutSec = 60),
                ).replace("\"name\":\"old-job\"", "\"name\":\"old-job\",\"parallel\":5")
                val m2 = kotlinx.serialization.json.Json.encodeToString(
                    WorkManifest.serializer(),
                    WorkManifest("s2", "r1", oldSpec, listOf(arm), emptyList(), listOf(bundle), ResourceBudget(5000, 4096, 4), preparationTimeoutSec = 60),
                ).replace("\"name\":\"old-job\"", "\"name\":\"old-job\",\"parallel\":5")
                s.execute("""INSERT INTO execution_sessions (id, job_id, generation, execution_class, release, budget, nomad_job_id, desired, token_hash, created_at, manifest)
                    VALUES ('s1', 1, 1, 'prepare', 'r1', '{"cpuMillis":2000,"memoryMiB":4096,"parallel":1}', 'nomad-1', 'stop', 'tok', 0, '$m1')""")
                s.execute("""INSERT INTO execution_sessions (id, job_id, generation, execution_class, release, budget, nomad_job_id, desired, token_hash, created_at)
                    VALUES ('s2', 1, 1, 'solve', 'r1', '{"cpuMillis":5000,"memoryMiB":4096,"parallel":4}', 'nomad-2', 'stop', 'tok', 0)""")
                s.execute("""INSERT INTO execution_manifests (session_id, manifest)
                    VALUES ('s2', '$m2')""")
                s.execute("""INSERT INTO trend_points (job_id, version, reference_stamp, computed_at, run, problems)
                    VALUES (1, 'v1', NULL, 0, NULL, '[]')""")
                s.execute("PRAGMA user_version = 24")
            }
        }

        val store = Store(file)
        assertEquals(Schema.version, version(file))

        val job = store.job(1)!!
        assertEquals("old-job", job.experiment.name)
        assertFalse(job.paused)

        val schedule = store.schedules.all().single()
        assertEquals("sweep", schedule.experiment.name)

        assertEquals("old-job", store.execution.manifest("s1").experiment.name)
        assertEquals("old-job", store.execution.manifest("s2").experiment.name)
        assertTrue(store.trendPoints.load(listOf(1)).isEmpty())
    }

    @Test
    fun `step 26 and step 33 strip retired confirm and sessionVcpus fields and release admission holds`() {
        val file = file()
        Store(file)
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { s ->
                s.execute("""INSERT INTO jobs (id, name, ref, status, created_at, session_vcpus, priority, paused, error, experiment, prepared_admission_hold)
                    VALUES (1, 'hours-held', 'main', 'RUNNING', 0, 3, 0, 1, 'Nomad admission: 100 cases could take 50 h; run lab resume 1 --confirm',
                    '{"name":"hours-held","confirm":true,"sessionVcpus":3,"bench":{"manifest":"bench.json"}}',
                    '{"type":"hours"}')""")
                s.execute("""INSERT INTO jobs (id, name, ref, status, created_at, session_vcpus, priority, paused, error, experiment, prepared_admission_hold)
                    VALUES (2, 'width-held', 'main', 'RUNNING', 0, 3, 0, 1, 'Nomad admission: needs 5 vCPUs',
                    '{"name":"width-held","confirm":true,"sessionVcpus":3,"bench":{"manifest":"bench.json"}}',
                    '{"type":"width","minSessionVcpus":5}')""")
                s.execute("""INSERT INTO schedules (id, name, ref, session_vcpus, priority, interval_sec, experiment)
                    VALUES (1, 'sweep', 'main', 1, 100, 3600,
                    '{"name":"sweep","confirm":true,"sessionVcpus":1,"bench":{"manifest":"bench.json"}}')""")
                val sha = "a".repeat(40)
                val arm = PlannedArm(Arm("base", emptyMap()), sha)
                val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("bin/bench", "c".repeat(64), 5)),
                    Repositories.DEFAULT, sha, "linux", "amd64", "test")
                val spec = ExperimentSpec("hours-held", bench = BenchSpec("bench.json"))
                val m1 = kotlinx.serialization.json.Json.encodeToString(
                    WorkManifest.serializer(),
                    WorkManifest("s1", "r1", spec, listOf(arm), emptyList(), listOf(bundle), ResourceBudget(2000, 4096, 1), preparationTimeoutSec = 60),
                ).replace("\"name\":\"hours-held\"", "\"name\":\"hours-held\",\"confirm\":true,\"sessionVcpus\":3")
                val m2 = kotlinx.serialization.json.Json.encodeToString(
                    WorkManifest.serializer(),
                    WorkManifest("s2", "r1", spec, listOf(arm), emptyList(), listOf(bundle), ResourceBudget(3000, 4096, 2), preparationTimeoutSec = 60),
                ).replace("\"name\":\"hours-held\"", "\"name\":\"hours-held\",\"confirm\":true,\"sessionVcpus\":3")
                s.execute("""INSERT INTO execution_sessions (id, job_id, generation, execution_class, release, budget, nomad_job_id, desired, token_hash, created_at, manifest)
                    VALUES ('s1', 1, 1, 'prepare', 'r1', '{"cpuMillis":2000,"memoryMiB":4096,"parallel":1}', 'nomad-1', 'stop', 'tok', 0, '$m1')""")
                s.execute("""INSERT INTO execution_sessions (id, job_id, generation, execution_class, release, budget, nomad_job_id, desired, token_hash, created_at)
                    VALUES ('s2', 1, 1, 'solve', 'r1', '{"cpuMillis":3000,"memoryMiB":4096,"parallel":2}', 'nomad-2', 'stop', 'tok', 0)""")
                s.execute("""INSERT INTO execution_manifests (session_id, manifest)
                    VALUES ('s2', '$m2')""")
                s.execute("""INSERT INTO trend_points (job_id, version, reference_stamp, computed_at, run, problems)
                    VALUES (1, 'v1', NULL, 0, NULL, '[]')""")
                s.execute("PRAGMA user_version = 25")
            }
        }

        val store = Store(file)
        assertEquals(Schema.version, version(file))

        val released = store.job(1)!!
        assertFalse(released.paused)
        assertNull(released.error)
        assertEquals("hours-held", released.experiment.name)

        val widthReleased = store.job(2)!!
        assertFalse(widthReleased.paused)
        assertNull(widthReleased.error)
        assertEquals("width-held", widthReleased.experiment.name)

        assertEquals("sweep", store.schedules.all().single().experiment.name)
        assertEquals("hours-held", store.execution.manifest("s1").experiment.name)
        assertEquals("hours-held", store.execution.manifest("s2").experiment.name)
        assertTrue(store.trendPoints.load(listOf(1)).isEmpty())
    }

    @Test
    fun `migration 29 creates hot-path indexes for outbox, cases and commands and activeJobs skips command counts`() {
        val file = file()
        val store = Store(file)
        assertEquals(Schema.version, version(file))
        val indexes = DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index'").use { r ->
                    buildSet { while (r.next()) add(r.getString(1)) }
                }
            }
        }
        assertTrue("outbox_unacknowledged" in indexes)
        assertTrue("cases_problem" in indexes)
        assertTrue("commands_job_status" in indexes)

        val plans = DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { s ->
                listOf(
                    "SELECT * FROM execution_outbox WHERE acknowledged = 0 ORDER BY rowid",
                    "SELECT 1 FROM commands c WHERE c.job_id = 1 AND c.status IN ('DONE', 'FAILED') AND NOT EXISTS (SELECT 1 FROM execution_checks e WHERE e.job_id = c.job_id AND e.idx = c.idx)",
                    "SELECT COUNT(*) FROM commands WHERE job_id = 1 AND status = 'QUEUED' AND host IS NULL",
                ).map { sql ->
                    s.executeQuery("EXPLAIN QUERY PLAN $sql").use { r ->
                        buildList { while (r.next()) add(r.getString("detail")) }.joinToString(" | ")
                    }
                }
            }
        }
        assertTrue("outbox_unacknowledged" in plans[0], plans[0])
        assertTrue("COVERING INDEX commands_job_status" in plans[1], plans[1])
        assertTrue("COVERING INDEX commands_job_status (job_id=? AND status=? AND host=?)" in plans[2], plans[2])

        val id = store.create("e", "main", listOf("true" to 1L, "false" to 1L), experiment = ExperimentSpec("e"))
        val withCounts = store.active(withCommands = false).single { it.id == id }
        val withoutCounts = store.activeJobs().single { it.id == id }
        assertEquals(2, withCounts.total)
        assertEquals(0, withoutCounts.total)
        assertEquals(withCounts.priority, withoutCounts.priority)
        assertEquals(withCounts.experiment, withoutCounts.experiment)
    }

    @Test
    fun `migration 30 adds provenances touched_at and initializes existing rows`() {
        val file = file()
        Store(file) // bring up to latest first, then downgrade provenances to pre-30 shape at user_version 29
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { s ->
                s.execute("DROP TABLE provenances")
                s.execute("CREATE TABLE provenances (sha TEXT PRIMARY KEY, provenance TEXT NOT NULL)")
                s.execute("INSERT INTO provenances (sha, provenance) VALUES ('${"a".repeat(64)}', '{\"vm\":\"v1\"}')")
                s.execute("PRAGMA user_version = 29")
            }
        }
        val before = System.currentTimeMillis()
        Store(file)
        assertEquals(Schema.version, version(file))
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT touched_at FROM provenances WHERE sha = '${"a".repeat(64)}'").use { r ->
                    assertTrue(r.next())
                    assertTrue(r.getLong(1) >= before, "existing provenances should be initialized to migration time")
                }
            }
        }
    }

    @Test
    fun `migration 34 adds results_pruned, maintenance_state, and partial indexes used by maintenance queries`() {
        val file = file()
        val store = Store(file)
        assertEquals(Schema.version, version(file))

        val plans = DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            fun explain(sql: String, vararg args: Any): String = c.prepareStatement("EXPLAIN QUERY PLAN $sql").use { ps ->
                args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
                ps.executeQuery().use { r ->
                    buildList { while (r.next()) add(r.getString("detail")) }.joinToString(" | ")
                }
            }
            listOf(
                explain(ExecutionMaintenance.COMMITTED_PREPARATION_SCAN_SQL, 0L, 10),
                explain(ExecutionMaintenance.COMMITTED_PREPARATION_RESULT_SCAN_SQL, 0L, 500),
                explain(ExecutionMaintenance.COMMITTED_PREPARATION_RECHECK_SQL, 0L),
                explain(
                    """SELECT j.id FROM jobs j
                        WHERE j.status = 'DONE' AND j.finished_at IS NOT NULL AND j.results_pruned < 2 AND j.finished_at < ?
                        ORDER BY j.finished_at ASC LIMIT 1""",
                    1000L,
                ),
            )
        }
        for (i in 0..2) {
            assertTrue("attempt_committed_preparation" in plans[i], plans[i])
            assertFalse("USE TEMP B-TREE FOR ORDER BY" in plans[i], plans[i])
        }
        assertTrue("jobs_done_prunable" in plans[3], plans[3])

        assertFalse(store.executionMaintenance.isBackfillDone(ExecutionMaintenance.SLIM_RESULTS_BACKFILL))
        store.executionMaintenance.markBackfillDone(ExecutionMaintenance.SLIM_RESULTS_BACKFILL)
        assertTrue(Store(file).executionMaintenance.isBackfillDone(ExecutionMaintenance.SLIM_RESULTS_BACKFILL))
    }

    @Test
    fun `a write inside a write joins it, and a read sees one committed snapshot`() {
        val store = Store(file())
        val id = store.create("e", "main", listOf("true" to 1L), experiment = ExperimentSpec("e"))
        assertFailsWith<IllegalStateException> {
            store.executionTransaction { db ->
                db.sqlUpdate("UPDATE jobs SET priority = 9 WHERE id = ?", id)
                store.executionTransaction { inner -> inner.sqlUpdate("UPDATE jobs SET paused = 1 WHERE id = ?", id) }
                error("abort both")
            }
        }
        val job = store.job(id)!!
        assertEquals(0 to false, job.priority to job.paused)
        assertEquals(1, store.reading { store.job(id)!!.commands.size })
    }
}
