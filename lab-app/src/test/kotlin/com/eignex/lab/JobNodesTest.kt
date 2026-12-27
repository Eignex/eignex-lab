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

class JobNodesTest {
    private val host = HostReport("Mac/Arm64", 10, "java")
    private val budget = ResourceBudget(2000, 2048, 2)
    private val pool = CapacityPool("avx2", "linux-avx2-spot", 16, 32768, 8, setOf("arch:x86_64", "simd:avx2"))
    private val config = Config(dataDir = testDir("job-nodes"), auth = Auth.Disabled)
    private val store = Store(config.database)

    private fun job(): Long {
        val spec = ExperimentSpec("preparing", host = Experiments.AUTO_HOST)
        return store.create(spec.name, "main", emptyList(), experiment = spec)
    }

    private fun bind(job: Long, session: String, allocation: String, node: String, local: Boolean = false,
                     executionClass: ExecutionClass = ExecutionClass.PREPARE) {
        val token = ExecutionStore.token()
        val payload = """{"Constraints":[{"LTarget":"${'$'}{node.class}","RTarget":"${if (local) "lab-native" else pool.nodeClass}"},{"LTarget":"${'$'}{attr.kernel.name}","RTarget":"${if (local) "darwin" else "linux"}"}],"Env":{"secret":"private-worker-credential"}}"""
        store.execution.createSession(session, job, executionClass, "release", budget, token, payload)
        store.execution.bind(session, token, allocation, node, "release")
    }

    @Test fun `queue and job page show the preparation node and link to its hardware`() = testApplication {
        val id = job()
        bind(id, "prep", "allocation", "nomad-node-uuid")
        val report = CapacitySnapshot(now(), 0, CapacityDecision(mapOf(pool.id to 1), emptyList(), emptyList(), emptyMap()),
            listOf(CapacityNode("avx2:i-worker", pool.id, CapacityNodeState.READY, listOf(CapacityReservation("allocation", id, budget)))), emptyMap(), listOf(pool))
        Files.createDirectories(config.nomadCapacityReport.parent)
        Files.writeString(config.nomadCapacityReport, Json.encodeToString(report))
        application { api(config, store, host) }

        for (path in listOf("/", "/jobs/$id")) {
            val response = client.get(path) { accept(ContentType.Text.Html) }
            assertEquals(HttpStatusCode.OK, response.status)
            val page = if (path == "/") client.queuePage() else response.bodyAsText()
            assertContains(page, "avx2:i-worker</a>")
            assertContains(page, "href=\"/nodes#node-avx2%3Ai-worker\"")
            assertContains(page, "title=\"Nomad node nomad-node-uuid\"")
            assertContains(page, "x86_64 / AVX2")
            assertContains(page, ">PREPARING</span>")
            assertFalse(page.contains("private-worker-credential"))
        }
        assertContains(client.get("/nodes").bodyAsText(), "id=\"node-avx2:i-worker\"")
    }

    @Test fun `a started job without a worker shows as queued in both pages while placement diagnostics explain why`() = testApplication {
        val id = job()
        bind(id, "lost", "lost-allocation", "lost-node")
        store.execution.loseSession("lost", "infrastructure:spot")
        application { api(config, store, host) }
        val queue = client.queuePage()
        assertContains(queue, "class=\"QUEUED\">QUEUED</span>")
        assertContains(queue, "#1 in the queue")
        assertContains(queue, "0 running · 1 queued")
        assertFalse(queue.contains("Waiting for capacity"))
        assertFalse(queue.contains("lost-node"))
        val jobPage = client.get("/jobs/$id") { accept(ContentType.Text.Html) }.bodyAsText()
        assertContains(jobPage, "class=\"QUEUED\">QUEUED</span>")
        assertContains(jobPage, "waiting for a node")
        assertFalse(jobPage.contains("lost-node"))
        val report = Waiting.report(config.status, store, { null })
        assertFalse(report.nodesUp)
        assertNotNull(report.jobs.single().waiting)
        assertNull(report.jobs.single().doing)
        assertEquals(Status.RUNNING, store.job(id)!!.status, "display activity must not rewrite the durable experiment state")
    }

