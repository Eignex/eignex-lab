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

import kotlin.test.*

class WaitingTest {
    @Test fun `placement reports Nomad waiting and paused work without legacy pool configuration`() {
        val config = Config(dataDir = testDir("waiting"), minFreeBytes = 0)
        val store = Store(config.database)
        val id = store.create("queued", "main", emptyList(), experiment = ExperimentSpec("queued"))
        val report = Waiting.report(config.status, store, { null })
        assertContains(report.jobs.single().waiting!!, "Nomad")
        store.setPaused(id, true)
        assertContains(Waiting.report(config.status, store, { null }).jobs.single().waiting!!, "paused")
    }
    @Test fun `maintenance admission excludes ordinary jobs and resumes capture analysis`() {
        val config = Config(dataDir = testDir("analysis"))
        val store = Store(config.database)
        store.create("solve", "main", emptyList(), experiment = ExperimentSpec("solve"))
        assertNull(store.nextAnalysis())
        val spec = ExperimentSpec("analysis", analyze = AnalyzeSpec(1))
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        assertEquals(id, store.nextAnalysis()!!.id)
        assertTrue(store.localBusy())
        assertEquals(id, store.nextAnalysis()!!.id)
    }

    @Test fun `placement lists active jobs by priority before status and reports update-pending local drain`() {
        val config = Config(dataDir = testDir("waiting-priority"), minFreeBytes = 0)
        val store = Store(config.database)
        val lowRunning = store.create("low", "main", emptyList(), priority = -2, experiment = ExperimentSpec("low", host = Experiments.LAB_HOST, priority = -2))
        val midRunning = store.create("mid-run", "main", emptyList(), priority = 0, experiment = ExperimentSpec("mid-run", host = Experiments.AUTO_HOST))
        val midQueued = store.create("mid-queued", "main", emptyList(), priority = 0, experiment = ExperimentSpec("mid-queued", host = Experiments.AUTO_HOST))
        val highWaiting = store.create("high-local", "main", emptyList(), priority = 101, experiment = ExperimentSpec("high-local", host = Experiments.LAB_HOST, priority = 101))
        val pausedHigh = store.create("paused-high", "main", emptyList(), priority = 200, experiment = ExperimentSpec("paused-high", host = Experiments.LAB_HOST, priority = 200))
        store.setPaused(pausedHigh, true)

        fun bind(job: Long, session: String, node: String) {
            val token = ExecutionStore.token()
            val payload = """{"Meta":{"lab_native_cpu_limit":"8000","lab_native_memory_limit":"16384"},"Constraints":[{"LTarget":"${'$'}{node.class}","RTarget":"lab-native"},{"LTarget":"${'$'}{attr.kernel.name}","RTarget":"darwin"}]}"""
            store.execution.createSession(session, job, ExecutionClass.SOLVE, "release", ResourceBudget(1000, 1024), token, payload)
            store.execution.bind(session, token, "alloc-$session", node, "release")
        }
        bind(lowRunning, "s-low", "native-1")
        bind(midRunning, "s-mid", "native-1")
        bind(highWaiting, "s-high", "native-1")
        store.execution.loseSession("s-high", "drained")

        java.nio.file.Files.createDirectories(config.nativeYield.parent)
        java.nio.file.Files.writeString(config.nativeYield, "update pending\n")

        val report = Waiting.report(config.status, store, { null })
        assertTrue(report.nativeUpdatePending)
        assertEquals(listOf(highWaiting, midRunning, midQueued, lowRunning, pausedHigh), report.jobs.map { it.id })
        assertContains(report.jobs.first().waiting!!, "draining for a lab update")
        assertContains(report.jobs.single { it.id == midQueued }.waiting!!, "Nomad")
    }

