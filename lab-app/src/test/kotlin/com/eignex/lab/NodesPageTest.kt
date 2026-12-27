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

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.*

class NodesPageTest {
    private val host = HostReport("Mac/Arm64", 10, "java")
    private val pool = CapacityPool("avx512", "linux-avx512-spot", 16, 65536, 8, setOf("arch:x86_64", "simd:avx512"), quotaGroup = "gcp")
    private val arm = CapacityPool("arm", "linux-arm-spot", 8, 32768, 8, setOf("arch:arm64", "simd:neon"), quotaGroup = "gcp")
    private val settings = CapacitySettings(listOf(pool, arm), quotaGroups = mapOf("gcp" to 64))
    private fun config(): Config {
        val root = testDir("nodes-page")
        val path = root.resolve("capacity.json")
        Files.writeString(path, Json.encodeToString(settings))
        return Config(dataDir = root, auth = Auth.Disabled, nomadCapacitySettings = path)
    }

    @Test fun `journal status exposes bounded usage retained errors and stale reports without leaking markup`() = testApplication {
        val config = config(); val store = Store(config.database)
        val path = config.dataDir.resolve("nomad/result-journal-status.json"); Files.createDirectories(path.parent)
        val report = ResultJournalReport(now() - 30_000,
            ResultJournal.Status(2, 125L * 1024 * 1024, 128L * 1024 * 1024, "failure<script>", 90_000, 3))
        Files.writeString(path, Json.encodeToString(report))
        application { api(config, store, host) }
        val page = client.get("/nodes").bodyAsText()
        assertContains(page, "2 pending batches"); assertContains(page, "oldest 90s")
        assertContains(page, "3 drain errors"); assertContains(page, "failure&lt;script&gt;")
        assertContains(page, "report is stale"); assertContains(page, "near capacity")
        val health = Json.parseToJsonElement(client.get("/health").bodyAsText()).toString()
        assertContains(health, "resultJournal"); assertContains(health, "oldestAgeMs")
        val status = Json.decodeFromString<ResultJournalReport>(client.get("/journal").bodyAsText())
        assertTrue(status.stale); assertEquals(2, status.status.batches)
    }

    @Test fun `nodes tab shows hardware allocations and expiring requests with a fresh report`() = testApplication {
        val config = config()
        val store = Store(config.database)
        val lease = store.capacityLeases.request(pool.id, 1, 60000)
        val reservation = CapacityReservation("allocation<script>", 42, ResourceBudget(2000, 4096))
        val report = CapacitySnapshot(now(), 0, CapacityDecision(mapOf(pool.id to 1), emptyList(), emptyList(), emptyMap()),
            listOf(CapacityNode("avx512:instance", pool.id, CapacityNodeState.READY, listOf(reservation))), emptyMap(), settings.pools)
        Files.createDirectories(config.nomadCapacityReport.parent)
        Files.writeString(config.nomadCapacityReport, Json.encodeToString(report))
        application { api(config, store, host) }

        val page = client.get("/nodes").bodyAsText()
        assertContains(page, "href=\"/nodes\" class=\"on\" aria-current=\"page\">Nodes")
        assertContains(page, "Mac/Arm64")
        assertContains(page, "16 vCPU / 65536 MiB")
        assertContains(page, "x86_64 / AVX-512")
        assertContains(page, "data-limit=\"4\"")
        assertContains(page, "avx512:instance")
        assertContains(page, "href=\"/jobs/42\">job 42")
        assertContains(page, "14.0 vCPU / 60416 MiB")
        assertContains(page, "allocation&lt;script&gt;")
        assertContains(page, "data-release-capacity=\"${lease.id}\"")
        assertContains(page, "setInterval(refresh, 10000)")
        assertContains(client.get("/").bodyAsText(), "href=\"/nodes\">Nodes")
        val alias = client.config { followRedirects = false }.get("/capacity/view")
        assertEquals(HttpStatusCode.Found, alias.status)
        assertEquals("/nodes", alias.headers[HttpHeaders.Location])
    }

