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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StoreTest {
    private fun store() = Store(testDir("lab").resolve("lab.db"))

    @Test
    fun `source classification updates invalidate only dependent trend points`() {
        val store = store()
        val source = ProblemKey("smtlib-qf_abv", "family/array")
        val other = ProblemKey("other", "family/array")
        val point = StoredTrendPoint("fixture", null, 1, null, setOf(source))
        store.trendPoints.save(1, point)
        store.trendPoints.save(2, point.copy(problems = setOf(other)))

        store.references.putFeatures(listOf(ProblemFeatures(source.collection, source.problem, listOf("arrays", "bitvectors"))))

        assertEquals(setOf(2L), store.trendPoints.load(listOf(1, 2)).keys)
    }

    @Test
    fun `scheduled runs update changed problem features globally without letting older runs from any schedule revert them`() {
        val store = store()
        val key = ProblemKey("miplib2017", "beavma")
        fun problemWith(themes: String, logic: String) = BenchRuns.problem(
            com.eignex.lab.bench.BenchCase(
                "miplib2017/beavma/default/1/0",
                attributes = mapOf(
                    "suite" to "miplib2017", "collection" to "miplib2017", "problem" to "beavma",
                    "themes" to themes, "structure" to "arithmetic", "logic" to logic,
                ),
            ),
        )
        val spec = ExperimentSpec("sweep", bench = BenchSpec("bench.json"))
        val scheduleAOldId = store.create("sweep-a@old", "old", emptyList(), experiment = spec, origin = JobOrigin.Scheduled("sweep-a"))
        val scheduleBNewId = store.create("sweep-b@new", "new", emptyList(), experiment = spec, origin = JobOrigin.Scheduled("sweep-b"))
        val scheduleBNextId = store.create("sweep-b@next", "next", emptyList(), experiment = spec, origin = JobOrigin.Scheduled("sweep-b"))
        store.references.putFeatures(listOf(ProblemFeatures("miplib2017", "beavma", listOf("linear-real", "mip"), "arithmetic", "MIP")))
        store.trendPoints.save(scheduleAOldId, StoredTrendPoint("fixture", null, 1, null, setOf(key)))
        val revBefore = store.references.featureRevision()

        recordScheduledFeatures(store, store.job(scheduleBNewId)!!, listOf(problemWith("mip", "MIP")))

        val revAfterUpdate = store.references.featureRevision()
        assertEquals(listOf("mip"), store.references.features(listOf(key))[key]?.themes)
        assertTrue(revAfterUpdate > revBefore)
        assertTrue(store.trendPoints.load(listOf(scheduleAOldId)).isEmpty())

        // An unchanged newer run advances provenance without bumping the revision or invalidating trend points.
        store.trendPoints.save(scheduleBNewId, StoredTrendPoint("fixture", null, 1, null, setOf(key)))
        recordScheduledFeatures(store, store.job(scheduleBNextId)!!, listOf(problemWith("mip", "MIP")))
        assertEquals(revAfterUpdate, store.references.featureRevision())
        assertEquals(setOf(scheduleBNewId), store.trendPoints.load(listOf(scheduleBNewId)).keys)

        // An older run from another schedule must not revert the newer classification.
        recordScheduledFeatures(store, store.job(scheduleAOldId)!!, listOf(problemWith("linear-real,mip", "MIP")))

        assertEquals(listOf("mip"), store.references.features(listOf(key))[key]?.themes)
        assertEquals(revAfterUpdate, store.references.featureRevision())
    }

    @Test
    fun `activity guards ignore paused work without decoding recipes or commands`() {
        val file = testDir("activity-store").resolve("lab.db")
        val store = Store(file)
        val first = store.create("first", "main", listOf("true" to 10L), experiment = ExperimentSpec("first"))
        val second = store.create("second", "main", emptyList(), experiment = ExperimentSpec("second"))
        store.startForTest()
        DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("UPDATE jobs SET experiment = 'invalid json'")
                for (query in listOf("SELECT id FROM jobs WHERE status IN ('QUEUED', 'RUNNING')",
                    "SELECT 1 FROM jobs WHERE status IN ('QUEUED', 'RUNNING') AND paused = 0 AND cancel_requested = 0 LIMIT 1")) {
                    val plan = statement.executeQuery("EXPLAIN QUERY PLAN $query").use { rows ->
                        generateSequence { if (rows.next()) rows.getString("detail") else null }.toList().joinToString(" ")
                    }
                    assertTrue("COVERING INDEX jobs_activity" in plan, plan)
                }
            }
        }
        assertEquals(setOf(first, second), store.activeJobIds())
        assertTrue(store.hasActiveWork())
        store.setPaused(first, true)
        store.setPaused(second, true)
        assertFalse(store.hasActiveWork())
        assertEquals(setOf(first, second), store.activeJobIds())
        store.setPaused(second, false)
        assertTrue(store.hasActiveWork())
        DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
            connection.createStatement().use { it.executeUpdate("UPDATE jobs SET cancel_requested = 1 WHERE id = $second") }
        }
        assertFalse(store.hasActiveWork())
    }

    @Test
    fun `hasLocalActiveWork ignores cloud-only jobs and detects local jobs and native sessions`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val cloud = store.create("cloud", "main", emptyList(), experiment = ExperimentSpec("cloud", host = Experiments.AWS_HOST))
        assertTrue(store.hasActiveWork())
        assertFalse(store.hasLocalActiveWork())

        val auto = store.create("auto", "main", emptyList(), experiment = ExperimentSpec("auto", host = Experiments.AUTO_HOST))
        assertFalse(store.hasLocalActiveWork())
        store.execution.createSession("native-s", auto, ExecutionClass.SOLVE, "r1", ResourceBudget(1000, 1024),
            "t".repeat(32), "{}", 1000)
        DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("UPDATE execution_sessions SET cpu_enforcement = '${CpuEnforcement.ADVISORY_NATIVE.stored}' WHERE id = 'native-s'")
            }
        }
        assertTrue(store.hasLocalActiveWork())
        store.execution.loseSession("native-s", "done")
        assertFalse(store.hasLocalActiveWork())

        val local = store.create("local", "main", emptyList(), experiment = ExperimentSpec("local", host = Experiments.LAB_HOST))
        assertTrue(store.hasLocalActiveWork())
        store.setPaused(local, true)
        assertFalse(store.hasLocalActiveWork())
        assertEquals(setOf(cloud, auto, local), store.referencedJobIds())
        assertTrue(store.isJobReferenced(cloud))
        assertFalse(store.isJobReferenced(999999L))
    }

    @Test
    fun `queue and estimate reads complete while the writer lock is held`() {
        val store = store()
        val id = store.create("queued", "main", listOf("true" to 10L), experiment = ExperimentSpec("queued"))
        val scheduleId = store.schedules.create("sweep", "main", ExperimentSpec("sweep"), 120)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = thread {
            synchronized(store) {
                entered.countDown()
                release.await()
            }
        }
        val reader = Executors.newSingleThreadExecutor()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val (reads, schedules) = reader.submit<Pair<List<List<Job>>, List<Schedule>>> {
                assertTrue(store.jobExists(id))
                assertFalse(store.jobExists(Long.MAX_VALUE))
                assertEquals(Status.QUEUED, store.jobStatus(id))
                assertEquals(null, store.jobStatus(Long.MAX_VALUE))
                listOf(store.active(), store.active(withCommands = false), store.jobsByIds(listOf(id))) to store.schedules.all()
            }.get(2, TimeUnit.SECONDS)
            assertEquals(listOf(scheduleId), schedules.map { it.id })
            assertEquals(listOf(id), reads[0].map { it.id })
            assertEquals(1, reads[0].single().commands.size)
            for (jobs in reads.drop(1)) {
                assertEquals(listOf(id), jobs.map { it.id })
                assertTrue(jobs.single().commands.isEmpty())
                assertEquals(CommandCounts(1, 0, 0, 0), jobs.single().counts)
            }
        } finally {
            release.countDown()
            writer.join()
            reader.shutdownNow()
        }
    }

    @Test
    fun `each case says where it ran, one run before the lab recorded that reading as its job's host`() {
        val store = store()
        fun job(host: HostPlacement): Long {
            val spec = ExperimentSpec("e", listOf(mapOf("suite" to "s")), host = host)
            val id = store.create("e", "main", emptyList(), experiment = spec)
            store.plan(id, listOf(PlannedArm(Arm("a", emptyMap()), "sha")), listOf(Problem("s", "p")), Experiments.cases(1, 1, listOf(1, 2, 3)),
                List(3) { "true" to 1L })
            return id
        }
        val local = job(Experiments.LAB_HOST)
        val cloud = job(Experiments.AWS_HOST)
        for (id in listOf(local, cloud)) {
            store.commandStarted(id, 0)
            store.commandFinished(id, 0, 0)
            store.commandStarted(id, 1, "i-7", "echo rendered")
        }

        val node = RecordedHost.Node("i-7")
        assertEquals(listOf(RecordedHost.Local, node, null), store.plans.cases(local).map { it.host })
        assertEquals(listOf(RecordedHost.UnknownCloud, node, null), store.plans.cases(cloud).map { it.host })
        assertEquals(listOf(null, node, null), store.job(local)!!.commands.map { it.host })
        assertEquals("echo rendered", store.job(local)!!.commands[1].cmd)
    }

    @Test
    fun `each case carries its native stdout files with their hashes, read from the job directory`() {
        val store = store()
        val dir = testDir("job")
        val id = store.create("e", "main", emptyList(), experiment = ExperimentSpec("e", listOf(mapOf("suite" to "s"))))
        store.plan(id, listOf(PlannedArm(Arm("a", emptyMap()), "sha")), listOf(Problem("s", "p")), Experiments.cases(1, 1, listOf(1, 2)),
            List(2) { "true" to 1L })
        dir.resolve("cases/0/profile-x").toFile().mkdirs()
        dir.resolve("cases/0/p_1.out").toFile().writeText("sat\n")
        dir.resolve("cases/0/p_1.json").toFile().writeText("{}")
        dir.resolve("cases/0/profile-x/cli.out").toFile().writeText("not the solver's")

        store.caseStdout(id, 0, CaseFile.stdout(dir, 0))
        store.caseStdout(id, 1, CaseFile.stdout(dir, 1))

        val expected = CaseFile("cases/0/p_1.out", 4, "d9dbf94b05b8314af9ca7f2034e92685c33447917605a7243b1099c693a12e5e")
        assertEquals(listOf(listOf(expected), emptyList()), store.plans.cases(id).map { it.stdout })
        assertTrue("\"sha256\":\"${expected.sha256}\"" in
            io.ktor.serialization.kotlinx.json.DefaultJson.encodeToString(CaseResult.serializer(), store.plans.cases(id)[0]))
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `each case records whether the lab ran its CLI with debug on`() {
        val store = store()
        val spec = ExperimentSpec("e", listOf(mapOf("suite" to "s")), grid = mapOf("debug" to listOf("true", "false")))
        val id = store.create("e", "main", emptyList(), experiment = spec)
        val arms = Experiments.arms(spec) + Arm("default", emptyMap())
        store.plan(id, arms.map { PlannedArm(it, "sha") }, listOf(Problem("s", "p")), Experiments.cases(1, 3, emptyList()),
            List(3) { "true" to 1L })

        assertEquals(mapOf("debug=true" to true, "debug=false" to false, "default" to true), store.plans.cases(id).associate { it.arm to it.labDebug })
        assertTrue("\"labDebug\":false" in io.ktor.serialization.kotlinx.json.DefaultJson.encodeToString(CaseResult.serializer(), store.plans.cases(id).single { it.arm == "debug=false" }))
    }

    @Test
    fun `repository arms report their actual recording and debug policies independently`() {
        val store = store()
        val spec = ExperimentSpec("bench", bench = BenchSpec("bench.json"), configs = listOf(mapOf("label" to "plain"), mapOf("label" to "recorded")))
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        store.plan(id, Experiments.arms(spec).map { PlannedArm(it, "sha") }, listOf(Problem("bench", "p")), Experiments.cases(1, 2, emptyList()), List(2) { "true" to 1L })
        store.caseRecord(id, 0, """{"stats":{"labMeasurement":"jfr","labDebug":"false"}}""")
        store.caseRecord(id, 1, """{"stats":{"labMeasurement":"compilation+log","labDebug":"true"}}""")

        for (cases in listOf(store.plans.cases(id), store.plans.scoringCases(id))) {
            assertEquals(listOf(false, true), cases.map { it.instrumented })
            assertEquals(listOf(false, true), cases.map { it.labDebug })
        }
    }

    @Test
    fun `a cancel from a second process lands while the other one keeps writing`() {
        val file = testDir("lab").resolve("lab.db")
        val runner = Store(file)
        val api = Store(file)
        val id = runner.create("a", "main", List(200) { "true" to 10L }, experiment = ExperimentSpec("a"))
        runner.startForTest()
        val writer = thread {
            repeat(200) { index ->
                runner.commandStarted(id, index)
                runner.commandFinished(id, index, 0)
            }
        }

        val cancelled = api.requestCancel(id)
        writer.join()

        assertEquals(CancelOutcome.CANCELLED, cancelled)
        assertEquals(Status.CANCELLED, runner.job(id)!!.status)
        assertTrue(runner.cancelRequested(id))
    }

    @Test
    fun `an ordinary running job is never claimed by the maintenance runner`() {
        val store = store()
        val id = store.create("a", "main", listOf("true" to 10L), experiment = ExperimentSpec("a"))
        store.startForTest()

        assertEquals(null, store.nextAnalysis())
        assertEquals(Status.RUNNING, store.job(id)!!.status)
    }

    @Test
    fun `cancelling a queued job cancels it without a runner`() {
        val store = store()
        val id = store.create("a", "main", listOf("true" to 10L), experiment = ExperimentSpec("a"))

        store.requestCancel(id)

        assertEquals(Status.CANCELLED, store.job(id)!!.status)
    }

    @Test
    fun `cancelling a finished job reports it as finished`() {
        val store = store()
        val id = store.create("a", "main", listOf("true" to 10L), experiment = ExperimentSpec("a"))
        store.startForTest()
        store.finish(id, Status.DONE)

        assertEquals(CancelOutcome.FINISHED, store.requestCancel(id))
    }

    @Test
    fun `a cancel that lands before the job finishes is not overwritten by its finish`() {
        val store = store()
        val id = store.create("a", "main", listOf("true" to 10L), experiment = ExperimentSpec("a"))
        store.startForTest()
        assertEquals(CancelOutcome.CANCELLED, store.requestCancel(id))

        assertEquals(0, store.finish(id, Status.DONE))
        assertEquals(Status.CANCELLED, store.job(id)!!.status)
    }

    @Test
    fun `a job's clock stops while it waits in the queue`() {
        val store = store()
        val id = store.create("a", "main", listOf("true" to 10L), experiment = ExperimentSpec("a"))
        store.startForTest()
        store.requeue(id)

        val waiting = checkNotNull(store.job(id))

        assertEquals(null to waiting.runMs, waiting.runningSince to waiting.elapsedMs(now() + 3_600_000))
    }

    @Test
    fun `a stale fetch cannot consume an edited schedule or queue a duplicate launch`() {
        val path = testDir("schedule-fetch").resolve("lab.db")
        val runner = Store(path)
        val api = Store(path)
        val spec = ExperimentSpec("sweep", bench = BenchSpec("bench.json"))
        val id = api.schedules.create(spec.name, "main", spec, 3600)
        api.schedules.launchNow(id)
        val before = runner.schedules.all().single()
        val edited = spec.copy(sessionVcpus = 8)
        api.schedules.update(id, edited, null)
        assertEquals(null, runner.createScheduled(before, "abc", spec.copy(name = "sweep@abc"), 1))
        assertTrue(runner.jobs().isEmpty())
        val pending = runner.schedules.all().single()
        assertTrue(pending.launchRequested)
        assertTrue(runner.schedules.moveCheck(pending, 1_000))
        val checked = pending.copy(checkedAt = 1_000)
        val run = edited.copy(name = "sweep@abc")
        assertEquals(null, runner.createScheduled(pending, "abc", run, 8))
        assertFalse(runner.schedules.moveCheck(pending, null))
        val queued = checkNotNull(runner.createScheduled(checked, "abc", run, 8))
        assertEquals(null, api.createScheduled(checked, "abc", run, 8))
        assertEquals(queued, api.jobs().single().id)
        assertEquals(pending.copy(checkedAt = 1_000, launchRequested = false, lastSha = "abc", lastJob = queued),
            api.schedules.all().single())
    }

    @Test
    fun `a launch asked for lasts until its run is queued and keeps the schedule's check time`() {
        val store = Store(testDir("lab").resolve("lab.db"))
        val id = store.schedules.create("sweep", "main", ExperimentSpec("sweep", listOf(mapOf("suite" to "s")), description = "d"), 3600)
        store.schedules.checked(id, 1_000)

        val launched = store.schedules.launchNow(id)
        val asked = store.schedules.all().single()
        store.schedules.ran(id, "abc", 7)
        val ran = store.schedules.all().single()

        assertEquals(listOf(true, true, 1_000L), listOf(launched, asked.launchRequested, asked.checkedAt))
        assertEquals(false, ran.launchRequested)
    }

}