    @Test fun `placement diagnoses auto job bound to native worker by preparation and blocked by native job`() {
        val config = Config(dataDir = testDir("waiting-native-bound"), minFreeBytes = 0, cores = 8, maxParallel = 4)
        val store = Store(config.database)
        val blockerSpec = ExperimentSpec("blocker-local", host = Experiments.LAB_HOST, priority = 1, sessionVcpus = 8)
        val blocker = store.create(blockerSpec.name, "main", emptyList(), priority = 1, sessionVcpus = 8, experiment = blockerSpec)
        val waitingSpec = ExperimentSpec("auto-prepared-mac", host = Experiments.AUTO_HOST, priority = 0)
        val waitingJob = store.create(waitingSpec.name, "main", emptyList(), priority = 0, experiment = waitingSpec)

        // Commit a macOS-bound preparation for waitingJob (auto placement, setupDone = true, no active solve session).
        val arms = listOf(PlannedArm(Arm("base", emptyMap()), "sha1"))
        val problems = listOf(Problem("suite", "p1"))
        val plan = Experiments.cases(1, 1, emptyList())
        val prepToken = ExecutionStore.token()
        val nativePayload = """{"Meta":{"lab_native_cpu_limit":"8000","lab_native_memory_limit":"16384"},"Constraints":[{"LTarget":"${'$'}{node.class}","RTarget":"lab-native"},{"LTarget":"${'$'}{attr.kernel.name}","RTarget":"darwin"}]}"""
        store.execution.createSession("prep-wait", waitingJob, ExecutionClass.PREPARE, "release", ResourceBudget(2000, 2048), prepToken, nativePayload)
        store.execution.bind("prep-wait", prepToken, "alloc-prep", "native-mac-1", "release")
        val prepClaim = store.execution.claim("prep-wait", prepToken, "alloc-prep")!!
        val macPlan = com.eignex.lab.bench.BenchPlan(listOf(
            com.eignex.lab.bench.BenchCase(
                id = "0",
                resources = com.eignex.lab.bench.BenchResources(cpus = 1, memoryMiB = 1024, requiredTags = setOf("platform:mac", "arch:arm64")),
            ),
        ))
        store.execution.phase(prepClaim.owner, "uploading")
        store.execution.commit(prepClaim.owner, IterationResult(emptyList(), preparation = PreparationResult(emptyList(), emptyList(), benchPlan = macPlan)))
        store.execution.loseSession("prep-wait", "completed")
        store.prepareNomad(waitingJob, arms, problems, plan, listOf(CaseCommand("true", 60)))

        // Give blocker an unclaimed case and a live native solve session (still wants native / holds native).
        store.prepareNomad(blocker, arms, problems, plan, listOf(CaseCommand("true", 60)))
        val blockerToken = ExecutionStore.token()
        store.execution.createSession("solve-blocker", blocker, ExecutionClass.SOLVE, "release", ResourceBudget(4000, 4096, 1), blockerToken, nativePayload)
        store.execution.bind("solve-blocker", blockerToken, "alloc-blocker", "native-mac-1", "release")

        val report = Waiting.report(config.status, store, { null })
        val diagnosed = report.jobs.single { it.id == waitingJob }
        assertEquals("native worker (arch:arm64, platform:mac)", diagnosed.preparedBinding)
        assertEquals(listOf(blocker), diagnosed.blockedBy)
        val waiting = assertNotNull(diagnosed.waiting)
        assertContains(waiting, "bound to native worker (arch:arm64, platform:mac) by preparation")
        assertContains(waiting, "#$blocker")
    }

    @Test fun `placement reports pending cloud session wait reason from fresh capacity snapshot`() {
        val config = Config(dataDir = testDir("waiting-cloud-pending"), minFreeBytes = 0)
        val store = Store(config.database)
        val spec = ExperimentSpec("cloud-waiting", host = Experiments.AUTO_HOST)
        val jobId = store.create(spec.name, "main", emptyList(), experiment = spec)
        val cloudPayload = """{"Constraints":[{"LTarget":"${'$'}{node.class}","RTarget":"linux-avx2-spot"},{"LTarget":"${'$'}{attr.kernel.name}","RTarget":"linux"}]}"""
        store.execution.createSession("s-cloud", jobId, ExecutionClass.SOLVE, "release", ResourceBudget(1250, 4096, 1), ExecutionStore.token(), cloudPayload)
        val pool = CapacityPool("avx2", "linux-avx2-spot", 16, 32768, 8, setOf("arch:x86_64", "platform:linux"))
        val snapshot = CapacitySnapshot(
            generatedAt = now(),
            ageMs = 0,
            decision = CapacityDecision(
                desired = mapOf(pool.id to 0),
                placements = emptyList(),
                waiting = listOf(CapacityWait("s-cloud", "capacity or vCPU limit")),
                history = emptyMap(),
            ),
            nodes = emptyList(),
            failures = emptyMap(),
            pools = listOf(pool),
            quotaLimitedPools = setOf(pool.id),
        )
        java.nio.file.Files.createDirectories(config.nomadCapacityReport.parent)
        java.nio.file.Files.writeString(config.nomadCapacityReport, kotlinx.serialization.json.Json.encodeToString(CapacitySnapshot.serializer(), snapshot))

        val report = Waiting.report(config.status, store, { null })
        val diagnosed = report.jobs.single { it.id == jobId }
        val waiting = assertNotNull(diagnosed.waiting)
        assertContains(waiting, "pending solve on avx2 (capacity or vCPU limit)")
    }
}
