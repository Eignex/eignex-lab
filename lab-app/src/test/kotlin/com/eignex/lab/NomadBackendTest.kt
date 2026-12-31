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

import com.eignex.lab.bench.BenchCase
import com.eignex.lab.bench.BenchInput
import com.eignex.lab.bench.BenchInputRoot
import com.eignex.lab.bench.BenchPlan
import com.eignex.lab.bench.BenchResources
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.netty.Netty
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.time.Duration
import java.net.URI
import java.net.http.HttpClient as JavaHttpClient
import java.net.http.HttpRequest as JavaHttpRequest
import java.net.http.HttpResponse as JavaHttpResponse
import kotlin.test.*

class NomadBackendTest {
    @ParameterizedTest @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `unregistered draining workers retire across restart and release replacement admission`(preparation: Boolean, submitted: Boolean) {
        val id = setup(preparation = preparation)
        control.allocations.clear()
        if (submitted) backend().reconcile()
        val original = session
        val originalToken = token
        val frozen = manifest
        store.execution.drain(original.id)

        val restarted = Store(file)
        backend(restarted).reconcile()
        assertEquals(Desired.STOP, restarted.execution.session(original.id)!!.desired)
        assertEquals("drained", restarted.execution.reports(id).single { it.session.id == original.id }.observation)
        assertTrue(restarted.execution.intents().any { it.session == original.id && it.operation == IntentOp.STOP })
        val next = restarted.execution.sessions(id).single { it.desired == Desired.RUN }
        assertEquals(frozen.copy(session = next.id), restarted.execution.manifest(next.id))
        assertEquals(0, restarted.execution.failureCount(id))
        repeat(3) { backend(restarted).reconcile() }
        assertEquals(2, restarted.execution.sessions(id).size)
        useReplacement(id, "replacement", "replacement-node")
        val claim = assertNotNull(backend().claim(session.id, token, "replacement"))
        assertEquals(if (preparation) emptyList() else listOf(0, 1), claim.indices)
        assertFailsWith<ExecutionFenced> { restarted.execution.bind(original.id, originalToken, "late", "node", "release") }
    }

    @Test fun `a worker claiming the last row during observation keeps its attempt`() {
        val id = setup(1)
        val spare = backend().enqueue(id, manifest.copy(session = "earlier"),
            NomadBatchJob("placeholder", NomadPlatform.LINUX, "fixture", NomadCpuCapacity(4000, 4), manifest.budget,
                listOf("worker"), "registry/worker@sha256:" + "d".repeat(64)), "http://127.0.0.1:8091")
        lateinit var claim: IterationClaim
        val racing = object : NomadControl by control {
            override fun allocations(job: String): List<NomadAllocation> {
                // Sessions are observed in ID order. Bind the second after both were read as unallocated.
                if (job == spare.nomadJobId) {
                    register()
                    claim = assertNotNull(backend().claim(session.id, token, "allocation"))
                }
                return control.allocations(job)
            }
        }
        NomadBackend(store, racing, artifacts, { root.resolve("jobs/$it") }).reconcile()
        assertEquals(id, store.execution.authorize(claim.owner))
        assertEquals(0, store.unclaimed(id))
        backend().reconcile()
        assertEquals(Desired.STOP, store.execution.session(spare.id)!!.desired)
        assertEquals(Desired.RUN, store.execution.session(session.id)!!.desired)
    }

    @Test fun `pausing an unregistered worker retires it without waiting for capacity`() {
        val id = setup()
        control.allocations.clear()
        store.setPaused(id, true)
        backend().reconcile()
        assertEquals(Desired.STOP, store.execution.session(session.id)!!.desired)
        assertEquals(1, store.execution.sessions(id).size)
        store.setPaused(id, false)
        backend(Store(file)).reconcile()
        assertEquals(1, store.execution.sessions(id).count { it.desired == Desired.RUN })
    }

