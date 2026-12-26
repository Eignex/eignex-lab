package com.eignex.lab

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.web.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class Overhaul7WebRunnerTest {

    @Test
    fun `POST experiments deduplicates Idempotency-Key retries and rejects payload mismatch`() = testApplication {
        val dir = testDir("overhaul7-idempotency")
        val queue = writeExampleQueue(dir.resolve("queue.json"))
        val config = Config(dataDir = dir, auth = Auth.Disabled, nomadQueueSettings = queue)
        val store = Store(config.database)
        application { api(config, store, HostReport("Test/arm64", 4, "java")) }

        val sha = "a".repeat(40)
        val body1 = """{"name":"idem-exp","description":"test idempotency","repository":"Eignex/klause","bench":{"manifest":"bench.json"},"base":{"ref":"$sha"},"configs":[{"label":"a"}]}"""
        val body2 = """{"name":"idem-exp-2","description":"different payload","repository":"Eignex/klause","bench":{"manifest":"bench.json"},"base":{"ref":"$sha"},"configs":[{"label":"a"}]}"""

        val first = client.post("/experiments") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", "req-001")
            setBody(body1)
        }
        assertEquals(HttpStatusCode.Created, first.status, first.bodyAsText())
        val id1 = Json.decodeFromString<Created>(first.bodyAsText()).id

        val retry = client.post("/experiments") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", "req-001")
            setBody(body1)
        }
        assertEquals(HttpStatusCode.Created, retry.status)
        assertEquals(id1, Json.decodeFromString<Created>(retry.bodyAsText()).id)
        assertEquals(1, store.jobs().size)

        val conflict = client.post("/experiments") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", "req-001")
            setBody(body2)
        }
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals(1, store.jobs().size)
    }

    @Test
    fun `GET jobs caps limit to 500`() = testApplication {
        val dir = testDir("overhaul7-jobs-cap")
        val config = Config(dataDir = dir, auth = Auth.Disabled)
        val store = Store(config.database)
        repeat(510) { i ->
            store.create("j-$i", "main", emptyList(), experiment = ExperimentSpec("j-$i", emptyList()))
        }
        application { api(config, store, HostReport("Test/arm64", 4, "java")) }

        val resp = client.get("/jobs?limit=99999")
        assertEquals(HttpStatusCode.OK, resp.status)
        val parsed = Json.parseToJsonElement(resp.bodyAsText()).jsonArray
        assertEquals(500, parsed.size)
    }

    @Test
    fun `POST capacity leases enforces cumulative active pool, global, and quota group limits atomically`() = testApplication {
        val dir = testDir("overhaul7-capacity-leases")
        val settingsFile = dir.resolve("capacity.json")
        val settings = CapacitySettings(
            pools = listOf(
                CapacityPool(id = "p1", nodeClass = "c1", vcpus = 4, memoryMiB = 8192, tags = setOf("cloud", "arch:x86_64"), maxNodes = 2, quotaGroup = "shared"),
                CapacityPool(id = "p2", nodeClass = "c2", vcpus = 4, memoryMiB = 8192, tags = setOf("cloud", "arch:x86_64"), maxNodes = 3, quotaGroup = "shared"),
            ),
            maxVcpus = 16,
            quotaGroups = mapOf("shared" to 12),
        )
        Files.writeString(settingsFile, Json.encodeToString(CapacitySettings.serializer(), settings))
        val config = Config(dataDir = dir, auth = Auth.Disabled, nomadCapacitySettings = settingsFile)
        val store = Store(config.database)
        application { api(config, store, HostReport("Test/arm64", 4, "java")) }

        val r1 = client.post("/capacity/leases") {
            contentType(ContentType.Application.Json)
            setBody("""{"pool":"p1","nodes":2,"ttlSec":600}""")
        }
        assertEquals(HttpStatusCode.Accepted, r1.status)

        // Pool p1 already at maxNodes (2/2): requesting 1 more node must conflict.
        val r2 = client.post("/capacity/leases") {
            contentType(ContentType.Application.Json)
            setBody("""{"pool":"p1","nodes":1,"ttlSec":600}""")
        }
        assertEquals(HttpStatusCode.Conflict, r2.status)

        // Quota group "shared" has 8/12 vCPUs used; requesting 2 nodes (8 vCPUs) on p2 exceeds 12.
        val r3 = client.post("/capacity/leases") {
            contentType(ContentType.Application.Json)
            setBody("""{"pool":"p2","nodes":2,"ttlSec":600}""")
        }
        assertEquals(HttpStatusCode.Conflict, r3.status)

        // Requesting 1 node (4 vCPUs) on p2 brings quota group "shared" to 12/12: accepted.
        val r4 = client.post("/capacity/leases") {
            contentType(ContentType.Application.Json)
            setBody("""{"pool":"p2","nodes":1,"ttlSec":600}""")
        }
        assertEquals(HttpStatusCode.Accepted, r4.status)
    }

    @Test
    fun `PUT corpus indexes streams JSON and rejects invalid UTF-8`() = testApplication {
        val dir = testDir("overhaul7-corpus-stream")
        val config = Config(dataDir = dir, auth = Auth.Disabled)
        val store = Store(config.database)
        application { api(config, store, HostReport("Test/arm64", 4, "java")) }

        val invalidUtf8 = client.put("/corpus/indexes/sample") {
            setBody(byteArrayOf('{'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), '}'.code.toByte()))
        }
        assertEquals(HttpStatusCode.BadRequest, invalidUtf8.status)
        assertTrue("UTF-8" in invalidUtf8.bodyAsText())
    }

    @Test
    fun `PasswordGate evicts expired and non-throttled clients without wiping throttled attackers`() {
        var now = 1_000L
        val gate = PasswordGate(Password.hash("secret"), maxClients = 4) { now }
        val bad = "Basic " + Base64.getEncoder().encodeToString(":wrong".toByteArray())

        // Attacker exhausts its 10 failures/minute quota.
        repeat(10) { assertEquals(Admission.REFUSE, gate.check(bad, "attacker")) }
        assertEquals(Admission.THROTTLE, gate.check(bad, "attacker"))

        // Spraying many distinct spoofed IPs must not clear "attacker"'s throttle state.
        repeat(50) { i -> assertEquals(Admission.REFUSE, gate.check(bad, "spoof-$i")) }
        assertEquals(Admission.THROTTLE, gate.check(bad, "attacker"))

        // After the 1-minute window elapses, attacker's window expires normally.
        now += 61_000L
        assertEquals(Admission.REFUSE, gate.check(bad, "attacker"))
    }

    @Test
    fun `DiskPage renders removed Docker tags as real code elements`() {
        val report = DiskReport(
            at = 1_000L,
            freeBytes = 10_000_000_000L,
            places = emptyList(),
            dockerCleanup = DockerCleanupRun(
                at = 1_000L,
                why = "it was requested",
                removedTags = listOf("eignex-lab-scip:old1", "eignex-lab-clasp:old2"),
            ),
        )
        val html = diskPage(report).toString()
        assertTrue("<code>eignex-lab-scip:old1</code>, <code>eignex-lab-clasp:old2</code>" in html, html)
        assertFalse("&lt;code&gt;" in html, "code tags must not be HTML-escaped")
    }

    @Test
    fun `ScheduleRepository update applies rename and experiment update atomically`() {
        val store = Store(testDir("overhaul7-sched-atomic").resolve("lab.db"))
        val spec = ExperimentSpec("sched-a", listOf(mapOf("suite" to "s")), description = "desc")
        val id1 = store.schedules.create("sched-a", "main", spec, 3600)
        store.schedules.create("sched-b", "main", spec.copy(name = "sched-b"), 3600)

        // Attempting to rename id1 onto an existing name must fail without changing intervalSec.
        assertFailsWith<IllegalArgumentException> {
            store.schedules.update(id1, spec.copy(description = "updated"), intervalSec = 7200, name = "sched-b")
        }
        val unchanged = store.schedules.all().single { it.id == id1 }
        assertEquals("sched-a", unchanged.name)
        assertEquals(3600L, unchanged.intervalSec)

        // Valid atomic rename + intervalSec + experiment update succeeds together.
        assertTrue(store.schedules.update(id1, spec.copy(description = "updated"), intervalSec = 7200, name = "sched-c"))
        val updated = store.schedules.all().single { it.id == id1 }
        assertEquals("sched-c", updated.name)
        assertEquals(7200L, updated.intervalSec)
        assertEquals("updated", updated.experiment.description)
        assertEquals("sched-c", updated.experiment.name)
    }

    @Test
    fun `Schedules preserves checkedAt on fetch failure and referencedImagesByRepo passes per-job repository`() {
        val dir = testDir("overhaul7-schedules")
        val store = Store(dir.resolve("lab.db"))
        val spec = ExperimentSpec("s1", emptyList(), description = "d", repository = "Eignex/klause", bench = BenchSpec("bench.json"))
        val id = store.schedules.create("s1", "main", spec, 3600)

        // Unreachable origin causes fetch failure; checkedAt must remain null so next poll retries immediately.
        val config = Config(dataDir = dir)
        val schedules = Schedules(
            config.paths, config.workers, Backoff(baseMs = 1, maxMs = 1, attempts = 1),
            store, sourceUrl = { dir.resolve("missing-origin.git").toString() },
        )
        schedules.enqueue()
        assertNull(store.schedules.all().single { it.id == id }.checkedAt)

        // referencedImagesByRepo passes each job's repository to the grep callback.
        val j1 = Job(1, "j1", "main", "sha1", Status.RUNNING, false, true, 0, experiment = ExperimentSpec("j1", emptyList(), repository = "Eignex/klause"))
        val j2 = Job(2, "j2", "main", "sha2", Status.RUNNING, false, true, 0,
            experiment = ExperimentSpec("j2", emptyList(), repository = "Eignex/bench", bench = BenchSpec("bench.json")))
        val seenRepos = mutableListOf<Pair<String?, String>>()
        val refs = referencedImagesByRepo(listOf(j1, j2), { emptyList() }, setOf("eignex-lab-scip")) { repo, _, rev ->
            seenRepos += repo to rev
            0 to "eignex-lab-scip:v1"
        }
        assertEquals(setOf("eignex-lab-scip:v1"), refs)
        assertTrue(seenRepos.any { it.first == "Eignex/klause" && it.second == "sha1" })
        assertTrue(seenRepos.any { it.first == "Eignex/bench" && it.second == "sha2" })
    }

    @Test
    fun `streaming CSV endpoints serve cases, bench, and metrics from pageCases`() = testApplication {
        val dir = testDir("overhaul7-csv")
        val config = Config(dataDir = dir, auth = Auth.Disabled)
        val store = Store(config.database)
        val id = store.create("csv-job", "main", emptyList(), experiment = ExperimentSpec("csv-job", emptyList()))
        val problem = Problem("suite", "p1", collection = "col", format = "DIMACS")
        store.plan(
            id, listOf(PlannedArm(Arm("base", emptyMap()), "sha")), listOf(problem),
            Experiments.cases(1, 1, emptyList()), listOf("true" to 1L),
        )
        store.commandStarted(id, 0)
        val benchRec = """{"solver":"klause","kind":"decide","feasible":true,"proven":true,"budgetMs":1000,"timeToBestMs":12,"stats":{"floatApproximation":"true"},"labBench":{"caseId":"p1","status":"success","metrics":[{"name":"wall","value":12.5,"unit":"ms","direction":"lower"}]}}"""
        store.caseRecord(id, 0, benchRec)
        store.commandFinished(id, 0, 0)
        store.finish(id, Status.DONE)
        application { api(config, store, HostReport("Test/arm64", 4, "java")) }

        val casesCsv = client.get("/experiments/$id/cases.csv")
        assertEquals(HttpStatusCode.OK, casesCsv.status)
        val csvBody = casesCsv.bodyAsText()
        assertTrue("p1" in csvBody)
        assertTrue(",true," in csvBody, "floatApproximation must be preserved in cases.csv: $csvBody")

        val benchCsv = client.get("/experiments/$id/bench.csv?arm=base")
        assertEquals(HttpStatusCode.OK, benchCsv.status)
        assertTrue("col,p1," in benchCsv.bodyAsText())

        val metricsCsv = client.get("/experiments/$id/metrics.csv")
        assertEquals(HttpStatusCode.OK, metricsCsv.status)
        assertTrue("\"wall\",\"12.5\",\"ms\"" in metricsCsv.bodyAsText())

        // Also verify historical records whose floatApproximation was compacted into labStatsZstd retain it in cases.csv.
        val compressedExtra = Base64.getEncoder().encodeToString(
            com.github.luben.zstd.Zstd.compress("""{"floatApproximation":"rounded-legacy"}""".toByteArray(Charsets.UTF_8)),
        )
        val legacyRec = """{"solver":"klause","kind":"decide","feasible":true,"proven":true,"budgetMs":1000,"timeToBestMs":12,"stats":{},"${StoredRecords.EXTRA_STATS}":"$compressedExtra"}"""
        java.sql.DriverManager.getConnection("jdbc:sqlite:${config.database}").use { conn ->
            conn.prepareStatement("UPDATE cases SET record = ? WHERE job_id = ? AND idx = 0").use { s ->
                s.setString(1, legacyRec)
                s.setLong(2, id)
                s.executeUpdate()
            }
        }
        val legacyCsv = client.get("/experiments/$id/cases.csv")
        assertEquals(HttpStatusCode.OK, legacyCsv.status)
        assertTrue("rounded-legacy" in legacyCsv.bodyAsText(), "historical labStatsZstd floatApproximation must be preserved")
    }

    @Test
    fun `SubmitIdempotency preserves committed submission when owner request is cancelled`() = runBlocking {
        val idempotency = SubmitIdempotency()
        val calls = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        try {
            val owner = launch(Dispatchers.Default) {
                idempotency.execute("k1", "hash-a") {
                    val n = calls.incrementAndGet()
                    entered.complete(Unit)
                    proceed.await()
                    Submission.Queued(Created(100L + n))
                }
            }
            entered.await()
            val waiter = async(Dispatchers.Default) {
                idempotency.execute("k1", "hash-a") {
                    calls.incrementAndGet()
                    Submission.Queued(Created(999L))
                }
            }
            // Give waiter a moment to attach to the in-flight Pending entry, then cancel the owner request.
            delay(50)
            owner.cancelAndJoin()
            proceed.complete(Unit)

            val result = waiter.await() as Submission.Queued
            assertEquals(101L, result.created.id)
            assertEquals(1, calls.get(), "submit must run exactly once even when the owner disconnects")

            // A subsequent retry also receives the committed job without re-running submit.
            val retry = idempotency.execute("k1", "hash-a") {
                calls.incrementAndGet()
                Submission.Queued(Created(888L))
            } as Submission.Queued
            assertEquals(101L, retry.created.id)
            assertEquals(1, calls.get())
        } finally {
            idempotency.close()
        }
    }
}
