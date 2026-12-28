package com.eignex.lab

import com.eignex.lab.capacity.*
import com.eignex.lab.cloud.CapacityGrants
import com.eignex.lab.cloud.CapacityRejected
import com.eignex.lab.cloud.ProviderError
import com.eignex.lab.cloud.hetzner.HetznerCloud
import com.eignex.lab.cloud.hetzner.HetznerCreateSpec
import com.eignex.lab.cloud.hetzner.HetznerLabels
import com.eignex.lab.cloud.hetzner.HetznerServer
import com.eignex.lab.domain.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class HetznerCapacityAdapterTest {
    private val root = testDir("hetzner-adapter")
    private val key = "hetzner-fixture-key-".repeat(2)
    private val digest = "europe-north1-docker.pkg.dev/p/r/lab-worker@sha256:" + "a".repeat(64)

    private fun poolDef(pool: String = "hetzner-cx43-hel1", maxNodes: Int = 4) = HetznerCapacityAdapter.PoolDefinition(
        pool = pool,
        nodeClass = pool,
        deploymentId = "lab-prod",
        ownership = "eignex-lab-prod-$pool",
        location = "hel1",
        serverType = "cx43",
        image = "987654",
        vcpus = 8,
        memoryMiB = 16384,
        bootstrapMemoryMiB = 15360,
        maxNodes = maxNodes,
        architecture = "x86_64",
        minimumFeatures = listOf("avx2"),
        cpuFamily = null,
        reservedMHz = 2000,
        workerImage = digest,
        workerEndpoint = "https://lab.eignex.com/worker/v1",
        nomadServers = listOf("lab.eignex.com:4647"),
        datacenter = "lab",
        firewallIds = listOf(100L),
        networkIds = emptyList(),
        sshKeys = emptyList(),
        enableIpv4 = true,
        enableIpv6 = true,
    )

    private fun signedGrant(
        pool: String = "hetzner-cx43-hel1",
        desired: Int = 0,
        maxNodes: Int = 4,
        issuedAt: Long = 1_766_300_000_000L,
        retirements: List<Pair<String, Long>> = emptyList(),
    ) = CapacityGrants.sign(
        buildJsonObject {
            put("schemaVersion", if (retirements.isEmpty()) CapacityWire.GRANT_SCHEMA_VERSION else CapacityWire.STARTUP_GRANT_SCHEMA_VERSION)
            put("pool", pool)
            put("maxNodes", maxNodes)
            put("desired", desired)
            put("issuedAt", issuedAt)
            if (retirements.isNotEmpty()) {
                put("startupRetirements", buildJsonArray {
                    retirements.forEach { (id, launchedAt) ->
                        add(buildJsonObject { put("id", id); put("launchedAt", launchedAt) })
                    }
                })
            }
        }.toString().toByteArray(Charsets.UTF_8),
        key,
    )

    private class FakeHetznerCloud(initial: List<HetznerServer> = emptyList()) : HetznerCloud {
        val servers = initial.toMutableList()
        val created = mutableListOf<HetznerCreateSpec>()
        val deleted = mutableListOf<Long>()
        val labelUpdates = mutableListOf<Pair<Long, Map<String, String>>>()
        var createError: ProviderError? = null
        var deleteError: ProviderError? = null
        private var nextId = 500L

        override fun listServers(labelSelector: String) = servers.toList()
        override fun createServer(spec: HetznerCreateSpec): HetznerServer {
            createError?.let { throw it }
            created += spec
            val server = HetznerServer(nextId++, spec.name, "initializing", spec.serverType, spec.location, 1_766_300_000_000L, spec.labels)
            servers += server
            return server
        }
        override fun deleteServer(id: Long) {
            deleteError?.let { throw it }
            deleted += id
            servers.removeAll { it.id == id }
        }
        override fun updateLabels(id: Long, labels: Map<String, String>) {
            labelUpdates += id to labels
            val idx = servers.indexOfFirst { it.id == id }
            if (idx >= 0) servers[idx] = servers[idx].copy(labels = labels)
        }
    }

    private class FakeNomadDrain(
        private val nodeList: MutableList<NomadNodeSummary> = mutableListOf(),
        private val busyNodes: MutableSet<String> = mutableSetOf(),
        private val raceOnIneligible: MutableSet<String> = mutableSetOf(),
    ) : HetznerNodeDrain {
        val eligibilityChanges = mutableListOf<Pair<String, Boolean>>()
        val drained = mutableListOf<String>()
        val purged = mutableListOf<String>()

        override fun nodes(nodeClass: String) = nodeList.toList()
        override fun hasActiveAllocations(nodeId: String) = nodeId in busyNodes
        override fun setEligibility(nodeId: String, eligible: Boolean) {
            eligibilityChanges += nodeId to eligible
            if (!eligible && nodeId in raceOnIneligible) {
                busyNodes += nodeId
            }
        }
        override fun drain(nodeId: String, deadlineSeconds: Long) { drained += nodeId }
        override fun purge(nodeId: String) { purged += nodeId }
    }

    @Test fun `host bootstrap tokens are single-use, bounded in TTL and validate PEM secret material`() {
        val secretFile = root.resolve("host-secret.json")
        val validSecret = """{"ca":"-----BEGIN CERTIFICATE-----\nA","certificate":"-----BEGIN CERTIFICATE-----\nB","privateKey":"-----BEGIN PRIVATE KEY-----\nC"}"""
        Files.writeString(secretFile, validSecret)
        var clock = 1_000_000L
        val store = HostBootstrapTokens(secretFile, clock = { clock })

        val issued = store.issue("hetzner-cx43-hel1", ttlSeconds = 300)
        assertEquals(clock + 300_000L, issued.expiresAt)
        assertEquals(1, store.activeCount())
        assertEquals(validSecret, store.consume(issued.token))
        assertNull(store.consume(issued.token), "token must be single-use")
        assertEquals(0, store.activeCount())

        val expiring = store.issue("hetzner-cx43-hel1", ttlSeconds = 60)
        clock += 61_000L
        assertNull(store.consume(expiring.token), "expired token must be rejected")

        assertFailsWith<IllegalArgumentException> { store.issue("hetzner-cx43-hel1", ttlSeconds = 10) }
        assertFailsWith<IllegalArgumentException> { store.issue("hetzner-cx43-hel1", ttlSeconds = 3600) }

        val badSecret = root.resolve("bad-secret.json").also { Files.writeString(it, """{"ca":"not-pem"}""") }
        val badStore = HostBootstrapTokens(badSecret, clock = { clock })
        val badToken = badStore.issue("hetzner-cx43-hel1").token
        assertFailsWith<IllegalStateException> { badStore.consume(badToken) }
    }

    @Test fun `scale-out mints one-time bootstrap tokens without embedding static private keys in user-data`() {
        val pool = poolDef()
        val cloud = FakeHetznerCloud()
        val nomad = FakeNomadDrain()
        val now = 1_766_300_000_000L
        var counter = 0

        val outcome = HetznerCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 2, issuedAt = now),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { "one-time-tok-${++counter}" },
            nowMs = { now },
            serverNameSuffix = { "abc$counter" },
        )

        assertEquals(listOf(500L, 501L), outcome.launched)
        assertEquals(2, cloud.created.size)
        assertTrue(cloud.created[0].userData.contains("bootstrap-hetzner.sh 'https://lab.eignex.com/worker/v1'"))
        assertTrue(cloud.created[0].userData.contains("one-time-tok-1"))
        assertTrue("-----BEGIN" !in cloud.created[0].userData, "static TLS private keys must never appear in user-data")
        assertEquals((now / 1000L + CapacityGrants.LEASE_SECONDS).toString(), cloud.created[0].labels[HetznerLabels.LEASE_UNTIL])
        assertEquals(pool.ownership, cloud.created[0].labels[HetznerLabels.OWNERSHIP])
    }

    @Test fun `scale-in drains and deletes only Nomad-empty nodes and aborts on allocation race`() {
        val pool = poolDef()
        val now = 1_766_300_000_000L
        fun server(id: Long, createdAt: Long, leaseUntil: Long) = HetznerServer(
            id = id, name = "lab-$id", status = "running", serverType = "cx43", location = "hel1",
            createdAt = createdAt,
            labels = HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, leaseUntil),
        )
        val cloud = FakeHetznerCloud(listOf(
            server(10L, now - 300_000L, now / 1000L + 1500), // busy -> keep
            server(11L, now - 200_000L, now / 1000L + 1500), // races on ineligible -> restore eligibility and keep
            server(12L, now - 100_000L, now / 1000L + 1500), // empty -> drain, delete, purge
        ))
        val nomad = FakeNomadDrain(
            nodeList = mutableListOf(
                NomadNodeSummary("n-10", "hetzner/10", "ready", eligible = true, draining = false),
                NomadNodeSummary("n-11", "hetzner/11", "ready", eligible = true, draining = false),
                NomadNodeSummary("n-12", "hetzner/12", "ready", eligible = true, draining = false),
            ),
            busyNodes = mutableSetOf("n-10"),
            raceOnIneligible = mutableSetOf("n-11"),
        )

        val outcome = HetznerCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 1, issuedAt = now),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { error("no launches expected") },
            nowMs = { now },
        )

        assertEquals(listOf(12L), outcome.deleted)
        assertEquals(listOf(10L, 11L), cloud.servers.map { it.id })
        assertEquals(listOf("n-12"), nomad.drained)
        assertEquals(listOf("n-12"), nomad.purged)
        assertTrue(("n-11" to false) in nomad.eligibilityChanges && ("n-11" to true) in nomad.eligibilityChanges)
    }

    @Test fun `failed deletion stays committed and retries even if recalculated grant raises desired`() {
        val pool = poolDef(maxNodes = 1)
        val now = 1_766_300_000_000L
        val server = HetznerServer(
            id = 30L, name = "lab-30", status = "running", serverType = "cx43", location = "hel1",
            createdAt = now - 300_000L,
            labels = HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, now / 1000L + 600),
        )
        val cloud = FakeHetznerCloud(listOf(server)).apply { deleteError = ProviderError("service_error", 500) }
        val nomad = FakeNomadDrain(mutableListOf(NomadNodeSummary("n-30", "hetzner/30", "ready", eligible = true, draining = false)))
        val drainingIds = mutableSetOf<Long>()
        val drainingNodes = mutableMapOf<Long, String>()

        // Initial scale-in marks node ineligible, starts drain, then fails on Hetzner DELETE.
        assertFailsWith<ProviderError> {
            HetznerCapacityAdapter.reconcilePool(
                pool = pool,
                grant = signedGrant(desired = 0, maxNodes = 1, issuedAt = now),
                key = key,
                cloud = cloud,
                nomad = nomad,
                issueBootstrapToken = { error("no launches expected") },
                drainingIds = drainingIds,
                drainingNodes = drainingNodes,
                nowMs = { now },
            )
        }
        assertTrue(30L in drainingIds, "committed retirement must remain tracked in drainingIds")
        assertEquals("n-30", drainingNodes[30L])

        // While Hetzner DELETE keeps failing, even with recalculated desired=1 it must retry delete without renewing
        // the lease or launching a replacement above pool.maxNodes.
        assertFailsWith<ProviderError> {
            HetznerCapacityAdapter.reconcilePool(
                pool = pool,
                grant = signedGrant(desired = 1, maxNodes = 1, issuedAt = now),
                key = key,
                cloud = cloud,
                nomad = nomad,
                issueBootstrapToken = { error("must not launch while failed delete is pending") },
                drainingIds = drainingIds,
                drainingNodes = drainingNodes,
                nowMs = { now },
            )
        }
        assertTrue(cloud.labelUpdates.isEmpty(), "retiring server lease must not be renewed")
        assertTrue(cloud.created.isEmpty(), "must not exceed pool.maxNodes")

        // Once transient error clears, even if recalculated grant has desired=1, step 0 finishes deleting server 30
        // and then launches its replacement cleanly within maxNodes.
        cloud.deleteError = null
        val retried = HetznerCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 1, maxNodes = 1, issuedAt = now),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { "replacement-tok" },
            drainingIds = drainingIds,
            drainingNodes = drainingNodes,
            nowMs = { now },
            serverNameSuffix = { "r1" },
        )
        assertEquals(listOf(30L), retried.deleted)
        assertEquals(listOf(500L), retried.launched)
        assertEquals(listOf("n-30"), nomad.purged)
        assertEquals(listOf(500L), cloud.servers.map { it.id })
    }

    @Test fun `lease renewal refreshes near-expiry labels and startup retirement deletes stuck server`() {
        val pool = poolDef()
        val now = 1_766_300_000_000L
        val stuckLaunched = now - CapacityWire.STARTUP_GRACE_MS - 10_000L
        val cloud = FakeHetznerCloud(listOf(
            HetznerServer(
                id = 20L, name = "lab-20", status = "running", serverType = "cx43", location = "hel1",
                createdAt = now - 600_000L,
                labels = HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, now / 1000L + 600),
            ),
            HetznerServer(
                id = 21L, name = "lab-21", status = "running", serverType = "cx43", location = "hel1",
                createdAt = stuckLaunched,
                labels = HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, now / 1000L + 1500),
            ),
        ))
        val nomad = FakeNomadDrain()

        val outcome = HetznerCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 2, issuedAt = now, retirements = listOf("hetzner/21" to stuckLaunched)),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { "replacement-tok" },
            nowMs = { now },
        )

        assertEquals(listOf(20L), outcome.renewed)
        assertEquals(listOf(21L), outcome.deleted)
        assertEquals(listOf(500L), outcome.launched)
        assertEquals((now / 1000L + CapacityGrants.LEASE_SECONDS).toString(), cloud.labelUpdates.single().second[HetznerLabels.LEASE_UNTIL])
    }

    @Test fun `capacity exhaustion reports UnfulfillableCapacity and tampered grants are rejected`() {
        val pool = poolDef()
        val now = 1_766_300_000_000L
        val cloud = FakeHetznerCloud().apply { createError = ProviderError("resource_unavailable", 422) }
        val outcome = HetznerCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 1, issuedAt = now),
            key = key,
            cloud = cloud,
            nomad = FakeNomadDrain(),
            issueBootstrapToken = { "tok" },
            nowMs = { now },
        )
        assertTrue(outcome.capacityExhausted)
        val inv = HetznerCapacityAdapter.inventory(pool, emptyList(), shortageAt = now, at = { now + 5_000L })
        assertEquals(
            CapacityError("UnfulfillableCapacity", now),
            Json.decodeFromString<CapacityInventory>(inv.toString()).capacityErrors[pool.pool],
        )

        assertFailsWith<CapacityRejected> {
            HetznerCapacityAdapter.reconcilePool(
                pool = pool,
                grant = signedGrant(pool = "other-pool", desired = 1, issuedAt = now),
                key = key,
                cloud = FakeHetznerCloud(),
                nomad = FakeNomadDrain(),
                issueBootstrapToken = { "tok" },
                nowMs = { now },
            )
        }
    }

    @Test fun `the Hetzner adapter example configuration parses cleanly and validates contract`() {
        val example = Json.parseToJsonElement(Files.readString(repositoryFile("deploy/infra/hetzner/adapter.example.json"))).jsonObject
        val pools = HetznerCapacityAdapter.definitions(example)
        assertEquals(listOf("hetzner-cx43-hel1", "hetzner-cx53-fsn1"), pools.map { it.pool })
        assertEquals(listOf("hel1", "fsn1"), pools.map { it.location })

        val contract = root.resolve("contract.json")
        Files.writeString(contract, """{"schemaVersion": 1, "pools": [
            {"id": "hetzner-cx43-hel1", "maxNodes": 4, "vcpus": 8, "memoryMiB": 16384},
            {"id": "hetzner-cx53-fsn1", "maxNodes": 4, "vcpus": 16, "memoryMiB": 32768}
        ]}""")
        val withContract = JsonObject(example + ("contract" to kotlinx.serialization.json.JsonPrimitive(contract.toString())))
        assertEquals(2, HetznerCapacityAdapter.definitions(withContract).size)
    }

    @Test fun `scale-in retires the empty server closest to its hourly billing rollover first`() {
        val pool = poolDef(maxNodes = 4)
        val now = 1_766_300_000_000L
        val leaseUntil = now / 1000L + 1500
        fun server(id: Long, createdAt: Long) = HetznerServer(
            id = id, name = "lab-$id", status = "running", serverType = "ccx33", location = "hel1",
            createdAt = createdAt,
            labels = HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, leaseUntil),
        )
        // Server 10 is oldest overall (80m ago -> 40m left in hour 2), but server 11 (56m ago -> 4m left in hour 1)
        // is closest to rolling into a new billed hour and must be retired first.
        val cloud = FakeHetznerCloud(listOf(
            server(10L, now - 4_800_000L), // 80m elapsed -> 40m left in hour 2
            server(11L, now - 3_360_000L), // 56m elapsed -> 4m left in hour 1
            server(12L, now - 900_000L),   // 15m elapsed -> 45m left in hour 1
        ))
        val nomad = FakeNomadDrain(mutableListOf(
            NomadNodeSummary("n-10", "hetzner/10", "ready", eligible = true, draining = false),
            NomadNodeSummary("n-11", "hetzner/11", "ready", eligible = true, draining = false),
            NomadNodeSummary("n-12", "hetzner/12", "ready", eligible = true, draining = false),
        ))

        val outcome = HetznerCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 2, maxNodes = 4, issuedAt = now),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { error("no launches expected") },
            nowMs = { now },
        )

        assertEquals(listOf(11L), outcome.deleted)
        assertEquals(listOf(10L, 12L), cloud.servers.map { it.id })
        assertEquals(listOf("n-11"), nomad.drained)
        assertEquals(listOf("n-11"), nomad.purged)
    }

    @Test fun `dropping an unused launch keeps the paid ready worker`() {
        val pool = poolDef()
        val now = 1_766_300_000_000L
        fun server(id: Long, age: Long) = HetznerServer(id, "lab-$id", "running", "cx43", "hel1", now - age,
            HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, now / 1000L + 1500))
        val cloud = FakeHetznerCloud(listOf(server(10L, 300_000), server(11L, 10_000)))
        val nomad = FakeNomadDrain(mutableListOf(NomadNodeSummary("n-10", "hetzner/10", "ready", true, false)))
        val p = CapacityPool(pool.pool, pool.nodeClass, 8, 16_384, 4, setOf("arch:x86_64"),
            billingIncrementMs = 3_600_000, idleMs = 60_000)
        val nodes = cloud.servers.map {
            val state = if (it.id == 10L) CapacityNodeState.READY else CapacityNodeState.BOOTING
            CapacityNode("hetzner/${it.id}", p.id, state, emptySince = it.createdAt, launchedAt = it.createdAt)
        }
        val decision = CapacityPolicy.evaluate(CapacitySettings(listOf(p)), nodes, emptyList(), at = now)
        assertEquals(1, decision.desired[p.id])
        val outcome = HetznerCapacityAdapter.reconcilePool(pool, signedGrant(desired = decision.desired.getValue(p.id), issuedAt = now),
            key, cloud, nomad, { error("no launch") }, nowMs = { now })
        assertTrue(outcome.deleted.isEmpty())
        assertTrue(nomad.eligibilityChanges.isEmpty())
    }

    @Test fun `failed allocation recheck restores scheduling before demand returns`() {
        val pool = poolDef()
        val now = 1_766_300_000_000L
        val cloud = FakeHetznerCloud(listOf(HetznerServer(20L, "lab-20", "running", "cx43", "hel1", now - 3_500_000,
            HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, now / 1000L + 1500))))
        var schedulable = true
        var checks = 0
        val nomad = object : HetznerNodeDrain by FakeNomadDrain() {
            override fun nodes(nodeClass: String) = listOf(NomadNodeSummary("n-20", "hetzner/20", "ready", schedulable, false))
            override fun hasActiveAllocations(nodeId: String): Boolean {
                if (++checks == 2) throw java.io.IOException("transient error")
                return false
            }
            override fun setEligibility(nodeId: String, eligible: Boolean) { schedulable = eligible }
        }
        val draining = mutableSetOf<Long>()
        val nodes = mutableMapOf<Long, String>()
        fun resize(n: Int) = HetznerCapacityAdapter.reconcilePool(pool, signedGrant(desired = n, issuedAt = now), key, cloud, nomad,
            { error("no launch") }, draining, nodes, nowMs = { now })
        assertFailsWith<java.io.IOException> { resize(0) }
        resize(1)
        assertTrue(schedulable, "worker still counted but cannot receive jobs")
        schedulable = false
        checks = 0
        assertFailsWith<java.io.IOException> { resize(0) }
        assertFalse(schedulable, "must preserve the operator's eligibility setting")
    }

    @Test fun `past max-age and lost previously-ready servers are retired even after Nomad node is purged`() {
        val pool = poolDef(maxNodes = 2)
        var now = 1_766_300_000_000L
        val maxAgeMs = com.eignex.lab.cloud.hetzner.HetznerExpiry.DEFAULT_MAX_AGE_SECONDS * 1000L
        fun server(id: Long, ageMs: Long) = HetznerServer(
            id = id, name = "lab-$id", status = "running", serverType = "cx43", location = "hel1",
            createdAt = now - ageMs,
            labels = HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, now / 1000L + 300),
        )
        // Server 10 is past 6h hard cap with its Nomad node already purged.
        // Server 11 is younger, observed ready, then disappears from Nomad.
        val cloud = FakeHetznerCloud(listOf(server(10L, maxAgeMs + 60_000L), server(11L, 1_800_000L)))
        val nomadNodes = mutableListOf(
            NomadNodeSummary("n-11", "hetzner/11", "ready", eligible = true, draining = false),
        )
        val nomad = FakeNomadDrain(nodeList = nomadNodes)
        val seenReady = mutableSetOf<Long>()
        val missingSince = mutableMapOf<Long, Long>()

        val first = HetznerCapacityAdapter.reconcilePool(
            pool = pool, grant = signedGrant(desired = 2, maxNodes = 2, issuedAt = now),
            key = key, cloud = cloud, nomad = nomad, issueBootstrapToken = { "tok" },
            seenReadyIds = seenReady, missingSinceMs = missingSince, nowMs = { now },
        )
        assertEquals(listOf(10L), first.deleted, "past max-age server must be deleted even without a Nomad node")
        assertTrue(10L !in first.renewed, "past max-age server must not have its lease renewed")
        assertEquals(1, first.launched.size)
        assertEquals(setOf(11L), seenReady)

        // Now server 11 disappears from Nomad (purged after going down).
        nomadNodes.clear()
        now += 10_000L
        assertTrue(HetznerCapacityAdapter.reconcilePool(
            pool = pool, grant = signedGrant(desired = 2, maxNodes = 2, issuedAt = now),
            key = key, cloud = cloud, nomad = nomad, issueBootstrapToken = { "tok" },
            seenReadyIds = seenReady, missingSinceMs = missingSince, nowMs = { now },
        ).deleted.isEmpty())

        now += HetznerCapacityAdapter.LOST_NODE_REAP_GRACE_MS
        val reaped = HetznerCapacityAdapter.reconcilePool(
            pool = pool, grant = signedGrant(desired = 2, maxNodes = 2, issuedAt = now),
            key = key, cloud = cloud, nomad = nomad, issueBootstrapToken = { "tok" },
            seenReadyIds = seenReady, missingSinceMs = missingSince, nowMs = { now },
        )
        assertEquals(listOf(11L), reaped.deleted)
    }

    @Test fun `NomadHttpNodeDrain normalizes HTTP 500 node not found and queries filtered allocations`() {
        val tokenFile = Files.createTempFile(root, "nomad-token", ".txt").also { Files.writeString(it, "secret-token") }
        val requests = mutableListOf<String>()
        var allocsBody = "[]"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val target = "${ex.requestMethod} ${ex.requestURI.rawPath}?${ex.requestURI.rawQuery.orEmpty()}"
            requests += target
            val (status, body) = when {
                ex.requestURI.path == "/v1/node/missing-node/drain" -> 500 to "node not found"
                ex.requestURI.path == "/v1/node/missing-node/eligibility" -> 500 to "node not found"
                ex.requestURI.path == "/v1/node/missing-node/purge" -> 500 to "node not found"
                ex.requestURI.path == "/v1/node/broken-node/drain" -> 500 to "No cluster leader"
                ex.requestURI.path == "/v1/allocations" -> 200 to allocsBody
                else -> 404 to "not found"
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val nomad = NomadHttpNodeDrain(
                address = URI.create("http://127.0.0.1:${server.address.port}"),
                tokenFile = tokenFile,
                client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
            )

            val drainMissing = assertFailsWith<ProviderError> { nomad.drain("missing-node", 60L) }
            assertEquals(404, drainMissing.status)
            assertEquals(NomadHttpNodeDrain.NODE_NOT_FOUND_CODE, drainMissing.code)

            val eligMissing = assertFailsWith<ProviderError> { nomad.setEligibility("missing-node", false) }
            assertEquals(404, eligMissing.status)
            assertEquals(NomadHttpNodeDrain.NODE_NOT_FOUND_CODE, eligMissing.code)

            // purge uses allowMissing = true and must succeed quietly on Nomad's 500 "node not found".
            nomad.purge("missing-node")

            // Genuine server errors must still surface as HTTP 500.
            val drainBroken = assertFailsWith<ProviderError> { nomad.drain("broken-node", 60L) }
            assertEquals(500, drainBroken.status)
            assertEquals("NOMAD_HTTP_500", drainBroken.code)

            // hasActiveAllocations uses filtered /v1/allocations without task_states/resources, not /v1/node/<id>/allocations.
            assertFalse(nomad.hasActiveAllocations("n-1"))
            val allocReq = requests.last()
            assertTrue(allocReq.startsWith("GET /v1/allocations?"), "must query /v1/allocations: $allocReq")
            assertTrue("task_states=false" in allocReq && "resources=false" in allocReq, "must omit heavy fields: $allocReq")
            assertTrue("filter=" in allocReq && "n-1" in allocReq, "must filter by NodeID and active ClientStatus: $allocReq")

            allocsBody = """[{"ID":"a-1","ClientStatus":"complete","Ignored":{"deep":123}}]"""
            assertFalse(nomad.hasActiveAllocations("n-1"))

            allocsBody = """[{"ID":"a-2","ClientStatus":"running","ExtraField":"ignored"}]"""
            assertTrue(nomad.hasActiveAllocations("n-1"))
        } finally {
            server.stop(0)
        }
    }

    @Test fun `NomadHttpNodeDrain falls back to streaming node allocations on 403 from filtered endpoint`() {
        val tokenFile = Files.createTempFile(root, "nomad-403-token", ".txt").also { Files.writeString(it, "secret-token") }
        val paths = mutableListOf<String>()
        var nodeAllocsBody = """[{"ID":"a-1","ClientStatus":"failed","Job":{"Big":"ignored"}}]"""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            paths += ex.requestURI.path
            val (status, body) = when (ex.requestURI.path) {
                "/v1/allocations" -> 403 to "Permission denied"
                "/v1/node/n-1/allocations" -> 200 to nodeAllocsBody
                else -> 404 to "not found"
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val nomad = NomadHttpNodeDrain(
                address = URI.create("http://127.0.0.1:${server.address.port}"),
                tokenFile = tokenFile,
                client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
            )
            assertFalse(nomad.hasActiveAllocations("n-1"))
            assertEquals(listOf("/v1/allocations", "/v1/node/n-1/allocations"), paths)

            nodeAllocsBody = """[{"ID":"a-1","ClientStatus":"complete"},{"ID":"a-2","ClientStatus":"pending"}]"""
            assertTrue(nomad.hasActiveAllocations("n-1"))
        } finally {
            server.stop(0)
        }
    }

    @Test fun `NomadHttpNodeDrain enforces request timeout when allocation response body stalls`() {
        val tokenFile = Files.createTempFile(root, "nomad-stall-token", ".txt").also { Files.writeString(it, "secret-token") }
        val releaseServer = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/") { ex ->
            // Send 200 headers and partial chunked JSON, then stall indefinitely.
            ex.sendResponseHeaders(200, 0L)
            ex.responseBody.write("[".toByteArray(Charsets.UTF_8))
            ex.responseBody.flush()
            releaseServer.await(10, TimeUnit.SECONDS)
            try { ex.responseBody.close() } catch (_: Exception) {}
        }
        server.start()
        try {
            val nomad = NomadHttpNodeDrain(
                address = URI.create("http://127.0.0.1:${server.address.port}"),
                tokenFile = tokenFile,
                client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
                requestTimeout = Duration.ofMillis(250),
            )
            val started = System.nanoTime()
            assertFailsWith<HttpTimeoutException> { nomad.hasActiveAllocations("n-1") }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue(elapsedMs < 3_000L, "stalled allocation body must fail near requestTimeout, took ${elapsedMs}ms")
        } finally {
            releaseServer.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test fun `Step 4 scale-in tolerates node disappearing before drain`() {
        val pool = poolDef(maxNodes = 2)
        val now = 1_766_300_000_000L
        val tags = HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, now / 1000L + 1500)
        val cloud = FakeHetznerCloud(listOf(
            HetznerServer(10L, "lab-10", "running", "cx43", "hel1", now - 3_500_000L, tags),
        ))
        var purged = false
        val nomad = object : HetznerNodeDrain {
            override fun nodes(nodeClass: String) = listOf(NomadNodeSummary("n-10", "hetzner/10", "ready", eligible = true, draining = false))
            override fun hasActiveAllocations(nodeId: String) = false
            override fun setEligibility(nodeId: String, eligible: Boolean) = Unit
            override fun drain(nodeId: String, deadlineSeconds: Long) {
                throw ProviderError(NomadHttpNodeDrain.NODE_NOT_FOUND_CODE, 404)
            }
            override fun purge(nodeId: String) { purged = true }
        }
        val outcome = HetznerCapacityAdapter.reconcilePool(
            pool = pool, grant = signedGrant(desired = 0, maxNodes = 2, issuedAt = now),
            key = key, cloud = cloud, nomad = nomad, issueBootstrapToken = { error("no launch") },
            nowMs = { now }, drainWaitMs = 0L,
        )
        assertEquals(listOf(10L), outcome.deleted)
        assertFalse(purged, "already-missing node must skip redundant purge")
    }
}
