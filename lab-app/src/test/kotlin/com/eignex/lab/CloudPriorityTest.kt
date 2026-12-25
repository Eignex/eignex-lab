package com.eignex.lab

import com.eignex.lab.bench.BenchCase
import com.eignex.lab.bench.BenchResources
import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import kotlin.test.*

class CloudPriorityTest {
    private val store = Store(testDir("cloud-priority").resolve("lab.db"))
    private val arm = cloudTarget("arm-spot", setOf("arch:arm64"))
    private val amd = cloudTarget("amd-spot", setOf("arch:x86_64"))
    private val targets = listOf(arm, amd)
    private val priority = CloudPriority(store, targets, setOf("arm-spot", "amd-spot"))

    private fun cloudTarget(nodeClass: String, tags: Set<String>) = NomadQueueTarget(
        NomadBatchJob("template", NomadPlatform.LINUX, nodeClass, NomadCpuCapacity(8000, 8), ResourceBudget(8000, 16_384, 8),
            listOf("worker"), image = "registry/worker@sha256:${"a".repeat(64)}", statusHostVolume = "lab-status"),
        tags, CapacityMarket.SPOT,
    )

    private fun job(name: String, value: Int = 0, host: HostPlacement = Experiments.AUTO_HOST, selector: NodeSelector? = null): Long =
        store.create(name, "main", emptyList(), priority = value,
            experiment = ExperimentSpec(name, problems = listOf(mapOf("suite" to "s")), host = host, nodeTags = selector))

