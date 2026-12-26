package com.eignex.lab

import com.eignex.lab.capacity.*
import com.eignex.lab.cloud.CapacityGrants
import com.eignex.lab.cloud.CapacityRejected
import com.eignex.lab.cloud.gcp.GcpCloud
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

    @Test fun `GCP inventory populates launchedAt from creationTimestamp and marks STOPPED or RECREATING Spot VMs draining`() {
        val created = "2026-12-26T10:00:00Z"
        val items = """[
            {"name": "vm-ok", "instance": "https://www.googleapis.com/compute/v1/projects/p/zones/z/instances/vm-ok", "currentAction": "NONE", "instanceStatus": "RUNNING", "creationTimestamp": "$created"},
            {"name": "vm-preempted", "instance": "https://www.googleapis.com/compute/v1/projects/p/zones/z/instances/vm-preempted", "currentAction": "RECREATING", "instanceStatus": "STOPPED", "creationTimestamp": "$created"}
        ]"""
        val cloud = object : GcpCloud {
            override val config = mapOf("POOL" to "gcp-spot")
            override fun owned() = Json.parseToJsonElement("""{"targetSize": 2}""").jsonObject
            override fun managedInstances() = Json.parseToJsonElement(items).jsonArray.map { it.jsonObject }
            override fun signingKey() = error("unused")
            override fun writeLease(until: Long) = error("unused")
            override fun readLease() = error("unused")
            override fun renewIam(until: Long) = error("unused")
            override fun close() = error("unused")
        }
        val (invJson, _) = GcpCapacityAdapter.inventory(cloud, previousShortageAt = null) { 1_798_280_000_000L }
        val inv = Json.decodeFromString<CapacityInventory>(invJson.toString())
        val ok = inv.instances.single { it.id.endsWith("/vm-ok") }
        val preempted = inv.instances.single { it.id.endsWith("/vm-preempted") }
        assertEquals(Instant.parse(created).toEpochMilli(), ok.launchedAt)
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
            HetznerServer(2L, "aging-srv", "running", "cx43", "hel1", now - HetznerExpiry.DEFAULT_MAX_AGE_SECONDS * 1000L + 60_000L, labels),
            HetznerServer(3L, "zombie-srv", "running", "cx43", "hel1", now - 600_000L, labels),
        )
        val deleted = mutableListOf<Long>()
        val cloud = object : HetznerCloud {
            override fun listServers(labelSelector: String) = servers.toList()
            override fun createServer(spec: HetznerCreateSpec) = error("no create expected")
            override fun deleteServer(id: Long) { deleted += id; servers.removeAll { it.id == id } }
            override fun updateLabels(id: Long, labels: Map<String, String>) = Unit
        }
        val eligibility = mutableListOf<Pair<String, Boolean>>()
        val purged = mutableListOf<String>()
        val nomad = object : HetznerNodeDrain {
            override fun nodes(nodeClass: String) = listOf(
                NomadNodeSummary("n-1", "hetzner/1", "down", eligible = false, draining = false),
                NomadNodeSummary("n-2", "hetzner/2", "ready", eligible = true, draining = false),
                NomadNodeSummary("n-3", "hetzner/3", "ready", eligible = false, draining = false),
            )
            override fun hasActiveAllocations(nodeId: String) = false
            override fun setEligibility(nodeId: String, eligible: Boolean) { eligibility += nodeId to eligible }
            override fun drain(nodeId: String, deadlineSeconds: Long) = Unit
            override fun purge(nodeId: String) { purged += nodeId }
        }
        val grant = CapacityGrants.sign(buildJsonObject {
            put("schemaVersion", 1); put("pool", "hetzner-hel1"); put("maxNodes", 4); put("desired", 2); put("issuedAt", now)
        }.toString().toByteArray(), key)

        val outcome = HetznerCapacityAdapter.reconcilePool(
            pool = pool, grant = grant, key = key, cloud = cloud, nomad = nomad,
            issueBootstrapToken = { error("unused") }, nowMs = { now },
        )
        assertEquals(listOf(1L), outcome.deleted, "powered-off server must be reaped")
        assertEquals(listOf("n-1"), purged)
        assertTrue(("n-2" to false) in eligibility, "aging server nearing 6h cap must be cordoned")
        assertTrue(("n-3" to true) in eligibility, "zombie ineligible healthy node must be restored when desired >= live")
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