    @Test fun `draining an unsubmitted worker delivers its stop even during a volume hold`() {
        val id = setup()
        control.allocations.clear()
        store.execution.drain(session.id)
        val held = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, workAllowed = { false })
        repeat(2) { held.reconcile() }
        assertEquals(Desired.STOP, store.execution.session(session.id)!!.desired)
        assertEquals(0, control.submissions)
        assertTrue(store.execution.intents().isEmpty())
        assertEquals(1, store.execution.sessions(id).size)
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `a Spot shortage moves pending preparation and solves to on-demand while preserving frozen inputs`(preparation: Boolean) {
        val policy = fallbackPolicy()
        val fallback = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, pendingPlacement = policy.first::apply)
        val id = setup(preparation = preparation, admitting = fallback)
        control.allocations.clear()
        val original = session
        val frozen = manifest
        val submitted = store.execution.submission(original.id)
        fallback.reconcile()
        assertEquals(Desired.RUN, store.execution.session(original.id)!!.desired)
        policy.second()
        fallback.reconcile()
        val next = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertEquals("on-demand", store.execution.placement(next.id).nodeClass)
        assertEquals(frozen.copy(session = next.id), store.execution.manifest(next.id))
        assertEquals(submitted, store.execution.submission(original.id), "original submissions remain immutable")
        assertEquals("placement-spot-unavailable", store.execution.reports(id).single { it.session.id == original.id }.observation)
        assertEquals(0, store.execution.failureCount(id)); assertNull(store.job(id)!!.runningSince)
        repeat(3) { fallback.reconcile() }
        assertEquals(2, store.execution.sessions(id).size, "fallback does not spend retries or spin sessions")
        val replacement = store.execution.submission(next.id)
        NomadBackend(Store(file), control, artifacts, { root.resolve("jobs/$it") }, pendingPlacement = policy.first::apply).reconcile()
        assertEquals(replacement, store.execution.submission(next.id), "restart preserves the on-demand placement")
    }

    @Test fun `a Spot shortage never retires a bound worker or splits its paired row`() {
        val id = setup(); register()
        val row = backend().claim(session.id, token, "allocation")!!
        val policy = fallbackPolicy(); policy.second()
        val fallback = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, pendingPlacement = policy.first::apply)
        repeat(3) { fallback.reconcile() }
        assertEquals(Desired.RUN, store.execution.session(session.id)!!.desired)
        assertEquals("fixture", store.execution.placement(session.id).nodeClass)
        assertEquals(row, fallback.claim(session.id, token, "allocation"))
        assertEquals(1, store.execution.sessions(id).size)
    }

    @Test fun `two explicit preparation interruptions move only the replacement to configured on-demand`() {
        val policy = fallbackPolicy(shortage = false); policy.second()
        val stable = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, pendingPlacement = policy.first::apply)
        val id = setup(preparation = true, admitting = stable); register()
        var allocation = "allocation"
        repeat(2) { index ->
            val frozen = store.execution.manifest(session.id)
            val claim = stable.claim(session.id, token, allocation)!!
            if (index == 1) {
                val interrupted = session
                val interruptedToken = token
                repeat(2) { slot -> setup(name = "pending-$slot", preparation = true, sessionId = "pending-$slot", admitting = stable) }
                control.allocations.remove("allocation")
                session = interrupted
                token = interruptedToken
            }
            val snapshot = ResourceCheckpoint(100, session.budget, "cgroup-v2-hard", "200000 100000", "1073741824",
                mapOf("cpu.stat" to "usage_usec 1000"), "worker-cumulative-lower-bound", "provider-interruption")
            store.execution.resourceCheckpoint(claim.owner, snapshot)
            stable.reconcile()
            val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
            assertEquals(if (index == 0) "fixture" else "on-demand", store.execution.placement(replacement.id).nodeClass)
            assertEquals(frozen.copy(session = replacement.id), store.execution.manifest(replacement.id))
            allocation = "replacement-$index"
            useReplacement(id, allocation, "node-$index")
        }
        assertEquals(2, Store(file).execution.preparationInterruptions(id, "fixture"))
        assertEquals(0, store.execution.preparationInterruptions(id, "another-pool"))
        assertEquals(2, store.execution.reports(id).count { it.resources?.cpuUsec == 1000L })
        val current = stable.claim(session.id, token, allocation)!!
        repeat(3) { stable.reconcile() }
        assertEquals(current, stable.claim(session.id, token, allocation), "the bound replacement keeps its own attempt")
        assertEquals(3, store.execution.sessions(id).size)
    }

    @Test fun `a provider warning after preparation acceptance does not count as lost preparation`() {
        val id = setup(preparation = true); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        store.execution.commit(claim.owner, IterationResult(emptyList(), preparation = PreparationResult(emptyList(), emptyList())))
        store.execution.resourceCheckpoint(claim.owner, ResourceCheckpoint(100, session.budget, "cgroup-v2-hard",
            "200000 100000", "1073741824", mapOf("cpu.stat" to "usage_usec 1000"), "worker-cumulative-lower-bound", "provider-interruption"))
        assertEquals(0, store.execution.preparationInterruptions(id, "fixture"))
        assertEquals(1, store.execution.accepted(id).size)
        assertEquals(1000L, store.execution.reports(id).single().resources?.cpuUsec)
    }

    private fun fallbackPolicy(shortage: Boolean = true): Pair<NomadSpotFallback, () -> Unit> {
        val spot = CapacityPool("spot", "fixture", 4, 8192, 4, setOf("arch:x86_64"), onDemandFallback = "on-demand")
        val demand = spot.copy(id = "on-demand", nodeClass = "on-demand", market = CapacityMarket.ON_DEMAND, onDemandFallback = null)
        val capacity = CapacitySettings(listOf(spot, demand))
        val template = NomadBatchJob("placeholder", NomadPlatform.LINUX, "fixture", NomadCpuCapacity(4000, 4), ResourceBudget(2000, 1024, 2),
            listOf("worker"), "registry/worker@sha256:" + "d".repeat(64))
        val original = NomadQueueTarget(template, spot.tags)
        val queue = NomadQueueSettings("release", "https://lab.example", listOf(original,
            original.copy(template = template.copy(nodeClass = demand.nodeClass), market = CapacityMarket.ON_DEMAND)))
        var enabled = false
        val snapshot = CapacitySnapshot(now(), 0, CapacityDecision(emptyMap(), emptyList(), emptyList(), emptyMap()), emptyList(), emptyMap(), capacity.pools,
            spotFallbacks = if (shortage) mapOf(spot.id to demand.id) else emptyMap())
        return NomadSpotFallback(ClusterSettings(queue, capacity), { snapshot.takeIf { enabled } },
            { store.job(it)?.experiment }, store.execution::preparationInterruptions) to { enabled = true }
    }

    @Test fun `terminal solve workers stop the finite run clock while the last accepted projection waits`() {
        val spec = ExperimentSpec("pressure-projection", profile = ProfileMain(main = "com.eignex.Main", runTimeoutSec = 60,
            classpath = listOf("tools/lib/*")), host = HostPlacement.AUTO)
        val id = setup(problems = 1, spec = spec); register()
        val owned = backend().claim(session.id, token, "allocation")!!
        var ready = false
        val held = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, solveAllowed = { false },
            projectResult = { _, _, work -> if (!ready) false else { work(); true } })
        store.execution.phase(owned.owner, "uploading")
        assertTrue(held.commit(owned.owner, IterationResult(owned.indices.map { ExecutionCaseResult(it, 0, now() - 1, now()) })))
        assertEquals(0, store.unclaimed(id))
        assertNull(held.claim(session.id, token, "allocation"))
        held.reconcile(); assertNotNull(store.job(id)!!.runningSince)
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "complete")
        repeat(3) { held.reconcile() }
        val waiting = store.job(id)!!
        assertEquals(Status.RUNNING, waiting.status); assertNull(waiting.runningSince)
        assertEquals(waiting.runMs, waiting.elapsedMs(now() + 120000))
        store.execution.expireRunDeadlines(now() + 120000)
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertEquals(1, store.execution.accepted(id).size); assertTrue(store.execution.ingested(id).isEmpty())
        ready = true; held.reconcile()
        assertEquals(Status.DONE, store.job(id)!!.status)
        assertEquals(waiting.runMs, store.job(id)!!.runMs)
        assertEquals(1, store.execution.accepted(id).size); assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `enqueue pressure holds only new solve identities and preserves idempotent existing sessions`() {
        val id = setup()
        val held = backend(solveAllowed = { false })
        val template = NomadBatchJob("placeholder", NomadPlatform.LINUX, "fixture", NomadCpuCapacity(4000, 4), manifest.budget,
            listOf("worker"), "registry/worker@sha256:" + "d".repeat(64))
        assertEquals(session, held.enqueue(id, manifest, template, "http://127.0.0.1:8091"))
        assertFailsWith<IllegalStateException> { held.enqueue(id, manifest.copy(session = "held-solve"), template, "http://127.0.0.1:8091") }
        assertEquals(1, store.execution.sessions(id).size); assertEquals(Status.QUEUED, store.job(id)!!.status)
        assertFalse(store.job(id)!!.paused); assertNull(store.job(id)!!.error)
    }

    @Test fun `journal pressure preserves owned results and allowance then waits without replacement spin`() {
        val spec = ExperimentSpec("pressure-clock", profile = ProfileMain(main = "com.eignex.Main", runTimeoutSec = 60,
            classpath = listOf("tools/lib/*")), host = HostPlacement.AUTO)
        val id = setup(problems = 3, spec = spec); register()
        val owned = backend().claim(session.id, token, "allocation")!!
        val frozen = manifest; val before = store.job(id)!!
        var allowed = false
        val held = backend(solveAllowed = { allowed })
        held.reconcile()
        assertEquals(Desired.RUN, store.execution.session(session.id)!!.desired)
        assertEquals(owned, held.claim(session.id, token, "allocation"))
        store.execution.renew(owned.owner)
        store.execution.phase(owned.owner, "uploading")
        assertTrue(held.commit(owned.owner, IterationResult(owned.indices.map { ExecutionCaseResult(it, 0, now() - 1, now()) })))
        assertNull(held.claim(session.id, token, "allocation"))
        assertNotNull(store.job(id)!!.runningSince, "the clock cannot stop before the real worker exits")
        held.reconcile(); assertNotNull(store.job(id)!!.runningSince)
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "complete")
        repeat(6) { held.reconcile() }
        val suspended = store.job(id)!!
        assertNull(suspended.runningSince); assertTrue(suspended.runMs >= before.runMs)
        assertEquals(suspended.runMs, suspended.elapsedMs(now() + 120000))
        store.execution.expireRunDeadlines(now() + 120000)
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertEquals(1, store.execution.sessions(id).size); assertEquals(1, store.execution.accepted(id).size)
        assertEquals(0, store.execution.failureCount(id)); assertEquals(before.experiment, suspended.experiment)
        assertEquals(before.priority, suspended.priority); assertEquals(before.paused, suspended.paused)
        allowed = true; held.reconcile()
        val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertEquals(frozen.copy(session = replacement.id), store.execution.manifest(replacement.id))
        assertEquals(suspended.runMs, store.job(id)!!.runMs)
        useReplacement(id, "after-pressure", "replacement-node")
        assertNotNull(store.job(id)!!.runningSince)
        assertEquals(suspended.runMs, store.job(id)!!.runMs)
        val next = held.claim(session.id, token, "after-pressure")!!
        assertTrue(next.indices.none { it in owned.indices })
    }

    @Test fun `pressure retires unbound solve submission without spin but still admits preparation`() {
        val id = setup()
        val frozen = manifest; val original = session
        var allowed = false
        val held = backend(solveAllowed = { allowed })
        repeat(6) { held.reconcile() }
        assertEquals(0, control.submissions)
        assertEquals(Desired.STOP, store.execution.session(original.id)!!.desired)
        assertEquals("journal-pressure", store.execution.reports(id).single().observation)
        assertEquals(1, store.execution.sessions(id).size); assertNull(store.job(id)!!.runningSince)
        assertTrue(store.execution.intents().isEmpty()); assertEquals(0, store.execution.failureCount(id))
        allowed = true; held.reconcile()
        val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertEquals(frozen.copy(session = replacement.id), store.execution.manifest(replacement.id))
        held.reconcile(); assertEquals(1, control.submissions)

        val preparing = setup(name = "preparation", preparation = true, sessionId = "preparation", admitting = held)
        allowed = false; held.reconcile(); register()
        val claim = held.claim(session.id, token, "allocation")!!
        assertEquals(ExecutionStore.PREPARATION, claim.owner.iteration)
        assertEquals(ExecutionClass.PREPARE, store.execution.session(session.id)!!.executionClass)
        assertTrue(store.execution.sessions(preparing).any { it.desired == Desired.RUN })
    }

    @Test fun `a full journal permits owned renewal logs progress and idempotent durable acceptance before idle204`() = testApplication {
        val id = setup(problems = 3); register()
        val owned = backend().claim(session.id, token, "allocation")!!
        val capture = "already durable capture".toByteArray(); val sha = ExecutionStore.digest(String(capture))
        val journal = ResultJournal(root.resolve("pressure-journal"), artifacts, maxBytes = 65536, start = false)
        val held = NomadBackend(store, control, journal, { root.resolve("jobs/$it") }, solveAllowed = journal::allowsNewSolve)
        application { workerApi(store, held, journal) { true } }
        suspend fun post(path: String, body: String) = client.post("/worker/v1/sessions/${session.id}/$path") {
            credentials()
            setBody(body)
        }
        try {
            journal.putAll(id, mapOf(sha to capture))
            var full = false
            for (n in 0 until 32) try { journal.putAll(id, mapOf(ExecutionStore.digest("filler-$n") to "filler-$n".toByteArray())) }
                catch (_: IllegalStateException) { full = true; break }
            assertTrue(full); assertFalse(journal.allowsNewSolve())
            val charged = journal.status().bytes
            val replay = post("claim", "{}")
            assertEquals(HttpStatusCode.OK, replay.status)
            assertEquals(owned, Json.decodeFromString<IterationClaim>(replay.bodyAsText()))
            assertEquals(HttpStatusCode.OK, post("renew", Json.encodeToString(owned.owner)).status)
            assertEquals(HttpStatusCode.NoContent, post("phase", Json.encodeToString(WorkerPhase(owned.owner, "executing"))).status)
            assertEquals(HttpStatusCode.NoContent, post("progress", Json.encodeToString(WorkerProgress(owned.owner, owned.indices.first()))).status)
            val log = client.put("/worker/v1/sessions/${session.id}/logs/${owned.indices.first()}/out?offset=0") {
                credentials()
                header("X-Lab-Attempt", Json.encodeToString(owned.owner)); setBody("owned progress")
            }
            assertEquals(HttpStatusCode.OK, log.status)
            assertEquals(HttpStatusCode.NoContent, post("phase", Json.encodeToString(WorkerPhase(owned.owner, "uploading"))).status)
            val result = IterationResult(owned.indices.map { ExecutionCaseResult(it, 0, now() - 1, now()) }, mapOf("${owned.indices.first()}.out" to sha))
            val body = Json.encodeToString(WorkerInlineCommit(owned.owner, result, mapOf(sha to Base64.getEncoder().encodeToString(capture))))
            repeat(2) { assertEquals(HttpStatusCode.NoContent, post("commit-inline", body).status) }
            assertEquals(charged, journal.status().bytes); assertEquals(1, store.execution.accepted(id).size)
            assertEquals(HttpStatusCode.NoContent, post("claim", "{}").status)
            assertEquals(Desired.DRAIN, store.execution.session(session.id)!!.desired)
            assertEquals(0, store.execution.failureCount(id))
        } finally { journal.close() }
    }

    @Test fun `solve staging reports live stages through the authenticated execution endpoint`() = testApplication {
        val id = setup(); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        assertEquals(2, claim.indices.size)
        val config = Config(dataDir = root, auth = Auth.Required(Password.hash("operator-password")), minFreeBytes = 0)
        application { workerApi(store, backend(), artifacts) { true } }
        externalServices {
            hosts("https://lab-operator.test") {
                api(config, store, HostReport("Test/Arm64", 4, "java"))
            }
        }
        suspend fun workerPost(path: String, body: String) = client.post("/worker/v1/sessions/session/$path") {
            credentials(); setBody(body)
        }
        suspend fun operatorReport(): ExecutionSessionReport {
            val response = client.get("https://lab-operator.test/jobs/$id/execution") {
                header(HttpHeaders.Authorization, "Basic " + Base64.getEncoder().encodeToString(":operator-password".toByteArray()))
            }
            assertEquals(HttpStatusCode.OK, response.status)
            return Json.decodeFromString<List<ExecutionSessionReport>>(response.bodyAsText()).single()
        }
        assertEquals(HttpStatusCode.NoContent, workerPost("phase", Json.encodeToString(WorkerPhase(claim.owner, "preparing"))).status)
        for ((index, stage) in listOf("download", "compiler-wait", "compilation").withIndex()) {
            val progress = PreparationProgress(stage, (index + 1) * 1000L, 500, emptyMap())
            val payload = Json.encodeToString(WorkerPreparationProgress(claim.owner, progress))
            assertEquals(HttpStatusCode.NoContent, workerPost("preparation-progress", payload).status)
            val report = operatorReport()
            assertEquals("preparing", report.phase)
            assertEquals(progress, report.preparation?.progress)
            assertContains(executionPage(id, listOf(report)).toString(), PreparationTrace.labels.getValue(stage))
            assertEquals(0, report.committed)
        }
        assertEquals(HttpStatusCode.NoContent, workerPost("phase", Json.encodeToString(WorkerPhase(claim.owner, "executing"))).status)
        val late = WorkerPreparationProgress(claim.owner, PreparationProgress("checkout", 4000, 1000, emptyMap()))
        assertEquals(HttpStatusCode.BadRequest, workerPost("preparation-progress", Json.encodeToString(late)).status)
        assertEquals("compilation", operatorReport().preparation?.progress?.stage)
        assertEquals(HttpStatusCode.NoContent, workerPost("phase", Json.encodeToString(WorkerPhase(claim.owner, "uploading"))).status)
        assertTrue(backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) })))
        assertEquals(1, operatorReport().committed)
    }

    @Test fun `packed data batches retain ownership and durability without accepting a partial row`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val journal = ResultJournal(root.resolve("batch-journal"), artifacts, start = false)
        val durableBackend = NomadBackend(store, control, journal, { root.resolve("jobs/$it") })
        application { workerApi(store, durableBackend, journal) { true } }
        val outputs = listOf("first capture", "second capture").associate { ExecutionStore.digest(it) to it.toByteArray() }
        suspend fun send(owner: AttemptOwner, sha: String, bytes: ByteArray): HttpResponse {
            val header = Json.encodeToString(WorkerPackedArtifacts(owner, listOf(ResultBlob(sha, bytes.size.toLong())))).toByteArray()
            return client.post("/worker/v1/sessions/${session.id}/uploads-packed") {
                credentials()
                setBody(java.nio.ByteBuffer.allocate(4 + header.size + bytes.size).putInt(header.size).put(header).put(bytes).array())
            }
        }
        try {
            val first = outputs.entries.first()
            assertEquals(HttpStatusCode.Conflict, send(claim.owner.copy(token = "wrong"), first.key, first.value).status)
            assertEquals(HttpStatusCode.BadRequest, send(claim.owner, first.key, ByteArray(first.value.size)).status)
            assertEquals(0, journal.status().batches); assertEquals(8192, journal.status().bytes)
            for ((sha, bytes) in outputs) {
                assertEquals(HttpStatusCode.NoContent, send(claim.owner, sha, bytes).status)
                assertEquals(HttpStatusCode.NoContent, send(claim.owner, sha, bytes).status)
                assertTrue(store.execution.accepted(id).isEmpty())
                assertFailsWith<IllegalArgumentException> { artifacts.file(id, sha) }
                journal.open(id, sha).use { assertContentEquals(bytes, it.readAllBytes()) }
            }
            assertEquals(2, journal.status().batches)
            val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) },
                mapOf("0.out" to outputs.keys.first(), "0.err" to outputs.keys.last()))
            repeat(2) {
                assertEquals(HttpStatusCode.NoContent, client.post("/worker/v1/sessions/${session.id}/commit") {
                    credentials()
                    setBody(Json.encodeToString(WorkerCommit(claim.owner, result)))
                }.status)
            }
            assertEquals(ExecutionStore.slim(result), store.execution.accepted(id).single().second)
            assertTrue(journal.drainGroup()); assertEquals(0, journal.status().batches)
            outputs.forEach { (sha, bytes) -> artifacts.open(id, sha).use { assertContentEquals(bytes, it.readAllBytes()) } }
        } finally { journal.close() }
    }

    @Test fun `data batches reject invalid bounds and fenced attempts without accepting cases`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        val journal = ResultJournal(root.resolve("bounded-batch-journal"), artifacts, start = false)
        application { workerApi(store, backend(), journal) { true } }
        suspend fun send(blobs: List<ResultBlob>, bytes: ByteArray = byteArrayOf()): HttpResponse {
            val header = Json.encodeToString(WorkerPackedArtifacts(claim.owner, blobs)).toByteArray()
            return client.post("/worker/v1/sessions/${session.id}/uploads-packed") {
                credentials()
                setBody(java.nio.ByteBuffer.allocate(4 + header.size + bytes.size).putInt(header.size).put(header).put(bytes).array())
            }
        }
        val bytes = "capture".toByteArray(); val sha = ExecutionStore.digest(String(bytes)); val blob = ResultBlob(sha, bytes.size.toLong())
        try {
            for (blobs in listOf(emptyList(), List(129) { blob }, listOf(blob, blob), listOf(blob.copy(bytes = PACKED_BYTES + 1L)))) {
                assertEquals(HttpStatusCode.BadRequest, send(blobs).status)
            }
            for (content in listOf(byteArrayOf(), bytes + byteArrayOf(1))) {
                assertEquals(HttpStatusCode.BadRequest, send(listOf(blob), content).status)
            }
            assertEquals(0, journal.status().batches); assertEquals(8192, journal.status().bytes)
            assertEquals(HttpStatusCode.NoContent, send(listOf(blob), bytes).status)
            store.execution.loseSession(session.id, "infrastructure:lost")
            assertEquals(HttpStatusCode.Conflict, send(listOf(blob), bytes).status)
            assertTrue(store.execution.accepted(id).isEmpty()); assertEquals(1, journal.status().batches)
        } finally { journal.close() }
    }

    @Test fun `pending placed preparations release cloud admission before image pull and worker registration`() {
        val id = setup(preparation = true)
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "pending")
        backend().reconcile()
        val pending = store.execution.sessions(id).single()
        assertEquals("node", pending.node); assertNull(pending.allocation)
        assertNull(store.job(id)!!.runningSince)
        assertTrue(PreparationAdmission(store).allows("fixture", false, 2))
        assertFailsWith<ExecutionFenced> { store.execution.claim(session.id, token, "allocation") }
    }

    @Test fun `scheduler retirement replaces unfinished work without calling a running task a software failure`() {
        val id = setup(); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(desired = "stop")
        backend().reconcile()
        assertEquals("retired:allocation-stopped", store.execution.reports(id).first().observation)
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertTrue(store.execution.sessions(id).any { it.id != session.id && it.desired == Desired.RUN })
        assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner) }
    }

    @Test fun `a reconnect keeps the original pair and its lease`() {
        val id = setup(); register()
        val original = control.allocations.getValue("allocation")
        val coordinator = backend()
        val claim = coordinator.claim(session.id, token, "allocation")!!
        assertEquals(listOf(0, 1), claim.indices)
        control.allocations["allocation"] = original.copy(client = "unknown")
        coordinator.reconcile()
        assertEquals(session.id, store.execution.sessions(id).single().id)
        assertEquals(Desired.RUN, store.execution.session(session.id)!!.desired)
        store.execution.renew(claim.owner)
        control.allocations["allocation"] = original
        coordinator.reconcile()
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) }, emptyMap())
        store.execution.phase(claim.owner, "uploading")
        assertTrue(coordinator.commit(claim.owner, result))
        assertEquals(listOf(0, 1), store.execution.accepted(id).single().second.cases.map { it.index })
    }

    @Test fun `a disconnect without recovery still fences and replaces the complete pair`() {
        val id = setup(); register()
        val original = control.allocations.getValue("allocation")
        val coordinator = backend()
        val first = coordinator.claim(session.id, token, "allocation")!!
        control.allocations["allocation"] = original.copy(client = "unknown")
        coordinator.reconcile()
        control.allocations["allocation"] = original.copy(client = "lost", desired = "stop")
        coordinator.reconcile()
        assertFailsWith<ExecutionFenced> { store.execution.renew(first.owner) }
        assertTrue(store.execution.accepted(id).isEmpty())
        useReplacement(id, "replacement", "replacement-node")
        val second = coordinator.claim(session.id, token, "replacement")!!
        assertEquals(first.indices, second.indices)
        assertTrue(second.owner.generation > first.owner.generation)
    }

    @Test fun `registration can retry during reconnect but still fences a stopped allocation`() = testApplication {
        setup()
        val original = control.allocations.getValue("allocation")
        application { workerApi(store, backend(), artifacts) { true } }
        suspend fun registerWorker(allocation: String = "allocation") = client.post("/worker/v1/sessions/${session.id}/register") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header("X-Lab-Allocation", allocation)
            header("X-Lab-Identity", jwt(allocation))
            setBody(Json.encodeToString(WorkerRegistration("release")))
        }
        control.allocations["allocation"] = original.copy(client = "unknown")
        assertEquals(HttpStatusCode.ServiceUnavailable, registerWorker().status)
        assertNull(store.execution.session(session.id)!!.allocation)
        control.allocations["allocation"] = original.copy(client = "unknown", desired = "stop")
        assertEquals(HttpStatusCode.Conflict, registerWorker().status)
        assertNull(store.execution.session(session.id)!!.allocation)
        control.allocations["allocation"] = original
        assertEquals(HttpStatusCode.OK, registerWorker().status)
        assertEquals("allocation", store.execution.session(session.id)!!.allocation)
        control.allocations["superseded"] = original.copy(id = "superseded", client = "unknown")
        assertEquals(HttpStatusCode.Conflict, registerWorker("superseded").status)
        store.execution.loseSession(session.id, "infrastructure:lost")
        control.allocations["allocation"] = original.copy(client = "unknown")
        assertEquals(HttpStatusCode.Conflict, registerWorker().status)
    }

    @Test fun `replacement of a pre-upgrade session acquires the reconnect policy`() {
        val id = setup()
        val submission = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
        val group = submission.getValue("TaskGroups").jsonArray.single().jsonObject
        val oldGroup = JsonObject(group + ("Disconnect" to buildJsonObject {
            put("LostAfter", 0); put("Replace", true); put("Reconcile", "keep_replacement")
        }))
        val oldSubmission = JsonObject(submission + ("TaskGroups" to JsonArray(listOf(oldGroup)))).toString()
        store.executionTransaction { db ->
            db.sqlUpdate("UPDATE execution_outbox SET payload = ? WHERE id = ?", oldSubmission, "${session.id}:submit")
        }
        store.execution.loseSession(session.id, "infrastructure:lost")
        backend().reconcile()
        val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
        val next = Json.parseToJsonElement(store.execution.submission(replacement.id)).jsonObject
        val disconnect = next.getValue("TaskGroups").jsonArray.single().jsonObject.getValue("Disconnect").jsonObject
        assertEquals(60_000_000_000L, disconnect.getValue("LostAfter").jsonPrimitive.long)
        assertFalse(disconnect.getValue("Replace").jsonPrimitive.boolean)
        assertEquals(oldSubmission, store.execution.submission(session.id))
    }

    @Test fun `only registration itself skips worker authentication, not a route whose last segment is register`() = testApplication {
        setup(1); register()
        application { workerApi(store, backend(), artifacts) { true } }
        // Unauthenticated: refused as fenced (409) before the handler, not reached and failing on a missing session.
        assertEquals(HttpStatusCode.Conflict, client.get("/worker/v1/sessions/session/gradle-cache/register").status)
        assertEquals(HttpStatusCode.Conflict, client.get("/worker/v1/sessions/session/inputs/register").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/worker/v1/sessions/session/register").status, "registration is a POST")
    }

    @Test fun `authenticated cost evidence survives fencing without permitting late work or foreign attempts`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        application { workerApi(store, backend(), artifacts) { false } }
        store.execution.loseSession(session.id, "infrastructure:lost")
        val snapshot = ResourceCheckpoint(10, session.budget, "cgroup-v2-hard", "200000 100000", "1073741824",
            mapOf("cpu.stat" to "usage_usec 100"), "worker-cumulative-lower-bound")
        suspend fun send(owner: AttemptOwner): HttpResponse = client.post("/worker/v1/sessions/session/resource-checkpoint") {
            credentials()
            setBody(Json.encodeToString(WorkerResourceCheckpoint(owner, snapshot)))
        }
        assertEquals(HttpStatusCode.Conflict, send(claim.owner.copy(token = "wrong")).status)
        assertEquals(HttpStatusCode.NoContent, send(claim.owner).status)
        assertEquals(100L, store.execution.reports(id).single().resources!!.cpuUsec)
        assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner) }
        assertTrue(store.execution.accepted(id).isEmpty())
    }

    @ParameterizedTest @ValueSource(strings = ["executing", "uploading"])
    fun `deadline diagnostics survive execution and upload expiry without accepting a partial row`(phase: String) = testApplication {
        val spec = ExperimentSpec("deadline-diagnostics", host = HostPlacement.AUTO, grid = mapOf("x" to listOf("a", "b")),
            profile = ProfileMain(main = "com.eignex.Main", runTimeoutSec = 60, classpath = listOf("tools/lib/*")))
        val id = setup(1, spec); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        assertEquals(2, claim.indices.size)
        store.execution.phase(claim.owner, phase)
        val text = "{\"diagnostic\":true}"
        val capture = WorkerDiagnosticFile(text.length.toLong(), Base64.getEncoder().encodeToString(text.toByteArray()))
        val body = WorkerDiagnosticFiles(mapOf("cases/0/out/result.json" to capture, "0.termination" to capture), false)
        application { workerApi(store, backend(), artifacts) { false } }
        suspend fun send(owner: AttemptOwner = claim.owner, value: WorkerDiagnosticFiles = body) =
            client.post("/worker/v1/sessions/${session.id}/deadline-diagnostics") {
                credentials()
                header("X-Lab-Attempt", Json.encodeToString(owner)); setBody(Json.encodeToString(value))
            }
        assertEquals(HttpStatusCode.Conflict, send().status, "a live row cannot publish failed diagnostics")
        store.execution.runTimedOut(claim.owner)
        assertEquals(HttpStatusCode.Conflict, send(claim.owner.copy(token = "wrong")).status)
        assertEquals(HttpStatusCode.BadRequest, send(value = body.copy(files = mapOf("cases/999/result.json" to capture))).status)
        repeat(2) { assertEquals(HttpStatusCode.NoContent, send().status) }
        val location = WorkerDiagnostics.path(root.resolve("jobs/$id"), claim.owner)
        assertEquals(text, Files.readString(location.resolve("cases/0/out/result.json")))
        val receipt = Json.parseToJsonElement(Files.readString(location.resolve("receipt.json"))).jsonObject
        assertEquals(false, receipt.getValue("accepted").jsonPrimitive.boolean)
        assertEquals(claim.owner.generation, receipt.getValue("generation").jsonPrimitive.int)
        assertFalse(receipt.toString().contains(claim.owner.token))
        assertFalse(Files.exists(root.resolve("jobs/$id/cases/0/out/result.json")))
        val restarted = Store(file)
        assertTrue(restarted.execution.accepted(id).isEmpty())
        assertTrue(restarted.plans.cases(id).all { it.record == null })
        assertEquals(Status.FAILED, restarted.job(id)!!.status)
        assertFailsWith<ExecutionFenced> { restarted.execution.renew(claim.owner) }
        assertFailsWith<ExecutionFenced> { restarted.execution.commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) })) }
        assertFailsWith<ExecutionFenced> { restarted.execution.authorizeDeadlineDiagnostics(claim.owner, now() + 121_000) }
        assertEquals(HttpStatusCode.BadRequest, send(value = body.copy(limited = true)).status, "retained snapshots are immutable")
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `large result paths retain complete records and enforce fenced idempotent acceptance`(packed: Boolean) = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val journal = ResultJournal(root.resolve("large-journal"), artifacts, start = false)
        val durableBackend = NomadBackend(store, control, journal, { root.resolve("jobs/$it") })
        application { workerApi(store, durableBackend, journal) { true } }
        val capture = "full capture".toByteArray(); val sha = ExecutionStore.digest(String(capture))
        val record = buildJsonObject { put("assignment", "λ".repeat(PACKED_HEADER_BYTES / 2 + 100)) }.toString()
        val result = IterationResult(claim.indices.mapIndexed { i, index -> ExecutionCaseResult(index, 0, 1, 2, if (i == 0) record else null) }, mapOf("0.out" to sha))
        if (!packed) journal.putAll(id, mapOf(sha to capture))
        suspend fun send(owner: AttemptOwner, large: Boolean): HttpResponse {
            val payload = if (packed) {
                val header = Json.encodeToString(WorkerPackedCommit(owner, result, listOf(ResultBlob(sha, capture.size.toLong())))).toByteArray()
                assertTrue(header.size > PACKED_HEADER_BYTES)
                java.nio.ByteBuffer.allocate(4 + header.size + capture.size).putInt(header.size).put(header).put(capture).array()
            } else Json.encodeToString(WorkerCommit(owner, result)).toByteArray().also { assertTrue(it.size > PACKED_HEADER_BYTES) }
            val path = (if (packed) "commit-packed" else "commit") + if (large) "-large" else ""
            return client.post("/worker/v1/sessions/${session.id}/$path") {
                credentials()
                setBody(payload)
            }
        }
        try {
            assertEquals(HttpStatusCode.BadRequest, send(claim.owner, false).status)
            assertTrue(store.execution.accepted(id).isEmpty())
            assertEquals(HttpStatusCode.Conflict, send(claim.owner.copy(generation = claim.owner.generation + 1), true).status)
            assertEquals(HttpStatusCode.NoContent, send(claim.owner, true).status)
            assertEquals(HttpStatusCode.NoContent, send(claim.owner, true).status)
            assertEquals(ExecutionStore.slim(result), store.execution.accepted(id).single().second)
        } finally { journal.close() }
    }

    @Test fun `packed results enforce ownership and checksums before durable acceptance and replay`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val journal = ResultJournal(root.resolve("packed-journal"), artifacts, start = false)
        val durableBackend = NomadBackend(store, control, journal, { root.resolve("jobs/$it") })
        application { workerApi(store, durableBackend, journal) { true } }
        val bytes = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
        val sha = sha256Hex(bytes)
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) }, mapOf("0.out" to sha))
        suspend fun send(owner: AttemptOwner, content: ByteArray): HttpResponse {
            val header = Json.encodeToString(WorkerPackedCommit(owner, result, listOf(ResultBlob(sha, bytes.size.toLong())))).toByteArray()
            val body = java.nio.ByteBuffer.allocate(4 + header.size + content.size).putInt(header.size).put(header).put(content).array()
            return client.post("/worker/v1/sessions/${session.id}/commit-packed") {
                credentials()
                setBody(body)
            }
        }
        try {
            assertEquals(HttpStatusCode.Conflict, send(claim.owner.copy(generation = claim.owner.generation + 1), bytes).status)
            assertEquals(HttpStatusCode.BadRequest, send(claim.owner, ByteArray(bytes.size)).status)
            assertEquals(0, journal.status().batches); assertTrue(store.execution.accepted(id).isEmpty())
            assertEquals(HttpStatusCode.NoContent, send(claim.owner, bytes).status)
            assertEquals(HttpStatusCode.NoContent, send(claim.owner, bytes).status)
            assertEquals(1, journal.status().batches); assertEquals(1, store.execution.accepted(id).size)
            durableBackend.reconcile()
            assertEquals(Status.DONE, store.job(id)!!.status)
            assertFalse(Files.exists(root.resolve("jobs/$id/0.out")), "ordinary command outputs stay single-copy in the artifact store")
            assertEquals(sha, journal.open(id, sha).use { sha256Hex(it.readAllBytes()) })
            assertFailsWith<IllegalArgumentException> { artifacts.file(id, sha) }
            assertTrue(journal.drainOne()); assertEquals(sha, hashFile(artifacts.file(id, sha)))
        } finally { journal.close() }
    }

    @Test fun `journaled acceptance survives coordinator restart and projects while the external store is unavailable`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val offline = object : ArtifactStore by artifacts {
            override fun putComplete(job: Long, blobs: List<ResultBlob>, source: (ResultBlob) -> java.io.InputStream) { error("external unavailable") }
            override fun putAll(job: Long, blobs: Map<String, ByteArray>) { error("external unavailable") }
        }
        val directory = root.resolve("journal")
        val journal = ResultJournal(directory, offline, start = false)
        val durableBackend = NomadBackend(store, control, journal, { root.resolve("jobs/$it") })
        val bytes = "journaled capture".toByteArray(); val sha = ExecutionStore.digest(String(bytes))
        val body = WorkerInlineCommit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) },
            mapOf("cases/0/profile-x/capture.jfr" to sha)),
            mapOf(sha to Base64.getEncoder().encodeToString(bytes)))
        application { workerApi(store, durableBackend, journal) { true } }
        try {
            val response = client.post("/worker/v1/sessions/${session.id}/commit-inline") {
                credentials()
                setBody(Json.encodeToString(body))
            }
            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals(1, store.execution.accepted(id).size)
            assertFailsWith<IllegalArgumentException> { artifacts.file(id, sha) }
        } finally { journal.close() }
        ResultJournal(directory, artifacts, start = false).use { recovered ->
            val freshStore = Store(root.resolve("lab.db"))
            NomadBackend(freshStore, control, recovered, { root.resolve("jobs/$it") }).reconcile()
            assertEquals(String(bytes), Files.readString(root.resolve("jobs/$id/cases/0/profile-x/capture.jfr")))
            assertEquals(Status.DONE, freshStore.job(id)!!.status)
            assertTrue(recovered.drainOne()); assertEquals(0, recovered.status().batches)
            assertEquals(String(bytes), Files.readString(artifacts.file(id, sha)))
        }
    }

    @Test fun `small durable commits remain responsive when all bulk upload workers are blocked`() {
        setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val entered = CountDownLatch(4); val release = CountDownLatch(1)
        val blocked = object : ArtifactStore by artifacts {
            override fun put(job: Long, sha: String, bytes: Long, offset: Long, input: java.io.InputStream): Long {
                entered.countDown(); check(release.await(10, SECONDS))
                return artifacts.put(job, sha, bytes, offset, input)
            }
        }
        val server = embeddedServer(Netty, configure = {
            connectors.add(EngineConnectorBuilder().apply { host = "127.0.0.1"; port = 0 })
        }) { workerApi(store, backend(), blocked) { true } }.start()
        try {
            val port = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().single().port }
            JavaHttpClient.newHttpClient().use { http ->
                fun request(path: String) = JavaHttpRequest.newBuilder(URI("http://127.0.0.1:$port/worker/v1/sessions/${session.id}/$path"))
                    .timeout(Duration.ofSeconds(3)).header("Authorization", "Bearer $token")
                    .header("X-Lab-Allocation", "allocation").header("X-Lab-Identity", jwt())
                val uploads = (0..3).map { index ->
                    val bytes = "bulk-$index".toByteArray(); val sha = ExecutionStore.digest(String(bytes))
                    http.sendAsync(request("uploads/$sha?bytes=${bytes.size}&offset=0").header("X-Lab-Attempt", Json.encodeToString(claim.owner))
                        .PUT(JavaHttpRequest.BodyPublishers.ofByteArray(bytes)).build(), JavaHttpResponse.BodyHandlers.ofString())
                }
                assertTrue(entered.await(2, SECONDS))
                val bytes = "small result".toByteArray(); val sha = ExecutionStore.digest(String(bytes))
                val body = WorkerInlineCommit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) }, mapOf("0.out" to sha)),
                    mapOf(sha to Base64.getEncoder().encodeToString(bytes)))
                val response = http.send(request("commit-inline").POST(JavaHttpRequest.BodyPublishers.ofString(Json.encodeToString(body))).build(), JavaHttpResponse.BodyHandlers.ofString())
                assertEquals(204, response.statusCode()); assertTrue(uploads.none { it.isDone })
                release.countDown(); uploads.forEach { assertEquals(200, it.get(3, SECONDS).statusCode()) }
            }
        } finally { release.countDown(); server.stop(0, 1000) }
    }

    @Test fun `cached signing keys preserve token expiry notice rotation and fail closed on expired refresh`() {
        setup()
        var clock = 0L
        val identity = NomadIdentity(control::jwks, monotonicMs = { clock })
        repeat(8) { identity.verify(jwt(), session, "allocation") }
        assertEquals(1, control.keyReads)
        assertFailsWith<IllegalArgumentException> { identity.verify(jwt(expires = now()/1000 - 1), session, "allocation") }
        control.keyId = "rotated"; clock = 1001
        identity.verify(jwt(kid = "rotated"), session, "allocation")
        assertEquals(2, control.keyReads)
        clock = 31_002; control.keyFailure = true
        assertFailsWith<IllegalStateException> { identity.verify(jwt(kid = "rotated"), session, "allocation") }
        control.keyFailure = false
        identity.verify(jwt(kid = "rotated"), session, "allocation")
    }

    @Test fun `small outputs commit durably in one request and lost acknowledgements remain idempotent`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val bytes = "inline capture".toByteArray(); val hash = ExecutionStore.digest(String(bytes))
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) }, mapOf("0.out" to hash))
        val body = WorkerInlineCommit(claim.owner, result, mapOf(hash to Base64.getEncoder().encodeToString(bytes)))
        application { workerApi(store, backend(), artifacts) { true } }
        suspend fun send(value: WorkerInlineCommit) = client.post("/worker/v1/sessions/${session.id}/commit-inline") {
            credentials()
            setBody(Json.encodeToString(value))
        }
        repeat(2) { assertEquals(HttpStatusCode.NoContent, send(body).status) }
        assertEquals(String(bytes), Files.readString(artifacts.file(id, hash)))
        assertEquals(1, store.execution.accepted(id).size)
        assertEquals(HttpStatusCode.Conflict, send(body.copy(result = result.copy(cases = result.cases.map { it.copy(exitCode = 1) }))).status)
        backend().reconcile()
        assertFalse(Files.exists(root.resolve("jobs/$id/0.out")), "ordinary command outputs stay single-copy in the artifact store")
        assertEquals(mapOf("0.out" to hash), store.execution.acceptedArtifacts(id))
        assertEquals(Status.DONE, store.job(id)!!.status)
    }

    @Test fun `bench pairs expose accepted worker provenance and preserve receipt retries`() = testApplication {
        val spec = ExperimentSpec("fixed-work", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO,
            configs = listOf(mapOf("label" to "before"), mapOf("label" to "after")))
        val id = setup(1, spec); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        assertEquals(2, claim.indices.size)
        store.execution.phase(claim.owner, "uploading")
        val observation = ResourceObservation("cgroup-v2-hard", manifest.budget, "200000 100000",
            "1073741824", "25", "Linux", "amd64", emptyMap(), "c".repeat(64), claim.parallel, claim.indices.size)
        val bytes = Json.encodeToString(observation).toByteArray()
        val hash = ExecutionStore.digest(String(bytes))
        val record = """{"schemaVersion":1,"caseId":"fixed-work-sat","metrics":{"nodes":100},"labExecution":{"policy":"spoofed"}}"""
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2, record, maxRssKiB = 1_048_576L * (it + 1)) },
            mapOf("nomad/${claim.owner.iteration.replace(':', '-')}-${claim.owner.generation}-resources.json" to hash))
        val body = WorkerInlineCommit(claim.owner, result, mapOf(hash to Base64.getEncoder().encodeToString(bytes)))
        application { workerApi(store, backend(), artifacts) { true } }
        repeat(2) {
            assertEquals(HttpStatusCode.NoContent, client.post("/worker/v1/sessions/${session.id}/commit-inline") {
                credentials()
                setBody(Json.encodeToString(body))
            }.status)
        }
        val cases = Store(file).plans.cases(id)
        val records = cases.map { assertNotNull(it.record).jsonObject }
        assertEquals(2, records.size)
        for ((case, accepted) in cases.zip(records)) {
            assertEquals("fixed-work-sat", accepted.getValue("caseId").jsonPrimitive.content)
            assertEquals(100, accepted.getValue("metrics").jsonObject.getValue("nodes").jsonPrimitive.int)
            assertEquals(hash, accepted.getValue("labExecution").jsonObject.getValue("receiptSha256").jsonPrimitive.content)
            assertEquals("cgroup-v2-hard", accepted.getValue("labExecution").jsonObject.getValue("frame").jsonObject.getValue("enforcement").jsonPrimitive.content)
            assertEquals(1_048_576L * (case.index + 1),
                accepted.getValue("labExecution").jsonObject.getValue("resources").jsonObject.getValue("maxRssKiB").jsonPrimitive.long)
        }
        // Each case's own peak memory, beside the attempt's shared frame.
        assertEquals(records[0]["labExecution"]!!.jsonObject["frame"], records[1]["labExecution"]!!.jsonObject["frame"])
        assertEquals(cases.map { it.arm to 1_048_576L * (it.index + 1) }, Store(file).plans.peakMemory(id))
        assertEquals(1, store.execution.accepted(id).size)
    }

    private class RegionalBlobs : BuildArchives {
        val objects = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        val gets = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun size(sha: String) = objects[sha]?.size?.toLong()
        override fun put(source: java.nio.file.Path, sha: String) { objects[sha] = Files.readAllBytes(source) }
        override fun get(sha: String, destination: java.nio.file.Path) { gets += sha; Files.write(destination, objects.getValue(sha)) }
    }

    @Test fun `regional outputs are accepted only at their declared size and fetched when the projection first reads them`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val results = RegionalBlobs()
        val journal = ResultJournal(root.resolve("regional-journal"), RegionalArtifactStore(artifacts, RegionalBlobs(), root.resolve("fetches"), results), start = false)
        val regionalBackend = NomadBackend(store, control, journal, { root.resolve("jobs/$it") })
        application { workerApi(store, regionalBackend, journal) { true } }
        val capture = ByteArray(64 * 1024) { (it % 13).toByte() }; val sha = sha256Hex(capture)
        val small = "small".toByteArray(); val smallSha = sha256Hex(small)
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) },
            mapOf("cases/0/profile-x/cli.jfr" to sha, "0.out" to smallSha), regionalBlobs = mapOf(sha to capture.size.toLong()))
        val body = WorkerInlineCommit(claim.owner, result, mapOf(smallSha to Base64.getEncoder().encodeToString(small)))
        suspend fun send(value: WorkerInlineCommit = body) = client.post("/worker/v1/sessions/${session.id}/commit-inline") {
            credentials()
            setBody(Json.encodeToString(value))
        }
        try {
            // Missing, or a different size than declared: refused as regional, never accepted on a hint.
            assertEquals(HttpStatusCode.UnprocessableEntity, send().status)
            results.objects[sha] = capture.copyOf(100)
            assertEquals(HttpStatusCode.UnprocessableEntity, send().status)
            assertTrue(store.execution.accepted(id).isEmpty())
            // A regional output must be one the result names.
            val foreign = "f".repeat(64)
            results.objects[foreign] = capture
            assertEquals(HttpStatusCode.BadRequest, send(body.copy(result = result.copy(regionalBlobs = result.regionalBlobs + (foreign to capture.size.toLong())))).status)
            results.objects[sha] = capture
            repeat(2) { assertEquals(HttpStatusCode.NoContent, send().status) }
            assertEquals(ExecutionStore.slim(result), store.execution.accepted(id).single().second)
            assertEquals(mapOf(sha to capture.size.toLong()), store.execution.acceptedRegionalBlobs(id))
            assertEquals(emptyList(), results.gets, "acceptance checks the store without reading the bytes")
            regionalBackend.reconcile()
            assertContentEquals(capture, Files.readAllBytes(root.resolve("jobs/$id/cases/0/profile-x/cli.jfr")))
            assertEquals(listOf(sha), results.gets)
            assertEquals(Status.DONE, store.job(id)!!.status)
        } finally { journal.close() }
    }

    @Test fun `a regional output expired before its projection leaves the job complete and the output unavailable`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val results = RegionalBlobs()
        val regional = RegionalArtifactStore(artifacts, RegionalBlobs(), root.resolve("fetches"), results)
        val regionalBackend = NomadBackend(store, control, regional, { root.resolve("jobs/$it") })
        application { workerApi(store, regionalBackend, regional) { true } }
        val capture = "an expiring capture".toByteArray(); val sha = sha256Hex(capture)
        results.objects[sha] = capture
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) },
            mapOf("cases/0/profile-x/cli.jfr" to sha), regionalBlobs = mapOf(sha to capture.size.toLong()))
        val response = client.post("/worker/v1/sessions/${session.id}/commit") {
            credentials()
            setBody(Json.encodeToString(WorkerCommit(claim.owner, result)))
        }
        assertEquals(HttpStatusCode.NoContent, response.status)
        results.objects.clear()
        regionalBackend.reconcile()
        assertFalse(Files.exists(root.resolve("jobs/$id/cases/0/profile-x/cli.jfr")))
        assertTrue(store.execution.events(id).any { it.detail == "regional-result-unavailable:cases/0/profile-x/cli.jfr:$sha" })
        assertEquals(Status.DONE, store.job(id)!!.status)
    }

    @Test fun `ordinary bench outputs and non-profile regional blobs stay lazy without duplicating into jobs`() = testApplication {
        val spec = ExperimentSpec("bench-single-copy", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val id = setup(1, spec); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val results = RegionalBlobs()
        val regional = RegionalArtifactStore(artifacts, RegionalBlobs(), root.resolve("fetches"), results)
        val regionalBackend = NomadBackend(store, control, regional, { root.resolve("jobs/$it") })
        application { workerApi(store, regionalBackend, regional) { true } }
        val bigStdout = ByteArray(64 * 1024) { (it % 11).toByte() }; val bigSha = sha256Hex(bigStdout)
        val smallOut = "small out".toByteArray(); val smallSha = sha256Hex(smallOut)
        val term = "1 timeout\n".toByteArray(); val termSha = sha256Hex(term)
        results.objects[bigSha] = bigStdout
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) },
            mapOf("cases/0/out/cli.stdout" to bigSha, "0.out" to smallSha, "0.termination" to termSha),
            regionalBlobs = mapOf(bigSha to bigStdout.size.toLong()))
        val body = WorkerInlineCommit(claim.owner, result, mapOf(
            smallSha to Base64.getEncoder().encodeToString(smallOut),
            termSha to Base64.getEncoder().encodeToString(term),
        ))
        val response = client.post("/worker/v1/sessions/${session.id}/commit-inline") {
            credentials()
            setBody(Json.encodeToString(body))
        }
        assertEquals(HttpStatusCode.NoContent, response.status)
        regionalBackend.reconcile()
        assertEquals(Status.DONE, store.job(id)!!.status)
        assertEquals(emptyList(), results.gets, "non-profile regional blobs are not eagerly downloaded at projection time")
        assertFalse(Files.exists(root.resolve("jobs/$id/cases/0/out/cli.stdout")))
        assertFalse(Files.exists(root.resolve("jobs/$id/0.out")))
        assertEquals("1 timeout\n", Files.readString(root.resolve("jobs/$id/0.termination")), "termination markers still project")
        assertTrue(artifacts.contains(id, smallSha))
        assertEquals(mapOf(bigSha to bigStdout.size.toLong()), store.execution.acceptedRegionalBlobs(id))
    }

    @Test fun `solves sign only their own result uploads and a refusing signer is not an outage`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val signed = java.util.concurrent.CopyOnWriteArrayList<String>()
        var refuse = false
        val signer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        signer.createContext("/") { exchange ->
            val text = String(exchange.requestBody.readAllBytes()); signed += text
            if (refuse) { exchange.sendResponseHeaders(400, -1); exchange.close(); return@createContext }
            val key = Json.parseToJsonElement(text).jsonObject.getValue("key").jsonPrimitive.content
            val reply = """{"url":"https://bucket.example/$key","headers":{"If-None-Match":"*"}}""".toByteArray()
            exchange.sendResponseHeaders(200, reply.size.toLong()); exchange.responseBody.write(reply); exchange.close()
        }
        signer.start()
        try {
            application { workerApi(store, backend(), artifacts, inputSigner = URI("http://127.0.0.1:${signer.address.port}/")) { true } }
            val sha = "a".repeat(64)
            suspend fun sign(signature: InputSignature, owner: AttemptOwner = claim.owner) = client.post("/worker/v1/sessions/${session.id}/input-signature") {
                credentials()
                header("X-Lab-Attempt", Json.encodeToString(owner))
                setBody(Json.encodeToString(InputSignature.serializer(), signature))
            }
            for (refused in listOf(InputSignature("PUT", "input-blobs/$sha", sha, 10), InputSignature("PUT", "build-blobs/$sha", sha, 10),
                InputSignature("PUT", ResultBlobs.key(sha), sha), InputSignature("PUT", ResultBlobs.key(sha), sha, ResultBlobs.MAX_BYTES + 1),
                InputSignature("PUT", ResultBlobs.key(sha), "b".repeat(64), 10), InputSignature("GET", ResultBlobs.key(sha), sha, 10),
                InputSignature("GET", ResultBlobs.key(sha)), InputSignature("HEAD", ResultBlobs.key(sha)),
                InputSignature("GET", "corpus/../secret"), InputSignature("HEAD", "input-blobs/$sha", sha),
                InputSignature("GET", "input-blobs/$sha", bytes = 10))) {
                assertEquals(HttpStatusCode.BadRequest, sign(refused).status, refused.toString())
            }
            assertTrue(signed.isEmpty())
            for (allowedRead in listOf(InputSignature("HEAD", "input-blobs/$sha"), InputSignature("GET", "input-blobs/$sha"),
                InputSignature("HEAD", "build-blobs/$sha"), InputSignature("GET", "build-blobs/$sha"),
                InputSignature("GET", "corpus/set/model.mzn"), InputSignature("GET", "corpus-packs/set.tar"))) {
                val read = sign(allowedRead)
                assertEquals(HttpStatusCode.OK, read.status, allowedRead.toString())
                assertEquals("https://bucket.example/${allowedRead.key}", Json.decodeFromString<SignedInput>(read.bodyAsText()).url)
            }
            signed.clear()
            val ok = sign(InputSignature("PUT", ResultBlobs.key(sha), sha, 10))
            assertEquals(HttpStatusCode.OK, ok.status)
            assertEquals("https://bucket.example/result-blobs/$sha", Json.decodeFromString<SignedInput>(ok.bodyAsText()).url)
            assertFalse("bytes" in signed.single(), "the store's signer sees only the operation it signs")
            assertEquals(HttpStatusCode.Conflict, sign(InputSignature("PUT", ResultBlobs.key(sha), sha, 10), claim.owner.copy(generation = 9)).status)
            refuse = true
            assertEquals(HttpStatusCode.UnprocessableEntity, sign(InputSignature("PUT", ResultBlobs.key(sha), sha, 10)).status)
        } finally { signer.stop(0) }
        assertTrue(store.execution.accepted(id).isEmpty())
    }

    @Test fun `inline outputs reject corrupt bytes and cancelled ownership before acceptance`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val hash = ExecutionStore.digest("expected")
        val body = WorkerInlineCommit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) }, mapOf("0.out" to hash)),
            mapOf(hash to Base64.getEncoder().encodeToString("corrupt".toByteArray())))
        application { workerApi(store, backend(), artifacts) { true } }
        suspend fun send() = client.post("/worker/v1/sessions/${session.id}/commit-inline") {
            credentials()
            setBody(Json.encodeToString(body))
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, send().status)
        assertTrue(store.execution.accepted(id).isEmpty())
        store.requestCancel(id)
        assertEquals(HttpStatusCode.Conflict, send().status)
        assertFailsWith<IllegalArgumentException> { artifacts.file(id, hash) }
    }

    @Test fun `automatic native work yields between iterations after another automatic job is reprioritized`() {
        nativePreemption("ordinary", "urgent")
    }

    @Test fun `local only native work yields between iterations to higher priority automatic work`() {
        nativePreemption("sweep@abc", "urgent")
    }

    @Test fun `local only native work yields between iterations to higher priority local only work`() {
        nativePreemption("sweep@abc", "other-sweep@abc")
    }

    @Test fun `a yielding native worker that names its claims takes no new row and drains once its rows end`() {
        val spec = ExperimentSpec("ordinary", problems = listOf(mapOf("suite" to "s")), grid = mapOf("x" to listOf("a", "b")),
            seeds = listOf(1), host = Experiments.AUTO_HOST)
        val id = setup(problems = 3, spec = spec, platform = NomadPlatform.MAC)
        store.setup(id, "a".repeat(40))
        register()
        val first = "1".repeat(32); val second = "2".repeat(32)
        val claim = backend().claim(session.id, token, "allocation", claimId = first)!!
        assertEquals(first, claim.claim)
        val waiting = store.create("urgent", "main", emptyList(), priority = -1, experiment = spec.copy(name = "urgent"))
        store.setPriority(waiting, 10)
        assertEquals(claim, backend().claim(session.id, token, "allocation", claimId = first), "a retried name keeps its row")
        assertNull(backend().claim(session.id, token, "allocation", claimId = second))
        assertEquals(Desired.RUN, store.execution.session(session.id)!!.desired, "its running row still owns the session")
        store.execution.phase(claim.owner, "uploading")
        assertTrue(backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) })))
        assertNull(backend().claim(session.id, token, "allocation", claimId = second))
        assertEquals(Desired.DRAIN, store.execution.session(session.id)!!.desired)
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `a yielding cloud solve session keeps its active row, drains with priority once idle, and does not thrash in reconcile`() {
        val spec = ExperimentSpec("cloud-low", problems = listOf(mapOf("suite" to "s")), grid = mapOf("x" to listOf("a")),
            seeds = listOf(1), host = Experiments.AUTO_HOST)
        var allowRow = true
        val cloudBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            cloudPriority = { _, _ -> allowRow }, cloudMayClaim = { _, _ -> allowRow })
        val id = setup(problems = 3, spec = spec, platform = NomadPlatform.LINUX, admitting = cloudBackend, parallel = 2)
        store.setup(id, "a".repeat(40))
        register()
        val first = "1".repeat(32); val second = "2".repeat(32)
        val claim = cloudBackend.claim(session.id, token, "allocation", claimId = first)!!
        assertEquals(first, claim.claim)

        // Higher-priority cloud work arrives while row `first` is still in flight.
        allowRow = false
        assertEquals(claim, cloudBackend.claim(session.id, token, "allocation", claimId = first), "a retried claim keeps its row")
        assertNull(cloudBackend.claim(session.id, token, "allocation", claimId = second), "no new row is issued while yielding")
        assertEquals(Desired.RUN, store.execution.session(session.id)!!.desired, "in-flight row is never drained or killed")

        // If the higher-priority session binds before `first` ends, yielding clears without draining.
        allowRow = true
        val resumedRow = cloudBackend.claim(session.id, token, "allocation", claimId = second)!!
        assertTrue(resumedRow.indices.none { it in claim.indices })

        // Now yield again and let both active rows finish: only the idle transition drains with observation "priority".
        allowRow = false
        store.execution.phase(claim.owner, "uploading")
        assertTrue(cloudBackend.commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) })))
        assertNull(cloudBackend.claim(session.id, token, "allocation", claimId = "3".repeat(32)))
        assertEquals(Desired.RUN, store.execution.session(session.id)!!.desired, "still holds second row")

        store.execution.phase(resumedRow.owner, "uploading")
        assertTrue(cloudBackend.commit(resumedRow.owner, IterationResult(resumedRow.indices.map { ExecutionCaseResult(it, 0, 1, 2) })))
        assertNull(cloudBackend.claim(session.id, token, "allocation", claimId = "3".repeat(32)))
        assertEquals(Desired.DRAIN, store.execution.session(session.id)!!.desired)
        assertEquals("priority", store.execution.observation(session.id))
        assertTrue(store.execution.events(id).any { it.detail == "yield:priority" })

        // Even if reconcile runs while the drained allocation is still exiting (overwriting `observation`),
        // completing it preserves "priority" and leaves re-admission to NomadQueue.
        cloudBackend.reconcile()
        assertEquals(Desired.DRAIN, store.execution.session(session.id)!!.desired)
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "complete")
        cloudBackend.reconcile()
        assertEquals(Desired.STOP, store.execution.session(session.id)!!.desired)
        assertEquals("priority", store.execution.observation(session.id))
        assertEquals(1, store.execution.sessions(id).size, "reconcile must not race NomadQueue to recreate a priority-yielded cloud session")
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `reconcile tracks placed unallocated cloud solve sessions without mutating node_id`() {
        val spec = ExperimentSpec("cloud-placed", problems = listOf(mapOf("suite" to "s")), grid = mapOf("x" to listOf("a")),
            seeds = listOf(1), host = Experiments.AUTO_HOST)
        var placed = emptySet<String>()
        val tracking = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            onPlacedPending = { placed = it })
        setup(problems = 2, spec = spec, platform = NomadPlatform.LINUX, admitting = tracking)
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "pending", node = "node-1")
        tracking.reconcile()
        assertEquals(setOf(session.id), placed, "pending allocation assigned to a node is reported as placed")
        assertNull(store.execution.session(session.id)!!.node, "node_id semantics for unallocated solves remain unchanged")

        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "pending", node = "")
        tracking.reconcile()
        assertTrue(placed.isEmpty(), "unplaced pending allocation clears placed set")
    }

    private fun nativePreemption(name: String, waitingName: String) {
        val spec = ExperimentSpec(name, problems = listOf(mapOf("suite" to "s")), grid = mapOf("x" to listOf("a", "b")),
            seeds = listOf(1), host = if ('@' in name) Experiments.LAB_HOST else Experiments.AUTO_HOST)
        val id = setup(spec = spec, platform = NomadPlatform.MAC)
        store.setup(id, "a".repeat(40))
        register()
        val claim = backend().claim(session.id, token, "allocation")!!
        val waiting = store.create(waitingName, "main", emptyList(), priority = -1, experiment = spec.copy(
            name = waitingName, host = if ('@' in waitingName) Experiments.LAB_HOST else Experiments.AUTO_HOST))
        store.setPriority(waiting, 10)

        // Priority edits cannot revoke a running pair or turn a retried claim into new ownership.
        assertEquals(claim, backend().claim(session.id, token, "allocation"))
        store.execution.renew(claim.owner)
        store.execution.phase(claim.owner, "uploading")
        assertTrue(backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) })))
        assertNull(backend().claim(session.id, token, "allocation"))
        assertEquals(Desired.DRAIN, store.execution.session(session.id)!!.desired)
        assertEquals(claim.indices.toSet(), store.job(id)!!.commands.filter { it.status == Status.DONE }.map { it.index }.toSet())
        assertTrue(store.job(id)!!.commands.filter { it.index !in claim.indices }.all { it.status == Status.QUEUED })

        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "complete")
        backend().reconcile()
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP }, "lower-priority work must not immediately replace itself")
        store.setPaused(waiting, true)
        backend().reconcile()
        val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
        val replacementToken = Json.parseToJsonElement(store.execution.submission(replacement.id)).jsonObject
            .getValue("TaskGroups").jsonArray[0].jsonObject.getValue("Tasks").jsonArray[0].jsonObject
            .getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
        store.execution.bind(replacement.id, replacementToken, "resume", "node", "release")
        val resumed = backend().claim(replacement.id, replacementToken, "resume")!!
        assertTrue(resumed.indices.none { it in claim.indices }, "accepted results survive yielding and resumption")
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `paused solve stops its clock after draining and resumes without losing accepted rows`() {
        val spec = ExperimentSpec("paused", profile = ProfileMain(main = "com.eignex.Main", runTimeoutSec = 60,
            classpath = listOf("tools/lib/*")), host = HostPlacement.AUTO)
        val id = setup(problems = 3, spec = spec); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.setPaused(id, true)
        backend().reconcile()
        assertEquals(Desired.DRAIN, store.execution.session(session.id)!!.desired)
        assertNotNull(store.job(id)!!.runningSince, "a draining row still consumes its allowance")
        store.execution.phase(claim.owner, "uploading")
        assertTrue(backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, now() - 1, now()) })))
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "complete")
        backend(Store(file)).reconcile()
        val paused = store.job(id)!!
        assertNull(paused.runningSince)
        assertEquals(paused.runMs, paused.elapsedMs(now() + 120_000))
        store.execution.expireRunDeadlines(now() + 120_000)
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertEquals(claim.indices.toSet(), store.job(id)!!.commands.filter { it.status == Status.DONE }.map { it.index }.toSet())

        store.setPaused(id, false)
        backend(Store(file)).reconcile()
        useReplacement(id, "resumed", "node")
        assertNotNull(store.job(id)!!.runningSince)
        assertEquals(paused.runMs, store.job(id)!!.runMs)
        assertTrue(store.execution.remainingRunMs(session.id)!! in 1L..60_000L)
        val resumed = backend().claim(session.id, token, "resumed")!!
        assertTrue(resumed.indices.none { it in claim.indices })
    }

    @Test fun `paused preparation freezes its clock after the worker drains across a restart`() {
        val spec = ExperimentSpec("paused-preparation", bench = BenchSpec("bench.json", runTimeoutSec = 60), host = HostPlacement.AUTO)
        val id = setup(spec = spec, preparation = true); register()
        assertNotNull(backend().claim(session.id, token, "allocation"))
        store.setPaused(id, true)
        backend().reconcile()
        assertNotNull(store.job(id)!!.runningSince)
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "complete")
        backend(Store(file)).reconcile()
        val paused = store.job(id)!!
        assertNull(paused.runningSince)
        assertEquals(paused.runMs, paused.elapsedMs(now() + 120_000))
        store.execution.expireRunDeadlines(now() + 120_000)
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
        assertEquals(1, store.execution.sessions(id).size)
    }

    @Test fun `reprioritization releases an unbound native reservation`() {
        val id = setup(platform = NomadPlatform.MAC)
        val waiting = store.create("urgent", "main", emptyList(), priority = 10,
            experiment = ExperimentSpec("urgent", problems = listOf(mapOf("suite" to "s"))))
        backend().reconcile()
        assertEquals(Desired.STOP, store.execution.session(session.id)!!.desired)
        assertEquals(0L to 0L, store.execution.nativeReservation())
        assertTrue(store.execution.sessions(waiting).isEmpty())
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `saturated log workers retry the final status after the job leaves the active set`() {
        val id = setup(); register()
        var available = false
        val delayed = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            writeLog = { _, write -> if (available) { write(); true } else false })
        delayed.reconcile(); store.requestCancel(id); delayed.reconcile()
        assertFalse(Files.exists(root.resolve("jobs/$id/job.log")))
        available = true; delayed.reconcile()
        assertContains(Files.readString(root.resolve("jobs/$id/job.log")), "CANCELLED")
    }

    @Test fun `blocked artifact upload leaves single call thread available for renewals and capacity`() {
        setup(1); backend().reconcile(); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val blocked = object : ArtifactStore by artifacts {
            override fun put(job: Long, sha: String, bytes: Long, offset: Long, input: java.io.InputStream): Long {
                entered.countDown(); check(release.await(10, SECONDS))
                return artifacts.put(job, sha, bytes, offset, input)
            }
        }
        val secret = "capacity-secret-".repeat(4)
        val key = root.resolve("capacity-token").also { Files.writeString(it, secret) }
        val inventory = root.resolve("inventory.json").also {
            Files.writeString(it, Json.encodeToString(CapacityInventory(now(), setOf("fixture"), emptyList())))
        }
        val pool = CapacityPool("fixture", "fixture", 4, 8192, 1, setOf("arch:x86_64"))
        val collector = CapacityCollector(CapacitySettings(listOf(pool)), listOf(inventory), key,
            root.resolve("capacity-state.json"), store, control, { true }, emptySet())
        collector.collect()
        val server = embeddedServer(Netty, configure = {
            connectors.add(EngineConnectorBuilder().apply { host = "127.0.0.1"; port = 0 })
            callGroupSize = 1; workerGroupSize = 1; connectionGroupSize = 1
        }) { workerApi(store, backend(), blocked) { true }; capacityApi(collector) }.start()
        try {
            val port = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().single().port }
            JavaHttpClient.newHttpClient().use { http ->
                fun request(path: String) = JavaHttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(3))
                fun worker(path: String) = request("/worker/v1/sessions/${session.id}/$path")
                    .header("Authorization", "Bearer $token").header("X-Lab-Allocation", "allocation").header("X-Lab-Identity", jwt())
                val bytes = "blocked upload".toByteArray(); val sha = ExecutionStore.digest(String(bytes))
                val upload = http.sendAsync(worker("uploads/$sha?bytes=${bytes.size}&offset=0")
                    .header("X-Lab-Attempt", Json.encodeToString(claim.owner))
                    .PUT(JavaHttpRequest.BodyPublishers.ofByteArray(bytes)).build(), JavaHttpResponse.BodyHandlers.ofString())
                assertTrue(entered.await(2, SECONDS))
                val capacity = http.send(request("/capacity/snapshot").header("Authorization", "Bearer $secret").GET().build(), JavaHttpResponse.BodyHandlers.ofString())
                assertEquals(200, capacity.statusCode())
                val renew = http.send(worker("renew").POST(JavaHttpRequest.BodyPublishers.ofString(Json.encodeToString(claim.owner))).build(), JavaHttpResponse.BodyHandlers.ofString())
                assertEquals(200, renew.statusCode())
                assertFalse(upload.isDone)
                release.countDown()
                assertEquals(200, upload.get(3, SECONDS).statusCode())
            }
        } finally { release.countDown(); server.stop(0, 1000) }
    }

    @Test fun `pending result copy never completes early and restart recovers the durable projection`() {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        val bytes = "accepted result".toByteArray(); val sha = ExecutionStore.digest(String(bytes))
        artifacts.put(id, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        store.execution.phase(claim.owner, "uploading")
        backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, now()-1, now(), "{}") },
            mapOf("cases/0/profile-x/capture.jfr" to sha)))
        val delayed = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, projectResult = { _, _, _ -> false })
        delayed.reconcile()
        assertTrue(store.execution.ingested(id).isEmpty())
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertFalse(Files.exists(root.resolve("jobs/$id/cases/0/profile-x/capture.jfr")))
        // Even pre-existing case checks cannot complete a job whose accepted files are still pending.
        claim.indices.forEach { store.execution.checkComplete(id, it, "valid") }
        assertFalse(store.execution.finishIfComplete(id))
        backend(Store(file)).reconcile()
        assertEquals(String(bytes), Files.readString(root.resolve("jobs/$id/cases/0/profile-x/capture.jfr")))
        assertEquals(Status.DONE, store.job(id)!!.status)
    }

    @Test fun `auto native worker finishes its iteration then yields to a sweep without an infrastructure failure`() {
        val id = setup(platform = NomadPlatform.MAC)
        register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.create("status-sweep@abc", "main", emptyList(), experiment = ExperimentSpec("status-sweep@abc",
            problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        assertTrue(store.execution.hasActiveAttempt(session.id))
        store.execution.phase(claim.owner, "uploading")
        assertTrue(backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) })))
        assertNull(backend().claim(session.id, token, "allocation"))
        assertEquals(Desired.DRAIN, store.execution.session(session.id)!!.desired)
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `cloud workers continue claiming while a local reference waits`() {
        setup(); register()
        store.create("reference", "main", emptyList(), experiment = ExperimentSpec("reference",
            problems = listOf(mapOf("suite" to "s")), base = mapOf("backend" to REFERENCE_BACKEND, "solver" to "gurobi")))
        assertNotNull(backend().claim(session.id, token, "allocation"))
        assertEquals(Desired.RUN, store.execution.session(session.id)!!.desired)
    }

    @Test fun `sharing policy retires a bound worker only after its current accepted iteration`() {
        val id = setup()
        backend().reconcile(); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        val frozen = store.execution.manifest(session.id)
        val changed = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, placementPolicy = { job ->
            JsonObject(job + ("Meta" to JsonObject(job.getValue("Meta").jsonObject + ("lab_per_host_parallel" to JsonPrimitive("4")))))
        })
        changed.reconcile()
        assertEquals(Desired.DRAIN, store.execution.session(session.id)!!.desired)
        store.execution.phase(claim.owner, "uploading")
        assertTrue(store.execution.commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) })))
        assertNull(store.execution.claim(session.id, token, "allocation"))
        assertEquals(frozen, store.execution.manifest(session.id))
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `default sharing strips old scheduler exclusions and retains operator exclusions`() {
        val template = NomadBatchJob("template", NomadPlatform.LINUX, "fixture", NomadCpuCapacity(4000, 4), ResourceBudget(1000, 1024),
            listOf("worker"), "registry/worker@sha256:" + "d".repeat(64), excludedNodes = setOf("operator"))
        val settings = NomadQueueSettings("release", "http://localhost:8091", listOf(NomadQueueTarget(template, setOf("arch:x86_64"))))
        val original = template.copy(excludedNodes = setOf("operator", "old-parallel-cap")).render()
        val policy = NomadPlacementPolicy(settings)
        val shared = policy.apply(original)
        val exclusions = shared.getValue("Constraints").jsonArray.filter { it.jsonObject["Operand"]?.jsonPrimitive?.content == "!=" }
        assertEquals(listOf("operator"), exclusions.map { it.jsonObject.getValue("RTarget").jsonPrimitive.content })
        assertEquals(original["TaskGroups"], shared["TaskGroups"])
        assertEquals(shared, policy.apply(shared))
    }

    @Test fun `approved worker patch replaces failed infrastructure while freezing all consumer inputs`() {
        val id = setup()
        val previous = session
        val frozen = manifest
        val before = store.execution.submission(session.id)
        val template = NomadBatchJob("template", NomadPlatform.LINUX, "fixture", NomadCpuCapacity(4000, 4), frozen.budget,
            listOf("worker"), "registry/patched@sha256:" + "e".repeat(64), environment = mapOf("LAB_JOBS_ARCHIVE" to "/archive"))
        val settings = NomadQueueSettings("patched", "http://localhost:8091", listOf(NomadQueueTarget(template, setOf("arch:x86_64"))), workerReplaces = setOf("release"))
        store.execution.loseSession(session.id, "infrastructure:worker-bug")
        val patched = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, workerRuntime = NomadWorkerRuntime(settings)::replace)
        patched.reconcile(); patched.reconcile()
        val next = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertEquals(frozen.copy(session = next.id, release = "patched"), store.execution.manifest(next.id))
        assertEquals(before, store.execution.submission(previous.id))
        val payload = Json.parseToJsonElement(store.execution.submission(next.id)).jsonObject
        val task = payload.getValue("TaskGroups").jsonArray.single().jsonObject.getValue("Tasks").jsonArray.single().jsonObject
        assertEquals(template.image, task.getValue("Config").jsonObject.getValue("image").jsonPrimitive.content)
        assertEquals("patched", task.getValue("Env").jsonObject.getValue("LAB_WORKER_RELEASE").jsonPrimitive.content)
        assertEquals("/archive", task.getValue("Env").jsonObject.getValue("LAB_JOBS_ARCHIVE").jsonPrimitive.content)
        assertEquals("/archive", NomadWorkerRuntime(settings).queue(settings.copy(release = "release")).targets.single()
            .template.environment["LAB_JOBS_ARCHIVE"])
        assertEquals(1, store.execution.failureCount(id), "the existing infrastructure-loss event is preserved")
        assertEquals(frozen.experiment, store.execution.manifest(next.id).experiment)
        assertEquals(frozen.bundles, store.execution.manifest(next.id).bundles)
    }

    @Test fun `worker runtime refresh drops retired targets and skips retired submission node classes`() {
        val keptTemplate = NomadBatchJob("native", NomadPlatform.MAC, "lab-native", NomadCpuCapacity(4000, 4),
            ResourceBudget(2000, 4096), listOf("/new/bin/eignex-lab", "worker"),
            environment = mapOf("LAB_WORKER_LAUNCHER" to "/new/bin/eignex-lab"))
        val retiredTemplate = NomadBatchJob("old-cloud", NomadPlatform.LINUX, "retired-cloud", NomadCpuCapacity(4000, 4),
            ResourceBudget(2000, 4096), listOf("worker"), "registry/old@sha256:" + "a".repeat(64))
        val frozen = NomadQueueSettings("old", "http://localhost:8091", listOf(
            NomadQueueTarget(keptTemplate.copy(command = listOf("/old/bin/eignex-lab", "worker"),
                environment = mapOf("LAB_WORKER_LAUNCHER" to "/old/bin/eignex-lab")), setOf("arch:arm64")),
            NomadQueueTarget(retiredTemplate, setOf("arch:x86_64")),
        ))
        val current = NomadQueueSettings("new", "http://localhost:8091",
            listOf(NomadQueueTarget(keptTemplate, setOf("arch:arm64"))), workerReplaces = setOf("old"))

        val refreshed = NomadWorkerRuntime(current).queue(frozen)
        assertEquals("new", refreshed.release)
        assertEquals(listOf("lab-native"), refreshed.targets.map { it.template.nodeClass })
        assertEquals("/new/bin/eignex-lab", refreshed.targets.single().template.environment["LAB_WORKER_LAUNCHER"])

        val retiredOnly = frozen.copy(targets = listOf(NomadQueueTarget(retiredTemplate, setOf("arch:x86_64"))))
        assertEquals(retiredOnly, NomadWorkerRuntime(current).queue(retiredOnly))

        val id = setup()
        val submission = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
        val untouched = NomadWorkerRuntime(current.copy(workerReplaces = setOf("release"))).replace(submission, manifest)
        assertEquals(submission to manifest, untouched)
    }

    @Test fun `worker runtime refresh appends newly configured compatible cloud targets without widening native-only recipes`() {
        val image = "registry/worker@sha256:" + "b".repeat(64)
        val nativeTemplate = NomadBatchJob("native", NomadPlatform.MAC, "lab-native", NomadCpuCapacity(4000, 4),
            ResourceBudget(2000, 4096), listOf("/new/bin/eignex-lab", "worker"))
        val hetznerTemplate = NomadBatchJob("hetzner", NomadPlatform.LINUX, "hetzner-linux-amd64", NomadCpuCapacity(8000, 8),
            ResourceBudget(4000, 8192), listOf("worker"), image)
        val ociTemplate = NomadBatchJob("oci", NomadPlatform.LINUX, "oci-linux-amd64-e3", NomadCpuCapacity(8000, 8),
            ResourceBudget(4000, 8192), listOf("worker"), image)
        val mismatchedOci = ociTemplate.copy(image = "registry/worker@sha256:" + "c".repeat(64))

        val frozen = NomadQueueSettings("old", "http://localhost:8091", listOf(
            NomadQueueTarget(nativeTemplate, setOf("arch:arm64")),
            NomadQueueTarget(hetznerTemplate, setOf("arch:x86_64")),
        ))
        // Approved replacement release appends newly configured cloud targets of the same OS.
        val replaced = NomadQueueSettings("new", "http://localhost:8091", listOf(
            NomadQueueTarget(nativeTemplate, setOf("arch:arm64")),
            NomadQueueTarget(hetznerTemplate, setOf("arch:x86_64")),
            NomadQueueTarget(ociTemplate, setOf("arch:x86_64")),
        ), workerReplaces = setOf("old"))
        val refreshedReplaced = NomadWorkerRuntime(replaced).queue(frozen)
        assertEquals("new", refreshedReplaced.release)
        assertEquals(listOf("lab-native", "hetzner-linux-amd64", "oci-linux-amd64-e3"),
            refreshedReplaced.targets.map { it.template.nodeClass })

        // Same release appends newly configured cloud targets only when their pinned image matches the frozen arch.
        val sameRelease = replaced.copy(release = "old", workerReplaces = emptySet())
        assertEquals(listOf("lab-native", "hetzner-linux-amd64", "oci-linux-amd64-e3"),
            NomadWorkerRuntime(sameRelease).queue(frozen).targets.map { it.template.nodeClass })
        val sameReleaseMismatch = sameRelease.copy(targets = listOf(
            NomadQueueTarget(nativeTemplate, setOf("arch:arm64")),
            NomadQueueTarget(hetznerTemplate.copy(image = mismatchedOci.image), setOf("arch:x86_64")),
            NomadQueueTarget(mismatchedOci, setOf("arch:x86_64")),
        ))
        assertEquals(listOf("lab-native", "hetzner-linux-amd64"),
            NomadWorkerRuntime(sameReleaseMismatch).queue(frozen).targets.map { it.template.nodeClass })

        // A native-only frozen recipe never gains cloud targets, and a cloud-only recipe never gains native.
        val nativeOnly = frozen.copy(targets = listOf(NomadQueueTarget(nativeTemplate, setOf("arch:arm64"))))
        assertEquals(listOf("lab-native"), NomadWorkerRuntime(replaced).queue(nativeOnly).targets.map { it.template.nodeClass })
        val cloudOnly = frozen.copy(targets = listOf(NomadQueueTarget(hetznerTemplate, setOf("arch:x86_64"))))
        assertEquals(listOf("hetzner-linux-amd64", "oci-linux-amd64-e3"),
            NomadWorkerRuntime(replaced).queue(cloudOnly).targets.map { it.template.nodeClass })

        // A new architecture not present in the frozen recipe is never appended (its source bundles were not published).
        val ociArmTemplate = NomadBatchJob("oci-arm", NomadPlatform.LINUX, "oci-linux-arm64", NomadCpuCapacity(8000, 8),
            ResourceBudget(4000, 8192), listOf("worker"), "registry/worker@sha256:" + "d".repeat(64))
        val withNewArch = replaced.copy(targets = replaced.targets + NomadQueueTarget(ociArmTemplate, setOf("arch:arm64")))
        assertEquals(listOf("lab-native", "hetzner-linux-amd64", "oci-linux-amd64-e3"),
            NomadWorkerRuntime(withNewArch).queue(frozen).targets.map { it.template.nodeClass })
        assertEquals(listOf("lab-native", "hetzner-linux-amd64", "oci-linux-amd64-e3"),
            NomadWorkerRuntime(withNewArch.copy(release = "old", workerReplaces = emptySet())).queue(frozen).targets.map { it.template.nodeClass })
    }

    private fun cpuNode(id: String, mhz: Int, nodeClass: String = "fixture", cores: Int = 4) = buildJsonObject {
        put("ID", id); put("NodeClass", nodeClass); put("Status", "ready"); put("SchedulingEligibility", "eligible")
        putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", mhz.toString()); put("cpu.numcores", cores.toString()) }
        putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
    }

    @Test fun `pending frozen work is recalibrated for replacement CPU frequency and completes`() {
        val id = setup(1)
        val previous = session
        val frozen = manifest
        val original = store.execution.submission(previous.id)
        control.allocations.clear()
        control.nodeInventory["replacement-node"] = cpuNode("replacement-node", 6000)

        backend().reconcile()
        backend(Store(file)).reconcile()

        val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
        val payload = control.jobs.getValue(replacement.nomadJobId)
        val task = payload.getValue("TaskGroups").jsonArray.single().jsonObject.getValue("Tasks").jsonArray.single().jsonObject
        assertEquals(3000, task.getValue("Resources").jsonObject.getValue("CPU").jsonPrimitive.int)
        assertTrue(payload.getValue("Constraints").jsonArray.any { it.jsonObject["LTarget"]?.jsonPrimitive?.content == "${'$'}{attr.cpu.usablecompute}" &&
            it.jsonObject["RTarget"]?.jsonPrimitive?.content == "6000" })
        assertEquals(frozen.copy(session = replacement.id), store.execution.manifest(replacement.id))
        assertEquals(original, store.execution.submission(previous.id))
        assertEquals(0, store.execution.failureCount(id))
        assertFalse(control.jobs.containsKey(previous.nomadJobId))

        useReplacement(id, "replacement-allocation", "replacement-node")
        val claim = backend().claim(session.id, token, "replacement-allocation")!!
        store.execution.phase(claim.owner, "uploading")
        backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, now() - 1, now(), "{}") }))
        backend().reconcile()
        assertEquals(Status.DONE, store.job(id)!!.status)
        assertEquals(2, store.job(id)!!.done)
    }

    @Test fun `a busy original CPU shape does not strand work beside a free compatible shape`() {
        control.nodeInventory["busy"] = cpuNode("busy", 4000)
        control.nodeInventory["free"] = cpuNode("free", 6000)
        control.nodeTasks["busy"] = listOf(buildJsonObject {
            put("ClientStatus", "running")
            putJsonObject("AllocatedResources") { putJsonObject("Tasks") { putJsonObject("worker") {
                putJsonObject("Cpu") { put("CpuShares", 4000) }; putJsonObject("Memory") { put("MemoryMB", 1024) }
            } } }
        })
        setup(1)
        val payload = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
        assertTrue(payload.getValue("Constraints").jsonArray.any { it.jsonObject["LTarget"]?.jsonPrimitive?.content == "${'$'}{attr.cpu.usablecompute}" &&
            it.jsonObject["RTarget"]?.jsonPrimitive?.content == "6000" })
        assertEquals(ResourceBudget(2000, 1024, 1), store.execution.manifest(session.id).budget)
    }

    @Test fun `CPU recalibration leaves an already bound allocation untouched`() {
        val id = setup(1); register()
        val original = store.execution.submission(session.id)
        control.nodeInventory["replacement"] = cpuNode("replacement", 6000)
        backend().reconcile()
        assertEquals(listOf(session.id), store.execution.sessions(id).filter { it.desired == Desired.RUN }.map { it.id })
        assertEquals(original, store.execution.submission(session.id))
        assertNotNull(backend().claim(session.id, token, "allocation"))
    }

    @Test fun `a pending allocation without resource telemetry does not fail job admission`() {
        control.nodeInventory["incomplete"] = cpuNode("incomplete", 6000)
        control.nodeTasks["incomplete"] = listOf(buildJsonObject { put("ClientStatus", "pending"); put("AllocatedResources", JsonNull) })
        val id = setup(1)
        assertNotEquals(Status.FAILED, store.job(id)!!.status)
        assertEquals(1, store.execution.sessions(id).size)
    }

    @Test fun `registration omits new optional fields for frozen older workers`() = testApplication {
        setup(preparation = true)
        application { workerApi(store, backend(), artifacts) { true } }
        val response = client.post("/worker/v1/sessions/${session.id}/register") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            header("X-Lab-Allocation", "allocation")
            header("X-Lab-Identity", jwt())
            setBody(Json.encodeToString(WorkerRegistration("release")))
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertFalse("sharedInputs" in Json.parseToJsonElement(body).jsonObject)
        assertEquals(manifest, Json.decodeFromString<WorkManifest>(body))
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `registration offers encoded result requests to cloud workers only`(native: Boolean) = testApplication {
        setup(platform = if (native) NomadPlatform.MAC else NomadPlatform.LINUX)
        assertEquals(native, store.execution.placement(session.id).native)
        application { workerApi(store, backend(), artifacts) { true } }
        val response = client.post("/worker/v1/sessions/${session.id}/register") {
            credentials()
            setBody(Json.encodeToString(WorkerRegistration("release")))
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(if (native) null else "zstd", response.headers[RequestEncoding.ACCEPT_HEADER])
        // Every worker sends its cases' peak memory; only cloud workers send compact records.
        val records = response.headers[RecordTransfer.HEADER]
        assertTrue(RecordTransfer.accepted(records, RecordTransfer.PEAK_MEMORY))
        assertEquals(!native, RecordTransfer.accepted(records))
    }

    @Test fun `encoded result requests store the decoded bytes and refuse bodies past their limits`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val journal = ResultJournal(root.resolve("encoded-journal"), artifacts, start = false)
        val durableBackend = NomadBackend(store, control, journal, { root.resolve("jobs/$it") })
        application { workerApi(store, durableBackend, journal) { true } }
        val bytes = "c 1 2 3 4 5 6 7 8 9\n".repeat(100_000).toByteArray()
        val sha = sha256Hex(bytes)
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2) }, mapOf("0.out" to sha))
        val record = Json.encodeToString(WorkerPackedCommit(claim.owner, result, listOf(ResultBlob(sha, bytes.size.toLong())))).toByteArray()
        val packed = java.nio.ByteBuffer.allocate(4 + record.size + bytes.size).putInt(record.size).put(record).put(bytes).array()
        suspend fun send(path: String, body: ByteArray, encoding: String? = "zstd") = client.post("/worker/v1/sessions/${session.id}/$path") {
            credentials()
            if (encoding != null) header(HttpHeaders.ContentEncoding, encoding)
            setBody(body)
        }
        try {
            // Raw bytes that claim to be zstd, an encoding the coordinator does not decode, trailing data past the declared
            // blobs, and a small body that decodes past the 4 MiB request limit are all refused before acceptance.
            assertEquals(HttpStatusCode.BadRequest, send("commit-packed", packed).status)
            assertEquals(HttpStatusCode.BadRequest, send("commit-packed", com.github.luben.zstd.Zstd.compress(packed, 3), "gzip").status)
            assertEquals(HttpStatusCode.BadRequest, send("commit-packed", com.github.luben.zstd.Zstd.compress(packed + byteArrayOf(0), 3)).status)
            val bomb = com.github.luben.zstd.Zstd.compress(ByteArray(16 * 1024 * 1024), 3)
            assertTrue(bomb.size < 64 * 1024)
            assertEquals(HttpStatusCode.BadRequest, send("commit-inline", bomb).status)
            assertEquals(0, journal.status().batches); assertTrue(store.execution.accepted(id).isEmpty())

            val encoded = com.github.luben.zstd.Zstd.compress(packed, 3)
            assertTrue(encoded.size < packed.size / 10)
            repeat(2) { assertEquals(HttpStatusCode.NoContent, send("commit-packed", encoded).status) }
            assertEquals(1, journal.status().batches); assertEquals(1, store.execution.accepted(id).size)
            journal.open(id, sha).use { assertContentEquals(bytes, it.readAllBytes()) }
        } finally { journal.close() }
    }

    @Test fun `compact records are accepted as the records they inflate to and their result files are written from them`() = testApplication {
        val spec = ExperimentSpec("fixed-work", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO,
            configs = listOf(mapOf("label" to "before"), mapOf("label" to "after")))
        val id = setup(1, spec); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        assertEquals(listOf(0, 1), claim.indices.sorted())
        store.execution.phase(claim.owner, "uploading")
        application { workerApi(store, backend(), artifacts) { true } }
        val (record, file) = solverResult("fixed-work-sat", 7)
        val compact = assertNotNull(RecordTransfer.compact(record))
        val (sha, provenanceJson) = assertNotNull(compact.provenance)
        val fileBytes = file.toByteArray(); val fileSha = sha256Hex(fileBytes)
        // Case 0 goes compact with its result file left to the coordinator; case 1 goes as an older worker sends it.
        val result = IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2, compact.text, compactRecord = true, derivedResult = true),
            ExecutionCaseResult(1, 0, 1, 2, record)), mapOf("cases/1/out/result.json" to fileSha))
        val body = WorkerInlineCommit(claim.owner, result, mapOf(fileSha to Base64.getEncoder().encodeToString(fileBytes)))
        suspend fun commit() = client.post("/worker/v1/sessions/${session.id}/commit-inline") { credentials(); setBody(Json.encodeToString(body)) }
        suspend fun sendProvenance(verb: HttpMethod, text: String? = null) = client.request("/worker/v1/sessions/${session.id}/provenances/$sha") {
            method = verb; credentials(); header("X-Lab-Attempt", Json.encodeToString(claim.owner))
            if (text != null) setBody(text)
        }
        // A record naming a provenance the coordinator does not keep is refused, and nothing is accepted.
        assertEquals(HttpStatusCode.NotFound, sendProvenance(HttpMethod.Get).status)
        assertEquals(HttpStatusCode.BadRequest, commit().status)
        assertTrue(store.execution.accepted(id).isEmpty())
        assertEquals(HttpStatusCode.BadRequest, sendProvenance(HttpMethod.Put, provenanceJson.replace("solver", "other")).status)
        assertEquals(HttpStatusCode.NoContent, sendProvenance(HttpMethod.Put, provenanceJson).status)
        assertEquals(HttpStatusCode.NoContent, sendProvenance(HttpMethod.Get).status)
        // A lost acknowledgement's retry offers the same compact result and is accepted again.
        repeat(2) { assertEquals(HttpStatusCode.NoContent, commit().status) }

        val stored = store.executionTransaction { db -> db.sqlRows("SELECT record FROM cases WHERE job_id = ? ORDER BY idx", id) { it.getString(1) } }
        assertEquals(stored[1], stored[0], "a compact record is stored as the old path stores the whole one")
        assertEquals(store.plans.caseRecordText(id, 1), store.plans.caseRecordText(id, 0))
        val accepted = store.execution.accepted(id).single().second
        assertTrue(accepted.cases.none { it.compactRecord || it.derivedResult })
        assertEquals(fileSha, accepted.artifacts["cases/1/out/result.json"])
        val derived = assertNotNull(accepted.artifacts["cases/0/out/result.json"])
        artifacts.open(id, derived).use { assertContentEquals(fileBytes, it.readAllBytes()) }
    }

    @Test fun `derived result files are refused outside bench jobs`() = testApplication {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        val (record, _) = solverResult("case", 1)
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1, 2, record, derivedResult = true) })
        assertFailsWith<IllegalArgumentException> { backend().commit(claim.owner, result) }
        assertTrue(store.execution.accepted(id).isEmpty())
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `registration keeps coordinator-only experiment fields off the worker wire`(preparation: Boolean) = testApplication {
        setup(spec = ExperimentSpec("pass-sweep", repeats = 3, repeatOrder = RepeatOrder.PASS, host = HostPlacement.AUTO),
            preparation = preparation)
        application { workerApi(store, backend(), artifacts) { true } }

        val response = client.post("/worker/v1/sessions/${session.id}/register") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            header("X-Lab-Allocation", "allocation")
            header("X-Lab-Identity", jwt())
            setBody(Json.encodeToString(WorkerRegistration("release")))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        val experiment = Json.parseToJsonElement(body).jsonObject.getValue("experiment").jsonObject
        assertFalse("repeatOrder" in experiment)
        assertFalse("sessionVcpus" in experiment)
        assertFalse("parallel" in experiment)
        assertEquals(manifest.copy(experiment = manifest.experiment.copy(repeatOrder = RepeatOrder.PROBLEM)),
            Json.decodeFromString<WorkManifest>(body))
        val stored = store.execution.manifest(session.id).experiment
        assertEquals(RepeatOrder.PASS, stored.repeatOrder)
    }

    private val root = testDir("nomad-backend")
    private val file = root.resolve("lab.db")
    private val store = Store(file)
    private val artifacts = LocalArtifactStore(root.resolve("artifacts"))
    private val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private val control = object : RecordingNomad() {
        override var namespace = "default"
        val allocationDetails = mutableMapOf<String, NomadAllocation>()
        val allocationFailures = mutableSetOf<String>()
        var submissions = 0; var failAfterSubmit = false
        override fun submit(job: JsonObject) { submissions++; super.submit(job); if (failAfterSubmit) { failAfterSubmit = false; error("lost acknowledgement") } }
        override fun allocation(id: String): NomadAllocation? {
            check(id !in allocationFailures) { "allocation lookup unavailable" }
            return allocationDetails[id] ?: allocations[id]
        }
        var startupErrors: String? = null
        var startupLogUnavailable = false
        override fun startupStderr(id: String): String? {
            check(!startupLogUnavailable) { "logs already collected" }
            return startupErrors
        }
        var keyReads = 0; var keyId = "test"; var keyFailure = false
        override fun jwks(): JsonObject {
            keyReads++; check(!keyFailure) { "issuer unavailable" }
            val key = pair.public as RSAPublicKey
            return buildJsonObject { putJsonArray("keys") { add(buildJsonObject { put("kid", keyId); put("kty", "RSA"); put("n", b64(key.modulus.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())); put("e", b64(key.publicExponent.toByteArray())) }) } }
        }
    }
    private fun backend(s: Store = store, solveAllowed: () -> Boolean = { true }) = NomadBackend(s, control, artifacts, { root.resolve("jobs/$it") }, solveAllowed = solveAllowed)
    private lateinit var session: ExecutionSession
    private lateinit var token: String
    private lateinit var manifest: WorkManifest
    private fun setup(problems: Int = 2, spec: ExperimentSpec = ExperimentSpec("test", problems = listOf(mapOf("suite" to "s")), grid = mapOf("x" to listOf("a", "b")), seeds = listOf(1), host = HostPlacement.AUTO), name: String = spec.name, platform: NomadPlatform = NomadPlatform.LINUX, preparation: Boolean = false, sessionId: String = "session", admitting: NomadBackend = backend(), parallel: Int = 1): Long {
        val spec = if (preparation && !spec.isProfile && spec.work.bench == null) spec.copy(problems = emptyList(), bench = BenchSpec("bench.json",
            referenceFilter = spec.problems.firstOrNull()?.get("reference")?.let { ReferenceFilterMode.valueOf(it.uppercase()) } ?: ReferenceFilterMode.ANY)) else spec
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        val cases = Experiments.cases(problems, arms.size, spec.seeds)
        val plannedProblems = List(problems) { index ->
            if (spec.isBench && !preparation) BenchRuns.problem(com.eignex.lab.bench.BenchCase("p$index",
                resources = com.eignex.lab.bench.BenchResources(cpus = 1, memoryMiB = 512, timeoutSeconds = 5)))
            else Problem("s", "p$index")
        }
        val id = store.create(name, "main", emptyList(), experiment = spec)
        if (!preparation) store.plan(id, arms, plannedProblems, cases, cases.map { "true" to 5L })
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("bin/bench", "c".repeat(64), 5)), Repositories.DEFAULT, "a".repeat(40), "linux", "amd64", "test")
        manifest = WorkManifest(sessionId, "release", spec, arms, if (preparation) emptyList() else cases.mapIndexed { index, case -> WorkCase(index, case.arm, plannedProblems[case.problem], case.seed, case.repeat, 5) }, listOf(bundle), ResourceBudget(2000, 1024, parallel), preparationTimeoutSec = if (preparation) 60 else null)
        val command = if (platform == NomadPlatform.LINUX) listOf("worker") else listOf("/releases/fixture/bin/eignex-lab", "worker")
        val image = if (platform == NomadPlatform.LINUX) "registry/worker@sha256:" + "d".repeat(64) else null
        session = admitting.enqueue(id, manifest, NomadBatchJob("placeholder", platform, "fixture", NomadCpuCapacity(4000, 4), manifest.budget, command, image), "http://127.0.0.1:8091")
        token = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject.getValue("TaskGroups").jsonArray[0].jsonObject.getValue("Tasks").jsonArray[0].jsonObject.getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
        control.allocations["allocation"] = NomadAllocation("allocation", session.nomadJobId, "node", "running", "run")
        return id
    }
    /** The worker headers of the test session's allocation: its bearer token and a signed identity. */
    private fun HttpRequestBuilder.credentials() {
        header(HttpHeaders.Authorization, "Bearer $token"); header("X-Lab-Allocation", "allocation"); header("X-Lab-Identity", jwt())
    }
    private fun jwt(allocation: String = "allocation", expires: Long = now()/1000 + 60, singleAudience: Boolean = false, namespace: String = control.namespace, kid: String = "test"): String {
        val header = b64("""{"alg":"RS256","kid":"$kid"}""".toByteArray())
        val claims = buildJsonObject { put("exp", expires); if (singleAudience) put("aud", "eignex-lab-worker") else putJsonArray("aud") { add("eignex-lab-worker") }; put("nomad_namespace", namespace); put("nomad_job_id", session.nomadJobId); put("nomad_task", "worker"); put("nomad_allocation_id", allocation) }
        val payload = "$header.${b64(claims.toString().toByteArray())}"
        val signature = Signature.getInstance("SHA256withRSA").apply { initSign(pair.private); update(payload.toByteArray()) }.sign()
        return "$payload.${b64(signature)}"
    }
    private fun register(allocation: String = "allocation") = backend().register(session.id, token, allocation, jwt(allocation), "release")
    private fun useReplacement(id: Long, allocation: String, node: String) {
        session = store.execution.sessions(id).single { it.desired == Desired.RUN }
        token = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject.getValue("TaskGroups").jsonArray[0].jsonObject
            .getValue("Tasks").jsonArray[0].jsonObject.getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
        control.allocations[allocation] = NomadAllocation(allocation, session.nomadJobId, node, "running", "run")
        register(allocation)
    }

    @Test fun `an older native retry uses configured capacity without requiring an idle host`() {
        val job = setup(platform = NomadPlatform.MAC, preparation = true)
        val previous = session
        val frozen = manifest
        val originalSubmission = store.execution.submission(previous.id)
        store.execution.loseSession(previous.id, "infrastructure:failed")
        setup(name = "other", platform = NomadPlatform.MAC, preparation = true, sessionId = "other")
        fun configured(cpu: Int) = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            nativeCapacity = ResourceBudget(cpu, 4096))

        configured(3000).reconcile()
        assertTrue(store.execution.sessions(job).all { it.desired == Desired.STOP }, "another worker's reservation must fit too")
        configured(4000).reconcile()
        val replacement = store.execution.sessions(job).single { it.desired != Desired.STOP }
        assertNotEquals(previous.id, replacement.id)
        assertEquals(previous.budget, replacement.budget)
        assertEquals(frozen.copy(session = replacement.id), store.execution.manifest(replacement.id))
        assertEquals(originalSubmission, store.execution.submission(previous.id))
        val meta = Json.parseToJsonElement(store.execution.submission(replacement.id)).jsonObject.getValue("Meta").jsonObject
        assertEquals("4000", meta.getValue("lab_native_cpu_limit").jsonPrimitive.content)
        assertEquals("4096", meta.getValue("lab_native_memory_limit").jsonPrimitive.content)
    }

    @Test fun `intentional unallocated native handoff waits for queue admission instead of recreating a cloud worker`() {
        val id = setup(1)
        val previous = session
        assertTrue(store.execution.loseUnallocatedSession(previous.id, "placement-native-capacity"))
        backend().reconcile()
        assertEquals(listOf(previous.id), store.execution.sessions(id).map { it.id })
        assertEquals(Desired.STOP, store.execution.session(previous.id)!!.desired)
    }

    @Test fun `handoff of the newest solve is respected even when an older session sorts last`() {
        val id = setup(1, sessionId = "z-old")
        store.execution.loseSession(session.id, "infrastructure:lost")
        backend().reconcile()
        val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertTrue(replacement.id < session.id)
        assertTrue(store.execution.loseUnallocatedSession(replacement.id, "placement-native-capacity"))

        backend(Store(file)).reconcile()
        assertEquals(2, store.execution.sessions(id).size)
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
    }

    @Test fun `repeated Spot loss replaces preparation on new nodes before there are planned commands`() {
        val id = setup(preparation = true); backend().reconcile(); register()
        var allocation = "allocation"
        repeat(8) { index ->
            val previous = session
            val frozen = store.execution.manifest(previous.id)
            val claim = backend().claim(previous.id, token, allocation)!!
            assertEquals("preparation", claim.owner.iteration)
            control.allocations[allocation] = control.allocations.getValue(allocation).copy(client = "lost")
            backend(Store(file)).reconcile()
            assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner) }
            val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
            assertEquals(ExecutionClass.PREPARE, replacement.executionClass)
            assertNotEquals(previous.id, replacement.id)
            assertEquals(frozen.copy(session = replacement.id), store.execution.manifest(replacement.id))
            assertEquals(Status.RUNNING, store.job(id)!!.status)
            assertNull(store.job(id)!!.error)
            assertTrue(store.job(id)!!.commands.isEmpty())
            allocation = "replacement-$index"
            useReplacement(id, allocation, "replacement-node-$index")
        }
        assertEquals(8, store.execution.failureCount(id))
        assertEquals(0, store.execution.preparationInterruptions(id, "fixture"), "unexplained loss is not a provider interruption")
    }

    @Test fun `provider interruptions replace preparation but a declared checksum failure stops it immediately`() = testApplication {
        val id = setup(preparation = true); register()
        var allocation = "allocation"
        repeat(4) { index ->
            val claim = backend().claim(session.id, token, allocation)!!
            val checkpoint = ResourceCheckpoint(100, session.budget, "cgroup-v2-hard", "200000 100000", "1073741824",
                mapOf("cpu.stat" to "usage_usec 1000"), "worker-cumulative-lower-bound", "provider-interruption")
            store.execution.resourceCheckpoint(claim.owner, checkpoint)
            backend(Store(file)).reconcile()
            assertEquals(Status.RUNNING, store.job(id)!!.status)
            assertNull(store.job(id)!!.error)
            assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner) }
            allocation = "provider-replacement-$index"
            useReplacement(id, allocation, "provider-node-$index")
        }
        val claim = backend().claim(session.id, token, allocation)!!
        val detail = "declared input checksum mismatch: model.cnf (declared ${ExecutionStore.digest("declared")}, " +
            "local ${ExecutionStore.digest("local")}, 5 bytes)"
        application { workerApi(store, backend(), artifacts) { true } }
        repeat(2) { // A lost acknowledgement must not create a replacement or fail a second time.
            val response = client.post("/worker/v1/sessions/${session.id}/build-failed") {
                header(HttpHeaders.Authorization, "Bearer $token")
                header("X-Lab-Allocation", allocation); header("X-Lab-Identity", jwt(allocation))
                setBody(Json.encodeToString(WorkerBuildError(claim.owner, detail)))
            }
            assertEquals(HttpStatusCode.NoContent, response.status)
        }
        repeat(3) { backend(Store(file)).reconcile() }
        val failed = Store(file).job(id)!!
        assertEquals(Status.FAILED, failed.status)
        assertEquals("source-build: $detail", failed.error)
        assertTrue(failed.commands.isEmpty())
        assertEquals(5, store.execution.sessions(id).size)
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
        assertEquals(4, store.execution.reports(id).count { it.resources?.retirement == "provider-interruption" })
        assertFalse(store.execution.events(id).any { it.detail.startsWith("preparation-worker-exit:") })
        assertEquals(1, store.execution.events(id).count { it.detail == "source-build-failed" })
    }

    @Test fun `preparation loss keeps controller termination evidence without counting OOM as software poison`() {
        val id = setup(preparation = true); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "preparing")
        val diagnostic = NomadTaskTermination("failed", "run", "dead", listOf("Started", "Terminated"), 137, 9, true, false, false, false)
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "failed", termination = diagnostic)
        backend(Store(file)).reconcile()
        val events = Store(file).execution.events(id)
        val retained = events.single { it.detail.startsWith("preparation-termination:") }
        assertEquals(diagnostic, Json.decodeFromString<NomadTaskTermination>(retained.detail.removePrefix("preparation-termination:")))
        assertFalse(events.any { it.detail.startsWith("preparation-worker-exit:") })
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner) }
    }

    @ParameterizedTest @ValueSource(strings = ["complete", "failed", "lost", "missing"])
    fun `bound solve losses retain full termination evidence over the authenticated API after restart and GC`(scenario: String) = testApplication {
        val state = if (scenario == "missing") "complete" else scenario
        val id = setup(); register()
        val original = session
        val claim = backend().claim(session.id, token, "allocation")!!
        assertEquals(2, claim.indices.size, "the entire paired row belongs to one attempt")
        store.execution.phase(claim.owner, "executing")
        val checkpoint = ResourceCheckpoint(100, session.budget, "cgroup-v2-hard", "200000 100000", "1073741824",
            mapOf("cpu.stat" to "usage_usec 1000"), "worker-cumulative-lower-bound")
        store.execution.resourceCheckpoint(claim.owner, checkpoint)
        val diagnostic = NomadTaskTermination(state, "run", "dead", listOf("Started", "Killing", "Terminated"),
            137, 9, true, true, false, false)
        // Nomad's list stubs omit evidence available from the full allocation endpoint.
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = state)
        control.allocationDetails["allocation"] = control.allocations.getValue("allocation").copy(termination = diagnostic)
        if (scenario == "missing") control.allocations.clear()
        val before = now()
        backend(Store(file)).reconcile()
        assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner) }
        assertTrue(store.job(id)!!.commands.all { it.status == Status.QUEUED })
        assertTrue(store.execution.accepted(id).isEmpty())
        val report = Store(file).execution.reports(id).single { it.session.id == original.id }
        val receipt = assertNotNull(report.termination)
        assertEquals("allocation", receipt.allocation); assertEquals("node", receipt.node)
        assertTrue(receipt.observedAt in before..now())
        assertEquals(diagnostic, receipt.task)
        assertEquals(checkpoint, report.resources, "failed-attempt costs stay on the original session")
        assertEquals("infrastructure:$state", report.observation)
        control.allocations.clear(); control.allocationDetails.clear()
        repeat(2) { backend(Store(file)).reconcile() }
        assertEquals(1, Store(file).execution.events(id).count { it.detail.startsWith("allocation-termination:") })
        val config = Config(dataDir = root, auth = Auth.Required(Password.hash("operator-password")), minFreeBytes = 0)
        application { api(config, Store(file), HostReport("Test/Arm64", 4, "java")) }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/jobs/$id/execution").status)
        val response = client.get("/jobs/$id/execution") {
            header(HttpHeaders.Authorization, "Basic " + Base64.getEncoder().encodeToString(":operator-password".toByteArray()))
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val reports = Json.decodeFromString<List<ExecutionSessionReport>>(response.bodyAsText())
        assertEquals(report, reports.single { it.session.id == original.id })
        assertFalse(response.bodyAsText().contains(token))
        assertNull(reports.single { it.session.desired == Desired.RUN }.termination)
        useReplacement(id, "replacement", "another-node")
        val retry = backend().claim(session.id, token, "replacement")!!
        assertEquals(claim.indices, retry.indices, "the complete unfinished row reruns on the replacement")
        assertNotEquals(claim.owner, retry.owner)
    }

    @ParameterizedTest @ValueSource(strings = ["missing", "lookup-error", "stub"])
    fun `solve loss with unavailable evidence still replaces the row without inventing an exit`(scenario: String) {
        val id = setup(); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "complete")
        when (scenario) {
            "lookup-error" -> control.allocationFailures += "allocation"
            "missing" -> {
                val other = control.allocations.remove("allocation")!!.copy(id = "other", termination =
                    NomadTaskTermination("complete", "run", "dead", listOf("Terminated"), 0, 0, false, false, false, false))
                control.allocations["other"] = other
            }
        }
        backend(Store(file)).reconcile()
        val receipt = assertNotNull(Store(file).execution.reports(id).single { it.session.id == session.id }.termination)
        assertEquals("allocation", receipt.allocation); assertEquals("node", receipt.node)
        assertNull(receipt.task, "another allocation's exit must not fill missing evidence")
        assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner) }
        assertEquals(1, store.execution.sessions(id).count { it.desired == Desired.RUN })
        assertTrue(store.job(id)!!.commands.all { it.status == Status.QUEUED })
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `full allocation evidence preserves a live bound solve when the list is stale`(missing: Boolean) {
        val id = setup(); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        control.allocationDetails["allocation"] = control.allocations.getValue("allocation")
        if (missing) control.allocations.clear()
        else control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "complete")
        backend().reconcile()
        store.execution.renew(claim.owner)
        assertEquals(1, store.execution.sessions(id).size)
        assertNull(store.execution.reports(id).single().termination)
    }

    @Test fun `three proven worker exits at the same preparation stage stop automatic replacement`() {
        val id = setup(preparation = true); register()
        var allocation = "allocation"
        repeat(3) { index ->
            val claim = backend().claim(session.id, token, allocation)!!
            store.execution.phase(claim.owner, "preparing")
            store.execution.preparationProgress(claim.owner, PreparationProgress("selection", 60_000, 60_000, emptyMap()))
            // The worker reports the exception that ends it before it exits.
            store.execution.preparationDiagnostics(claim.owner, PreparationDiagnostics(60_000, "selection", session.budget, "advisory-native",
                null, null, emptyMap(), 1000, null, 2, error = "IllegalStateException: corpus pack $index unavailable"))
            control.allocations[allocation] = control.allocations.getValue(allocation).copy(client = "failed", workerExit = NomadWorkerExit(WORKER_SOFTWARE_EXIT))
            backend(Store(file)).reconcile()
            if (index < 2) {
                assertEquals(Status.RUNNING, store.job(id)!!.status)
                allocation = "crash-replacement-$index"
                useReplacement(id, allocation, "node-$index")
            }
        }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertContains(store.job(id)!!.error!!, "3 worker exits without acceptance at stage selection")
        assertContains(store.job(id)!!.error!!, "exit 70, release release): IllegalStateException: corpus pack 2 unavailable")
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
        repeat(3) { backend().reconcile() }
        assertEquals(3, store.execution.sessions(id).size)
        assertEquals(3, store.execution.events(id).count { it.detail.startsWith("preparation-worker-exit:") })

        assertTrue(store.retry(id)); backend().reconcile()
        useReplacement(id, "retry-crash", "retry-node")
        val claim = backend().claim(session.id, token, "retry-crash")!!
        store.execution.phase(claim.owner, "preparing")
        store.execution.preparationProgress(claim.owner, PreparationProgress("selection", 1, 1, emptyMap()))
        control.allocations["retry-crash"] = control.allocations.getValue("retry-crash").copy(client = "failed", workerExit = NomadWorkerExit(WORKER_SOFTWARE_EXIT))
        backend().reconcile()
        assertEquals(Status.RUNNING, store.job(id)!!.status, "manual retry starts a new crash budget")
    }

    @Test fun `failed preparation allocations with legacy temporary or absent exit evidence remain infrastructure recovery`() {
        val id = setup(preparation = true); register()
        var allocation = "allocation"
        repeat(9) { index ->
            val claim = backend().claim(session.id, token, allocation)!!
            store.execution.phase(claim.owner, "preparing")
            control.allocations[allocation] = control.allocations.getValue(allocation).copy(client = "failed",
                workerExit = when (index % 3) { 0 -> null; 1 -> NomadWorkerExit(1); else -> NomadWorkerExit(WORKER_TEMPORARY_EXIT) })
            backend().reconcile()
            assertEquals(Status.RUNNING, store.job(id)!!.status)
            allocation = "infra-replacement-$index"
            useReplacement(id, allocation, "node-$index")
        }
        assertFalse(store.execution.events(id).any { it.detail.startsWith("preparation-worker-exit:") })
    }

    @Test fun `software crashes before registration cannot replace preparation forever`() {
        val id = setup(preparation = true)
        var allocation = "allocation"
        repeat(3) { index ->
            control.allocations[allocation] = control.allocations.getValue(allocation).copy(client = "failed", workerExit = NomadWorkerExit(WORKER_SOFTWARE_EXIT))
            backend(Store(file)).reconcile()
            if (index < 2) {
                session = store.execution.sessions(id).single { it.desired == Desired.RUN }
                allocation = "startup-failure-$index"
                control.allocations[allocation] = NomadAllocation(allocation, session.nomadJobId, "node-$index", "running", "run")
            }
        }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertContains(store.job(id)!!.error!!, "3 worker exits without acceptance at stage registration")
        assertEquals(3, store.execution.sessions(id).size)
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `exit 126 before registration has bounded diagnostics and a durable replacement budget`(preparation: Boolean) {
        val id = setup(preparation = preparation)
        val original = manifest
        var allocation = "allocation"
        val credentials = mutableListOf<String>()
        repeat(3) { index ->
            val env = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject.getValue("TaskGroups").jsonArray[0]
                .jsonObject.getValue("Tasks").jsonArray[0].jsonObject.getValue("Env").jsonObject
            credentials += env.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
            control.startupErrors = "x".repeat(20_000) + "\n/opt/lab/bin/eignex-lab: Permission denied ${credentials.last()}"
            control.allocations[allocation] = control.allocations.getValue(allocation).copy(client = "failed", workerExit = NomadWorkerExit(126))
            backend(Store(file)).reconcile()
            if (index < 2) {
                session = store.execution.sessions(id).single { it.desired == Desired.RUN }
                assertEquals(original.copy(session = session.id), store.execution.manifest(session.id))
                allocation = "exit126-$index"
                control.allocations[allocation] = NomadAllocation(allocation, session.nomadJobId, "node-$index", "running", "run")
            }
        }
        val failed = store.job(id)!!
        assertEquals(Status.FAILED, failed.status)
        assertContains(failed.error!!, "3 identical executable launch failures")
        assertContains(failed.error!!, "executable=/opt/lab/worker-entrypoint.sh")
        assertContains(failed.error!!, "/opt/lab/bin/eignex-lab: Permission denied")
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
        val events = store.execution.events(id)
        assertEquals(3, events.count { it.detail.startsWith("worker-startup-failure:") })
        val receipts = events.filter { it.detail.startsWith("worker-startup:") }
        assertEquals(3, receipts.size)
        assertTrue(receipts.all { it.detail.length <= 8192 + "worker-startup:".length })
        val log = Files.readString(root.resolve("jobs/$id/job.log"))
        credentials.forEach { assertFalse(log.contains(it)) }
        assertContains(log, "[redacted]")
        repeat(3) { backend(Store(file)).reconcile() }
        assertEquals(3, store.execution.sessions(id).size)
        assertTrue(store.retry(id)); backend(Store(file)).reconcile()
        session = store.execution.sessions(id).single { it.desired == Desired.RUN }
        control.allocations["manual"] = NomadAllocation("manual", session.nomadJobId, "repaired", "failed", "run", workerExit = NomadWorkerExit(126))
        control.startupLogUnavailable = true
        backend(Store(file)).reconcile()
        assertTrue(store.job(id)!!.status.isActive, "manual retry resets the startup budget even when logs are unavailable")
        assertContains(store.execution.events(id).last { it.detail.startsWith("worker-startup:") }.detail, "stderr=unavailable")
    }

    @Test fun `driver executable failures before registration are bounded without a process exit`() {
        val id = setup(preparation = true)
        var allocation = "allocation"
        repeat(3) { index ->
            // List stubs omit task errors, and one session can have several Nomad rescheduling allocations.
            val stub = control.allocations.getValue(allocation).copy(client = "failed", createdAt = 2)
            control.allocations[allocation] = stub
            control.allocations["old-$index"] = stub.copy(id = "old-$index", createdAt = 1)
            control.allocationDetails[allocation] = stub.copy(
                launchError = "unable to start container process: exec: /opt/lab/worker-entrypoint.sh: permission denied")
            backend(Store(file)).reconcile()
            if (index < 2) {
                session = store.execution.sessions(id).single { it.desired == Desired.RUN }
                allocation = "driver-$index"
                control.allocations[allocation] = NomadAllocation(allocation, session.nomadJobId, "node-$index", "running", "run")
            }
        }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertContains(store.job(id)!!.error!!, "worker-entrypoint.sh: permission denied")
        assertContains(Files.readString(root.resolve("jobs/$id/job.log")), "stderr=unavailable")
    }

    @Test fun `unproven startup exits and node losses retain evidence without exhausting the executable budget`() {
        val id = setup(preparation = true)
        var allocation = "allocation"
        repeat(9) { index ->
            control.allocations[allocation] = control.allocations.getValue(allocation).copy(
                client = if (index % 3 == 0) "lost" else "failed",
                workerExit = when (index % 3) { 0 -> null; 1 -> NomadWorkerExit(1); else -> NomadWorkerExit(WORKER_TEMPORARY_EXIT) })
            control.startupLogUnavailable = true
            backend(Store(file)).reconcile()
            assertTrue(store.job(id)!!.status.isActive)
            session = store.execution.sessions(id).single { it.desired == Desired.RUN }
            allocation = "infra-startup-$index"
            control.allocations[allocation] = NomadAllocation(allocation, session.nomadJobId, "node-$index", "running", "run")
        }
        assertEquals(9, store.execution.events(id).count { it.detail.startsWith("worker-startup:") })
        assertFalse(store.execution.events(id).any { it.detail.startsWith("worker-startup-failure:") })
    }

    @Test fun `startup exit 127 retains prior attempts costs and accepted solve work`() {
        val id = setup(problems = 3); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        val started = now() - 2000
        store.execution.phase(claim.owner, "executing", started)
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, started, now()) })
        store.execution.phase(claim.owner, "uploading")
        assertTrue(backend().commit(claim.owner, result)); backend().reconcile()
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "lost")
        backend().reconcile()
        val before = store.job(id)!!
        repeat(3) { index ->
            session = store.execution.sessions(id).single { it.desired == Desired.RUN }
            val allocation = "missing-launcher-$index"
            control.allocations[allocation] = NomadAllocation(allocation, session.nomadJobId, "node-$index", "failed", "run", workerExit = NomadWorkerExit(127))
            backend(Store(file)).reconcile()
        }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertTrue(store.job(id)!!.runMs >= before.runMs)
        assertEquals(result, store.execution.accepted(id, claim.owner.iteration))
        assertTrue(store.job(id)!!.commands.filter { it.index in claim.indices }.all { it.status == Status.DONE })
        assertEquals(4, store.execution.sessions(id).size)
    }

    private fun benchProblem(name: String, collection: String = "") = BenchRuns.problem(com.eignex.lab.bench.BenchCase(name,
        attributes = mapOf("suite" to "s", "collection" to collection)))

    private fun benchPreparation(selections: List<List<Problem>>, bundles: List<WorkerBundle>, features: List<ProblemFeatures> = emptyList(),
                                 artifacts: Map<String, String>) = PreparationResult(selections, bundles, features = features, artifacts = artifacts,
        benchPlan = com.eignex.lab.bench.BenchPlan(selections.flatten().map { it.benchCase!! }),
        benchDescriptor = com.eignex.lab.bench.BenchDescriptor("fixture", "protocol fixture"),
        armPlans = manifest.arms.associate { it.arm.label to com.eignex.lab.bench.BenchPlan(selections.flatten().map { it.benchCase!! }) })

    @ParameterizedTest
    @EnumSource(NomadPlatform::class)
    fun `native snapshots cannot name another job or be supplied by a cloud allocation`(platform: NomadPlatform) {
        val id = setup(1, ExperimentSpec("snapshot-owner", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO),
            platform = platform, preparation = true)
        register()
        val claim = backend().claim(session.id, token, "allocation")!!
        val original = manifest.bundles.single()
        val directories = listOf("bin")
        val metadata = preparedTreeManifest(original.files, directories).toByteArray()
        val sha = preparedTreeDigest(original.files, directories)
        val bundle = original.copy(sha256 = sha, tree = PreparedTree(if (platform == NomadPlatform.MAC) id + 1 else id, directories))
        artifacts.put(id, sha, metadata.size.toLong(), 0, metadata.inputStream())
        store.execution.phase(claim.owner, "preparing")
        val selected = backend().selectPreparation(claim.owner, listOf(listOf(benchProblem("p"))))
        val outputs = mapOf(preparationArtifact(bundle) to sha)
        store.execution.phase(claim.owner, "uploading")
        assertFailsWith<IllegalArgumentException> {
            backend().commit(claim.owner, IterationResult(emptyList(), outputs,
                preparation = benchPreparation(selected, listOf(bundle), artifacts = outputs)))
        }
        assertNull(store.execution.acceptedPreparation(id))
    }

    @ParameterizedTest
    @EnumSource(value = Status::class, names = ["DONE", "FAILED"])
    fun `bench replay pins accepted builds and refuses changed revisions requests and inputs`(status: Status) {
        val originalSpec = ExperimentSpec("original", bench = BenchSpec("bench.json", com.eignex.lab.bench.BenchRequest(mapOf("mode" to "original"))), host = HostPlacement.AUTO)
        val id = setup(1, originalSpec, preparation = true)
        register()
        val claim = backend().claim(session.id, token, "allocation")!!
        val bytes = "prepared build".toByteArray()
        val sha = ExecutionStore.digest(String(bytes))
        artifacts.put(id, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        val prepared = manifest.bundles.single().copy(sha256 = sha)
        val case = benchProblem("p").benchCase!!
        val problem = BenchRuns.problem(case.copy(attributes = case.attributes + ("labInputDigest" to ExecutionStore.digest(""))))
        val outputs = mapOf("preparation/${prepared.commit}.zip" to sha)
        store.execution.phase(claim.owner, "preparing")
        val selected = backend().selectPreparation(claim.owner, listOf(listOf(problem)))
        val preparation = benchPreparation(selected, listOf(prepared), artifacts = outputs)
        store.execution.phase(claim.owner, "uploading")
        backend().commit(claim.owner, IterationResult(emptyList(), outputs, preparation = preparation))
        store.plan(id, manifest.arms, listOf(problem), Experiments.cases(1, 1, emptyList()), listOf("true" to 5L))
        store.finish(id, status)
        val spec = originalSpec.copy(configs = listOf(mapOf("label" to "before", "ref" to prepared.commit), mapOf("label" to "after", "ref" to prepared.commit)),
            bench = originalSpec.work.bench!!.copy(frozenCases = listOf(problem.benchCase!!), replayJobs = mapOf("before" to id, "after" to id)))
        val arms = Experiments.arms(spec).map { PlannedArm(it, prepared.commit) }

        val replay = replaySources(store, spec, arms)

        assertEquals(setOf("before", "after"), replay.keys)
        assertTrue(replay.values.all { it.preparation.bundles.single().sha256 == sha })
        assertEquals(setOf("before", "after"), benchReplay(replay, spec.work.bench!!)!!.plans.keys)
        assertFailsWith<IllegalArgumentException> { replaySources(store, spec.copy(bench = spec.work.bench!!.copy(request = com.eignex.lab.bench.BenchRequest(mapOf("mode" to "changed")))), arms) }
        assertFailsWith<IllegalArgumentException> { replaySources(store, spec, arms.map { it.copy(sha = "f".repeat(40)) }) }
        assertFailsWith<IllegalArgumentException> { replaySources(store, spec.copy(bench = spec.work.bench!!.copy(manifest = "other.json")), arms) }
        val changed = problem.benchCase!!.copy(attributes = problem.benchCase!!.attributes + ("labInputDigest" to ExecutionStore.digest("changed")))
        assertFailsWith<IllegalArgumentException> { replaySources(store, spec.copy(bench = spec.work.bench!!.copy(frozenCases = listOf(changed))), arms) }
        val missing = problem.benchCase!!.copy(attributes = mapOf("comparisonKey" to "missing"))
        assertFailsWith<IllegalArgumentException> { replaySources(store, spec.copy(bench = spec.work.bench!!.copy(frozenCases = listOf(missing))), arms) }
    }

    @Test fun `failed replay requires a retained preparation`() {
        val original = ExperimentSpec("missing-preparation", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val id = setup(1, original, preparation = true)
        val problem = benchProblem("p")
        val cases = Experiments.cases(1, manifest.arms.size, emptyList())
        store.plan(id, manifest.arms, listOf(problem), cases, cases.map { "true" to 5L })
        store.finish(id, Status.FAILED)
        val arm = manifest.arms.single()
        val spec = original.copy(bench = original.work.bench!!.copy(
            frozenCases = listOf(benchProblem("p").benchCase!!), replayJobs = mapOf(arm.arm.label to id)))

        val failure = assertFailsWith<IllegalArgumentException> { replaySources(store, spec, listOf(arm)) }

        assertContains(failure.message.orEmpty(), "preparation")
    }

    @Test fun `replay preserves the retained runtime for each arm`() {
        val original = ExperimentSpec("paired-replay", bench = BenchSpec("bench.json"),
            configs = listOf(mapOf("label" to "ordinary", "param.mode" to "false"),
                mapOf("label" to "incremental", "param.mode" to "true")), host = HostPlacement.AUTO)
        val id = setup(1, original, preparation = true)
        register()
        val claim = backend().claim(session.id, token, "allocation")!!
        val bytes = "prepared pair".toByteArray()
        val sha = ExecutionStore.digest(String(bytes))
        artifacts.put(id, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        val prepared = manifest.bundles.single().copy(sha256 = sha)
        val case = benchProblem("p").benchCase!!
        val problem = BenchRuns.problem(case.copy(attributes = case.attributes + ("labInputDigest" to ExecutionStore.digest(""))))
        val outputs = mapOf(("preparation/" + prepared.commit + ".zip") to sha)
        store.execution.phase(claim.owner, "preparing")
        val selected = backend().selectPreparation(claim.owner, listOf(listOf(problem)))
        val preparation = benchPreparation(selected, listOf(prepared), artifacts = outputs).copy(
            armPlans = manifest.arms.associate { arm ->
                arm.arm.label to com.eignex.lab.bench.BenchPlan(listOf(problem.benchCase!!.copy(
                    parameters = mapOf("mode" to arm.arm.values.getValue("param.mode")))))
            })
        store.execution.phase(claim.owner, "uploading")
        backend().commit(claim.owner, IterationResult(emptyList(), outputs, preparation = preparation))
        val cases = Experiments.cases(1, manifest.arms.size, emptyList())
        store.plan(id, manifest.arms, listOf(problem), cases, cases.map { "true" to 5L })
        store.finish(id, Status.DONE)
        val spec = original.copy(bench = original.work.bench!!.copy(frozenCases = listOf(problem.benchCase!!),
            replayJobs = manifest.arms.associate { it.arm.label to id }))
        val arms = Experiments.arms(spec).map { PlannedArm(it, prepared.commit) }

        val replay = replaySources(store, spec, arms)
        val plans = benchReplay(replay, spec.work.bench!!)!!.plans

        assertEquals(mapOf("ordinary" to "false", "incremental" to "true"),
            plans.mapValues { it.value.cases.single().parameters.getValue("mode") })
    }

    @Test fun `accepted preparation is retained without completing the experiment or preparing twice`() {
        val id = setup(preparation = true); backend().reconcile(); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        val bytes = "prepared source".toByteArray(); val sha = ExecutionStore.digest(String(bytes))
        artifacts.put(id, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        val prepared = manifest.bundles.single().copy(sha256 = sha)
        val outputs = mapOf("preparation/${prepared.commit}.zip" to sha)
        store.execution.phase(claim.owner, "preparing")
        val selected = backend().selectPreparation(claim.owner, listOf(listOf(benchProblem("p"))))
        val preparation = benchPreparation(selected, listOf(prepared), artifacts = outputs)
        store.execution.phase(claim.owner, "uploading")
        backend().commit(claim.owner, IterationResult(emptyList(), outputs, preparation = preparation))
        backend(Store(file)).reconcile()
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertFalse(store.job(id)!!.setupDone)
        assertEquals(1, store.execution.sessions(id).size)
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
        assertEquals(preparation, store.execution.accepted(id).single().second.preparation)
        assertEquals("prepared source", Files.readString(artifacts.file(id, sha)))
        assertFalse(Files.exists(root.resolve("jobs/$id/preparation/${prepared.commit}.zip")), "preparation archives stay single-copy in the artifact store")
        assertEquals(outputs, store.execution.acceptedArtifacts(id))
        val problems = selected.flatten()
        val cases = Experiments.cases(problems.size, manifest.arms.size, manifest.experiment.seeds)
        store.plan(id, manifest.arms, problems, cases, cases.map { "true" to 5L })
        repeat(3) { backend(Store(file)).reconcile() }
        assertEquals(1, store.execution.sessions(id).size, "published cases must not resurrect accepted preparation")
    }

    @Test fun `selection approval is durable idempotent and cannot be changed by a preparing worker`() {
        val spec = ExperimentSpec("selection", problems = listOf(mapOf("suite" to "s", "reference" to "proven", "max" to "1")), host = HostPlacement.AUTO)
        val id = setup(2, spec, preparation = true); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "preparing")
        store.references.put(
            listOf(ProblemKey("", "p1") to Reference("gecode", false, 1.0, true, true, 100, 60000,
                version = "gecode-fixture", sourceIdentity = "src-p1")),
            "fixture",
        )
        val requested = listOf(listOf(benchProblem("p0"), benchProblem("p1")))
        val selected = backend().selectPreparation(claim.owner, requested)
        assertEquals(listOf("p1"), selected.single().map { it.problem })
        store.references.retire("", "gecode")
        assertEquals(selected, backend(Store(file)).selectPreparation(claim.owner, requested))
        assertFailsWith<ExecutionFenced> { backend().selectPreparation(claim.owner, requested.map { it.reversed() }) }
        val bytes = "source".toByteArray(); val sha = ExecutionStore.digest(String(bytes))
        artifacts.put(id, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        val outputs = mapOf("preparation/${manifest.bundles.single().commit}.zip" to sha)
        val forged = benchPreparation(listOf(listOf(benchProblem("p0"))), listOf(manifest.bundles.single().copy(sha256 = sha)), artifacts = outputs)
        store.execution.phase(claim.owner, "uploading")
        assertFailsWith<IllegalArgumentException> { backend().commit(claim.owner, IterationResult(emptyList(), outputs, preparation = forged)) }
        assertTrue(store.execution.accepted(id).isEmpty())
    }

    @Test fun `missing reference selection keeps problems whose stored rows are unbound or lack a version`() {
        val spec = ExperimentSpec(
            "missing-backfill",
            bench = BenchSpec("bench.json", referenceFilter = ReferenceFilterMode.MISSING),
            base = mapOf("backend" to REFERENCE_BACKEND, "timeout" to "60000"),
            configs = listOf(mapOf("label" to "chuffed", "solver" to "chuffed")),
            host = HostPlacement.AUTO,
        )
        val id = setup(4, spec, platform = NomadPlatform.MAC, preparation = true); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "preparing")
        store.references.put(
            listOf(
                ProblemKey("hakank", "unbound") to Reference("chuffed", false, null, true, true, 50, 60_000, version = "", sourceIdentity = null),
                ProblemKey("hakank", "blank-version") to Reference("chuffed", false, null, true, true, 50, 60_000, version = "", sourceIdentity = "src-blank"),
                ProblemKey("hakank", "other-bound") to Reference("cp-sat", false, null, true, true, 50, 60_000, version = "cp-sat-v1", sourceIdentity = "src-other"),
                ProblemKey("hakank", "other-bound") to Reference("chuffed", false, null, true, true, 50, 60_000, version = "chuffed-v1", sourceIdentity = null),
                ProblemKey("hakank", "ready") to Reference("chuffed", false, null, true, true, 50, 60_000, version = "chuffed-v1", sourceIdentity = "src-ready"),
            ),
            "fixture",
        )
        val requested = listOf(
            listOf("unbound", "blank-version", "other-bound", "ready").map { benchProblem(it, collection = "hakank") },
        )
        val selected = backend().selectPreparation(claim.owner, requested)
        assertEquals(listOf("unbound", "blank-version", "other-bound"), selected.single().map { it.problem })
    }

    @Test fun `reference-only preparation accepts the planner cache before applying reference resources`() = testApplication {
        val spec = ExperimentSpec("reference-only", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO,
            base = mapOf("backend" to REFERENCE_BACKEND, "timeout" to "180000"),
            configs = listOf(mapOf("label" to "chuffed", "solver" to "chuffed"), mapOf("label" to "cp-sat", "solver" to "cp-sat")))
        val id = setup(1, spec, platform = NomadPlatform.MAC, preparation = true)
        register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "preparing")
        val raw = BenchPlan(listOf(BenchCase("fixture", inputs = listOf(BenchInput("model.mzn", BenchInputRoot.SOURCE, "model")),
            resources = BenchResources(cpus = 1, memoryMiB = 16384, timeoutSeconds = 3140),
            attributes = mapOf("recordSchema" to "solver-v1", "labInputDigest" to "a".repeat(64)))))
        val plans = manifest.arms.associate { it.arm.label to BenchRuns.referencePlan(raw, it.arm) }
        val canonical = plans.getValue("chuffed")
        assertNotEquals(raw.cases.single().resources.timeoutSeconds, canonical.cases.single().resources.timeoutSeconds)
        val selected = backend().selectPreparation(claim.owner, listOf(canonical.cases.map(BenchRuns::problem)))
        val bytes = "prepared reference source".toByteArray()
        val sha = sha256Hex(bytes)
        artifacts.put(id, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        val bundle = manifest.bundles.single().copy(sha256 = sha)
        val outputs = mapOf("preparation/${bundle.commit}.zip" to sha)
        val preparation = benchPreparation(selected, listOf(bundle), artifacts = outputs).copy(armPlans = plans)
        val entry = BenchSelectionEntry("b".repeat(64), "chuffed", preparation.benchDescriptor!!, raw, "c".repeat(64))
        store.execution.phase(claim.owner, "uploading")
        application { workerApi(store, backend(), artifacts) { true } }

        suspend fun commit(cache: BenchSelectionEntry) = client.post("/worker/v1/sessions/${session.id}/commit") {
            credentials()
            val result = IterationResult(emptyList(), outputs, preparation = preparation.copy(selectionCache = listOf(cache)))
            setBody(Json.encodeToString(WorkerCommit(claim.owner, result)))
        }.status

        assertEquals(HttpStatusCode.BadRequest, commit(entry.copy(arm = "cp-sat")))
        val changedInput = raw.cases.single().let { it.copy(attributes = it.attributes + ("labInputDigest" to "d".repeat(64))) }
        assertEquals(HttpStatusCode.BadRequest, commit(entry.copy(plan = BenchPlan(listOf(changedInput)))))
        assertNull(store.execution.acceptedPreparation(id))
        assertEquals(HttpStatusCode.NoContent, commit(entry))
        assertEquals(HttpStatusCode.NoContent, commit(entry))
        assertEquals(plans, store.execution.acceptedPreparation(id)!!.armPlans)
        assertTrue(store.execution.acceptedSelectionCases(listOf(entry.key)).isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["ej", "ej/default/7/2"])
    fun `extra substring annotations do not reject or expand an approved preparation`(runtimeName: String) {
        val spec = ExperimentSpec("annotations", problems = listOf(mapOf("suite" to "s", "reference" to "any")), host = HostPlacement.AUTO)
        val id = setup(1, spec, preparation = true); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        val bytes = "prepared source".toByteArray(); val sha = ExecutionStore.digest(String(bytes))
        artifacts.put(id, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        val prepared = manifest.bundles.single().copy(sha256 = sha)
        val outputs = mapOf("preparation/${prepared.commit}.zip" to sha)
        store.execution.phase(claim.owner, "preparing")
        val runtime = benchProblem(runtimeName, "miplib").benchCase!!
        val source = runtime.copy(attributes = runtime.attributes + ("problem" to "ej"))
        val selected = backend().selectPreparation(claim.owner, listOf(listOf(BenchRuns.problem(source))))
        val feature = ProblemFeatures("miplib", "ej", listOf("mip"))
        val preparation = benchPreparation(selected, listOf(prepared), features = listOf(feature, feature.copy(problem = "sutlej")), artifacts = outputs)
        val result = IterationResult(emptyList(), outputs, preparation = preparation)
        store.execution.phase(claim.owner, "uploading")
        assertTrue(backend().commit(claim.owner, result))
        assertTrue(backend().commit(claim.owner, result), "ambiguous acknowledgements retain the normalized acceptance")
        val accepted = store.execution.accepted(id).single().second.preparation!!
        assertEquals(selected, accepted.selections)
        assertEquals(listOf(feature), accepted.features)
        assertEquals(Status.RUNNING, store.job(id)!!.status)
    }

    @Test fun `empty approved selection is a permanent preparation failure`() {
        val spec = ExperimentSpec("empty", problems = listOf(mapOf("suite" to "s", "reference" to "proven")), host = HostPlacement.AUTO)
        val id = setup(1, spec, preparation = true); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "preparing")
        assertFailsWith<ExecutionFenced> { backend().selectPreparation(claim.owner, listOf(listOf(benchProblem("p0")))) }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertTrue(store.job(id)!!.error!!.contains("reference filter"))
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
    }

    @Test fun `retired frozen preparation is fenced instead of returning retryable selection errors`() = testApplication {
        val id = setup(preparation = true)
        val legacy = manifest.experiment.copy(bench = null, problems = listOf(mapOf("set" to "sweep")))
        store.executionTransaction { db ->
            db.sqlUpdate("UPDATE jobs SET experiment = ? WHERE id = ?", Json.encodeToString(legacy), id)
            db.sqlUpdate("UPDATE execution_manifests SET manifest = ? WHERE session_id = ?", Json.encodeToString(manifest.copy(experiment = legacy, schemaVersion = 1)), session.id)
        }
        register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "preparing")
        application { workerApi(store, backend(), artifacts) { true } }
        repeat(3) {
            val response = client.post("/worker/v1/sessions/${session.id}/selection") {
                credentials()
                setBody(Json.encodeToString(WorkerSelection(claim.owner, listOf(listOf(Problem("profile", "main"))))))
            }
            assertEquals(HttpStatusCode.Conflict, response.status)
            backend().reconcile()
        }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertContains(store.job(id)!!.error!!, "repository bench manifest or explicit profile")
        assertEquals(1, store.execution.sessions(id).size)
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
    }

    @Test fun `retired preparation cannot be replaced after infrastructure loss`() {
        val id = setup(preparation = true)
        val legacy = manifest.experiment.copy(bench = null)
        store.executionTransaction { db ->
            db.sqlUpdate("UPDATE execution_manifests SET manifest = ? WHERE session_id = ?", Json.encodeToString(manifest.copy(experiment = legacy, schemaVersion = 1)), session.id)
        }
        store.execution.loseSession(session.id, "infrastructure:failed")
        repeat(3) { backend().reconcile() }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertContains(store.job(id)!!.error!!, "legacy solver recipes must be migrated")
        assertEquals(1, store.execution.sessions(id).size)
    }

    @Test fun `repeated internal selection failures are bounded across restart and replacement and reset on manual retry`() {
        val id = setup(preparation = true); register()
        fun broken() = NomadBackend(Store(file), control, artifacts, { root.resolve("jobs/$it") },
            selectProblems = { _, _, _, _ -> error("broken selection invariant") })
        val requested = listOf(listOf(benchProblem("p0")))
        var allocation = "allocation"
        repeat(3) { index ->
            val claim = backend().claim(session.id, token, allocation)!!
            store.execution.phase(claim.owner, "preparing")
            if (index < 2) {
                assertFailsWith<IllegalStateException> { broken().selectPreparation(claim.owner, requested) }
                assertEquals(Status.RUNNING, store.job(id)!!.status)
                store.execution.loseSession(session.id, "infrastructure:failed")
                backend(Store(file)).reconcile()
                allocation = "error-replacement-$index"
                useReplacement(id, allocation, "node-$index")
            } else assertFailsWith<ExecutionFenced> { broken().selectPreparation(claim.owner, requested) }
        }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertContains(store.job(id)!!.error!!, "problem selection failed 3 times")
        assertContains(store.job(id)!!.error!!, "broken selection invariant")
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
        repeat(3) { backend().reconcile() }
        assertEquals(3, store.execution.sessions(id).size)

        assertTrue(store.retry(id))
        backend().reconcile(); useReplacement(id, "manual-retry", "repaired-node")
        val retry = backend().claim(session.id, token, "manual-retry")!!
        store.execution.phase(retry.owner, "preparing")
        assertFailsWith<IllegalStateException> { broken().selectPreparation(retry.owner, requested) }
        assertEquals(Status.RUNNING, store.job(id)!!.status, "manual retry grants a fresh error budget")
        assertEquals(requested, backend().selectPreparation(retry.owner, requested))
    }

    @Test fun `selection outages and cancellation do not consume the poison error budget`() {
        val id = setup(preparation = true); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "preparing")
        val requested = listOf(listOf(benchProblem("p0")))
        val held = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, workAllowed = { false })
        val offline = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            selectProblems = { _, _, _, _ -> throw java.io.IOException("temporary storage failure") })
        val cancelled = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            selectProblems = { _, _, _, _ -> throw java.util.concurrent.CancellationException("shutting down") })
        repeat(4) {
            assertFailsWith<IllegalStateException> { held.selectPreparation(claim.owner, requested) }
            assertFailsWith<java.io.IOException> { offline.selectPreparation(claim.owner, requested) }
            assertFailsWith<java.util.concurrent.CancellationException> { cancelled.selectPreparation(claim.owner, requested) }
        }
        assertFalse(store.execution.events(id).any { it.detail.startsWith("preparation-error:") })
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertEquals(requested, backend().selectPreparation(claim.owner, requested))
    }

    @Test fun `pending source checks preserve accepted output without blocking reconciliation or finishing early`() {
        val id = setup(1); register()
        val claim = backend().claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "uploading")
        backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, now() - 1, now(), "{}") }))
        var ready = false
        val asynchronous = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, checkCase = { _, _ -> if (ready) "valid" else null })
        asynchronous.reconcile()
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertEquals(1, store.execution.accepted(id).size)
        assertTrue(store.execution.checksComplete(id).isEmpty())
        ready = true; asynchronous.reconcile()
        assertEquals(Status.DONE, store.job(id)!!.status)
    }

    @Test fun `nondefault namespace scopes both submitted jobs and signed worker registration`() {
        control.namespace = "benchmarks"; setup(); backend().reconcile()
        assertEquals("benchmarks", control.jobs.getValue(session.nomadJobId).getValue("Namespace").jsonPrimitive.content)
        assertFailsWith<IllegalArgumentException> { backend().register(session.id, token, "allocation", jwt(namespace = "default"), "release") }
        assertEquals(manifest, register())
    }

    @Test fun `an outage longer than the refusal limit preserves submit and stop across restart`() {
        val id = setup()
        control.allocations.clear()
        val offline = object : NomadControl by control {
            override fun submit(job: JsonObject): Unit = throw java.net.ConnectException("offline")
            override fun stop(id: String): Unit = throw java.net.http.HttpTimeoutException("timeout")
        }
        val unavailable = NomadBackend(store, offline, artifacts, { root.resolve("jobs/$it") })
        repeat(NomadBackend.MAX_INTENT_ATTEMPTS) { unavailable.reconcile() }
        assertEquals(IntentOp.SUBMIT, store.execution.intents().single().operation)
        backend(Store(file)).reconcile()
        assertTrue(control.jobs.containsKey(session.nomadJobId))

        store.requestCancel(id)
        repeat(NomadBackend.MAX_INTENT_ATTEMPTS) { unavailable.reconcile() }
        assertEquals(IntentOp.STOP, store.execution.intents().single().operation)
        backend(Store(file)).reconcile()
        assertFalse(control.jobs.containsKey(session.nomadJobId))
        assertTrue(store.execution.intents().isEmpty())
    }

    @Test fun `an intent Nomad keeps refusing neither blocks later intents nor stays forever`() {
        setup(sessionId = "colliding")
        val colliding = session
        control.jobs[colliding.nomadJobId] = buildJsonObject { putJsonObject("Meta") { put("lab_spec_hash", "other") } }
        setup(sessionId = "second")
        val backend = backend()

        backend.reconcile()
        assertTrue(control.jobs.containsKey(session.nomadJobId))
        assertEquals(listOf(colliding.id), store.execution.intents().map { it.session })

        repeat(NomadBackend.MAX_INTENT_ATTEMPTS - 1) { backend.reconcile() }
        assertTrue(store.execution.intents().isEmpty())
        assertTrue(store.execution.events(colliding.jobId).any { it.detail.startsWith("intent-abandoned:submit") })
        backend.reconcile()
        assertTrue(colliding.nomadJobId in control.jobs)
        assertEquals(Status.FAILED, store.job(colliding.jobId)!!.status)
    }

    @Test fun `refused submit fails the job and fences its unbound session across restart`() {
        val id = setup(preparation = true)
        control.allocations.clear()
        val refusing = object : NomadControl by control {
            override fun submit(job: JsonObject): Unit = error("Nomad refused the job specification")
        }
        val controller = NomadBackend(store, refusing, artifacts, { root.resolve("jobs/$it") })
        repeat(NomadBackend.MAX_INTENT_ATTEMPTS) { controller.reconcile() }
        val recovered = backend(Store(file))
        repeat(3) { recovered.reconcile() }

        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertEquals(Desired.STOP, store.execution.session(session.id)!!.desired)
        assertTrue(store.execution.intents().isEmpty())
    }

    @Test fun `cancelled jobs retain stop intents until a restarted coordinator delivers them`() {
        val id = setup(); backend().reconcile(); register()
        store.requestCancel(id)
        assertFalse(store.deleteJob(id))
        assertTrue(control.jobs.containsKey(session.nomadJobId))
        backend(Store(file)).reconcile()
        assertFalse(control.jobs.containsKey(session.nomadJobId))
        assertTrue(store.deleteJob(id))
        assertTrue(store.execution.intents().isEmpty())
    }

    @Test fun `profile timeout fails permanently and projects accepted capture output after restart`() {
        val id = setup(1, ExperimentSpec("profile", profile = ProfileMain(main = "com.eignex.Main", runTimeoutSec = 30, classpath = listOf("tools/lib/*"))), platform = NomadPlatform.MAC)
        register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        val bytes = "capture flushed during grace".toByteArray(); val hash = ExecutionStore.digest(String(bytes))
        artifacts.put(id, hash, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        store.execution.phase(claim.owner, "uploading")
        backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 124, now()-1, now()) },
            mapOf("cases/0/out/profile.jfr" to hash), runTimedOut = true))
        backend(Store(file)).reconcile()
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertEquals(String(bytes), Files.readString(root.resolve("jobs/$id/cases/0/out/profile.jfr")))
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `repeated Spot loss retains committed results and finishes unfinished work on another machine`() {
        val id = setup(); register()
        val accepted = backend().claim(session.id, token, "allocation")!!
        store.execution.phase(accepted.owner, "uploading")
        val result = IterationResult(accepted.indices.map { ExecutionCaseResult(it, 0, now() - 1, now(), "{}") })
        backend().commit(accepted.owner, result)
        backend().reconcile()
        var allocation = "allocation"
        repeat(8) { index ->
            val previous = session
            val frozen = store.execution.manifest(previous.id)
            val original = store.execution.submission(previous.id)
            val claim = backend().claim(previous.id, token, allocation)!!
            assertTrue(claim.indices.none { it in accepted.indices })
            store.execution.phase(claim.owner, "executing")
            control.allocations[allocation] = control.allocations.getValue(allocation).copy(client = "lost")
            backend().reconcile()
            val restarted = Store(file)
            assertEquals(Status.RUNNING, restarted.job(id)!!.status)
            assertNull(restarted.job(id)!!.error)
            assertEquals(accepted.indices.size, restarted.job(id)!!.done)
            assertEquals(ExecutionStore.slim(result), restarted.execution.accepted(id).single().second)
            assertFailsWith<ExecutionFenced> { restarted.execution.renew(claim.owner) }
            assertFailsWith<ExecutionFenced> { backend(restarted).commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, now() - 1, now(), "{}") })) }
            val replacement = restarted.execution.sessions(id).single { it.desired == Desired.RUN }
            assertNull(replacement.node)
            assertNull(replacement.allocation)
            assertEquals(frozen.copy(session = replacement.id), restarted.execution.manifest(replacement.id))
            assertEquals(original, restarted.execution.submission(previous.id))
            val constraints = Json.parseToJsonElement(restarted.execution.submission(replacement.id)).jsonObject.getValue("Constraints").jsonArray
            assertTrue(constraints.none { it.jsonObject["LTarget"]?.jsonPrimitive?.content == "${'$'}{node.unique.id}" && it.jsonObject["Operand"]?.jsonPrimitive?.content == "=" })
            allocation = "replacement-$index"
            useReplacement(id, allocation, "replacement-node-$index")
        }
        val remaining = backend().claim(session.id, token, allocation)!!
        store.execution.phase(remaining.owner, "uploading")
        backend().commit(remaining.owner, IterationResult(remaining.indices.map { ExecutionCaseResult(it, 0, now() - 1, now(), "{}") }))
        backend(Store(file)).reconcile()
        assertEquals(Status.DONE, store.job(id)!!.status)
        assertEquals(8, store.execution.failureCount(id))
        assertEquals(2, store.execution.accepted(id).size)
        assertEquals(8, store.execution.events(id).count { it.detail.startsWith("lost:infrastructure:") })
    }

    @Test fun `cloud admission refuses local placement exceptions and respects schedule cloud opt in`() {
        val spec = ExperimentSpec("test", problems = listOf(mapOf("suite" to "s")), host = HostPlacement.AUTO)
        for ((candidate, name) in listOf(spec.copy(host = HostPlacement.LOCAL) to "test", spec to "test${JobOrigin.CONFIRM_SUFFIX}", spec to "schedule@sha",
            spec.copy(base = mapOf("backend" to REFERENCE_BACKEND, "solver" to "gurobi")) to "test")) {
            assertFailsWith<IllegalArgumentException>(name) { setup(1, candidate, name) }
        }
        store.schedules.create("schedule", "main", spec, 3600)
        setup(1, spec, "schedule@sha")
    }

    @Test fun `cloud workers can stage exact problem lists`() {
        val spec = ExperimentSpec("exact", problemList = listOf(Problem("s", "p0")), host = HostPlacement.AUTO)
        val id = setup(1, spec)
        assertEquals(id, session.jobId)
    }

    @Test fun `cloud workers enforce the whole run profile deadline`() {
        val spec = ExperimentSpec("bounded", profile = ProfileMain(main = "com.eignex.Main", runTimeoutSec = 1, classpath = listOf("tools/lib/*")), host = HostPlacement.AUTO)
        val id = setup(1, spec)
        assertEquals(id, session.jobId)
    }

    @Test fun `ambiguous registration retries persisted identity and coordinator restart retains claims`() {
        val id = setup(); control.failAfterSubmit = true
        backend().reconcile()
        assertEquals(1, store.execution.intents().size)
        backend(Store(file)).reconcile(); assertEquals(1, control.submissions); assertTrue(store.execution.intents().isEmpty())
        assertEquals(manifest, register())
        val claim = store.execution.claim(session.id, token, "allocation")!!
        backend(Store(file)).reconcile()
        assertEquals(claim.indices, Store(file).execution.claim(session.id, token, "allocation")!!.indices)
        assertEquals(0, store.job(id)!!.done)
    }

    @Test fun `signed workload allocation identity rejects spoofing and expired tokens`() {
        setup()
        assertFailsWith<IllegalArgumentException> { backend().register(session.id, token, "other", jwt(), "release") }
        assertFailsWith<IllegalArgumentException> { backend().register(session.id, token, "allocation", jwt(expires = now()/1000 - 1), "release") }
        val damaged = jwt().split('.').toMutableList().also { it[1] = b64("{}".toByteArray()) }.joinToString(".")
        assertFailsWith<IllegalArgumentException> { backend().register(session.id, token, "allocation", damaged, "release") }
        backend().register(session.id, token, "allocation", jwt(singleAudience = true), "release")
        register()
        assertFailsWith<IllegalArgumentException> { backend().register(session.id, token, "allocation", jwt(), "wrong-release") }
    }

    @Test fun `verified artifacts project only accepted complete iterations and survive restart`() {
        val id = setup(1); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        val bytes = "case log".toByteArray(); val sha = sha256Hex(bytes)
        assertEquals(3, artifacts.put(id, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes.take(3).toByteArray())))
        assertFailsWith<IllegalArgumentException> { artifacts.file(id, sha) }
        artifacts.put(id, sha, bytes.size.toLong(), 3, ByteArrayInputStream(bytes.drop(3).toByteArray()))
        store.execution.phase(claim.owner, "uploading")
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, now()-1, now(), "{}") },
            mapOf("cases/0/profile-x/capture.jfr" to sha, "0.out" to sha))
        assertTrue(backend().commit(claim.owner, result)); assertTrue(backend().commit(claim.owner, result))
        assertFalse(Files.exists(root.resolve("jobs/$id/cases/0/profile-x/capture.jfr")))
        assertFalse(Files.exists(root.resolve("jobs/$id/0.out")))
        backend(Store(file)).reconcile()
        assertEquals("case log", Files.readString(root.resolve("jobs/$id/cases/0/profile-x/capture.jfr")))
        assertFalse(Files.exists(root.resolve("jobs/$id/0.out")))
        assertEquals(Status.DONE, store.job(id)!!.status)
    }

    @Test fun `provisional log retries are bounded and fenced without overwriting accepted output`() {
        val id = setup(); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        val logs = backend().logs; val bytes = "provisional".toByteArray()
        assertEquals(bytes.size.toLong(), logs.append(claim.owner, 0, "out", 0, bytes))
        assertEquals(bytes.size.toLong(), logs.append(claim.owner, 0, "out", 0, bytes))
        assertFailsWith<IllegalArgumentException> { logs.append(claim.owner, 0, "out", 0, "different".toByteArray()) }
        val directory = root.resolve("jobs/$id")
        assertEquals("provisional", Files.readString(WorkerLogs.resolve(store, directory, id, listOf("0.out"))!!))
        assertFalse(Files.exists(directory.resolve("0.out")))
        assertFailsWith<ExecutionFenced> { logs.append(claim.owner, 99, "out", 0, bytes) }
        var offset = logs.append(claim.owner, 1, "err", 0, byteArrayOf(1))
        while (offset < WorkerLogs.MAX_BYTES) offset = logs.append(claim.owner, 1, "err", offset, ByteArray(WorkerLogs.CHUNK_BYTES))
        assertEquals(WorkerLogs.MAX_BYTES, offset)
        assertEquals(offset, logs.append(claim.owner, 1, "err", offset, bytes))
        store.execution.loseSession(session.id, "revoked")
        assertNull(WorkerLogs.resolve(store, directory, id, listOf("0.out")))
        assertFailsWith<ExecutionFenced> { logs.append(claim.owner, 0, "out", bytes.size.toLong(), bytes) }
    }

    @Test fun `durable event projection supplies lab tail and never recreates trimmed ended jobs`() {
        val id = setup(); register(); val backend = backend()
        backend.reconcile()
        val path = root.resolve("jobs/$id/job.log")
        assertTrue(Files.readString(path).contains("session-created"))
        assertFalse(Files.readString(path).contains(token))
        store.requestCancel(id); backend.reconcile()
        assertTrue(Files.readString(path).contains("CANCELLED"))
        deleteTree(path.parent); backend.reconcile()
        assertFalse(Files.exists(path.parent))
    }

    @Test fun `an unchanged job log is not reread or rewritten on later passes`() {
        val id = setup(); register(); val backend = backend()
        backend.reconcile()
        val path = root.resolve("jobs/$id/job.log")
        Files.writeString(path, "sentinel")
        backend.reconcile()
        assertEquals("sentinel", Files.readString(path), "no new event or status: the projection is skipped")
        store.requestCancel(id); backend.reconcile()
        assertContains(Files.readString(path), "CANCELLED")
    }

    @Test fun `accepted output still ingests after cancellation wins before reconciliation`() {
        val id = setup(); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        val bytes = "accepted before cancel".toByteArray(); val hash = ExecutionStore.digest(String(bytes))
        artifacts.put(id, hash, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        store.execution.phase(claim.owner, "uploading")
        backend().commit(claim.owner, IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, now()-1, now(), "{}") },
            mapOf("cases/0/profile-x/capture.jfr" to hash, "0.out" to hash)))
        store.requestCancel(id)
        assertEquals(listOf(id), store.execution.pendingProjectionJobs())
        backend().reconcile()
        assertEquals(Status.CANCELLED, store.job(id)!!.status)
        assertEquals("accepted before cancel", Files.readString(root.resolve("jobs/$id/cases/0/profile-x/capture.jfr")))
        assertFalse(Files.exists(root.resolve("jobs/$id/0.out")))
        assertTrue(store.execution.pendingProjectionJobs().isEmpty())
    }

    @Test fun `lost allocation fences incomplete iteration and enqueues a replacement with new credentials`() {
        val id = setup(); register()
        val claim = store.execution.claim(session.id, token, "allocation")!!
        store.execution.phase(claim.owner, "executing")
        control.allocations["allocation"] = control.allocations.getValue("allocation").copy(client = "lost")
        backend().reconcile()
        assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner) }
        val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertNotEquals(session.id, replacement.id)
        assertEquals(1, store.execution.failureCount(id))
        assertEquals(2, store.execution.intents().size)
        assertFailsWith<ExecutionFenced> { store.execution.credential(replacement.id, token) }
        assertTrue(store.job(id)!!.commands.all { it.status == Status.QUEUED })
    }

    @Test fun `an admission hold preserves active worker leases and progress but blocks new work`() = testApplication {
        setup(1)
        var allowed = true
        application { workerApi(store, backend(), artifacts) { allowed } }
        client.post("/worker/v1/sessions/session/register") { credentials(); setBody(Json.encodeToString(WorkerRegistration("release"))) }
        val claim = Json.decodeFromString<IterationClaim>(client.post("/worker/v1/sessions/session/claim") { credentials() }.bodyAsText())
        allowed = false
        assertEquals(HttpStatusCode.OK, client.post("/worker/v1/sessions/session/renew") { credentials(); setBody(Json.encodeToString(claim.owner)) }.status)
        assertEquals(HttpStatusCode.NoContent, client.post("/worker/v1/sessions/session/phase") { credentials(); setBody(Json.encodeToString(WorkerPhase(claim.owner, "executing"))) }.status)
        assertEquals(HttpStatusCode.NoContent, client.post("/worker/v1/sessions/session/progress") { credentials(); setBody(Json.encodeToString(WorkerProgress(claim.owner, claim.indices.first()))) }.status)
        val blockedClaim = client.post("/worker/v1/sessions/session/claim") { credentials() }
        assertEquals(HttpStatusCode.ServiceUnavailable, blockedClaim.status)
        assertEquals("true", blockedClaim.headers[STORAGE_HELD_HEADER])
        val blockedTransfer = client.get("/worker/v1/sessions/session/inputs/${"a".repeat(64)}") { credentials() }
        assertEquals(HttpStatusCode.ServiceUnavailable, blockedTransfer.status)
        assertEquals("true", blockedTransfer.headers[STORAGE_HELD_HEADER])
        val blockedRegister = client.post("/worker/v1/sessions/session/register") { credentials(); setBody(Json.encodeToString(WorkerRegistration("release"))) }
        assertEquals(HttpStatusCode.ServiceUnavailable, blockedRegister.status)
        assertEquals("true", blockedRegister.headers[STORAGE_HELD_HEADER])
        store.requestCancel(session.jobId)
        assertEquals(HttpStatusCode.Conflict, client.post("/worker/v1/sessions/session/renew") { credentials(); setBody(Json.encodeToString(claim.owner)) }.status)
    }

    @Test fun `a preparation commit reports storage hold and resumes with the same owner`() = testApplication {
        val id = setup(preparation = true)
        val backend = backend()
        var allowed = true
        application { workerApi(store, backend, artifacts) { allowed } }
        client.post("/worker/v1/sessions/session/register") { credentials(); setBody(Json.encodeToString(WorkerRegistration("release"))) }
        val claim = Json.decodeFromString<IterationClaim>(client.post("/worker/v1/sessions/session/claim") { credentials() }.bodyAsText())
        val bytes = "prepared source".toByteArray()
        val sha = sha256Hex(bytes)
        artifacts.put(id, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        val bundle = manifest.bundles.single().copy(sha256 = sha)
        val outputs = mapOf("preparation/${bundle.commit}.zip" to sha)
        store.execution.phase(claim.owner, "preparing")
        val selections = backend.selectPreparation(claim.owner, listOf(listOf(benchProblem("p"))))
        val preparation = benchPreparation(selections, listOf(bundle), artifacts = outputs)
        store.execution.phase(claim.owner, "uploading")
        val receipt = Json.encodeToString(WorkerCommit(claim.owner, IterationResult(emptyList(), outputs, preparation = preparation)))
        suspend fun commit() = client.post("/worker/v1/sessions/session/commit") { credentials(); setBody(receipt) }

        allowed = false
        val held = commit()
        assertEquals(HttpStatusCode.ServiceUnavailable, held.status)
        assertEquals("true", held.headers[STORAGE_HELD_HEADER])
        assertTrue(store.execution.accepted(id).isEmpty())
        allowed = true
        assertEquals(HttpStatusCode.NoContent, commit().status)
        assertEquals(preparation, store.execution.accepted(id).single().second.preparation)
    }

    @Test fun `named claims over the worker API run rows side by side while unnamed replies keep their old shape`() = testApplication {
        setup(3, ExperimentSpec("single-arm", problems = listOf(mapOf("suite" to "s")), seeds = listOf(1), host = HostPlacement.AUTO), parallel = 2)
        application { workerApi(store, backend(), artifacts) { true } }
        client.post("/worker/v1/sessions/session/register") { credentials(); setBody(Json.encodeToString(WorkerRegistration("release"))) }
        suspend fun claim(name: String?) = client.post("/worker/v1/sessions/session/claim") {
            credentials(); setBody(Json.encodeToString(ClaimRequest(wait = true, claim = name)))
        }
        val a = Json.decodeFromString<IterationClaim>(claim("a".repeat(32)).bodyAsText())
        val b = Json.decodeFromString<IterationClaim>(claim("b".repeat(32)).bodyAsText())
        assertEquals("a".repeat(32), a.claim); assertEquals("b".repeat(32), b.claim)
        assertNotEquals(a.owner, b.owner)
        assertTrue(a.indices.intersect(b.indices.toSet()).isEmpty())
        assertEquals(HttpStatusCode.NoContent, claim("c".repeat(32)).status, "two slots, both running")
        assertEquals(a, Json.decodeFromString<IterationClaim>(claim("a".repeat(32)).bodyAsText()))
        assertEquals(HttpStatusCode.BadRequest, claim("not a name").status)
        val unnamed = claim(null).bodyAsText()
        assertFalse(Json.parseToJsonElement(unnamed).jsonObject.containsKey("claim"), "an older worker reads the reply strictly")
        for (owned in listOf(a, b)) {
            store.execution.phase(owned.owner, "uploading")
            assertTrue(backend().commit(owned.owner, IterationResult(owned.indices.map { ExecutionCaseResult(it, 0, 1, 2) })))
        }
        val c = Json.decodeFromString<IterationClaim>(claim("c".repeat(32)).bodyAsText())
        assertTrue(c.indices.none { it in a.indices || it in b.indices })
    }

    @Test fun `worker API has no operator routes and scopes mutation and uploads to its signed allocation`() = testApplication {
        setup(1)
        application { workerApi(store, backend(), artifacts) { true } }
        assertEquals(HttpStatusCode.NotFound, client.get("/jobs").status)
        assertEquals(HttpStatusCode.Conflict, client.post("/worker/v1/sessions/session/register") { setBody(Json.encodeToString(WorkerRegistration("release"))) }.status)
        assertEquals(HttpStatusCode.OK, client.post("/worker/v1/sessions/session/register") { credentials(); setBody(Json.encodeToString(WorkerRegistration("release"))) }.status)
        val claimed = client.post("/worker/v1/sessions/session/claim") { credentials() }
        val claim = Json.decodeFromString<IterationClaim>(claimed.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, client.get("/worker/v1/sessions/session/inputs/" + "f".repeat(64)) { credentials() }.status)
        assertEquals(HttpStatusCode.NoContent, client.post("/worker/v1/sessions/session/phase") { credentials(); setBody(Json.encodeToString(WorkerPhase(claim.owner, "executing"))) }.status)
        assertEquals(HttpStatusCode.OK, client.put("/worker/v1/sessions/session/logs/0/out?offset=0") {
            credentials(); header("X-Lab-Attempt", Json.encodeToString(claim.owner)); setBody("live output")
        }.status)
        assertEquals(HttpStatusCode.Conflict, client.put("/worker/v1/sessions/session/logs/0/out?offset=0") {
            credentials(); setBody("missing attempt")
        }.status)
        assertEquals(HttpStatusCode.NoContent, client.post("/worker/v1/sessions/session/progress") { credentials(); setBody(Json.encodeToString(WorkerProgress(claim.owner, claim.indices.first()))) }.status)
        store.requestCancel(session.jobId)
        val late = client.post("/worker/v1/sessions/session/renew") { credentials(); setBody(Json.encodeToString(claim.owner)) }
        assertEquals(HttpStatusCode.Conflict, late.status)
    }

    @Test fun `artifact-backed preparation commits validate ownership, accept zstd manifests, and stay idempotent`() = testApplication {
        val id = setup(preparation = true)
        val backend = backend()
        application { workerApi(store, backend, artifacts) { true } }
        client.post("/worker/v1/sessions/session/register") { credentials(); setBody(Json.encodeToString(WorkerRegistration("release"))) }
        val claim = Json.decodeFromString<IterationClaim>(client.post("/worker/v1/sessions/session/claim") { credentials() }.bodyAsText())
        val bundleBytes = "prepared source".toByteArray()
        val bundleSha = sha256Hex(bundleBytes)
        artifacts.put(id, bundleSha, bundleBytes.size.toLong(), 0, ByteArrayInputStream(bundleBytes))
        val bundle = manifest.bundles.single().copy(sha256 = bundleSha)
        val outputs = mapOf("preparation/${bundle.commit}.zip" to bundleSha)
        store.execution.phase(claim.owner, "preparing")
        // Verify zstd-encoded streaming /selection also works end-to-end.
        val selectionPayload = Json.encodeToString(WorkerSelection(claim.owner, listOf(listOf(benchProblem("p"))))).toByteArray()
        val encodedSelection = RequestEncoding.encode(selectionPayload)
        val selectionReply = client.post("/worker/v1/sessions/session/selection") {
            credentials()
            if (encodedSelection != null) header(HttpHeaders.ContentEncoding, RequestEncoding.ZSTD)
            setBody(encodedSelection ?: selectionPayload)
        }
        assertEquals(HttpStatusCode.OK, selectionReply.status)
        val selections = Json.decodeFromString<List<List<Problem>>>(selectionReply.bodyAsText())
        val preparation = benchPreparation(selections, listOf(bundle), artifacts = outputs)
        val commitJson = Json.encodeToString(WorkerCommit(claim.owner, IterationResult(emptyList(), outputs, preparation = preparation))).toByteArray()
        val compressed = java.io.ByteArrayOutputStream().also { out ->
            RequestEncoding.encoding(out).use { it.write(commitJson) }
        }.toByteArray()
        val commitSha = sha256Hex(compressed)
        val uploadReply = client.put("/worker/v1/sessions/session/uploads/$commitSha?bytes=${compressed.size}&offset=0") {
            credentials(); header("X-Lab-Attempt", Json.encodeToString(claim.owner)); setBody(compressed)
        }
        assertEquals(HttpStatusCode.OK, uploadReply.status)

        val ref = WorkerArtifactCommit(claim.owner, commitSha, compressed.size.toLong(), RequestEncoding.ZSTD)
        // Refused before uploading phase.
        assertEquals(HttpStatusCode.BadRequest, client.post("/worker/v1/sessions/session/commit-preparation") {
            credentials(); setBody(Json.encodeToString(ref))
        }.status)

        store.execution.phase(claim.owner, "uploading")
        // Refused when declared size mismatches stored artifact.
        assertEquals(HttpStatusCode.BadRequest, client.post("/worker/v1/sessions/session/commit-preparation") {
            credentials(); setBody(Json.encodeToString(ref.copy(bytes = ref.bytes + 1)))
        }.status)
        // Refused when owner token is wrong.
        assertEquals(HttpStatusCode.Conflict, client.post("/worker/v1/sessions/session/commit-preparation") {
            credentials(); setBody(Json.encodeToString(ref.copy(owner = claim.owner.copy(token = "wrong"))))
        }.status)
        // Accepted on valid request and idempotent on retry.
        assertEquals(HttpStatusCode.NoContent, client.post("/worker/v1/sessions/session/commit-preparation") {
            credentials(); setBody(Json.encodeToString(ref))
        }.status)
        assertEquals(preparation, store.execution.acceptedPreparation(id))
        assertEquals(HttpStatusCode.NoContent, client.post("/worker/v1/sessions/session/commit-preparation") {
            credentials(); setBody(Json.encodeToString(ref))
        }.status)
    }

    @Test fun `build-failed accepts terminal preparation failures during uploading but still rejects solves`() = testApplication {
        val prepId = setup(preparation = true)
        application { workerApi(store, backend(), artifacts) { true } }
        client.post("/worker/v1/sessions/session/register") { credentials(); setBody(Json.encodeToString(WorkerRegistration("release"))) }
        val claim = Json.decodeFromString<IterationClaim>(client.post("/worker/v1/sessions/session/claim") { credentials() }.bodyAsText())
        store.execution.phase(claim.owner, "preparing")
        store.execution.phase(claim.owner, "uploading")
        val reply = client.post("/worker/v1/sessions/session/build-failed") {
            credentials()
            setBody(Json.encodeToString(WorkerBuildError(claim.owner, "preparation manifest exceeds the 512 MiB transport limit")))
        }
        assertEquals(HttpStatusCode.NoContent, reply.status)
        assertEquals(Status.FAILED, store.job(prepId)!!.status)
        assertEquals("source-build: preparation manifest exceeds the 512 MiB transport limit", store.job(prepId)!!.error)
        assertTrue(store.execution.sessions(prepId).all { it.desired == Desired.STOP })

        val solveId = setup(1, sessionId = "solve-session")
        val solveSession = session
        register()
        val solveClaim = backend().claim(solveSession.id, token, "allocation")!!
        store.execution.phase(solveClaim.owner, "executing")
        store.execution.phase(solveClaim.owner, "uploading")
        assertFailsWith<IllegalArgumentException> { store.execution.rejectBuild(solveClaim.owner, "not a preparation") }
        assertEquals(Status.RUNNING, store.job(solveId)!!.status)
    }

    @Test fun `reconcile observes higher-priority jobs before lower-priority check backlogs`() {
        val lowId = setup(1, sessionId = "low-session")
        val lowSession = session
        val lowToken = token
        store.setPriority(lowId, -1)
        control.allocations["alloc-low"] = NomadAllocation("alloc-low", lowSession.nomadJobId, "node-1", "running", "run")
        store.execution.bind(lowSession.id, lowToken, "alloc-low", "node-1", "release")
        val lowClaim = backend().claim(lowSession.id, lowToken, "alloc-low")!!
        store.execution.phase(lowClaim.owner, "uploading")
        backend().commit(lowClaim.owner, IterationResult(lowClaim.indices.map { ExecutionCaseResult(it, 0, now() - 1, now(), "{}") }))

        val highId = setup(1, sessionId = "high-session")
        val highSession = session
        val highToken = token
        store.setPriority(highId, 100)
        control.allocations["alloc-high"] = NomadAllocation("alloc-high", highSession.nomadJobId, "node-1", "running", "run")
        store.execution.bind(highSession.id, highToken, "alloc-high", "node-1", "release")
        val highClaim = backend().claim(highSession.id, highToken, "alloc-high")!!
        store.execution.phase(highClaim.owner, "uploading")
        backend().commit(highClaim.owner, IterationResult(highClaim.indices.map { ExecutionCaseResult(it, 0, now() - 1, now(), "{}") }))

        val checkedOrder = mutableListOf<Long>()
        val ordered = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, checkCase = { id, _ ->
            checkedOrder += id
            "valid"
        })
        ordered.reconcile()
        assertEquals(listOf(highId, lowId), checkedOrder.distinct())
        assertEquals(Status.DONE, store.job(highId)!!.status)
        assertEquals(Status.DONE, store.job(lowId)!!.status)
    }
}