    @Test fun `manual starts select the exact pool respect limits and can be released`() = testApplication {
        val config = config()
        val store = Store(config.database)
        application { api(config, store, host) }

        val page = client.get("/nodes").bodyAsText()
        assertContains(page, "Capacity has not reported")
        assertContains(page, "id=\"node-request\"")
        assertContains(page, "value=\"arm\"")
        assertContains(page, "<label for=\"node-count\">Minimum nodes in pool<input")
        assertContains(page, "<label for=\"node-duration\">Keep for<select")
        val response = client.post("/capacity/leases") {
            contentType(ContentType.Application.Json)
            setBody("""{"pool":"arm","nodes":2,"ttlSec":900}""")
        }
        assertEquals(HttpStatusCode.Accepted, response.status)
        val lease = store.capacityLeases.active().single()
        assertEquals(arm.id, lease.pool)
        assertEquals(2, lease.nodes)
        assertTrue(lease.expiresAt in now() + 890000..now() + 900000)
        for ((body, status) in listOf(
            """{"pool":"avx512","nodes":5}""" to HttpStatusCode.BadRequest,
            """{"pool":"unknown","nodes":1}""" to HttpStatusCode.NotFound,
            """{"pool":"arm","nodes":0}""" to HttpStatusCode.BadRequest,
            """{"pool":"arm","nodes":1,"ttlSec":3601}""" to HttpStatusCode.BadRequest,
        )) assertEquals(status, client.post("/capacity/leases") {
            contentType(ContentType.Application.Json); setBody(body)
        }.status, body)
        assertEquals(listOf(lease), store.capacityLeases.active())
        assertEquals(HttpStatusCode.Forbidden, client.delete("/capacity/leases/${lease.id}") { header("Sec-Fetch-Site", "cross-site") }.status)
        assertEquals(listOf(lease), store.capacityLeases.active())
        assertEquals(HttpStatusCode.NoContent, client.delete("/capacity/leases/${lease.id}").status)
        assertTrue(store.capacityLeases.active().isEmpty())
        assertContains(client.get("/nodes").bodyAsText(), "No active requests.")
    }

    @Test fun `nodes and manual capacity are protected by the operator password`() = testApplication {
        val config = config().copy(auth = Auth.Required(Password.hash("fixture-password")))
        val store = Store(config.database)
        application { api(config, store, host) }

        assertEquals(HttpStatusCode.Unauthorized, client.get("/nodes").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/journal").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/capacity/leases") {
            contentType(ContentType.Application.Json); setBody("""{"pool":"arm","nodes":1}""")
        }.status)
        assertTrue(store.capacityLeases.active().isEmpty())
        val response = client.get("/nodes") { basicAuth("lab", "fixture-password") }
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test fun `manual capacity UI and route enforce pool quotaGroup vCPU limits`() = testApplication {
        val grouped = CapacitySettings(
            listOf(pool.copy(quotaGroup = "gcp"), arm.copy(quotaGroup = "gcp")),
            quotaGroups = mapOf("gcp" to 32),
        )
        val root = testDir("nodes-page-groups")
        val path = root.resolve("capacity.json")
        Files.writeString(path, Json.encodeToString(grouped))
        val config = Config(dataDir = root, auth = Auth.Disabled, nomadCapacitySettings = path)
        val store = Store(config.database)
        application { api(config, store, host) }

        val page = client.get("/nodes").bodyAsText()
        // pool is 16 vCPU with maxNodes=8 and gcp quotaGroup=32 -> effective pool limit 2 (shown in both form and table).
        assertContains(page, "value=\"avx512\" data-limit=\"2\"")
        assertContains(page, "<td class=\"num\">2</td>")
        assertEquals(HttpStatusCode.BadRequest, client.post("/capacity/leases") {
            contentType(ContentType.Application.Json); setBody("""{"pool":"avx512","nodes":3,"ttlSec":900}""")
        }.status)
        assertEquals(HttpStatusCode.Accepted, client.post("/capacity/leases") {
            contentType(ContentType.Application.Json); setBody("""{"pool":"avx512","nodes":2,"ttlSec":900}""")
        }.status)
    }
}

class JournalHoldTextTest {
    private fun report(bytes: Long, held: Boolean, ageMs: Long = 1000) = ResultJournalReport(1, ResultJournal.Status(5, bytes, 128L * 1024 * 1024, null,
        solveAdmission = ResultJournal.SolveAdmission(held, 96L * 1024 * 1024, 64L * 1024 * 1024)), ageMs)

    @Test fun `a held fresh journal names its fill and resume point`() {
        assertEquals("result journal 100/128 MiB, new solve claims resume below 64 MiB", Waiting.journalHold(report(100L * 1024 * 1024, true)))
    }

    @Test fun `an open or stale journal report says nothing`() {
        assertNull(Waiting.journalHold(report(100L * 1024 * 1024, false)))
        assertNull(Waiting.journalHold(report(100L * 1024 * 1024, true, ageMs = 60_000)))
    }
}