    private fun pendingSession(jobId: Long, target: NomadQueueTarget, executionClass: ExecutionClass = ExecutionClass.SOLVE,
                               budget: ResourceBudget = ResourceBudget(4000, 4096, 3),
                               solveCases: List<WorkCase> = listOf(WorkCase(0, 0, Problem("s", "p"), 1L, 0, 5L))): Pair<ExecutionSession, String> {
        val id = "sess-${jobId}-${target.template.nodeClass}-${executionClass.stored}"
        val token = ExecutionStore.token()
        val payload = target.template.copy(id = "lab-$jobId-$executionClass-$id-1", budget = budget).render(store.job(jobId)!!.priority).toString()
        val cases = if (executionClass == ExecutionClass.PREPARE) emptyList() else solveCases
        val manifest = WorkManifest(id, "release", store.job(jobId)!!.experiment,
            listOf(PlannedArm(Arm("base", emptyMap()), "a".repeat(40))), cases,
            listOf(
                WorkerBundle("1".repeat(64), listOf(InputFile("f", "1".repeat(64), 1)), Repositories.DEFAULT, "a".repeat(40), "linux", "arm64", "jdk25"),
                WorkerBundle("2".repeat(64), listOf(InputFile("f", "2".repeat(64), 1)), Repositories.DEFAULT, "a".repeat(40), "linux", "amd64", "jdk25"),
            ), budget, preparationTimeoutSec = if (executionClass == ExecutionClass.PREPARE) 60 else null)
        return store.execution.createSession(id, jobId, executionClass, "release", budget, token, payload,
            manifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), manifest)) to token
    }

    private fun markPreparedWithUnclaimed(jobId: Long) {
        val spec = store.job(jobId)!!.experiment
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        store.plan(jobId, arms, listOf(Problem("s", "p")), Experiments.cases(1, arms.size, spec.seeds), listOf("true" to 5L))
        store.setup(jobId, "a".repeat(40))
    }

    @Test fun `pending higher priority cloud session blocks same and other compatible pools until bound`() {
        val low = job("low", 0)
        val high = job("high", 20)
        markPreparedWithUnclaimed(high)
        val (session, token) = pendingSession(high, arm)

        assertFalse(priority.allows(low, "arm-spot"), "same cloud pool is blocked")
        assertFalse(priority.allows(low, "amd-spot"), "another compatible pool is also blocked")
        assertTrue(priority.allows(high, "arm-spot"), "higher priority job never blocks itself")
        assertTrue(priority.allows(high, "amd-spot"))

        // Binding the higher-priority session releases both pools to lower-priority work.
        store.execution.bind(session.id, token, "alloc-high", "arm-node", "release")
        assertTrue(priority.allows(low, "arm-spot"))
        assertTrue(priority.allows(low, "amd-spot"))
    }

    @Test fun `incompatible tags do not block an unrelated cloud pool`() {
        val lowX86 = job("low-x86", 0, selector = NodeSelector(require = setOf("arch:x86_64")))
        val highArm = job("high-arm", 20, selector = NodeSelector(require = setOf("arch:arm64")))
        markPreparedWithUnclaimed(highArm)
        pendingSession(highArm, arm)

        assertFalse(priority.allows(lowX86, "arm-spot"))
        assertTrue(priority.allows(lowX86, "amd-spot"), "arm64-only job cannot use amd64 pool")
    }

    @Test fun `paused cancelled exhausted and inactive-pool sessions do not block lower priority work`() {
        val low = job("low", 0)
        val high = job("high", 20)
        markPreparedWithUnclaimed(high)
        pendingSession(high, arm)
        assertFalse(priority.allows(low, "arm-spot"))

        store.setPaused(high, true)
        assertTrue(priority.allows(low, "arm-spot"))
        store.setPaused(high, false)
        assertFalse(priority.allows(low, "arm-spot"))

        // A session stranded on a pool removed from active capacity settings never deadlocks active pools.
        val onlyAmdActive = CloudPriority(store, targets, setOf("amd-spot"))
        assertTrue(onlyAmdActive.allows(low, "amd-spot"))

        // Once all cases of high are claimed, its pending solve no longer blocks low.
        store.commandStarted(high, 0, "worker")
        assertTrue(priority.allows(low, "arm-spot"))
    }

    @Test fun `pending cloud preparation whose committed contract excludes native does not block native work`() {
        val macTags = setOf("local", "arch:arm64", "platform:mac")
        val low = job("low-native", 0)
        val high = job("high-linux-build", 20)
        val id = "sess-linux-only-prep"
        val token = ExecutionStore.token()
        val budget = ResourceBudget(2000, 4096, 1)
        val payload = amd.template.copy(id = "lab-$high-prepare-$id-1", budget = budget).render(20).toString()
        val manifest = WorkManifest(id, "release", store.job(high)!!.experiment,
            listOf(PlannedArm(Arm("base", emptyMap()), "a".repeat(40))), emptyList(),
            listOf(WorkerBundle("2".repeat(64), listOf(InputFile("f", "2".repeat(64), 1)), Repositories.DEFAULT,
                "a".repeat(40), "linux", "amd64", "jdk25", build = WorkerBuild(requiredTags = setOf("arch:x86_64")))),
            budget, preparationTimeoutSec = 60)
        store.execution.createSession(id, high, ExecutionClass.PREPARE, "release", budget, token, payload,
            manifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), manifest))

        assertTrue(NativePriority(store).allows(low, macTags), "linux-only preparation contract cannot run natively")

        // Even after the cloud preparation is retired for priority, its frozen retry manifest still excludes native.
        val queueSettings = NomadQueueSettings("release", "http://127.0.0.1:8091", targets)
        store.execution.queueRecipe(high, queueSettings)
        assertTrue(store.execution.loseUnallocatedSession(id, "priority"))
        assertNotNull(store.execution.pendingPreparationRetry(high))
        assertTrue(NativePriority(store).allows(low, macTags), "retired linux-only preparation contract must still not block native")
    }

    @Test fun `prepared solve runtime requiredTags do not block an incompatible pool`() {
        val avx512 = cloudTarget("amd-avx512-spot", setOf("arch:x86_64", "simd:avx512"))
        val priorityWithAvx = CloudPriority(store, listOf(amd, avx512), setOf("amd-spot", "amd-avx512-spot"))
        val low = job("low-amd", 0)
        val high = store.create("high-avx512", "main", emptyList(), priority = 20,
            experiment = ExperimentSpec("high-avx512", problems = emptyList(), bench = BenchSpec("bench.json"), host = Experiments.AUTO_HOST))
        markPreparedWithUnclaimed(high)
        val id = "sess-avx512-solve"
        val token = ExecutionStore.token()
        val budget = ResourceBudget(4000, 4096, 3)
        val payload = avx512.template.copy(id = "lab-$high-solve-$id-1", budget = budget).render(20).toString()
        val avxCase = com.eignex.lab.bench.BenchCase("p0",
            resources = com.eignex.lab.bench.BenchResources(timeoutSeconds = 5, requiredTags = setOf("simd:avx512")))
        val manifest = WorkManifest(id, "release", store.job(high)!!.experiment,
            listOf(PlannedArm(Arm("base", emptyMap()), "a".repeat(40))),
            listOf(WorkCase(0, 0, BenchRuns.problem(avxCase), 1L, 0, 5L, avxCase)),
            listOf(WorkerBundle("2".repeat(64), listOf(InputFile("f", "2".repeat(64), 1)), Repositories.DEFAULT,
                "a".repeat(40), "linux", "amd64", "jdk25")),
            budget)
        store.execution.createSession(id, high, ExecutionClass.SOLVE, "release", budget, token, payload,
            manifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), manifest))

        assertFalse(priorityWithAvx.allows(low, "amd-avx512-spot"))
        assertTrue(priorityWithAvx.allows(low, "amd-spot"), "ordinary amd64 pool lacks simd:avx512 required by the prepared cases")
    }

    @Test fun `a wide higher-priority solve still blocks a smaller compatible pool it can resize down to`() {
        val large = NomadQueueTarget(
            NomadBatchJob("template", NomadPlatform.LINUX, "amd-16", NomadCpuCapacity(16_000, 16), ResourceBudget(16_000, 32_768, 16),
                listOf("worker"), image = "registry/worker@sha256:${"a".repeat(64)}", statusHostVolume = "lab-status"),
            setOf("arch:x86_64"), CapacityMarket.SPOT,
        )
        val small = amd // 8 vCPU
        val check = CloudPriority(store, listOf(large, small), setOf("amd-16", "amd-spot"))
        val low = job("low", 0)
        val high = store.create("high-16", "main", emptyList(), sessionVcpus = 16, priority = 20,
            experiment = ExperimentSpec("high-16", problems = listOf(mapOf("suite" to "s")), sessionVcpus = 16, host = Experiments.AUTO_HOST))
        markPreparedWithUnclaimed(high)
        pendingSession(high, large, ExecutionClass.SOLVE, ResourceBudget(16_000, 16_384, 15))

        assertFalse(check.allows(low, "amd-16"))
        assertFalse(check.allows(low, "amd-spot"), "16-vCPU single-threaded solve can cap down to the 8-vCPU pool")
    }

    @Test fun `a higher-priority job only blocks pools present in its frozen queue recipe`() {
        val low = job("low", 0)
        val high = job("high-frozen-arm", 20)
        markPreparedWithUnclaimed(high)
        // High's frozen recipe only knew about arm-spot; amd-spot was added later.
        store.execution.queueRecipe(high, NomadQueueSettings("release", "http://127.0.0.1:8091", listOf(arm)))
        pendingSession(high, arm)

        assertFalse(priority.allows(low, "arm-spot"))
        assertTrue(priority.allows(low, "amd-spot"), "high's frozen queue recipe cannot select the newly added amd-spot pool")
    }

    @Test fun `pending cloud preparation whose frozen recipe has no native target does not block native work`() {
        val macTags = setOf("local", "arch:arm64", "platform:mac")
        val low = job("low-native", 0)
        val high = job("high-cloud-recipe", 20)
        store.execution.queueRecipe(high, NomadQueueSettings("release", "http://127.0.0.1:8091", targets))
        pendingSession(high, amd, ExecutionClass.PREPARE, ResourceBudget(2000, 4096, 1))

        assertTrue(NativePriority(store).allows(low, macTags), "frozen recipe has no native target, so it cannot hand off to native")
    }

    @Test fun `wide higher-priority cloud preparation does not block a smaller cloud pool it cannot narrow onto`() {
        val large = NomadQueueTarget(
            NomadBatchJob("template", NomadPlatform.LINUX, "gcp-general-spot", NomadCpuCapacity(8000, 8), ResourceBudget(8000, 28672, 6),
                listOf("worker"), image = "registry/worker@sha256:${"a".repeat(64)}", statusHostVolume = "lab-status"),
            setOf("arch:x86_64"), CapacityMarket.SPOT,
        )
        val small = NomadQueueTarget(
            NomadBatchJob("template", NomadPlatform.LINUX, "gcp-general-small-spot", NomadCpuCapacity(2000, 2), ResourceBudget(2000, 6144, 2),
                listOf("worker"), image = "registry/worker@sha256:${"a".repeat(64)}", statusHostVolume = "lab-status"),
            setOf("arch:x86_64"), CapacityMarket.SPOT,
        )
        val policy = NomadQueueSettings("release", "http://127.0.0.1:8091", listOf(small, large),
            preparationBudget = ResourceBudget(2000, 4096, 1))
        val check = CloudPriority(store, policy.targets, setOf("gcp-general-spot", "gcp-general-small-spot"))
        val low = job("low-2vcpu", 0)
        val high = store.create("high-8vcpu", "main", emptyList(), sessionVcpus = 8, priority = 20,
            experiment = ExperimentSpec("high-8vcpu", problems = listOf(mapOf("suite" to "s")), sessionVcpus = 8, host = Experiments.AWS_HOST))
        store.execution.queueRecipe(high, policy)
        pendingSession(high, large, ExecutionClass.PREPARE, ResourceBudget(8000, 16384, 1))

        assertFalse(check.allows(low, "gcp-general-spot"))
        assertTrue(check.allows(low, "gcp-general-small-spot"),
            "an 8-vCPU preparation excludes the 2-vCPU small class, so lower-priority 2-vCPU work may still use it")
    }

    @Test fun `a repeated bench case still blocks compatible lower priority work`() {
        val other = cloudTarget("amd-other-spot", setOf("arch:x86_64"))
        val priorityWithPeer = CloudPriority(store, listOf(amd, other), setOf("amd-spot", "amd-other-spot"))
        val low = job("low-amd", 0)
        val high = store.create("high-other", "main", emptyList(), priority = 20,
            experiment = ExperimentSpec("high-other", problems = emptyList(), bench = BenchSpec("bench.json"), host = Experiments.AUTO_HOST))
        markPreparedWithUnclaimed(high)
        val case = BenchCase("p0", resources = BenchResources(timeoutSeconds = 5))
        pendingSession(high, other, solveCases = List(2) { repeat ->
            WorkCase(repeat, 0, BenchRuns.problem(case), 1L, repeat, 5L, case)
        })

        assertFalse(priorityWithPeer.allows(low, "amd-other-spot"))
        assertFalse(priorityWithPeer.allows(low, "amd-spot"), "compatible amd64 pool should block")
    }

    @Test fun `allowsRow ignores already-placed sessions and honors yieldGraceMs and cacheMs`() {
        var nowMs = 100_000L
        val timed = CloudPriority(store, targets, setOf("arm-spot", "amd-spot"),
            yieldGraceMs = 15_000L, cacheMs = 2_000L, clock = { nowMs })
        val low = job("low-row", 0)
        val high = job("high-row", 20)
        markPreparedWithUnclaimed(high)
        val (session, token) = pendingSession(high, arm)

        // Backdate created_at so we control elapsed wait time deterministically.
        store.executionTransaction { db ->
            db.sqlUpdate("UPDATE execution_sessions SET created_at = ? WHERE id = ?", nowMs, session.id)
        }
        assertFalse(timed.allows(low, "arm-spot"), "admission still blocks immediately")
        assertTrue(timed.allowsRow(low, "arm-spot"), "bound worker does not yield before yieldGraceMs")

        // Advance past grace, but still within the cached 2s window from the first allowsRow call.
        nowMs = 115_000L
        // Wait: 115_000 - 100_000 >= cacheMs, so cache refreshes now and sees the aged unplaced session.
        assertFalse(timed.allowsRow(low, "arm-spot"), "unplaced session past yieldGraceMs yields bound worker")
        assertFalse(timed.allowsRow(low, "amd-spot"), "compatible pool yields too")
        assertTrue(timed.allowsRow(high, "arm-spot"), "higher priority job never yields to itself")

        // Bind high's session; cached snapshot holds for cacheMs, then releases once cache expires.
        store.execution.bind(session.id, token, "alloc-high-row", "arm-node", "release")
        nowMs = 116_000L
        assertFalse(timed.allowsRow(low, "arm-spot"), "snapshot stays cached within cacheMs")
        nowMs = 117_000L
        assertTrue(timed.allowsRow(low, "arm-spot"), "refresh after cacheMs stops yielding")
    }

    @Test fun `allowsRow ignores pending sessions that Nomad already assigned to a node`() {
        val placed = HashSet<String>()
        val rowPriority = CloudPriority(store, targets, setOf("arm-spot", "amd-spot"), yieldGraceMs = 0L, isPlaced = { it in placed })
        val low = job("low-placed", 0)
        val high = job("high-placed", 20)
        markPreparedWithUnclaimed(high)
        val (prep, _) = pendingSession(high, arm, ExecutionClass.PREPARE, ResourceBudget(2000, 4096, 1))
        assertFalse(rowPriority.allows(low, "arm-spot"))
        assertFalse(rowPriority.allowsRow(low, "arm-spot"))

        store.execution.preparationNode(prep.id, "node-arm-1")
        assertFalse(rowPriority.allows(low, "arm-spot"), "admission still respects placed pending preparation")
        assertTrue(rowPriority.allowsRow(low, "arm-spot"), "bound worker does not yield for an already-placed preparation")

        // Pending cloud SOLVE sessions keep node_id NULL until bind(); NomadReconciler supplies placed session IDs.
        store.execution.loseUnallocatedSession(prep.id, "drained")
        val (solve, _) = pendingSession(high, arm, ExecutionClass.SOLVE)
        assertFalse(rowPriority.allowsRow(low, "arm-spot"))
        placed += solve.id
        assertFalse(rowPriority.allows(low, "arm-spot"), "admission still respects placed pending solve")
        assertTrue(rowPriority.allowsRow(low, "arm-spot"), "bound worker does not yield for an already-placed solve")
    }
}