    @Test fun `completed commands awaiting checks do not claim they need another worker`() {
        val id = job()
        bind(id, "finished", "finished-allocation", "finished-node")
        store.execution.loseSession("finished", "completed")
        val checking = store.job(id)!!.copy(setupDone = true, counts = CommandCounts(2, 2, 0, 0))
        val page = jobPage(config.status, checking, false)
        assertContains(page, ">CHECKING</span>")
        assertContains(page, "checking results")
        assertFalse(page.contains("waiting for a node"))
        assertFalse(page.contains("waiting for compatible capacity"))
    }

    @Test fun `active assignments deduplicate nodes omit stopped sessions and survive a missing capacity report`() = testApplication {
        val id = job()
        bind(id, "old", "old-allocation", "old-node")
        store.execution.loseSession("old", "infrastructure:spot")
        bind(id, "cloud", "cloud-allocation", "cloud-node-uuid", executionClass = ExecutionClass.SOLVE)
        bind(id, "same-node", "second-allocation", "cloud-node-uuid", executionClass = ExecutionClass.SOLVE)
        bind(id, "native", "native-allocation", "native-node-uuid", local = true, executionClass = ExecutionClass.SOLVE)
        val waiting = job()
        application { api(config, store, host) }

        val nodes = jobNodes(config.status, store, listOf(id, waiting))
        assertEquals(listOf("native-node-uuid", "cloud-node-uuid"), nodes.getValue(id).map { it.id })
        assertNull(nodes[waiting])
        val page = client.queuePage()
        assertContains(page, "local + cloud</span>")
        assertContains(page, "native · native-n</a>")
        assertContains(page, "href=\"/nodes#local-node\"")
        assertContains(page, "linux-avx2-spot · cloud-no</a>")
        assertContains(page, "title=\"Nomad node cloud-node-uuid\"")
        assertContains(page, "waiting for a node")
        assertFalse(page.contains("old-node"))
    }

    @Test fun `verbose GCP node IDs are compacted in queue, job, and nodes pages with full ID on hover`() = testApplication {
        val gcpPool = CapacityPool("gcp-general-spot", "linux-gcp-spot", 16, 32768, 8, setOf("arch:x86_64", "simd:avx512"))
        val fullId = "gcp-general-spot:projects/eignex-lab-gcp/zones/europe-north1-b/instances/lab-gcp-general-spot-1edb8671-9jzn"
        val id = job()
        bind(id, "prep", "gcp-alloc", "nomad-node-uuid")
        val report = CapacitySnapshot(now(), 0, CapacityDecision(mapOf(gcpPool.id to 1), emptyList(), emptyList(), emptyMap()),
            listOf(CapacityNode(fullId, gcpPool.id, CapacityNodeState.READY, listOf(CapacityReservation("gcp-alloc", id, budget)))), emptyMap(), listOf(gcpPool))
        Files.createDirectories(config.nomadCapacityReport.parent)
        Files.writeString(config.nomadCapacityReport, Json.encodeToString(report))
        application { api(config, store, host) }

        assertEquals("gcp-general-spot · 9jzn", compactNodeName(fullId, gcpPool.id))
        assertEquals("gcp-sve2-spot · custom-vm", compactNodeName("gcp-sve2-spot:projects/p/zones/z/instances/custom-vm", "gcp-sve2-spot"))
        assertEquals(
            "oci-e3-8-fra · ynazhbfa",
            compactNodeName("oci-e3-8-fra:oci/ocid1.instance.oc1.eu-frankfurt-1.antheljrq4mtfwqctapkicdnnhrwpgp3g2jenaozndrtvsbofypbynazhbfa", "oci-e3-8-fra"),
        )
        assertEquals("hetzner-ccx33-hel1 · 183159911", compactNodeName("hetzner-ccx33-hel1:hetzner/183159911", "hetzner-ccx33-hel1"))
        assertEquals("avx2:i-worker", compactNodeName("avx2:i-worker", "avx2"))

        val queue = client.queuePage()
        assertContains(queue, ">gcp-general-spot · 9jzn</a>")
        assertContains(queue, "title=\"$fullId (Nomad node nomad-node-uuid)\"")

        val nodes = client.get("/nodes").bodyAsText()
        assertContains(nodes, "id=\"node-$fullId\"")
        assertContains(nodes, "title=\"$fullId\">gcp-general-spot · 9jzn</span>")
    }

