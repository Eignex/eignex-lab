package com.eignex.lab

import com.eignex.lab.analysis.*
import com.eignex.lab.domain.*
import com.eignex.lab.nomad.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Base64
import java.util.Properties
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.*
import kotlin.test.*

class Phase0SafetyTest {
    private val root = testDir("phase0-safety")

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun gzip(text: String): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(text.toByteArray()) }
    }.toByteArray()

    @Test fun `database writeDepth recovers cleanly after SQLITE_BUSY on BEGIN IMMEDIATE`() {
        val dbFile = root.resolve("busy.db")
        val db = Database(dbFile, busyTimeoutMs = 50L)
        try {
            db.write { it.sqlUpdate("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT)") }
            DriverManager.getConnection("jdbc:sqlite:$dbFile", Properties().apply { setProperty("transaction_mode", "IMMEDIATE") }).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("INSERT INTO kv (k, v) VALUES ('holder', '1')") }
                assertFailsWith<SQLException> {
                    db.write { it.sqlUpdate("INSERT INTO kv (k, v) VALUES ('blocked', '1')") }
                }
                blocker.commit()
            }
            assertFailsWith<IllegalStateException> {
                db.write { conn ->
                    conn.sqlUpdate("INSERT INTO kv (k, v) VALUES ('rolled_back', '1')")
                    error("abort transaction")
                }
            }
            val rows = db.read { conn -> conn.sqlRows("SELECT k FROM kv ORDER BY k") { it.getString(1) } }
            assertEquals(listOf("holder"), rows, "write transaction must remain atomic after prior SQLITE_BUSY")
        } finally {
            db.close()
        }
    }

    @Test fun `gradle cache isolates partitions by session target platform and fences stopped sessions`() = testApplication {
        val store = Store(root.resolve("lab.db"))
        val artifacts = LocalArtifactStore(root.resolve("artifacts"))
        val cache = GradleBuildCache(root.resolve("gradle-cache"), 1_000_000)
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val nomad = object : RecordingNomad() {
            override var namespace = "default"
            override fun jwks(): JsonObject {
                val key = pair.public as RSAPublicKey
                return buildJsonObject {
                    putJsonArray("keys") {
                        add(buildJsonObject {
                            put("kid", "test"); put("kty", "RSA")
                            put("n", b64(key.modulus.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()))
                            put("e", b64(key.publicExponent.toByteArray()))
                        })
                    }
                }
            }
        }
        fun jwt(nomadJobId: String, allocation: String): String {
            val header = b64("""{"alg":"RS256","kid":"test"}""".toByteArray())
            val claims = buildJsonObject {
                put("exp", now() / 1000 + 60)
                putJsonArray("aud") { add("eignex-lab-worker") }
                put("nomad_namespace", nomad.namespace)
                put("nomad_job_id", nomadJobId)
                put("nomad_task", "worker")
                put("nomad_allocation_id", allocation)
            }
            val payload = "$header.${b64(claims.toString().toByteArray())}"
            val sig = Signature.getInstance("SHA256withRSA").apply { initSign(pair.private); update(payload.toByteArray()) }.sign()
            return "$payload.${b64(sig)}"
        }
        val backend = NomadBackend(store, nomad, artifacts, { root.resolve("jobs/$it") })
        val spec = ExperimentSpec("multi-platform", host = HostPlacement.AUTO, bench = BenchSpec("bench.json"))
        val macJobId = store.create("multi-platform-mac", "main", emptyList(), experiment = spec)
        val linuxJobId = store.create("multi-platform-linux", "main", emptyList(), experiment = spec)
        val arm = PlannedArm(Experiments.arms(spec).single(), "a".repeat(40))
        val macBundle = WorkerBundle("1".repeat(64), listOf(InputFile("src", "2".repeat(64), 1)),
            spec.repository, arm.sha, "mac", "arm64", "jdk25", build = WorkerBuild(benchManifest = "bench.json"))
        val linuxBundle = WorkerBundle("3".repeat(64), listOf(InputFile("src", "4".repeat(64), 1)),
            spec.repository, arm.sha, "linux", "amd64", "jdk25", build = WorkerBuild(benchManifest = "bench.json"))
        val budget = ResourceBudget(2000, 2048)

        val macTemplate = NomadBatchJob("prep-mac", NomadPlatform.MAC, "native", NomadCpuCapacity(8000, 8), budget,
            listOf("/releases/fixture/bin/eignex-lab", "worker"), targetOs = "mac", targetArch = "arm64")
        val linuxTemplate = NomadBatchJob("prep-linux", NomadPlatform.LINUX, "cloud", NomadCpuCapacity(8000, 8), budget,
            listOf("worker"), "registry/worker@sha256:" + "d".repeat(64), targetOs = "linux", targetArch = "amd64")

        val macManifest = WorkManifest("sess-mac", "rel", spec, listOf(arm), emptyList(), listOf(macBundle, linuxBundle),
            budget, preparationTimeoutSec = 60)
        val linuxManifest = WorkManifest("sess-linux", "rel", spec, listOf(arm), emptyList(), listOf(macBundle, linuxBundle),
            budget, preparationTimeoutSec = 60)

        val macSession = backend.enqueue(macJobId, macManifest, macTemplate, "http://127.0.0.1:8091")
        val linuxSession = backend.enqueue(linuxJobId, linuxManifest, linuxTemplate, "http://127.0.0.1:8091")

        fun sessionToken(sessionId: String): String = Json.parseToJsonElement(store.execution.submission(sessionId)).jsonObject
            .getValue("TaskGroups").jsonArray.single().jsonObject
            .getValue("Tasks").jsonArray.single().jsonObject
            .getValue("Env").jsonObject
            .getValue("LAB_WORKER_TOKEN").jsonPrimitive.content

        val macToken = sessionToken(macSession.id)
        val linuxToken = sessionToken(linuxSession.id)
        nomad.allocations["alloc-mac"] = NomadAllocation("alloc-mac", macSession.nomadJobId, "node-mac", "running", "run")
        nomad.allocations["alloc-linux"] = NomadAllocation("alloc-linux", linuxSession.nomadJobId, "node-linux", "running", "run")
        val macJwt = jwt(macSession.nomadJobId, "alloc-mac")
        val linuxJwt = jwt(linuxSession.nomadJobId, "alloc-linux")
        backend.register(macSession.id, macToken, "alloc-mac", macJwt, "rel")
        backend.register(linuxSession.id, linuxToken, "alloc-linux", linuxJwt, "rel")

        application { workerApi(store, backend, artifacts, gradleCache = cache) { true } }
        val key = "0123456789abcdef0123456789abcdef"

        val putMac = client.put("/worker/v1/sessions/${macSession.id}/gradle-cache/$key") {
            header(HttpHeaders.Authorization, "Bearer $macToken")
            header("X-Lab-Allocation", "alloc-mac")
            header("X-Lab-Identity", macJwt)
            setBody(gzip("mac-entry"))
        }
        assertEquals(HttpStatusCode.Created, putMac.status)

        val getFromLinux = client.get("/worker/v1/sessions/${linuxSession.id}/gradle-cache/$key") {
            header(HttpHeaders.Authorization, "Bearer $linuxToken")
            header("X-Lab-Allocation", "alloc-linux")
            header("X-Lab-Identity", linuxJwt)
        }
        assertEquals(HttpStatusCode.NotFound, getFromLinux.status, "linux session must not read mac gradle cache partition")

        val putLinux = client.put("/worker/v1/sessions/${linuxSession.id}/gradle-cache/$key") {
            header(HttpHeaders.Authorization, "Bearer $linuxToken")
            header("X-Lab-Allocation", "alloc-linux")
            header("X-Lab-Identity", linuxJwt)
            setBody(gzip("linux-entry"))
        }
        assertEquals(HttpStatusCode.Created, putLinux.status)

        val linuxBytes = client.get("/worker/v1/sessions/${linuxSession.id}/gradle-cache/$key") {
            header(HttpHeaders.Authorization, "Bearer $linuxToken")
            header("X-Lab-Allocation", "alloc-linux")
            header("X-Lab-Identity", linuxJwt)
        }.readRawBytes()
        val macBytes = client.get("/worker/v1/sessions/${macSession.id}/gradle-cache/$key") {
            header(HttpHeaders.Authorization, "Bearer $macToken")
            header("X-Lab-Allocation", "alloc-mac")
            header("X-Lab-Identity", macJwt)
        }.readRawBytes()
        assertEquals("linux-entry", java.util.zip.GZIPInputStream(linuxBytes.inputStream()).use { String(it.readAllBytes()) })
        assertEquals("mac-entry", java.util.zip.GZIPInputStream(macBytes.inputStream()).use { String(it.readAllBytes()) })

        store.execution.loseSession(linuxSession.id, "cancelled")
        val fencedPut = client.put("/worker/v1/sessions/${linuxSession.id}/gradle-cache/$key") {
            header(HttpHeaders.Authorization, "Bearer $linuxToken")
            header("X-Lab-Allocation", "alloc-linux")
            header("X-Lab-Identity", linuxJwt)
            setBody(gzip("poison"))
        }
        assertEquals(HttpStatusCode.Conflict, fencedPut.status)
    }

    @Test fun `confirm ignores pathological scientific notation objectives without OOM`() {
        val problem = Problem("s", "p")
        val huge = CaseResult(0, Status.DONE, problem, "base",
            record = buildJsonObject {
                put("optimize", true); put("maximize", false); put("feasible", true)
                put("objective", "1e99999999"); put("proven", false); put("budgetMs", 1000)
            })
        val normal = CaseResult(1, Status.DONE, problem, "base",
            record = buildJsonObject {
                put("optimize", true); put("maximize", false); put("feasible", true)
                put("objective", "10"); put("proven", false); put("budgetMs", 1000)
            })
        val flips = Confirm.flips(listOf(huge), listOf(normal))
        assertTrue(flips.objectiveLost.isEmpty())
    }

    @Test fun `domain completion poison pill backs off without wedging queue admission`() {
        val store = Store(root.resolve("queue.db"))
        val config = Config(
            dataDir = root.resolve("data"),
            jobsDir = root.resolve("jobs"),
            corpusDir = root.resolve("corpus"),
            minFreeBytes = 0,
            cores = 8,
            cpuCapabilities = CpuCapabilities("arm64", setOf("neon"), "fixture", true),
        )
        Files.createDirectories(config.dataDir)
        val artifacts = LocalArtifactStore(root.resolve("artifacts"))
        val nomad = RecordingNomad()
        val backend = NomadBackend(store, nomad, artifacts, config::createJobDir)
        val target = NomadQueueTarget(NomadBatchJob("native", NomadPlatform.MAC, "native", NomadCpuCapacity(8000, 8),
            ResourceBudget(8000, 8192), listOf("/releases/fixture/bin/eignex-lab", "worker")), setOf("arch:arm64"))
        val settings = NomadQueueSettings("rel", "http://127.0.0.1:8091", listOf(target),
            ResourceBudget(1000, 512), caseMemoryMiB = 512, sessionMemoryMiB = 256)

        val brokenSpec = ExperimentSpec("broken", bench = BenchSpec("bench.json"))
        val brokenId = store.create("broken", "main", emptyList(), experiment = brokenSpec, origin = JobOrigin.Scheduled("broken"))
        store.finish(brokenId, Status.DONE)
        val healthyId = store.create("healthy", "main", emptyList(), experiment = ExperimentSpec("healthy", host = HostPlacement.AUTO, bench = BenchSpec("bench.json")))
        var calls = 0
        var sourcePolledForHealthy = false
        val queue = NomadQueue(config, store, backend, artifacts, settings, allowed = { true }, nativeAllowed = { true },
            source = { job, _, _ ->
                if (job.id == healthyId) sourcePolledForHealthy = true
                null
            },
            completed = { job ->
                calls++
                error("simulated confirmation crash for job ${job.id}")
            })

        queue.reconcile()
        assertTrue(sourcePolledForHealthy, "healthy active job must still be admitted when domain completion throws")
        assertEquals(1, calls)
        queue.reconcile()
        assertEquals(1, calls)
    }
}
