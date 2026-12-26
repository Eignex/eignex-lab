package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.nomad.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import kotlinx.serialization.json.*
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class Overhaul3CoordinatorTest {
    private val root = testDir("overhaul3-coordinator")

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun `finishIfComplete atomically stops remaining live sessions and enqueues STOP intents`() {
        val store = Store(root.resolve("finish.db"))
        val spec = ExperimentSpec("finish-atomic")
        val jobId = store.create(spec.name, "main", listOf("echo ok" to 60L), experiment = spec)
        val token = ExecutionStore.token()
        val budget = ResourceBudget(1000, 1024)
        val session = store.execution.createSession("s-1", jobId, ExecutionClass.SOLVE, "rel-1", budget, token, "{}", 1000)
        store.execution.bind("s-1", token, "alloc-1", "node-1", "rel-1", 1000)
        val claim = store.execution.claim("s-1", token, "alloc-1", 1001)!!
        store.execution.phase(claim.owner, "uploading", 1002)
        val result = IterationResult(listOf(ExecutionCaseResult(0, 0, 1001, 1002)), emptyMap())
        assertTrue(store.execution.commit(claim.owner, result, 1003))
        store.execution.markIngested(jobId, claim.owner.iteration)
        store.execution.checkComplete(jobId, 0, "ok")

        assertTrue(store.execution.finishIfComplete(jobId))
        assertEquals(Status.DONE, store.jobStatus(jobId))
        val updated = store.execution.session(session.id)!!
        assertEquals(Desired.STOP, updated.desired)
        assertTrue(store.execution.intents().any { it.id == "${session.id}:stop" && it.operation == IntentOp.STOP },
            "STOP outbox intent must be durably enqueued in the same transaction as DONE")
    }

    @Test fun `loseSession and expire pause running_since immediately when last live session stops`() {
        val store = Store(root.resolve("clock.db"))
        val spec = ExperimentSpec("clock-pause")
        val jobId = store.create(spec.name, "main", listOf("echo a" to 60L, "echo b" to 60L), experiment = spec)
        val token = ExecutionStore.token()
        val budget = ResourceBudget(1000, 1024)
        store.execution.createSession("s-1", jobId, ExecutionClass.SOLVE, "rel-1", budget, token, "{}", 1000)
        store.execution.bind("s-1", token, "alloc-1", "node-1", "rel-1", 1000)
        assertNotNull(store.jobHeader(jobId)!!.runningSince)

        store.execution.loseSession("s-1", "infrastructure:failed", at = 1500)
        val afterLoss = store.jobHeader(jobId)!!
        assertNull(afterLoss.runningSince, "running_since must pause immediately when last live session is lost")
        assertEquals(500L, afterLoss.runMs)

        // Expire path must also pause running_since atomically.
        val token2 = ExecutionStore.token()
        store.execution.createSession("s-2", jobId, ExecutionClass.SOLVE, "rel-1", budget, token2, "{}", 2000)
        store.execution.bind("s-2", token2, "alloc-2", "node-2", "rel-1", 2000)
        val claim = store.execution.claim("s-2", token2, "alloc-2", 2100)!!
        assertNotNull(store.jobHeader(jobId)!!.runningSince)

        store.execution.expire(at = claim.leaseUntil + 1)
        val afterExpire = store.jobHeader(jobId)!!
        assertNull(afterExpire.runningSince, "running_since must pause immediately when last live session expires")
        assertTrue(afterExpire.runMs > 500L)
    }

    @Test fun `createSession rejects a second concurrent live primary PREPARE session for the same job`() {
        val store = Store(root.resolve("prep-unique.db"))
        val spec = ExperimentSpec("prep-unique")
        val jobId = store.create(spec.name, "main", emptyList(), experiment = spec)
        val budget = ResourceBudget(2000, 2048)
        store.execution.createSession("p-1", jobId, ExecutionClass.PREPARE, "rel-1", budget, ExecutionStore.token(), "{}", 1000)
        assertFailsWith<IllegalStateException> {
            store.execution.createSession("p-2", jobId, ExecutionClass.PREPARE, "rel-1", budget, ExecutionStore.token(), "{}", 1001)
        }
        // After stopping p-1, a replacement primary PREPARE succeeds.
        store.execution.loseUnallocatedSession("p-1", "priority", 1002)
        store.execution.createSession("p-2", jobId, ExecutionClass.PREPARE, "rel-1", budget, ExecutionStore.token(), "{}", 1003)
    }

    @Test fun `NomadJobRender disables Nomad rescheduling since coordinator owns replacement sessions`() {
        val spec = NomadBatchJob(
            "job-1", NomadPlatform.LINUX, "general", NomadCpuCapacity(16000, 8),
            ResourceBudget(2000, 2048), listOf("worker"), "registry/worker@sha256:" + "a".repeat(64),
        )
        val group = spec.render().getValue("TaskGroups").jsonArray.single().jsonObject
        val reschedule = group.getValue("ReschedulePolicy").jsonObject
        assertEquals(0, reschedule.getValue("Attempts").jsonPrimitive.int)
        assertEquals(false, reschedule.getValue("Unlimited").jsonPrimitive.boolean)
    }

    @Test fun `NomadCpuPlacement deducts pending cloud admissions locally until next sample refresh`() {
        var nowNs = 1_000_000_000L
        val nodeJson = buildJsonObject {
            put("ID", "n1")
            put("Status", "ready")
            put("SchedulingEligibility", "eligible")
            put("NodeClass", "general")
            putJsonObject("Attributes") {
                put("kernel.name", "linux")
                put("cpu.usablecompute", "8000")
                put("cpu.numcores", "4")
            }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
            putJsonObject("ReservedResources") { putJsonObject("Memory") { put("MemoryMB", 0) } }
            putJsonObject("Meta") { put("lab_capacity_id", "cap-1") }
        }
        val nomad = object : NomadControl {
            override val namespace = "default"
            override fun jwks(): JsonObject = buildJsonObject { putJsonArray("keys") {} }
            override fun submit(job: JsonObject) = Unit
            override fun stop(jobId: String) = Unit
            override fun job(jobId: String): JsonObject? = null
            override fun allocations(jobId: String): List<NomadAllocation> = emptyList()
            override fun allocation(id: String): NomadAllocation? = null
            override fun nodes(): List<JsonObject> = listOf(nodeJson)
            override fun node(id: String): JsonObject = nodeJson
            override fun nodeAllocations(id: String): List<JsonObject> = emptyList()
            override fun hostVolumes(): List<JsonObject> = emptyList()
            override fun createHostVolume(spec: JsonObject) = Unit
        }
        val placement = NomadCpuPlacement(nomad, nanoTime = { nowNs })
        val template = NomadBatchJob(
            "s", NomadPlatform.LINUX, "general", NomadCpuCapacity(8000, 4),
            ResourceBudget(2000, 4096), listOf("worker"), "registry/worker@sha256:" + "b".repeat(64),
        )
        val half = ResourceBudget(2000, 4096)
        assertTrue(placement.hasCapacity(template, half))
        placement.recordPending("general", 4, emptySet(), half)
        assertTrue(placement.hasCapacity(template, half), "second 2-vCPU session still fits on 4-vCPU node")
        placement.recordPending("general", 4, emptySet(), half)
        assertFalse(placement.hasCapacity(template, half), "third 2-vCPU session must not stampede full 4-vCPU node")

        // After 10s sample window expires, fresh Nomad sample restores real capacity.
        nowNs += 11_000_000_000L
        assertTrue(placement.hasCapacity(template, half))
    }

    @Test fun `CoordinatorSignal wakes immediately when idle and coalesces rapid burst wakeups`() {
        val signal = CoordinatorSignal(minIntervalMs = 80L)
        signal.wake()
        val firstStart = System.nanoTime()
        assertTrue(signal.await(500))
        val firstMs = (System.nanoTime() - firstStart) / 1_000_000L
        assertTrue(firstMs < 50L, "first wakeup after idle must be immediate, took ${firstMs}ms")

        signal.wake()
        val secondStart = System.nanoTime()
        assertTrue(signal.await(500))
        val secondMs = (System.nanoTime() - secondStart) / 1_000_000L
        assertTrue(secondMs >= 60L, "back-to-back wakeup should coalesce by minIntervalMs, took ${secondMs}ms")
    }

    @Test fun `NomadReconciler acknowledges orphan outbox intents and does not kill concurrently bound sessions`() {
        val store = Store(root.resolve("reconciler.db"))
        val artifacts = LocalArtifactStore(root.resolve("artifacts"))
        val spec = ExperimentSpec("reconciler-toctou")
        val jobId = store.create(spec.name, "main", listOf("echo ok" to 60L), experiment = spec)
        val token = ExecutionStore.token()
        val budget = ResourceBudget(1000, 1024)
        val session = store.execution.createSession("s-toctou", jobId, ExecutionClass.SOLVE, "rel-1", budget, token, "{}", 1000)
        // Acknowledge submit intent so reconciler moves straight to observe().
        store.execution.acknowledge("${session.id}:submit")

        val stopped = mutableListOf<String>()
        val allocCalls = AtomicInteger(0)
        val nomad = object : NomadControl {
            override val namespace = "default"
            override fun jwks(): JsonObject = buildJsonObject { putJsonArray("keys") {} }
            override fun submit(job: JsonObject) = Unit
            override fun stop(jobId: String) { stopped += jobId }
            override fun job(jobId: String): JsonObject? = null
            override fun allocations(jobId: String): List<NomadAllocation> {
                // Simulate a worker registering and binding the session concurrently right as reconciler checks stale failed alloc.
                if (allocCalls.incrementAndGet() == 1) {
                    store.execution.bind(session.id, token, "alloc-new", "node-new", "rel-1", 1005)
                }
                return listOf(NomadAllocation("alloc-old", jobId, "failed", "stop", "node-old", createdAt = 1000))
            }
            override fun allocation(id: String): NomadAllocation =
                NomadAllocation(id, session.nomadJobId, "failed", "stop", "node-old", createdAt = 1000)
            override fun nodes(): List<JsonObject> = emptyList()
            override fun node(id: String): JsonObject? = null
            override fun nodeAllocations(id: String): List<JsonObject> = emptyList()
            override fun hostVolumes(): List<JsonObject> = emptyList()
            override fun createHostVolume(spec: JsonObject) = Unit
        }
        val backend = NomadBackend(store, nomad, artifacts, { Files.createDirectories(root.resolve("jobs/$it")) })
        backend.reconcile()

        val after = store.execution.session(session.id)!!
        assertEquals(Desired.RUN, after.desired, "concurrently bound worker must not be killed by stale unbound observation")
        assertEquals("alloc-new", after.allocation)
    }

    @Test fun `tryWithMirrorLock returns null immediately without blocking when mirror lock is held`() {
        val mirror = Files.createDirectories(root.resolve("repo.git"))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val holder = Thread {
            withMirrorLock(mirror) {
                entered.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        holder.start()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertNull(tryWithMirrorLock(mirror) { "should-not-run" }, "must not block when another thread holds mirror lock")
        } finally {
            release.countDown()
            holder.join(5_000)
        }
        assertEquals("acquired", tryWithMirrorLock(mirror) { "acquired" })
    }
}
