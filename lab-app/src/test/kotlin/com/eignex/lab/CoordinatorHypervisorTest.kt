package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.web.*
import com.eignex.lab.worker.*

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.server.testing.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class CoordinatorHypervisorTest {
    private val root: Path = testDir("hypervisor")
    private val store = Store(root.resolve("lab.db"))
    private val artifacts = LocalArtifactStore(root.resolve("artifacts"))
    private val control = FakeNomadControl()

    private fun jobSetup(problems: Int, priority: Int = 0, sessionId: String): Triple<Long, WorkManifest, NomadBatchJob> {
        val spec = ExperimentSpec("exp-$sessionId", problems = listOf(mapOf("suite" to "s")),
            grid = mapOf("x" to listOf("a")), seeds = listOf(1), host = HostPlacement.AUTO)
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        val cases = Experiments.cases(problems, arms.size, spec.seeds)
        val plannedProblems = List(problems) { index -> Problem("s", "p$index") }
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        store.setPriority(id, priority)
        store.plan(id, arms, plannedProblems, cases, cases.map { "true" to 5L })
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("bin/bench", "c".repeat(64), 5)),
            Repositories.DEFAULT, "a".repeat(40), "linux", "amd64", "test")
        val manifest = WorkManifest(sessionId, "release", spec, arms,
            cases.mapIndexed { index, case -> WorkCase(index, case.arm, plannedProblems[case.problem], case.seed, case.repeat, 5) },
            listOf(bundle), ResourceBudget(2000, 1024, 2))
        val template = NomadBatchJob("placeholder", NomadPlatform.LINUX, "fixture", NomadCpuCapacity(4000, 4),
            manifest.budget, listOf("worker"), "registry/worker@sha256:" + "d".repeat(64))
        return Triple(id, manifest, template)
    }

    private fun tokenOf(sessionId: String): String =
        Json.parseToJsonElement(store.execution.submission(sessionId)).jsonObject
            .getValue("TaskGroups").jsonArray[0].jsonObject
            .getValue("Tasks").jsonArray[0].jsonObject
            .getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content

    private fun commitCases(backend: NomadBackend, session: ExecutionSession, allocation: String) {
        control.allocations[allocation] = NomadAllocation(allocation, session.nomadJobId, "node-1", "running", "run")
        val token = tokenOf(session.id)
        store.execution.bind(session.id, token, allocation, "node-1", session.release)
        while (true) {
            val claim = backend.claim(session.id, token, allocation) ?: break
            store.execution.phase(claim.owner, "uploading")
            val results = claim.indices.map { idx -> ExecutionCaseResult(idx, 0, now() - 1, now(), "{}") }
            backend.commit(claim.owner, IterationResult(results))
        }
    }

    @Test fun `enqueue does not block while reconcile is stuck inside observe`() {
        val (job1, manifest1, template1) = jobSetup(1, priority = 0, sessionId = "s1")
        val (job2, manifest2, template2) = jobSetup(1, priority = 10, sessionId = "s2")
        val enteredCheck = CountDownLatch(1)
        val releaseCheck = CountDownLatch(1)
        val backend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            checkCase = { id, _ ->
                if (id == job1) {
                    enteredCheck.countDown()
                    assertTrue(releaseCheck.await(5, SECONDS))
                }
                "ok"
            })
        val s1 = backend.enqueue(job1, manifest1, template1, "http://127.0.0.1:8091")
        backend.reconcile()
        commitCases(backend, s1, "alloc-1")

        val reconcileDone = CountDownLatch(1)
        val reconcilerThread = Thread {
            try { backend.reconcile() } finally { reconcileDone.countDown() }
        }.apply { start() }
        assertTrue(enteredCheck.await(5, SECONDS), "reconcile entered checkCase")

        // Enqueue for a second job must NOT block behind reconcile's observe/check work.
        val enqueueDone = CountDownLatch(1)
        var enqueued: ExecutionSession? = null
        val admissionThread = Thread {
            enqueued = backend.enqueue(job2, manifest2, template2, "http://127.0.0.1:8091")
            enqueueDone.countDown()
        }.apply { start() }

        assertTrue(enqueueDone.await(2, SECONDS), "enqueue completed while reconcile was blocked in observe")
        assertNotNull(enqueued)
        releaseCheck.countDown()
        assertTrue(reconcileDone.await(5, SECONDS))
        reconcilerThread.join(5_000)
        admissionThread.join(5_000)
    }

    @Test fun `reconcile observe yields on time budget and wakes reconciler so intents deliver first`() {
        val (job1, manifest1, template1) = jobSetup(4, priority = 0, sessionId = "b1")
        val (job2, manifest2, template2) = jobSetup(1, priority = 10, sessionId = "b2")
        val clockNs = AtomicLong(1_000_000_000L)
        val wakeCount = AtomicInteger(0)
        val checkedOrder = mutableListOf<Int>()
        val backend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            checkCase = { id, idx ->
                if (id == job1) {
                    checkedOrder += idx
                    clockNs.addAndGet(1_500_000_000L) // 1.5s per case
                }
                "ok"
            },
            observeBudgetMs = 2_000L,
            nanoTime = clockNs::get,
            wakeReconcile = { wakeCount.incrementAndGet() })

        val s1 = backend.enqueue(job1, manifest1, template1, "http://127.0.0.1:8091")
        backend.reconcile()
        commitCases(backend, s1, "alloc-1")
        wakeCount.set(0)

        // Pass 1: budget is 2s; each check advances clock by 1.5s, so pass 1 checks 2 cases (0s -> 1.5s -> 3.0s) and yields.
        backend.reconcile()
        assertEquals(2, checkedOrder.size, "pass 1 should stop after exceeding 2s budget")
        assertEquals(2, store.execution.checksComplete(job1).size, "completed checks are flushed before yielding")
        assertTrue(wakeCount.get() >= 1, "yielding on budget must wake reconciler for remaining work")

        // Enqueue a higher-priority job between passes; Pass 2 must deliver its SUBMIT intent immediately!
        val s2 = backend.enqueue(job2, manifest2, template2, "http://127.0.0.1:8091")
        val subsBefore = control.submissions
        backend.reconcile()
        assertEquals(subsBefore + 1, control.submissions, "pass 2 delivers new SUBMIT intent immediately")
        assertTrue(store.execution.intents().none { it.session == s2.id }, "job2 intent acknowledged")

        // Subsequent passes finish checking job1 without losing progress.
        repeat(3) { backend.reconcile() }
        assertEquals(4, store.execution.checksComplete(job1).size)
        assertEquals(Status.DONE, store.jobStatus(job1))
    }

    @Test fun `reconcile rotates across jobs when observe budget expires so lower priority jobs do not starve`() {
        val (highJob, highManifest, highTemplate) = jobSetup(3, priority = 100, sessionId = "r-high")
        val (lowJob, lowManifest, lowTemplate) = jobSetup(1, priority = 0, sessionId = "r-low")
        val clockNs = AtomicLong(1_000_000_000L)
        val observed = mutableListOf<Long>()
        val backend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            checkCase = { id, _ ->
                observed += id
                clockNs.addAndGet(3_000_000_000L) // exceeds 2s budget on a single check
                "ok"
            },
            observeBudgetMs = 2_000L,
            nanoTime = clockNs::get)

        val sHigh = backend.enqueue(highJob, highManifest, highTemplate, "http://127.0.0.1:8091")
        val sLow = backend.enqueue(lowJob, lowManifest, lowTemplate, "http://127.0.0.1:8091")
        commitCases(backend, sHigh, "alloc-high")
        commitCases(backend, sLow, "alloc-low")
        observed.clear()

        // Pass 1 observes highJob (1 check, exceeds budget) and breaks before lowJob.
        backend.reconcile()
        assertEquals(listOf(highJob), observed)

        // Pass 2 rotates to lowJob rather than starving it behind highJob's remaining checks!
        backend.reconcile()
        assertEquals(listOf(highJob, lowJob), observed)
        assertEquals(Status.DONE, store.jobStatus(lowJob))
    }

    @Test fun `reconcile retains older full-scan jobs across budgeted passes until finished`() {
        val clockNs = AtomicLong(1_000_000_000L)
        val wakeCount = AtomicInteger(0)
        val backend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            checkCase = { _, _ ->
                clockNs.addAndGet(3_000_000_000L) // exceeds 2s budget on each check
                "ok"
            },
            observeBudgetMs = 2_000L,
            nanoTime = clockNs::get,
            wakeReconcile = { wakeCount.incrementAndGet() })
        val (oldJob, oldManifest, oldTemplate) = jobSetup(2, priority = 0, sessionId = "old-scan")
        val sOld = backend.enqueue(oldJob, oldManifest, oldTemplate, "http://127.0.0.1:8091")
        commitCases(backend, sOld, "alloc-old")
        // Mark oldJob terminal with finished_at 2 hours ago (outside incremental 1h window), still needing checks!
        java.sql.DriverManager.getConnection("jdbc:sqlite:${root.resolve("lab.db")}").use { conn ->
            conn.createStatement().executeUpdate(
                "UPDATE jobs SET status = 'CANCELLED', finished_at = ${now() - 2 * 3_600_000L}, running_since = NULL, local = 0, paused = 0 WHERE id = $oldJob")
        }
        val (activeJob, activeManifest, activeTemplate) = jobSetup(1, priority = 100, sessionId = "active-scan")
        val sActive = backend.enqueue(activeJob, activeManifest, activeTemplate, "http://127.0.0.1:8091")
        commitCases(backend, sActive, "alloc-active")
        wakeCount.set(0)

        // Pass 1 triggers startup full scan, observes activeJob (higher priority) and hits budget before reaching oldJob.
        backend.reconcile()
        assertEquals(0, store.execution.checksComplete(oldJob).size)
        assertTrue(wakeCount.get() >= 1, "full-scan backlog must wake reconciler")

        // Pass 2 & Pass 3 must still retain oldJob from the full scan (despite finished_at > 1h ago) until all 2 checks complete!
        backend.reconcile()
        assertEquals(1, store.execution.checksComplete(oldJob).size, "pass 2 processes first check of older full-scan job")
        backend.reconcile()
        assertEquals(2, store.execution.checksComplete(oldJob).size, "pass 3 finishes remaining check of older full-scan job")
    }

    @Test fun `reconcile retains failing full-scan job for retry without immediate wakeup spin`() {
        val wakeCount = AtomicInteger(0)
        var failCheck = true
        val backend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            checkCase = { _, _ ->
                if (failCheck) error("transient check error")
                "ok"
            },
            observeBudgetMs = 2_000L,
            wakeReconcile = { wakeCount.incrementAndGet() })
        val (oldJob, oldManifest, oldTemplate) = jobSetup(1, priority = 0, sessionId = "fail-scan")
        val sOld = backend.enqueue(oldJob, oldManifest, oldTemplate, "http://127.0.0.1:8091")
        commitCases(backend, sOld, "alloc-fail")
        java.sql.DriverManager.getConnection("jdbc:sqlite:${root.resolve("lab.db")}").use { conn ->
            conn.createStatement().executeUpdate(
                "UPDATE jobs SET status = 'CANCELLED', finished_at = ${now() - 2 * 3_600_000L}, running_since = NULL, local = 0, paused = 0 WHERE id = $oldJob")
        }
        wakeCount.set(0)

        // Pass 1 fails observation: job stays retained in full-scan backlog, but must NOT trigger an immediate wakeup spin.
        backend.reconcile()
        assertEquals(0, store.execution.checksComplete(oldJob).size)
        assertEquals(0, wakeCount.get(), "failed observation must back off instead of immediately waking reconciler")

        // Next scheduled pass retries the retained job and completes its check once healthy.
        failCheck = false
        backend.reconcile()
        assertEquals(1, store.execution.checksComplete(oldJob).size)
    }

    @Test fun `heartbeats and watchdog reports are written and exposed on health endpoint`() = testApplication {
        val clock = AtomicLong(1_700_000_000_000L)
        var volumeIssue: String? = null
        val heartbeats = CoordinatorHeartbeats(clock = clock::get, pid = 4242L, volumeProblem = { volumeIssue })
        heartbeats.register("nomad-admission")
        heartbeats.track("nomad-reconcile") { clock.addAndGet(500L) }
        assertFailsWith<IllegalStateException> {
            heartbeats.track("nomad-capacity") {
                clock.addAndGet(200L)
                error("adapter timeout")
            }
        }
        val hbPath = root.resolve("nomad/coordinator-heartbeats.json")
        Files.createDirectories(hbPath.parent)
        writeCoordinatorHeartbeats(hbPath, heartbeats)

        val wdPath = root.resolve("maintenance/watchdog.json")
        Files.createDirectories(wdPath.parent)
        val wd = WatchdogReport(at = 1_700_000_000L, ok = true, coordinatorPid = 4242L,
            purgedNodes = listOf("stale-node-1"), recoveredNodes = listOf("zombie-node-1"), restartsLastHour = 0)
        Files.writeString(wdPath, Json.encodeToString(wd))

        val config = Config(dataDir = root, auth = Auth.Disabled)
        val host = HostReport("Mac/Arm64", 10, "java")
        application { api(config, store, host) }

        val health = Json.decodeFromString<Health>(client.get("/health").bodyAsText())
        val hb = assertNotNull(health.coordinatorHeartbeats)
        assertEquals(4242L, hb.pid)
        assertEquals(500L, hb.loops["nomad-reconcile"]?.lastDurationMs)
        assertEquals(1L, hb.loops["nomad-reconcile"]?.passes)
        assertEquals(false, hb.loops["nomad-capacity"]?.ok)
        assertContains(hb.loops["nomad-capacity"]?.lastError.orEmpty(), "adapter timeout")
        assertEquals(0L, hb.loops["nomad-admission"]?.passes)
        assertNull(hb.volumeProblem)

        val reportedWd = assertNotNull(health.watchdog)
        assertTrue(reportedWd.ok)
        assertEquals(listOf("stale-node-1"), reportedWd.purgedNodes)
        assertEquals(listOf("zombie-node-1"), reportedWd.recoveredNodes)

        // Volume problem propagates into snapshot when set.
        volumeIssue = "archive volume missing"
        assertEquals("archive volume missing", heartbeats.snapshot().volumeProblem)
    }

    private inner class FakeNomadControl : NomadControl {
        override val namespace = "default"
        var submissions = 0
        val allocations = mutableMapOf<String, NomadAllocation>()
        private val jobs = mutableMapOf<String, JsonObject>()
        override fun jwks(): JsonObject = buildJsonObject { putJsonArray("keys") {} }
        override fun job(id: String) = jobs[id]
        override fun submit(job: JsonObject) { submissions++; jobs[job.getValue("ID").jsonPrimitive.content] = job }
        override fun stop(id: String) { jobs.remove(id) }
        override fun allocations(job: String) = allocations.values.filter { it.job == job }
        override fun allocation(id: String) = allocations[id]
        override fun nodes() = emptyList<JsonObject>()
        override fun node(id: String) = null
        override fun nodeAllocations(id: String) = emptyList<JsonObject>()
        override fun startupStderr(id: String) = null
    }
}
