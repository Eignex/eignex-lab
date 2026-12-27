package com.eignex.lab

import com.eignex.lab.capacity.*
import com.eignex.lab.cloud.CapacityGrants
import com.eignex.lab.cloud.CapacityRejected
import com.eignex.lab.cloud.ProviderHttp
import com.eignex.lab.cloud.ProviderResponse
import com.eignex.lab.cloud.gcp.GcpCloud
import com.eignex.lab.cloud.gcp.GcpRestCloud
import com.eignex.lab.cloud.hetzner.HetznerCloud
import com.eignex.lab.cloud.hetzner.HetznerCreateSpec
import com.eignex.lab.cloud.hetzner.HetznerExpiry
import com.eignex.lab.cloud.hetzner.HetznerLabels
import com.eignex.lab.cloud.hetzner.HetznerServer
import com.eignex.lab.domain.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class Overhaul4CapacityTest {
    private val root = testDir("overhaul4-capacity")
    private val key = "overhaul4-capacity-key-".repeat(2)

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun `GCP inventory marks STOPPED or RECREATING Spot VMs draining without emitting unsupported launchedAt`() {
        val http = object : ProviderHttp() {
            override fun exchange(
                method: String,
                uri: java.net.URI,
                body: ByteArray,
                timeout: java.time.Duration,
                transient: (ProviderResponse) -> Boolean,
                prepare: () -> Map<String, String>,
            ): ProviderResponse = when {
                method == "GET" && uri.path.endsWith("/instanceGroupManagers/mig-spot") ->
                    ProviderResponse(200, emptyMap(), """{"targetSize": 2, "description": "own-spot"}""".toByteArray())
                method == "POST" && uri.path.endsWith("/listManagedInstances") ->
                    ProviderResponse(200, emptyMap(), """{"managedInstances": [
                        {"id": "101", "instance": "https://www.googleapis.com/compute/v1/projects/p/zones/z/instances/vm-ok", "currentAction": "NONE", "instanceStatus": "RUNNING"},
                        {"id": "102", "instance": "https://www.googleapis.com/compute/v1/projects/p/zones/z/instances/vm-preempted", "currentAction": "RECREATING", "instanceStatus": "STOPPED"}
                    ]}""".toByteArray())
                else -> error("unexpected $method $uri")
            }
        }
        val cloud = GcpRestCloud(
            mapOf("PROJECT" to "p", "ZONE" to "z", "GROUP" to "mig-spot", "POOL" to "gcp-spot", "OWNERSHIP" to "own-spot", "BUCKET" to "b"),
            token = { "tok" },
            http = http,
        )
        val (invJson, _) = GcpCapacityAdapter.inventory(cloud, previousShortageAt = null) { 1_798_280_000_000L }
        val inv = Json.decodeFromString<CapacityInventory>(invJson.toString())
        val ok = inv.instances.single { it.id.endsWith("/vm-ok") }
        val preempted = inv.instances.single { it.id.endsWith("/vm-preempted") }
        assertNull(ok.launchedAt, "GCP must not emit launchedAt while GcpRenewFunction refuses schema-2 startupRetirements")
        assertFalse(ok.draining)
        assertTrue(ok.countedInTarget)
        assertTrue(preempted.draining, "STOPPED/RECREATING Spot VM must be marked draining for SpotReclaims")
        assertFalse(preempted.countedInTarget)
    }

    @Test fun `GCP renewal debounces steady-state calls and immediately renews when desired grows or debounce window elapses`() {
        Files.writeString(root.resolve("key"), key)
        val config = Json.parseToJsonElement("""{
            "PROJECT": "p", "serviceAccount": "sa@p.iam.gserviceaccount.com",
            "inventoryFile": "${root.resolve("inv.json")}",
            "capacityTokenFile": "${root.resolve("key")}",
            "coordinator": "http://127.0.0.1",
            "pools": [{"POOL": "gcp-spot", "ZONE": "z", "GROUP": "g", "OWNERSHIP": "o", "BUCKET": "b", "renewUrl": "https://r.run.app"}]
        }""").jsonObject
        val state = mapOf("gcp-spot" to GcpCapacityAdapter.GroupState(targetSize = 1, instanceCount = 1))
        val lastRenewed = ConcurrentHashMap<String, Pair<Long, Long>>()
        var now = 1_000_000L
        val calls = AtomicInteger(0)
        fun grant(desired: Int) = CapacityGrants.sign(buildJsonObject {
            put("schemaVersion", 1); put("pool", "gcp-spot"); put("maxNodes", 4); put("desired", desired); put("issuedAt", now)
        }.toString().toByteArray(), key)

        GcpCapacityAdapter.renew(config, { _, _ -> calls.incrementAndGet() }, grant = { _, _ -> grant(1) },
            groups = state, lastRenewed = lastRenewed, nowMs = { now })
        assertEquals(1, calls.get())

        // Within 10m debounce window at same desired -> skipped.
        now += 60_000L
        GcpCapacityAdapter.renew(config, { _, _ -> calls.incrementAndGet() }, grant = { _, _ -> grant(1) },
            groups = state, lastRenewed = lastRenewed, nowMs = { now })
        assertEquals(1, calls.get(), "steady-state renewal within debounce window should be skipped")

        // Desired increases -> immediate renewal.
        now += 10_000L
        GcpCapacityAdapter.renew(config, { _, _ -> calls.incrementAndGet() }, grant = { _, _ -> grant(2) },
            groups = state, lastRenewed = lastRenewed, nowMs = { now })
        assertEquals(2, calls.get(), "scale-out must bypass renewal debounce")

        // After RENEW_DEBOUNCE_MS elapses -> renews again.
        now += GcpCapacityAdapter.RENEW_DEBOUNCE_MS + 1_000L
        GcpCapacityAdapter.renew(config, { _, _ -> calls.incrementAndGet() }, grant = { _, _ -> grant(2) },
            groups = state, lastRenewed = lastRenewed, nowMs = { now })
        assertEquals(3, calls.get())
    }

    @Test fun `CapacityGrants rejects replayed nonces when replay guard is enabled`() {
        val seen = ConcurrentHashMap<String, Long>()
        val now = 1_766_300_000_000L
        val grant = CapacityGrants.sign(buildJsonObject {
            put("schemaVersion", 1); put("pool", "p"); put("maxNodes", 4); put("desired", 1); put("issuedAt", now); put("nonce", "n-123")
        }.toString().toByteArray(), key)

        CapacityGrants.verify(grant, key, "p", 4, now, seenNonces = seen)
        assertEquals("capacity grant replayed", assertFailsWith<CapacityRejected> {
            CapacityGrants.verify(grant, key, "p", 4, now + 1000L, seenNonces = seen)
        }.message)
    }

    @Test fun `Hetzner reconcilePool reaps off servers, cordons aging nodes, recovers zombie ineligible nodes, and polls drain`() {
        val digest = "europe-north1-docker.pkg.dev/p/r/lab-worker@sha256:" + "a".repeat(64)
        val pool = HetznerCapacityAdapter.PoolDefinition(
            pool = "hetzner-hel1", nodeClass = "hetzner-hel1", deploymentId = "dep", ownership = "own",
            location = "hel1", serverType = "cx43", image = "1", vcpus = 8, memoryMiB = 16384, bootstrapMemoryMiB = 15360,
            maxNodes = 4, architecture = "x86_64", minimumFeatures = listOf("avx2"), cpuFamily = null, reservedMHz = 2000,
            workerImage = digest, workerEndpoint = "https://lab.eignex.com/worker/v1", nomadServers = listOf("lab.eignex.com:4647"),
            datacenter = "lab", firewallIds = emptyList(), networkIds = emptyList(), sshKeys = emptyList(),
            enableIpv4 = true, enableIpv6 = true,
        )
        val now = 1_766_300_000_000L
        val labels = HetznerLabels.serverLabels("dep", "hetzner-hel1", "own", now / 1000L + 1500)
        val servers = mutableListOf(
            HetznerServer(1L, "off-srv", "off", "cx43", "hel1", now - 60_000L, labels),
            HetznerServer(2L, "aging-busy-srv", "running", "cx43", "hel1", now - HetznerExpiry.DEFAULT_MAX_AGE_SECONDS * 1000L + 60_000L, labels),
            HetznerServer(3L, "aging-empty-srv", "running", "cx43", "hel1", now - HetznerExpiry.DEFAULT_MAX_AGE_SECONDS * 1000L + 60_000L, labels),
            HetznerServer(4L, "zombie-srv", "running", "cx43", "hel1", now - 600_000L, labels),
        )
        val deleted = mutableListOf<Long>()
        val created = mutableListOf<Long>()
        var nextId = 100L
        val cloud = object : HetznerCloud {
            override fun listServers(labelSelector: String) = servers.toList()
            override fun createServer(spec: HetznerCreateSpec): HetznerServer {
                val srv = HetznerServer(nextId++, spec.name, "initializing", spec.serverType, spec.location, now, spec.labels)
                servers += srv; created += srv.id; return srv
            }
            override fun deleteServer(id: Long) { deleted += id; servers.removeAll { it.id == id } }
            override fun updateLabels(id: Long, labels: Map<String, String>) = Unit
        }
        val eligibility = mutableListOf<Pair<String, Boolean>>()
        val purged = mutableListOf<String>()
        val nomad = object : HetznerNodeDrain {
            override fun nodes(nodeClass: String) = listOf(
                NomadNodeSummary("n-1", "hetzner/1", "down", eligible = false, draining = false),
                NomadNodeSummary("n-2", "hetzner/2", "ready", eligible = true, draining = false),
                NomadNodeSummary("n-3", "hetzner/3", "ready", eligible = true, draining = false),
                NomadNodeSummary("n-4", "hetzner/4", "ready", eligible = false, draining = false),
            )
            override fun hasActiveAllocations(nodeId: String) = nodeId == "n-2"
            override fun setEligibility(nodeId: String, eligible: Boolean) { eligibility += nodeId to eligible }
            override fun drain(nodeId: String, deadlineSeconds: Long) = Unit
            override fun purge(nodeId: String) { purged += nodeId }
        }
        val grant = CapacityGrants.sign(buildJsonObject {
            put("schemaVersion", 1); put("pool", "hetzner-hel1"); put("maxNodes", 4); put("desired", 3); put("issuedAt", now)
        }.toString().toByteArray(), key)

        val outcome = HetznerCapacityAdapter.reconcilePool(
            pool = pool, grant = grant, key = key, cloud = cloud, nomad = nomad,
            issueBootstrapToken = { "tok-replacement" }, nowMs = { now },
        )
        assertEquals(listOf(1L, 3L), outcome.deleted, "powered-off and empty aging servers must be retired")
        assertEquals(listOf("n-1", "n-3"), purged)
        assertEquals(listOf(100L), outcome.launched, "retired empty aging server must be replaced immediately within desired target")
        assertTrue(("n-2" to false) in eligibility, "busy aging server nearing 6h cap must be cordoned without killing active work")
        assertTrue(("n-4" to true) in eligibility, "zombie ineligible healthy node must be restored when desired >= live")
    }

    @Test fun `Hetzner Step 0 deletes committed draining servers even when powered off or already purged from Nomad`() {
        val digest = "europe-north1-docker.pkg.dev/p/r/lab-worker@sha256:" + "a".repeat(64)
        val pool = HetznerCapacityAdapter.PoolDefinition(
            pool = "hetzner-hel1", nodeClass = "hetzner-hel1", deploymentId = "dep", ownership = "own",
            location = "hel1", serverType = "cx43", image = "1", vcpus = 8, memoryMiB = 16384, bootstrapMemoryMiB = 15360,
            maxNodes = 4, architecture = "x86_64", minimumFeatures = listOf("avx2"), cpuFamily = null, reservedMHz = 2000,
            workerImage = digest, workerEndpoint = "https://lab.eignex.com/worker/v1", nomadServers = listOf("lab.eignex.com:4647"),
            datacenter = "lab", firewallIds = emptyList(), networkIds = emptyList(), sshKeys = emptyList(),
            enableIpv4 = true, enableIpv6 = true,
        )
        val now = 1_766_300_000_000L
        val labels = HetznerLabels.serverLabels("dep", "hetzner-hel1", "own", now / 1000L + 1500)
        val servers = mutableListOf(
            HetznerServer(10L, "off-committed", "off", "cx43", "hel1", now - 60_000L, labels),
            HetznerServer(11L, "purged-committed", "running", "cx43", "hel1", now - 60_000L, labels),
        )
        val deleted = mutableListOf<Long>()
        val cloud = object : HetznerCloud {
            override fun listServers(labelSelector: String) = servers.toList()
            override fun createServer(spec: HetznerCreateSpec) = error("no launch")
            override fun deleteServer(id: Long) { deleted += id; servers.removeAll { it.id == id } }
            override fun updateLabels(id: Long, labels: Map<String, String>) = Unit
        }
        val drained = mutableListOf<String>()
        val nomad = object : HetznerNodeDrain {
            override fun nodes(nodeClass: String) = emptyList<NomadNodeSummary>()
            override fun hasActiveAllocations(nodeId: String) = false
            override fun setEligibility(nodeId: String, eligible: Boolean) = Unit
            override fun drain(nodeId: String, deadlineSeconds: Long) {
                drained += nodeId
                if (nodeId == "n-11") throw com.eignex.lab.cloud.ProviderError("NOMAD_HTTP_404", 404)
            }
            override fun purge(nodeId: String) = Unit
        }
        val grant = CapacityGrants.sign(buildJsonObject {
            put("schemaVersion", 1); put("pool", "hetzner-hel1"); put("maxNodes", 4); put("desired", 0); put("issuedAt", now)
        }.toString().toByteArray(), key)

        val outcome = HetznerCapacityAdapter.reconcilePool(
            pool = pool, grant = grant, key = key, cloud = cloud, nomad = nomad,
            issueBootstrapToken = { error("no launch") },
            drainingIds = mutableSetOf(10L, 11L),
            drainingNodes = mutableMapOf(10L to "n-10", 11L to "n-11"),
            nowMs = { now },
        )
        assertEquals(listOf(10L, 11L), outcome.deleted)
        assertEquals(listOf("n-11"), drained, "powered-off server skips drain; 404 on purged node still deletes server")
    }

    @Test fun `HostBootstrapTokens persists across restarts and enforces expectedPool when provided`() {
        val secretFile = root.resolve("secret.json")
        val stateFile = root.resolve("bootstrap-state.json")
        val validSecret = """{"ca":"-----BEGIN CERTIFICATE-----\nA","certificate":"-----BEGIN CERTIFICATE-----\nB","privateKey":"-----BEGIN PRIVATE KEY-----\nC"}"""
        Files.writeString(secretFile, validSecret)

        var clock = 1_000_000L
        val first = HostBootstrapTokens(secretFile, clock = { clock }, stateFile = stateFile)
        val issued = first.issue("hetzner-hel1", ttlSeconds = 300)
        // Disk state must never contain plaintext token.
        assertFalse(Files.readString(stateFile).contains(issued.token))

        // Simulate coordinator restart.
        val restarted = HostBootstrapTokens(secretFile, clock = { clock }, stateFile = stateFile)
        assertEquals(1, restarted.activeCount())
        assertNull(restarted.consume(issued.token, expectedPool = "wrong-pool"), "wrong pool must be refused")
        assertEquals(validSecret, restarted.consume(issued.token, expectedPool = "hetzner-hel1"))
        assertNull(restarted.consume(issued.token, expectedPool = "hetzner-hel1"), "redeemed token must stay consumed")

        val afterConsume = HostBootstrapTokens(secretFile, clock = { clock }, stateFile = stateFile)
        assertEquals(0, afterConsume.activeCount(), "consumed token must not reappear after another restart")
    }
}