    @Test fun `queue, job, and execution pages show parallel runs across multi-session cloud nodes`() = testApplication {
        val spec = ExperimentSpec("multi-session", host = Experiments.AUTO_HOST)
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        val arms = listOf(PlannedArm(Arm("a", emptyMap()), "abc"))
        val problems = (1..6).map { Problem("s", "p$it") }
        val plan = Experiments.cases(problems.size, arms.size, emptyList())
        store.prepareNomad(id, arms, problems, plan, plan.map { CaseCommand("true", 60) })

        val oneSlot = ResourceBudget(1250, 4608, 1)
        val payload = """{"Constraints":[{"LTarget":"${'$'}{node.class}","RTarget":"${pool.nodeClass}"},{"LTarget":"${'$'}{attr.kernel.name}","RTarget":"linux"}]}"""
        fun bindSolve(session: String, allocation: String, node: String, startExecuting: Boolean) {
            val token = ExecutionStore.token()
            store.execution.createSession(session, id, ExecutionClass.SOLVE, "release", oneSlot, token, payload)
            store.execution.bind(session, token, allocation, node, "release")
            if (startExecuting) {
                val claim = store.execution.claim(session, token, allocation)!!
                store.execution.phase(claim.owner, "executing")
            }
        }
        // Three 1-slot solve sessions on node-a (2 executing, 1 starting), one executing on node-b, and one pending.
        bindSolve("s1", "a1", "node-a-uuid", startExecuting = true)
        bindSolve("s2", "a2", "node-a-uuid", startExecuting = true)
        bindSolve("s3", "a3", "node-a-uuid", startExecuting = false)
        bindSolve("s4", "a4", "node-b-uuid", startExecuting = true)
        store.execution.createSession("s5", id, ExecutionClass.SOLVE, "release", oneSlot, ExecutionStore.token(), payload)

        val report = CapacitySnapshot(now(), 0, CapacityDecision(mapOf(pool.id to 2), emptyList(), emptyList(), emptyMap()),
            listOf(
                CapacityNode("avx2:node-a", pool.id, CapacityNodeState.READY, listOf(
                    CapacityReservation("a1", id, oneSlot),
                    CapacityReservation("a2", id, oneSlot),
                    CapacityReservation("a3", id, oneSlot),
                )),
                CapacityNode("avx2:node-b", pool.id, CapacityNodeState.READY, listOf(
                    CapacityReservation("a4", id, oneSlot),
                )),
            ), emptyMap(), listOf(pool))
        Files.createDirectories(config.nomadCapacityReport.parent)
        Files.writeString(config.nomadCapacityReport, Json.encodeToString(report))
        application { api(config, store, host) }

        val nodes = jobNodes(config.status, store, listOf(id)).getValue(id)
        assertEquals(listOf("avx2:node-a" to (3 to 2), "avx2:node-b" to (1 to 1)), nodes.map { it.name to (it.slots to it.executing) })

        val queue = client.queuePage()
        assertContains(queue, "In parallel</th>")
        assertContains(queue, ">3</strong><span class=\"parallel-cap\"> / 4</span>")
        assertContains(queue, "+1 pending</small>")
        assertContains(queue, "title=\"2 of 3 worker slots executing on this node\">×3</span>")
        assertContains(queue, "title=\"1 run executing in parallel on this node\">×1</span>")

        val job = client.get("/jobs/$id") { accept(ContentType.Text.Html) }.bodyAsText()
        assertContains(job, "3 of 4 slots running · 1 awaiting allocation · ")

        val execution = client.get("/jobs/$id/execution") { accept(ContentType.Text.Html) }.bodyAsText()
        assertContains(execution, "1.25 vCPU / 4608 MiB · 1 slot")
    }
}
