package com.eignex.lab

import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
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
                               budget: ResourceBudget = ResourceBudget(4000, 4096, 3)): Pair<ExecutionSession, String> {
        val id = "sess-${jobId}-${target.template.nodeClass}-${executionClass.stored}"
        val token = ExecutionStore.token()
        val payload = target.template.copy(id = "lab-$jobId-$executionClass-$id-1", budget = budget).render(store.job(jobId)!!.priority).toString()
        val cases = if (executionClass == ExecutionClass.PREPARE) emptyList() else listOf(WorkCase(0, 0, Problem("s", "p"), 1L, 0, 5L))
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
    }
}
