package com.eignex.lab

import com.eignex.lab.capacity.*
import com.eignex.lab.cloud.CapacityGrants
import com.eignex.lab.cloud.CapacityRejected
import com.eignex.lab.cloud.ProviderError
import com.eignex.lab.cloud.oci.OciCloud
import com.eignex.lab.cloud.oci.OciCreateSpec
import com.eignex.lab.cloud.oci.OciInstance
import com.eignex.lab.cloud.oci.OciLabels
import com.eignex.lab.cloud.oci.OciRestCloud
import com.eignex.lab.domain.CapacityWire
import kotlinx.serialization.json.Json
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
import java.nio.file.Files
import kotlin.test.*

class OciCapacityAdapterTest {
    private val root = testDir("oci-adapter")
    private val key = "oci-fixture-key-".repeat(2)
    private val digest = "europe-north1-docker.pkg.dev/p/r/lab-worker@sha256:" + "a".repeat(64)
    private val compartment = "ocid1.compartment.oc1..aaaaaaacompartment"
    private val imageId = "ocid1.image.oc1.eu-frankfurt-1.aaaaaaaimage"
    private val subnetId = "ocid1.subnet.oc1.eu-frankfurt-1.aaaaaaasubnet"

    private fun instId(n: Int) = "ocid1.instance.oc1.eu-frankfurt-1.aaaaaaainst$n"

    private fun poolDef(
        pool: String = "oci-e4-8-fra",
        maxNodes: Int = 4,
        ads: List<String> = listOf("AD-1", "AD-2"),
    ) = OciCapacityAdapter.PoolDefinition(
        pool = pool,
        nodeClass = pool,
        deploymentId = "lab-prod",
        ownership = "eignex-lab-prod-$pool",
        compartmentId = compartment,
        availabilityDomains = ads,
        shape = "VM.Standard.E4.Flex",
        ocpus = 4.0,
        memoryInGBs = 16.0,
        imageId = imageId,
        subnetId = subnetId,
        nsgIds = emptyList(),
        assignPublicIp = true,
        bootVolumeSizeInGBs = 50L,
        preemptible = true,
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
    )

    private fun signedGrant(
        pool: String = "oci-e4-8-fra",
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

    private open class FakeOciCloud(initial: List<OciInstance> = emptyList()) : OciCloud {
        val instances = initial.toMutableList()
        val launched = mutableListOf<OciCreateSpec>()
        val terminated = mutableListOf<String>()
        val tagUpdates = mutableListOf<Pair<String, Map<String, String>>>()
        val exhaustedAds = mutableSetOf<String>()
        var launchError: ProviderError? = null
        private var nextNum = 500

        override fun listInstances(compartmentId: String) = instances.toList()
        override fun launchInstance(spec: OciCreateSpec): OciInstance {
            launchError?.let { throw it }
            if (spec.availabilityDomain in exhaustedAds) {
                throw ProviderError(OciRestCloud.OUT_OF_HOST_CAPACITY, 500)
            }
            launched += spec
            val id = "ocid1.instance.oc1.eu-frankfurt-1.aaaaaaainst${nextNum++}"
            val instance = OciInstance(id, spec.displayName, "PROVISIONING", spec.shape, spec.availabilityDomain, 1_766_300_000_000L, spec.freeformTags)
            instances += instance
            return instance
        }
        override fun terminateInstance(id: String) {
            terminated += id
            instances.removeAll { it.id == id }
        }
        override fun updateFreeformTags(id: String, freeformTags: Map<String, String>) {
            tagUpdates += id to freeformTags
            val idx = instances.indexOfFirst { it.id == id }
            if (idx >= 0) instances[idx] = instances[idx].copy(freeformTags = freeformTags)
        }
    }

    private class FakeNomadDrain(
        private val nodeList: MutableList<NomadNodeSummary> = mutableListOf(),
        private val busyNodes: MutableSet<String> = mutableSetOf(),
        private val raceOnIneligible: MutableSet<String> = mutableSetOf(),
    ) : NomadNodeDrain {
        val eligibilityChanges = mutableListOf<Pair<String, Boolean>>()
        val drained = mutableListOf<String>()
        val purged = mutableListOf<String>()

        override fun nodes(nodeClass: String) = nodeList.toList()
        override fun hasActiveAllocations(nodeId: String) = nodeId in busyNodes
        override fun setEligibility(nodeId: String, eligible: Boolean) {
            eligibilityChanges += nodeId to eligible
            if (!eligible && nodeId in raceOnIneligible) busyNodes += nodeId
        }
        override fun drain(nodeId: String, deadlineSeconds: Long) { drained += nodeId }
        override fun purge(nodeId: String) { purged += nodeId }
    }

    @Test fun `scale-out mints one-time bootstrap tokens and fails over across availability domains on OutOfHostCapacity`() {
        val pool = poolDef(ads = listOf("AD-1", "AD-2"))
        val cloud = FakeOciCloud().apply { exhaustedAds += "AD-1" }
        val nomad = FakeNomadDrain()
        val now = 1_766_300_000_000L
        var tokenCount = 0

        val outcome = OciCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 2, issuedAt = now),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { "oci-tok-${++tokenCount}" },
            nowMs = { now },
            instanceNameSuffix = { "abc$tokenCount" },
        )

        assertEquals(2, outcome.launched.size)
        assertFalse(outcome.capacityExhausted)
        assertEquals(2, tokenCount, "AD failover must reuse the unconsumed bootstrap token for the same launch")
        assertTrue(cloud.launched.all { it.availabilityDomain == "AD-2" })
        assertTrue(cloud.launched[0].userData.contains("bootstrap-oci.sh 'https://lab.eignex.com/worker/v1'"))
        assertTrue(cloud.launched[0].userData.contains("oci-tok-1"))
        assertTrue("-----BEGIN" !in cloud.launched[0].userData, "static TLS private keys must never appear in user-data")
        assertEquals((now / 1000L + CapacityGrants.LEASE_SECONDS).toString(), cloud.launched[0].freeformTags[OciLabels.LEASE_UNTIL])
    }

    @Test fun `scale-out reports UnfulfillableCapacity when all configured availability domains are exhausted`() {
        val pool = poolDef(ads = listOf("AD-1", "AD-2"))
        val cloud = FakeOciCloud().apply { exhaustedAds += setOf("AD-1", "AD-2") }
        val nomad = FakeNomadDrain()
        val now = 1_766_300_000_000L

        val outcome = OciCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 1, issuedAt = now),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { "tok" },
            nowMs = { now },
        )

        assertTrue(outcome.launched.isEmpty())
        assertTrue(outcome.capacityExhausted)
        assertTrue(outcome.failure!!.contains("OutOfHostCapacity"))

        val inv = OciCapacityAdapter.inventory(pool, cloud.instances, failure = outcome.failure, shortageAt = now, at = { now + 5_000L })
        assertEquals(
            "UnfulfillableCapacity",
            inv.getValue("capacityErrors").jsonObject.getValue(pool.pool).jsonObject.getValue("code").jsonPrimitive.content,
        )
    }

    @Test fun `scale-in drains and terminates only Nomad-empty nodes and aborts on allocation race`() {
        val pool = poolDef()
        val now = 1_766_300_000_000L
        fun inst(n: Int, createdAt: Long, leaseUntil: Long) = OciInstance(
            id = instId(n), displayName = "lab-$n", lifecycleState = "RUNNING",
            shape = "VM.Standard.E4.Flex", availabilityDomain = "AD-1", createdAt = createdAt,
            freeformTags = OciLabels.instanceTags(pool.deploymentId, pool.pool, pool.ownership, leaseUntil),
        )
        val cloud = FakeOciCloud(listOf(
            inst(10, now - 300_000L, now / 1000L + 1500), // busy -> keep
            inst(11, now - 200_000L, now / 1000L + 1500), // races on ineligible -> restore eligibility and keep
            inst(12, now - 100_000L, now / 1000L + 1500), // empty -> drain, terminate, purge
        ))
        val nomad = FakeNomadDrain(
            nodeList = mutableListOf(
                NomadNodeSummary("n-10", OciLabels.capacityId(instId(10)), "ready", eligible = true, draining = false),
                NomadNodeSummary("n-11", OciLabels.capacityId(instId(11)), "ready", eligible = true, draining = false),
                NomadNodeSummary("n-12", OciLabels.capacityId(instId(12)), "ready", eligible = true, draining = false),
            ),
            busyNodes = mutableSetOf("n-10"),
            raceOnIneligible = mutableSetOf("n-11"),
        )

        val outcome = OciCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 1, issuedAt = now),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { error("no launches on scale-in") },
            nowMs = { now },
            drainWaitMs = 0L,
        )

        assertEquals(listOf(instId(12)), outcome.deleted)
        assertEquals(listOf(instId(12)), cloud.terminated)
        assertEquals(listOf("n-12"), nomad.drained)
        assertEquals(listOf("n-12"), nomad.purged)
        assertTrue(("n-11" to false) in nomad.eligibilityChanges)
        assertTrue(("n-11" to true) in nomad.eligibilityChanges, "race on n-11 must restore eligibility")
    }

    @Test fun `inventory excludes TERMINATED instances, reaps STOPPED instances, renews leases and applies startup retirements`() {
        val pool = poolDef()
        val now = 1_766_300_000_000L
        val nowSec = now / 1000L
        fun inst(n: Int, state: String, leaseUntil: Long, createdAt: Long = now - 60_000L) = OciInstance(
            id = instId(n), displayName = "lab-$n", lifecycleState = state,
            shape = "VM.Standard.E4.Flex", availabilityDomain = "AD-1", createdAt = createdAt,
            freeformTags = OciLabels.instanceTags(pool.deploymentId, pool.pool, pool.ownership, leaseUntil),
        )
        val stuckLaunchedAt = now - CapacityWire.STARTUP_GRACE_MS - 60_000L
        val cloud = FakeOciCloud(listOf(
            inst(1, "RUNNING", nowSec + 600), // below renew threshold -> renew
            inst(2, "RUNNING", nowSec + 1700, createdAt = stuckLaunchedAt), // targeted by startup retirement
            inst(3, "STOPPED", nowSec + 1700), // powered off -> reap
            inst(4, "TERMINATED", nowSec + 1700), // already terminated -> ignored completely
        ))
        val nomad = FakeNomadDrain()

        val inv = OciCapacityAdapter.inventory(pool, cloud.instances, at = { now })
        val listedIds = inv.getValue("instances").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        assertTrue(OciLabels.capacityId(instId(4)) !in listedIds, "TERMINATED OCI instances must be excluded from inventory")
        assertEquals(3, listedIds.size)

        val outcome = OciCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(
                desired = 1,
                issuedAt = now,
                retirements = listOf(OciLabels.capacityId(instId(2)) to stuckLaunchedAt),
            ),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { "tok" },
            nowMs = { now },
            drainWaitMs = 0L,
        )

        assertEquals(listOf(instId(1)), outcome.renewed)
        assertEquals(setOf(instId(2), instId(3)), outcome.deleted.toSet())
        assertEquals(listOf(instId(1), instId(4)), cloud.instances.map { it.id })
    }

    @Test fun `definitions validate Flex ocpus, boot volume size, contract agreement and distinct pools`() {
        val contractFile = root.resolve("contract.json")
        Files.writeString(
            contractFile,
            buildJsonObject {
                put("schemaVersion", 1)
                put("pools", buildJsonArray {
                    add(buildJsonObject {
                        put("id", "oci-e4-8-fra")
                        put("nodeClass", "oci-e4-8-fra")
                        put("maxNodes", 4)
                        put("vcpus", 8)
                        put("memoryMiB", 16384)
                    })
                })
            }.toString(),
        )
        fun baseConfig(
            shape: String = "VM.Standard.E4.Flex",
            ocpus: Double? = 4.0,
            memoryInGBs: Double? = 16.0,
            bootGb: Long? = 50L,
            maxNodes: Int = 4,
        ) = buildJsonObject {
            put("contract", contractFile.toString())
            put("deploymentId", "lab-prod")
            put("compartmentId", compartment)
            put("workerEndpoint", "https://lab.eignex.com/worker/v1")
            put("nomadServers", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("lab.eignex.com:4647")) })
            put("pools", buildJsonArray {
                add(buildJsonObject {
                    put("pool", "oci-e4-8-fra")
                    put("availabilityDomain", "AD-1")
                    put("shape", shape)
                    ocpus?.let { put("ocpus", it) }
                    memoryInGBs?.let { put("memoryInGBs", it) }
                    bootGb?.let { put("bootVolumeSizeInGBs", it) }
                    put("imageId", imageId)
                    put("subnetId", subnetId)
                    put("vcpus", 8)
                    put("memoryMiB", 16384)
                    put("maxNodes", maxNodes)
                    put("workerImage", digest)
                })
            })
        }

        val parsed = OciCapacityAdapter.definitions(baseConfig())
        assertEquals(1, parsed.size)
        assertEquals(listOf("AD-1"), parsed[0].availabilityDomains)
        assertEquals(4.0, parsed[0].ocpus)
        assertTrue(parsed[0].preemptible)

        assertFailsWith<CapacityRejected> { OciCapacityAdapter.definitions(baseConfig(ocpus = null)) }
        assertFailsWith<CapacityRejected> { OciCapacityAdapter.definitions(baseConfig(bootGb = 30L)) }
        assertFailsWith<CapacityRejected> { OciCapacityAdapter.definitions(baseConfig(maxNodes = 8)) }

        val invFile = root.resolve("stale-inv.json")
        val staleConfig = buildJsonObject {
            baseConfig().forEach { (k, v) -> put(k, v) }
            put("inventoryFile", invFile.toString())
        }
        assertFailsWith<CapacityRejected> {
            OciCapacityAdapter.publish(
                staleConfig,
                startedNanos = System.nanoTime() - (CapacityAdapter.FRESHNESS_MS + 1_000L) * 1_000_000L,
            ) { pool -> OciCapacityAdapter.inventory(pool, emptyList()) }
        }
        assertFalse(Files.exists(invFile), "stale inventory exceeding freshness deadline must not be published")
    }

    @Test fun `LimitExceeded and TooManyRequests back off cleanly without throwing and defer launches while cooling down`() {
        val pool = poolDef(ads = listOf("AD-1", "AD-2", "AD-3"))
        val now = 1_766_300_000_000L
        val nomad = FakeNomadDrain()

        // Non-AD-scoped LimitExceeded stops immediately (1 call), marks capacityExhausted and returns LIMIT_BACKOFF_MS.
        val triedTenancyLimit = mutableListOf<String>()
        val tenancyLimitCloud = object : FakeOciCloud() {
            override fun launchInstance(spec: OciCreateSpec): OciInstance {
                triedTenancyLimit += spec.availabilityDomain
                throw ProviderError("LimitExceeded.instances", 400)
            }
        }
        val limitOutcome = OciCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 3, issuedAt = now),
            key = key,
            cloud = tenancyLimitCloud,
            nomad = nomad,
            issueBootstrapToken = { "tok" },
            nowMs = { now },
        )
        assertEquals(listOf("AD-1"), triedTenancyLimit)
        assertTrue(limitOutcome.capacityExhausted)
        assertEquals(OciCapacityAdapter.LIMIT_BACKOFF_MS, limitOutcome.backoffMs)
        assertTrue(limitOutcome.failure?.contains("LimitExceeded.instances") == true, limitOutcome.failure)

        // AD-scoped LimitExceeded fails over across ADs before backing off.
        val triedAdLimit = mutableListOf<String>()
        val adLimitCloud = object : FakeOciCloud() {
            override fun launchInstance(spec: OciCreateSpec): OciInstance {
                triedAdLimit += spec.availabilityDomain
                throw ProviderError("LimitExceeded.standard_e3_core_ad_count", 400)
            }
        }
        val adLimitOutcome = OciCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 2, issuedAt = now),
            key = key,
            cloud = adLimitCloud,
            nomad = nomad,
            issueBootstrapToken = { "tok" },
            nowMs = { now },
        )
        assertEquals(listOf("AD-1", "AD-2", "AD-3"), triedAdLimit)
        assertTrue(adLimitOutcome.capacityExhausted)
        assertEquals(OciCapacityAdapter.LIMIT_BACKOFF_MS, adLimitOutcome.backoffMs)

        // TooManyRequests (429) stops immediately without throwing and returns RATE_LIMIT_BACKOFF_MS.
        val triedRateLimit = mutableListOf<String>()
        val rateLimitCloud = object : FakeOciCloud() {
            override fun launchInstance(spec: OciCreateSpec): OciInstance {
                triedRateLimit += spec.availabilityDomain
                throw ProviderError(OciRestCloud.TOO_MANY_REQUESTS, 429)
            }
        }
        val rateOutcome = OciCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 2, issuedAt = now),
            key = key,
            cloud = rateLimitCloud,
            nomad = nomad,
            issueBootstrapToken = { "tok" },
            nowMs = { now },
        )
        assertEquals(listOf("AD-1"), triedRateLimit)
        assertFalse(rateOutcome.capacityExhausted)
        assertEquals(OciCapacityAdapter.RATE_LIMIT_BACKOFF_MS, rateOutcome.backoffMs)
        assertTrue(rateOutcome.failure?.contains("TooManyRequests") == true, rateOutcome.failure)

        // While backed off (launchAllowed = false), scale-out is deferred without issuing any LaunchInstance call.
        val deferred = OciCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 2, issuedAt = now),
            key = key,
            cloud = rateLimitCloud,
            nomad = nomad,
            issueBootstrapToken = { error("must not issue bootstrap token when launchAllowed=false") },
            nowMs = { now },
            launchAllowed = false,
        )
        assertEquals(listOf("AD-1"), triedRateLimit, "no additional LaunchInstance call while backed off")
        assertTrue(deferred.launchDeferred)
        assertNull(deferred.failure)
    }

    @Test fun `past max-age and down aging instances are terminated without lease renewal even after Nomad purge`() {
        val pool = poolDef(maxNodes = 2)
        val now = 1_766_300_000_000L
        val nowSec = now / 1000L
        val maxAgeMs = com.eignex.lab.cloud.oci.OciExpiry.DEFAULT_MAX_AGE_SECONDS * 1000L
        fun inst(n: Int, ageMs: Long) = OciInstance(
            id = instId(n), displayName = "lab-$n", lifecycleState = "RUNNING",
            shape = "VM.Standard.E4.Flex", availabilityDomain = "AD-1", createdAt = now - ageMs,
            freeformTags = OciLabels.instanceTags(pool.deploymentId, pool.pool, pool.ownership, nowSec + 300),
        )
        // inst 1: past 6h hard cap, already purged from Nomad (node == null), lease near expiry.
        // inst 2: in 5h50m..6h aging window, Nomad node is down with a stale allocation entry.
        val cloud = FakeOciCloud(listOf(
            inst(1, maxAgeMs + 60_000L),
            inst(2, maxAgeMs - 5 * 60_000L),
        ))
        val nomad = FakeNomadDrain(
            nodeList = mutableListOf(
                NomadNodeSummary("n-2", OciLabels.capacityId(instId(2)), "down", eligible = false, draining = false),
            ),
            busyNodes = mutableSetOf("n-2"),
        )

        val outcome = OciCapacityAdapter.reconcilePool(
            pool = pool,
            grant = signedGrant(desired = 2, maxNodes = 2, issuedAt = now),
            key = key,
            cloud = cloud,
            nomad = nomad,
            issueBootstrapToken = { "tok" },
            nowMs = { now },
            drainWaitMs = 0L,
        )

        assertEquals(setOf(instId(1), instId(2)), outcome.deleted.toSet())
        assertTrue(instId(1) !in outcome.renewed, "past max-age instance must not have its lease renewed")
        assertTrue(nomad.drained.isEmpty(), "purged or down nodes must skip Nomad drain")
        assertEquals(listOf("n-2"), nomad.purged)
        assertEquals(2, outcome.launched.size, "retired aging/expired instances must be replaced within desired")
    }

    @Test fun `previously ready instance lost from Nomad is reaped after grace while never-ready boot stays with CapacityStartup`() {
        val pool = poolDef(maxNodes = 2)
        var now = 1_766_300_000_000L
        val nowSec = now / 1000L
        fun inst(n: Int) = OciInstance(
            id = instId(n), displayName = "lab-$n", lifecycleState = "RUNNING",
            shape = "VM.Standard.E4.Flex", availabilityDomain = "AD-1", createdAt = now - 1_800_000L,
            freeformTags = OciLabels.instanceTags(pool.deploymentId, pool.pool, pool.ownership, nowSec + 1500),
        )
        val cloud = FakeOciCloud(listOf(inst(1), inst(2)))
        val nomadNodes = mutableListOf(
            NomadNodeSummary("n-1", OciLabels.capacityId(instId(1)), "ready", eligible = true, draining = false),
        )
        val nomad = FakeNomadDrain(nodeList = nomadNodes)
        val seenReady = mutableSetOf<String>()
        val missingSince = mutableMapOf<String, Long>()

        // Tick 1: inst 1 is ready; inst 2 never registered (no startup retirement in grant).
        val first = OciCapacityAdapter.reconcilePool(
            pool = pool, grant = signedGrant(desired = 2, maxNodes = 2, issuedAt = now),
            key = key, cloud = cloud, nomad = nomad, issueBootstrapToken = { "tok" },
            seenReadyIds = seenReady, missingSinceMs = missingSince, nowMs = { now }, drainWaitMs = 0L,
        )
        assertTrue(first.deleted.isEmpty())
        assertEquals(setOf(instId(1)), seenReady)

        // Tick 2: inst 1's Nomad node disappears (purged after going down). Not reaped before grace expires.
        nomadNodes.clear()
        now += 10_000L
        val beforeGrace = OciCapacityAdapter.reconcilePool(
            pool = pool, grant = signedGrant(desired = 2, maxNodes = 2, issuedAt = now),
            key = key, cloud = cloud, nomad = nomad, issueBootstrapToken = { "tok" },
            seenReadyIds = seenReady, missingSinceMs = missingSince, nowMs = { now }, drainWaitMs = 0L,
        )
        assertTrue(beforeGrace.deleted.isEmpty())

        // Tick 3: once LOST_NODE_REAP_GRACE_MS elapses, inst 1 is terminated and replaced, while never-ready inst 2 is untouched.
        now += OciCapacityAdapter.LOST_NODE_REAP_GRACE_MS
        val afterGrace = OciCapacityAdapter.reconcilePool(
            pool = pool, grant = signedGrant(desired = 2, maxNodes = 2, issuedAt = now),
            key = key, cloud = cloud, nomad = nomad, issueBootstrapToken = { "tok" },
            seenReadyIds = seenReady, missingSinceMs = missingSince, nowMs = { now }, drainWaitMs = 0L,
        )
        assertEquals(listOf(instId(1)), afterGrace.deleted)
        assertEquals(1, afterGrace.launched.size)
        assertTrue(cloud.instances.any { it.id == instId(2) }, "never-ready instance must stay under CapacityStartup circuit control")
    }

    @Test fun `Step 0 committed retirement tolerates 404 on Nomad drain and skips drain for STOPPED instances`() {
        val pool = poolDef(maxNodes = 2)
        val now = 1_766_300_000_000L
        val tags = OciLabels.instanceTags(pool.deploymentId, pool.pool, pool.ownership, now / 1000L + 1500)
        val cloud = FakeOciCloud(listOf(
            OciInstance(instId(1), "stopped", "STOPPED", "VM.Standard.E4.Flex", "AD-1", now - 60_000L, tags),
            OciInstance(instId(2), "purged", "RUNNING", "VM.Standard.E4.Flex", "AD-1", now - 60_000L, tags),
        ))
        val drained = mutableListOf<String>()
        val nomad = object : NomadNodeDrain {
            override fun nodes(nodeClass: String) = emptyList<NomadNodeSummary>()
            override fun hasActiveAllocations(nodeId: String) = false
            override fun setEligibility(nodeId: String, eligible: Boolean) = Unit
            override fun drain(nodeId: String, deadlineSeconds: Long) {
                drained += nodeId
                if (nodeId == "n-2") throw ProviderError("NOMAD_HTTP_404", 404)
            }
            override fun purge(nodeId: String) = Unit
        }
        val outcome = OciCapacityAdapter.reconcilePool(
            pool = pool, grant = signedGrant(desired = 0, maxNodes = 2, issuedAt = now),
            key = key, cloud = cloud, nomad = nomad, issueBootstrapToken = { error("no launch") },
            drainingIds = mutableSetOf(instId(1), instId(2)),
            drainingNodes = mutableMapOf(instId(1) to "n-1", instId(2) to "n-2"),
            nowMs = { now }, drainWaitMs = 0L,
        )
        assertEquals(setOf(instId(1), instId(2)), outcome.deleted.toSet())
        assertEquals(listOf("n-2"), drained, "STOPPED instance skips drain; 404 on purged node still terminates instance")
    }

    @Test fun `Step 0 committed retirement finishes when Nomad returns HTTP 500 node not found and unblocks lease renewal`() {
        val pool = poolDef(maxNodes = 2)
        val now = 1_766_300_000_000L
        val nowSec = now / 1000L
        val tokenFile = Files.createTempFile(root, "nomad-oci-token", ".txt").also { Files.writeString(it, "secret-token") }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var drainCalls = 0
        var purgeCalls = 0
        server.createContext("/") { ex ->
            val (status, body) = when (ex.requestURI.path) {
                "/v1/node/n-purged/drain" -> {
                    drainCalls++
                    500 to "node not found"
                }
                "/v1/node/n-purged/purge" -> {
                    purgeCalls++
                    500 to "node not found"
                }
                "/v1/nodes" -> 200 to """[{"ID":"n-live","NodeClass":"${pool.nodeClass}"}]"""
                "/v1/node/n-live" -> 200 to """{"ID":"n-live","Status":"ready","SchedulingEligibility":"eligible","Drain":false,"CreateIndex":1,"Meta":{"${CapacityWire.CAPACITY_ID_META}":"${OciLabels.capacityId(instId(2))}"}}"""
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
            // inst 1: previously committed to drainingIds/drainingNodes, whose Nomad node was later purged.
            // inst 2: healthy live instance whose lease needs renewal.
            val cloud = FakeOciCloud(listOf(
                OciInstance(instId(1), "stuck", "RUNNING", "VM.Standard.E4.Flex", "AD-1", now - 7 * 3_600_000L,
                    OciLabels.instanceTags(pool.deploymentId, pool.pool, pool.ownership, nowSec - 600)),
                OciInstance(instId(2), "live", "RUNNING", "VM.Standard.E4.Flex", "AD-1", now - 3_600_000L,
                    OciLabels.instanceTags(pool.deploymentId, pool.pool, pool.ownership, nowSec + 300)),
            ))
            val drainingIds = mutableSetOf(instId(1))
            val drainingNodes = mutableMapOf(instId(1) to "n-purged")
            val outcome = OciCapacityAdapter.reconcilePool(
                pool = pool,
                grant = signedGrant(desired = 2, maxNodes = 2, issuedAt = now),
                key = key,
                cloud = cloud,
                nomad = nomad,
                issueBootstrapToken = { "tok" },
                drainingIds = drainingIds,
                drainingNodes = drainingNodes,
                nowMs = { now },
                drainWaitMs = 0L,
            )
            assertEquals(1, drainCalls)
            assertEquals(0, purgeCalls, "missing node must skip redundant purge")
            assertEquals(listOf(instId(1)), outcome.deleted, "stuck instance must be terminated despite Nomad 500 node not found")
            assertTrue(instId(1) !in drainingNodes)
            assertEquals(listOf(instId(2)), outcome.renewed, "unblocked pool must renew healthy node lease")
            assertEquals(1, outcome.launched.size, "unblocked pool must launch replacement up to desired")
        } finally {
            server.stop(0)
        }
    }
}
