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

import io.ktor.client.statement.bodyAsText

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

class CapacityCollectorTest {
    @Test fun `a fresh shortage is published at once but buys on-demand capacity only after its wait`() {
        val spot = pool.copy(onDemandFallback = "on-demand")
        val fallback = pool.copy(id = "on-demand", nodeClass = "on-demand", market = CapacityMarket.ON_DEMAND)
        val settings = CapacitySettings(listOf(spot, fallback))
        store.capacityLeases.request(pool.id, 1, 1_800_000, at)
        fun inventory() = Files.writeString(inventory, Json.encodeToString(CapacityInventory(at,
            settings.pools.map { it.id }.toSet(), emptyList(), capacityErrors = mapOf(pool.id to CapacityError("UnfulfillableCapacity", at)))))
        inventory()
        val collector = CapacityCollector(settings, listOf(inventory), tokenFile, state, store, control, { true }, setOf("local"), { at }, { nanos })
        collector.collect()
        assertEquals(setOf(pool.id), collector.snapshot().spotShortages)
        assertTrue(collector.snapshot().spotFallbacks.isEmpty(), "a shortage alone buys nothing")
        assertEquals(0, collector.snapshot().decision.desired[fallback.id])
        at += spot.onDemandAfterMs - 1; inventory(); collector.collect()
        assertTrue(collector.snapshot().spotFallbacks.isEmpty())
        at += 1; inventory(); collector.collect()
        assertEquals(mapOf(pool.id to fallback.id), collector.snapshot().spotFallbacks, "nothing waits for Spot indefinitely")
        assertEquals(1, collector.snapshot().decision.desired[fallback.id])
    }

    @Test fun `a reclaimed Spot instance makes its pool short without any failed launch`() {
        val spot = pool.copy(onDemandFallback = "on-demand")
        val fallback = pool.copy(id = "on-demand", nodeClass = "on-demand", market = CapacityMarket.ON_DEMAND)
        val settings = CapacitySettings(listOf(spot, fallback))
        fun inventory(vararg instances: CapacityInstance) = Files.writeString(inventory,
            Json.encodeToString(CapacityInventory(at, settings.pools.map { it.id }.toSet(), instances.toList())))
        store.capacityLeases.request(pool.id, 1, 3_600_000, at)
        val collector = CapacityCollector(settings, listOf(inventory), tokenFile, state, store, control, { true }, setOf("local"), { at }, { nanos })
        inventory(CapacityInstance("i-spot", pool.id)); collector.collect()
        assertEquals(1, collector.snapshot().decision.desired[pool.id])
        assertTrue(collector.snapshot().spotShortages.isEmpty())
        // The provider takes the instance back while the pool still wants it.
        at += 5000; inventory(CapacityInstance("i-spot", pool.id, draining = true, countedInTarget = false)); collector.collect()
        assertEquals(setOf(pool.id), collector.snapshot().spotShortages)
        assertTrue(collector.snapshot().spotFallbacks.isEmpty(), "a reclaim alone buys nothing")
        at += spot.onDemandAfterMs; inventory(); collector.collect()
        assertTrue(collector.snapshot().spotShortages.isEmpty(), "the pool is tried again after the usual pause")
        // An on-demand instance that ends is no Spot reclaim.
        store.capacityLeases.request(fallback.id, 1, 3_600_000, at)
        inventory(CapacityInstance("i-od", fallback.id)); collector.collect()
        at += 5000; inventory(); collector.collect()
        assertTrue(collector.snapshot().spotShortages.isEmpty())
    }

    @Test fun `manual Spot requests fall back on a fresh capacity shortage and retain expiry and shared limits`() {
        val spot = pool.copy(onDemandFallback = "on-demand", onDemandAfterMs = 0)
        val fallback = pool.copy(id = "on-demand", nodeClass = "on-demand", market = CapacityMarket.ON_DEMAND)
        val settings = CapacitySettings(listOf(spot, fallback))
        val lease = store.capacityLeases.request(pool.id, 1, 60000, at)
        fun inventory(errorAt: Long) = Files.writeString(inventory, Json.encodeToString(CapacityInventory(at,
            settings.pools.map { it.id }.toSet(), emptyList(), capacityErrors = mapOf(pool.id to CapacityError("UnfulfillableCapacity", errorAt)))))
        inventory(at)
        val collector = CapacityCollector(settings, listOf(inventory), tokenFile, state, store, control, { true }, setOf("local"), { at }, { nanos })
        collector.collect()
        assertEquals(mapOf(pool.id to fallback.id), collector.snapshot().spotFallbacks)
        assertEquals(0, collector.snapshot().decision.desired[pool.id])
        assertEquals(1, collector.snapshot().decision.desired[fallback.id])
        assertEquals(lease, store.capacityLeases.active(at).single(), "fallback never rewrites the operator's request")
        control.full = buildJsonObject {
            put("ID", "ready-spot"); put("NodeClass", pool.nodeClass); put("Status", "ready"); put("ModifyIndex", 1)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "i-spot") }
        }
        Files.writeString(inventory, Json.encodeToString(CapacityInventory(at, settings.pools.map { it.id }.toSet(), listOf(CapacityInstance("i-spot", pool.id)),
            capacityErrors = mapOf(pool.id to CapacityError("UnfulfillableCapacity", at)))))
        collector.collect()
        assertEquals(1, collector.snapshot().decision.desired[pool.id])
        assertEquals(0, collector.snapshot().decision.desired[fallback.id], "ready Spot nodes already satisfy the manual minimum")
        control.full = null
        at += 61000; inventory(at); collector.collect()
        assertTrue(collector.snapshot().decision.desired.values.all { it == 0 }, "expired requests cannot retain paid capacity")
    }

    @Test fun `a grant is lab-capacity's signed grant of its payload and verifies there`() {
        sample(emptyList()); val c = collector(); c.collect()
        val grant = c.grant(pool.id)
        val raw = java.util.Base64.getUrlDecoder().decode(grant.payload)
        // The form the collector built by hand before: unpadded URL-safe base64 and the domain-separated HMAC.
        assertEquals(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw), grant.payload)
        assertEquals(com.eignex.lab.cloud.CapacityGrants.signature(raw, token), grant.signature)
        assertEquals(com.eignex.lab.cloud.CapacityGrants.sign(raw, token).toString(), Json.encodeToString(grant))
        com.eignex.lab.cloud.CapacityGrants.verify(Json.encodeToJsonElement(grant), token, pool.id, pool.maxNodes, at)
    }

    private val root = testDir("capacity-collector")
    private val store = Store(root.resolve("lab.db"))
    private val token = "capacity-secret-".repeat(4)
    private val tokenFile = root.resolve("token").also { Files.writeString(it, token) }
    private val inventory = root.resolve("inventory.json")
    private val state = root.resolve("state.json")
    private val pool = CapacityPool("general", "general", 16, 65536, 4, setOf("arch:x86_64", "simd:avx2"), sustainedMs = 0)
    private val settings = CapacitySettings(listOf(pool))
    private var at = 1000L
    private var nanos = 0L
    private var writable = true
    private val control = object : NomadControl {
        var full: JsonObject? = null
        var allocations = emptyList<JsonObject>()
        var nodeReads = 0
        var nodesFailure = false
        override fun job(id: String): JsonObject? = null
        override fun submit(job: JsonObject) { error("collector cannot submit") }
        override fun stop(id: String) { error("collector cannot stop") }
        override fun allocations(job: String) = emptyList<NomadAllocation>()
        override fun allocation(id: String): NomadAllocation? = null
        override fun jwks() = buildJsonObject { }
        override fun nodes(): List<JsonObject> {
            check(!nodesFailure) { "Nomad inventory unavailable" }
            return full?.let { listOf(JsonObject(it - "Meta")) } ?: emptyList()
        }
        override fun node(id: String): JsonObject? { nodeReads++; return full }
        override fun nodeAllocations(id: String) = allocations
    }
    private fun sample(instances: List<CapacityInstance> = emptyList()) {
        Files.writeString(inventory, Json.encodeToString(CapacityInventory(at, setOf(pool.id), instances)))
    }
    /**
     * What the cloud renewal functions' verifier (lab-capacity's CapacityGrants) makes of [grant] as the coordinator
     * serves it, at [nowMs]: the pool and desired size, or why not.
     */
    private fun providerVerify(grant: CapacityGrant, pool: String, maxNodes: Int, nowMs: Long): String = try {
        val served = Json.parseToJsonElement(Json.encodeToString(grant))
        val value = com.eignex.lab.cloud.CapacityGrants.verify(served, token, pool, maxNodes, nowMs)
        "${value.getValue("pool").jsonPrimitive.content} ${value.getValue("desired").jsonPrimitive.int}"
    } catch (error: com.eignex.lab.cloud.CapacityRejected) {
        error.message!!
    }
    private fun collector() = CapacityCollector(settings, listOf(inventory), tokenFile, state, store, control, { writable }, setOf("local"), { at }, { nanos })

    @Test fun `overdue unregistered boot is replaced without increasing target and intent survives restart`() {
        at = 4_000_000
        val instance = CapacityInstance("i-overdue", pool.id, launchedAt = at - CapacityStartup.GRACE_MS)
        store.capacityLeases.request(pool.id, 1, 60_000, at)
        sample(listOf(instance))
        val c = collector(); c.collect()
        assertEquals(1, c.snapshot().decision.desired[pool.id])
        assertEquals(CapacityNodeState.REPLACING, c.snapshot().nodes.single().state)
        fun payload(grant: CapacityGrant) = Json.parseToJsonElement(java.util.Base64.getUrlDecoder().decode(grant.payload).toString(Charsets.UTF_8)).jsonObject
        val first = payload(c.grant(pool.id))
        assertEquals(CapacityWire.STARTUP_GRANT_SCHEMA_VERSION, first.getValue("schemaVersion").jsonPrimitive.int)
        assertEquals(instance.id, first.getValue("startupRetirements").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content)
        val restarted = collector(); restarted.collect()
        assertEquals(first.getValue("startupRetirements"), payload(restarted.grant(pool.id)).getValue("startupRetirements"))
        val durable = Json.decodeFromString<CapacityStartupState>(Files.readString(state.resolveSibling("capacity-startup-state.json")))
        assertEquals(1, durable.failed.getValue(pool.id).size, "polling and restart must not spend another replacement")
    }

    @Test fun `fresh registration before signing prevents retirement even outside the expected node class`() {
        at = 4_000_000
        val instance = CapacityInstance("i-overdue", pool.id, launchedAt = at - CapacityStartup.GRACE_MS)
        sample(listOf(instance)); val c = collector(); c.collect()
        control.full = buildJsonObject {
            put("ID", "late-node"); put("NodeClass", "wrong-class"); put("Name", "wrong-pool-${instance.id}"); put("Status", "ready")
        }
        val grant = c.grant(pool.id)
        val payload = Json.parseToJsonElement(java.util.Base64.getUrlDecoder().decode(grant.payload).toString(Charsets.UTF_8)).jsonObject
        assertFalse("startupRetirements" in payload)
        assertEquals(CapacityWire.GRANT_SCHEMA_VERSION, payload.getValue("schemaVersion").jsonPrimitive.int)
        val durable = Json.decodeFromString<CapacityStartupState>(Files.readString(state.resolveSibling("capacity-startup-state.json")))
        assertTrue(durable.retiring.isEmpty()); assertTrue(durable.failed.isEmpty())
    }

    @Test fun `ready first join remains usable after a lost retirement grant without refunding its budget`() {
        at = 4_000_000
        val instance = CapacityInstance("i-overdue", pool.id, launchedAt = at - CapacityStartup.GRACE_MS)
        store.capacityLeases.request(pool.id, 1, 60_000, at)
        sample(listOf(instance))
        val c = collector(); c.collect(); c.grant(pool.id) // Its response never reaches the provider.
        control.full = buildJsonObject {
            put("ID", "late-node"); put("NodeClass", pool.nodeClass); put("Status", "ready"); put("ModifyIndex", 1)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, instance.id) }
        }
        repeat(2) { c.collect() }
        val restarted = collector(); restarted.collect()
        val node = restarted.snapshot().nodes.single()
        assertEquals(CapacityNodeState.READY, node.state)
        val demand = CapacityDemand("late-demand", 1, ResourceBudget(1000, 1024), 100, pool = pool.id)
        val plan = CapacityPolicy.evaluate(settings, listOf(node), listOf(demand), at = at)
        assertTrue(plan.placements.single().ready, "the joined worker must serve pending work")
        val grant = restarted.grant(pool.id)
        val payload = Json.parseToJsonElement(java.util.Base64.getUrlDecoder().decode(grant.payload).toString(Charsets.UTF_8)).jsonObject
        assertFalse("startupRetirements" in payload)
        val durable = Json.decodeFromString<CapacityStartupState>(Files.readString(state.resolveSibling("capacity-startup-state.json")))
        assertTrue(durable.retiring.values.single().authorized, "an already issued grant can still be in flight")
        assertEquals(1, durable.failed.getValue(pool.id).size, "joining after authorization does not refund circuit history")
    }

    @Test fun `failed fresh Nomad revalidation cannot issue a startup retirement`() {
        at = 4_000_000
        sample(listOf(CapacityInstance("i-overdue", pool.id, launchedAt = at - CapacityStartup.GRACE_MS)))
        val c = collector(); c.collect()
        control.nodesFailure = true
        assertEquals("Nomad inventory unavailable", assertFailsWith<IllegalStateException> { c.grant(pool.id) }.message)
        val durable = Json.decodeFromString<CapacityStartupState>(Files.readString(state.resolveSibling("capacity-startup-state.json")))
        assertTrue(durable.failed.isEmpty()); assertFalse(durable.retiring.values.single().authorized)
    }

    @Test fun `lost grant history does not block a distinct failed neighbor or reissue after a ready node disappears`() {
        at = 4_000_000
        val original = CapacityInstance("i-original", pool.id, launchedAt = at - CapacityStartup.GRACE_MS)
        val neighbor = original.copy(id = "i-neighbor")
        store.capacityLeases.request(pool.id, 2, 60_000, at)
        sample(listOf(original)); val c = collector(); c.collect(); c.grant(pool.id)
        control.full = buildJsonObject {
            put("ID", "joined-node"); put("NodeClass", pool.nodeClass); put("Status", "ready"); put("ModifyIndex", 1)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, original.id) }
        }
        sample(listOf(original, neighbor)); c.collect()
        fun retirementIds(grant: CapacityGrant): List<String> {
            val payload = Json.parseToJsonElement(java.util.Base64.getUrlDecoder().decode(grant.payload).toString(Charsets.UTF_8)).jsonObject
            return payload["startupRetirements"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("id").jsonPrimitive.content }
        }
        assertEquals(listOf(neighbor.id), retirementIds(c.grant(pool.id)))
        control.full = null
        c.collect()
        val restarted = collector(); restarted.collect()
        assertEquals(listOf(neighbor.id), retirementIds(restarted.grant(pool.id)), "the original ready identity must never be reissued as a startup retirement")
        val nodes = restarted.snapshot().nodes.associateBy { it.id }
        assertEquals(CapacityNodeState.UNAVAILABLE, nodes.getValue(CapacityStartup.key(original)).state)
        assertEquals(CapacityNodeState.REPLACING, nodes.getValue(CapacityStartup.key(neighbor)).state)
        val durable = Json.decodeFromString<CapacityStartupState>(Files.readString(state.resolveSibling("capacity-startup-state.json")))
        assertEquals(setOf(CapacityStartup.key(original), CapacityStartup.key(neighbor)), durable.retiring.keys)
        assertTrue(durable.retiring.values.all { it.authorized })
        assertEquals(2, durable.failed.getValue(pool.id).size, "old history remains charged without blocking the next exact identity")
    }

    @Test fun `previously ready instance losing Nomad registration reports provider retirement and draining stays draining`() {
        at = 4_000_000
        val instance = CapacityInstance("i-was-ready", pool.id, launchedAt = at - CapacityStartup.GRACE_MS - 60_000)
        control.full = buildJsonObject {
            put("ID", "ready-node"); put("NodeClass", pool.nodeClass); put("Status", "ready"); put("ModifyIndex", 1)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, instance.id) }
        }
        sample(listOf(instance))
        val c = collector(); c.collect()
        assertEquals(CapacityNodeState.READY, c.snapshot().nodes.single().state)
        assertTrue(c.snapshot().failures.isEmpty())

        // Nomad node disappears (e.g. purged after going down) while provider still lists instance as live.
        control.full = null
        c.collect()
        assertEquals(CapacityNodeState.UNAVAILABLE, c.snapshot().nodes.single().state)
        assertEquals(
            "1 previously ready instances lost Nomad registration; awaiting provider retirement",
            c.snapshot().failures[pool.id],
        )

        // Once the provider begins terminating it, state stays DRAINING and the failure clears.
        sample(listOf(instance.copy(draining = true, countedInTarget = false)))
        c.collect()
        assertEquals(CapacityNodeState.DRAINING, c.snapshot().nodes.single().state)
        assertTrue(c.snapshot().failures.isEmpty())
    }

    @Test fun `expired capacity sample cannot authorize startup retirement`() {
        at = 4_000_000
        sample(listOf(CapacityInstance("i-overdue", pool.id, launchedAt = at - CapacityStartup.GRACE_MS)))
        val c = collector(); c.collect()
        nanos += 31_000_000_000
        assertFailsWith<IllegalStateException> { c.grant(pool.id) }
    }

    @Test fun `node allocations keep reconnecting jobs active while desired to run`() {
        fun view(job: String, client: String?, desired: String?) = CapacityObservation.AllocationView("a-$job", job, client, desired)
        val active = CapacityObservation.activeJobs(listOf(view("running", "running", "run"), view("pending", "pending", "run"),
            view("stopping", "running", "stop"), view("complete", "complete", "run"), view("reconnecting", "unknown", "run"),
            view("disconnected-stop", "unknown", "stop"), view("legacy", "running", null)))
        assertEquals(setOf("running", "pending", "reconnecting"), active)
    }

    @Test fun `unchanged historical nodes do not require full reads on every refresh`() {
        sample(listOf(CapacityInstance("vm", pool.id)))
        control.full = buildJsonObject {
            put("ID", "node"); put("NodeClass", pool.nodeClass); put("ModifyIndex", 1); put("Status", "ready")
            putJsonObject("Meta") { put("lab_capacity_id", "vm") }
        }
        val c = collector()
        repeat(3) { c.collect() }
        assertEquals(1, control.nodeReads)
        control.full = JsonObject(control.full!! + mapOf("ModifyIndex" to JsonPrimitive(2), "Status" to JsonPrimitive("down")))
        c.collect()
        assertEquals(2, control.nodeReads)
        assertEquals(CapacityNodeState.UNAVAILABLE, c.snapshot().nodes.single().state)
        sample(); c.collect()
        assertTrue(c.snapshot().nodes.isEmpty())
        assertEquals(2, control.nodeReads)
        sample(listOf(CapacityInstance("vm", pool.id))); c.collect()
        assertEquals(3, control.nodeReads, "removed nodes must not leave a stale identity cache")
    }

    @Test fun `provider freshness volume health and monotonic sample expiry gate all growth metrics`() {
        sample(); val c = collector(); c.collect()
        assertTrue(c.metrics().contains("lab_capacity_desired_nodes{pool=\"general\"} 0"))
        assertTrue(c.authorized(token)); assertFalse(c.authorized("worker-secret"))
        at += 3_600_000 // Wall-clock changes never rejuvenate a cached sample.
        nanos += 31_000_000_000
        assertFailsWith<IllegalStateException> { c.snapshot() }
        assertFailsWith<IllegalArgumentException> { c.collect() }
        sample(); c.collect(); writable = false
        assertFailsWith<IllegalStateException> { c.snapshot() }
        assertFailsWith<IllegalStateException> { c.collect() }
    }
    @Test fun `cloud grants sign the exact portable payload and cannot outlive a fresh sample`() {
        sample(); val c = collector(); c.collect()
        val grant = c.grant(pool.id)
        val raw = java.util.Base64.getUrlDecoder().decode(grant.payload)
        val payload = Json.parseToJsonElement(raw.toString(Charsets.UTF_8)).jsonObject
        assertEquals(at, payload.getValue("issuedAt").jsonPrimitive.long)
        assertEquals(pool.maxNodes, payload.getValue("maxNodes").jsonPrimitive.int)
        assertEquals(0, payload.getValue("desired").jsonPrimitive.int)
        // The provider side's own verifier accepts the grant as the coordinator issued it, and only it.
        assertEquals("${pool.id} 0", providerVerify(grant, pool.id, pool.maxNodes, at))
        assertEquals("invalid capacity signature", providerVerify(grant.copy(signature = "0".repeat(64)), pool.id, pool.maxNodes, at))
        assertEquals("capacity grant expired", providerVerify(grant, pool.id, pool.maxNodes, at + CapacityWire.FRESH_MS + 1))
        assertFailsWith<IllegalArgumentException> { c.grant("unknown") }
        nanos += 31_000_000_000
        assertFailsWith<IllegalStateException> { c.grant(pool.id) }
    }
    @Test fun `booting capacity is preserved and unknown allocations consume a conservative node budget`() {
        store.capacityLeases.request(pool.id, 1, 60000, at)
        sample(listOf(CapacityInstance("vm", pool.id)))
        val c = collector(); c.collect()
        assertEquals(CapacityNodeState.BOOTING, c.snapshot().nodes.single().state)
        assertEquals(1, c.snapshot().decision.desired[pool.id])
        control.full = buildJsonObject { put("ID", "node"); put("NodeClass", pool.nodeClass); put("Status", "ready"); put("SchedulingEligibility", "eligible"); putJsonObject("Meta") { put("lab_capacity_id", "vm") } }
        control.allocations = listOf(buildJsonObject { put("ID", "other"); put("JobID", "other-job"); put("ClientStatus", "running") })
        c.collect()
        assertEquals(pool.cpuMillis, c.snapshot().nodes.single().reservations.single().budget.cpuMillis)
        assertEquals(pool.availableMemoryMiB, c.snapshot().nodes.single().reservations.single().budget.memoryMiB)
    }
    @Test fun `a pool the scaler never resizes is reported and its service asked to restart until the provider follows`() {
        val restart = root.resolve("scaler-restart")
        val c = CapacityCollector(settings, listOf(inventory), tokenFile, state, store, control, { writable }, setOf("local"), { at }, { nanos },
            scalerRestartFile = restart)
        fun pass(instances: List<CapacityInstance> = emptyList()) { sample(instances); c.collect() }
        store.capacityLeases.request(pool.id, 1, 3_600_000, at)
        pass()
        assertEquals(1, c.snapshot().decision.desired[pool.id])
        at += ScalerWatch.GROW_MS - 1; pass()
        assertTrue(c.snapshot().failures.isEmpty() && !Files.exists(restart), "the scaler has a few minutes to apply a size")
        at += 1; pass()
        assertEquals("the scaler has not requested the desired nodes for 180 s", c.snapshot().failures[pool.id])
        assertTrue(c.snapshot().healthy, "the stall holds no growth: the desired size stays published for the restarted scaler")
        assertEquals(1, c.snapshot().decision.desired[pool.id])
        assertTrue(Files.exists(restart))
        // The service consumed the request; the stall is not answered with a second restart at once.
        Files.delete(restart)
        at += ScalerWatch.RESTART_EVERY_MS - 1; pass()
        assertFalse(Files.exists(restart))
        at += 1; pass()
        assertTrue(Files.exists(restart), "a restart that did not help is asked for again")
        Files.delete(restart)
        // The restarted scaler raised the provider's target: the launch it is filling ends the stall.
        at += 10_000; pass(listOf(CapacityInstance("booting-0", pool.id)))
        assertTrue(c.snapshot().failures.isEmpty(), c.snapshot().failures.toString())
        at += ScalerWatch.RESTART_EVERY_MS; pass(listOf(CapacityInstance("booting-0", pool.id)))
        assertFalse(Files.exists(restart))
    }
    @Test fun `a stalled scaler is only reported when no restart file is configured`() {
        val c = collector()
        store.capacityLeases.request(pool.id, 1, 3_600_000, at)
        sample(); c.collect()
        at += ScalerWatch.GROW_MS; sample(); c.collect()
        assertEquals(setOf(pool.id), c.snapshot().failures.keys)
        assertEquals(1, c.snapshot().decision.desired[pool.id])
    }
    @Test fun `manual capacity survives a coordinator restart and expires without changing pool purchasing`() {
        sample(); val lease = store.capacityLeases.request(pool.id, 2, 60000, at)
        collector().collect()
        assertEquals(2, collector().also { it.collect() }.snapshot().decision.desired[pool.id])
        assertEquals(lease, Store(root.resolve("lab.db")).capacityLeases.active(at).single())
        at += 60000; sample(); val c = collector(); c.collect()
        assertEquals(0, c.snapshot().decision.desired[pool.id]); assertTrue(store.capacityLeases.active(at).isEmpty())
    }
    @Test fun `registered down draining and ineligible clients are never reported as booting capacity`() {
        sample(listOf(CapacityInstance("vm", pool.id)))
        fun node(status: String, eligible: Boolean = true, drain: Boolean = false) = buildJsonObject {
            put("ID", "node"); put("NodeClass", pool.nodeClass); put("Status", status)
            put("SchedulingEligibility", if (eligible) "eligible" else "ineligible"); put("Drain", drain)
            putJsonObject("Meta") { put("lab_capacity_id", "vm") }
        }
        val c = collector()
        for ((node, expected) in listOf(
            node("down") to CapacityNodeState.UNAVAILABLE,
            node("ready", eligible = false) to CapacityNodeState.UNAVAILABLE,
            node("ready", drain = true) to CapacityNodeState.DRAINING,
            node("ready") to CapacityNodeState.READY,
        )) {
            control.full = node
            c.collect()
            assertEquals(expected, c.snapshot().nodes.single().state)
            assertEquals(1, c.snapshot().decision.desired[pool.id], "provider-owned instances remain counted against quota")
        }
    }
    @Test fun `worker listener exposes only authenticated read only capacity diagnostics`() = testApplication {
        sample(); val c = collector(); c.collect()
        val artifacts = LocalArtifactStore(root.resolve("artifacts"))
        val backend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        application { workerApi(store, backend, artifacts) { true }; capacityApi(c) { ResultJournal.Status(1, 16384, 134217728, null, 5000) } }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/capacity/journal") { bearerAuth("worker-secret") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/capacity/journal") { bearerAuth(token) }.status)
        assertContains(client.get("/capacity/metrics") { bearerAuth(token) }.bodyAsText(), "lab_result_journal_pending_batches 1")
        assertEquals(HttpStatusCode.Unauthorized, client.get("/capacity/snapshot").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/capacity/snapshot") { bearerAuth("worker-secret") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/capacity/snapshot") { bearerAuth(token) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/capacity/api/v1/query") { bearerAuth(token); parameter("query", "lab_capacity_desired_nodes{pool=\"general\"}") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/capacity/api/v1/query") { bearerAuth(token); parameter("query", "arbitrary_promql") }.status)
        assertEquals(HttpStatusCode.NotFound, client.post("/capacity/leases") { bearerAuth(token) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/capacity/grant/general").status)
        assertEquals(HttpStatusCode.OK, client.get("/capacity/grant/general") { bearerAuth(token) }.status)
        nanos += 31_000_000_000
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/capacity/grant/general") { bearerAuth(token) }.status)
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/capacity/metrics") { bearerAuth(token) }.status)
    }

    @Test fun `host bootstrap tokens are issued only on authenticated capacity API and redeemed once on worker API`() = testApplication {
        sample(); val c = collector(); c.collect()
        val secretFile = root.resolve("host-bootstrap.json")
        val secretJson = """{"ca":"-----BEGIN CERTIFICATE-----\nCA","certificate":"-----BEGIN CERTIFICATE-----\nCERT","privateKey":"-----BEGIN PRIVATE KEY-----\nKEY"}"""
        Files.writeString(secretFile, secretJson)
        val bootstrapTokens = HostBootstrapTokens(secretFile)
        val artifacts = LocalArtifactStore(root.resolve("artifacts"))
        val backend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        application {
            workerApi(store, backend, artifacts, bootstrapTokens = bootstrapTokens) { true }
            capacityApi(c, bootstrapTokens = bootstrapTokens)
        }
        // Unauthenticated or wrong token cannot mint bootstrap tokens.
        assertEquals(HttpStatusCode.Unauthorized, client.post("/capacity/bootstrap-tokens") {
            setBody("""{"pool":"general"}""")
        }.status)
        // Unknown pool is rejected.
        assertEquals(HttpStatusCode.BadRequest, client.post("/capacity/bootstrap-tokens") {
            bearerAuth(token); setBody("""{"pool":"unknown-pool"}""")
        }.status)
        // Valid pool mints a single-use token.
        val issued = client.post("/capacity/bootstrap-tokens") {
            bearerAuth(token); setBody("""{"pool":"general","ttlSeconds":300}""")
        }
        assertEquals(HttpStatusCode.OK, issued.status)
        val oneTimeToken = Json.parseToJsonElement(issued.bodyAsText()).jsonObject.getValue("token").jsonPrimitive.content

        // First redemption on /worker/v1/host-bootstrap returns the PEM secret JSON with no-store.
        val first = client.post("/worker/v1/host-bootstrap") { bearerAuth(oneTimeToken) }
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals("no-store", first.headers[HttpHeaders.CacheControl])
        assertEquals(secretJson, first.bodyAsText())

        // Second redemption with the same token is rejected.
        assertEquals(HttpStatusCode.Unauthorized, client.post("/worker/v1/host-bootstrap") { bearerAuth(oneTimeToken) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/worker/v1/host-bootstrap").status)
    }

    @Test fun `leases survive pool changes without blocking collection or exceeding the new limit`() {
        val retired = store.capacityLeases.request("retired", 1, 60_000, at)
        val existing = store.capacityLeases.request(pool.id, 3, 60_000, at)
        val limited = settings.copy(pools = listOf(pool.copy(maxNodes = 2)))
        val c = CapacityCollector(limited, listOf(inventory), tokenFile, state, store, control, { true }, setOf("local"), { at }, { nanos })
        sample(); c.collect()
        assertEquals(mapOf(pool.id to 2), c.snapshot().decision.desired)
        assertEquals(setOf(retired, existing), store.capacityLeases.active(at).toSet())
    }

    @Test fun `a stale target and its terminating instances still spend the shared quota`() {
        val grouped = pool.copy(quotaGroup = "gcp")
        val other = pool.copy(id = "other", nodeClass = "other", quotaGroup = "gcp")
        val otherInventory = root.resolve("other-inventory.json")
        val c = CapacityCollector(CapacitySettings(listOf(grouped, other), quotaGroups = mapOf("gcp" to 64)), listOf(inventory, otherInventory), tokenFile, state,
            store, control, { true }, setOf("local"), { at }, { nanos })
        sample()
        Files.writeString(otherInventory, Json.encodeToString(CapacityInventory(at, setOf(other.id), listOf(
            CapacityInstance("boot", other.id), CapacityInstance("leaving", other.id, draining = true, countedInTarget = false),
        ))))
        val lease = store.capacityLeases.request(other.id, 2, 3_600_000, at)
        c.collect()
        assertEquals(2, c.snapshot().decision.desired[other.id])
        store.capacityLeases.release(lease.id)
        at += 60_000
        store.capacityLeases.request(pool.id, 4, 3_600_000, at)
        sample(); c.collect()
        // Two held nodes (one still unobserved) plus one terminating leave room for just one fresh node.
        assertEquals(mapOf(pool.id to 1, other.id to 2), c.snapshot().decision.desired)
        Files.writeString(otherInventory, Json.encodeToString(CapacityInventory(at, setOf(other.id), emptyList())))
        c.collect()
        assertEquals(mapOf(pool.id to 4, other.id to 0), c.snapshot().decision.desired)
    }

    @Test fun `a stale provider holds its pools while a fresh one is still decided`() {
        val other = CapacityPool("arm", "arm", 16, 65536, 4, setOf("arch:arm64", "simd:neon"), sustainedMs = 0)
        val armInventory = root.resolve("arm-inventory.json")
        fun armSample(instances: List<CapacityInstance>) =
            Files.writeString(armInventory, Json.encodeToString(CapacityInventory(at, setOf(other.id), instances)))
        val c = CapacityCollector(CapacitySettings(listOf(pool, other)), listOf(inventory, armInventory), tokenFile, state, store, control,
            { writable }, setOf("local"), { at }, { nanos })
        sample(); armSample(listOf(CapacityInstance("a1", other.id), CapacityInstance("a2", other.id)))
        val lease = store.capacityLeases.request(other.id, 2, 3_600_000, at)
        c.collect()
        assertEquals(2, c.snapshot().decision.desired.getValue(other.id))
        // The arm provider stops reporting and nothing asks for its nodes any more: a fresh decision would drop them,
        // but its pool keeps its two nodes while the general pool is still decided.
        store.capacityLeases.release(lease.id)
        at += 60_000; nanos += 60_000_000_000
        sample()
        c.collect()
        val snapshot = c.snapshot()
        assertEquals(0, snapshot.decision.desired.getValue(pool.id))
        assertEquals(2, snapshot.decision.desired.getValue(other.id))
        assertTrue(snapshot.failures.getValue(other.id).startsWith("inventory stale"), snapshot.failures.toString())
        // Every provider stale: nothing is decided.
        at += 60_000; nanos += 60_000_000_000
        assertFailsWith<IllegalArgumentException> { c.collect() }
    }

    @Test fun `a stale pool reserves its quotaGroup without starving another group`() {
        val gcpA = CapacityPool("gcp-a", "gcp-a", 8, 32768, 4, setOf("arch:x86_64"), sustainedMs = 0, quotaGroup = "gcp")
        val gcpB = CapacityPool("gcp-b", "gcp-b", 8, 32768, 4, setOf("arch:arm64", "simd:neon"), sustainedMs = 0, quotaGroup = "gcp")
        val hetzner = CapacityPool("hetzner-a", "hetzner-a", 8, 32768, 4, setOf("arch:x86_64"), sustainedMs = 0, quotaGroup = "hetzner")
        val multi = CapacitySettings(listOf(gcpA, gcpB, hetzner), quotaGroups = mapOf("gcp" to 16, "hetzner" to 32))
        val gcpAInv = root.resolve("gcp-a.json")
        val gcpBInv = root.resolve("gcp-b.json")
        val hetznerInv = root.resolve("hetzner.json")
        fun write(path: java.nio.file.Path, poolId: String, instances: List<CapacityInstance> = emptyList()) =
            Files.writeString(path, Json.encodeToString(CapacityInventory(at, setOf(poolId), instances)))
        val c = CapacityCollector(multi, listOf(gcpAInv, gcpBInv, hetznerInv), tokenFile, state, store, control,
            { true }, setOf("local"), { at }, { nanos })
        write(gcpAInv, gcpA.id, listOf(CapacityInstance("g1", gcpA.id)))
        write(gcpBInv, gcpB.id)
        write(hetznerInv, hetzner.id)
        val leaseA = store.capacityLeases.request(gcpA.id, 1, 3_600_000, at)
        c.collect()
        assertEquals(1, c.snapshot().decision.desired[gcpA.id])
        store.capacityLeases.release(leaseA.id)
        // gcp-a goes stale while holding 1 node (8 vCPU); fresh gcp-b asks for 2 nodes (16 vCPU) and hetzner asks for 4 (32 vCPU).
        at += 60_000; nanos += 60_000_000_000
        write(gcpBInv, gcpB.id)
        write(hetznerInv, hetzner.id)
        store.capacityLeases.request(gcpB.id, 2, 3_600_000, at)
        store.capacityLeases.request(hetzner.id, 4, 3_600_000, at)
        c.collect()
        // gcp-a holds 8 vCPU of gcp's 16 vCPU limit, so gcp-b gets only 1 node (8 vCPU) while hetzner still gets all 4 (32 vCPU).
        assertEquals(mapOf(gcpA.id to 1, gcpB.id to 1, hetzner.id to 4), c.snapshot().decision.desired)
        // Both provider groups are now at their ceilings (gcp 16/16, hetzner 32/32), so every pool is quota-limited.
        assertEquals(setOf(gcpA.id, gcpB.id, hetzner.id), c.snapshot().quotaLimitedPools)

        // With hetzner requesting only 2 nodes (16/32 vCPUs), gcp is still full (16/16) while hetzner has headroom.
        store.capacityLeases.active(at).filter { it.pool == hetzner.id }.forEach { store.capacityLeases.release(it.id) }
        store.capacityLeases.request(hetzner.id, 2, 3_600_000, at)
        c.collect()
        assertEquals(mapOf(gcpA.id to 1, gcpB.id to 1, hetzner.id to 2), c.snapshot().decision.desired)
        assertEquals(setOf(gcpA.id, gcpB.id), c.snapshot().quotaLimitedPools)
    }

    @Test fun `observeNodes propagates instance launchedAt to hold billing-increment nodes warm until rollover`() {
        val hourly = pool.copy(idleMs = 60_000, billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000)
        val launchedAt = 1_000_000L
        val atMidHour = launchedAt + 1_200_000L
        val (nodes, idle) = CapacityObservation.observeNodes(
            instances = listOf(CapacityInstance("hetzner/42", hourly.id, launchedAt = launchedAt)),
            pools = mapOf(hourly.id to hourly),
            byInstance = mapOf((hourly.nodeClass to "hetzner/42") to CapacityObservation.NodeView("n-42", "ready", eligible = true, draining = false)),
            allocations = { emptyList() },
            sessions = emptyMap(),
            idleSince = mapOf("${hourly.id}:hetzner/42" to launchedAt + 600_000L),
            at = atMidHour,
        )
        assertEquals(launchedAt, nodes.single().launchedAt)
        assertEquals(launchedAt + 600_000L, idle["${hourly.id}:hetzner/42"])
        val settings = CapacitySettings(listOf(hourly))
        assertEquals(1, CapacityPolicy.evaluate(settings, nodes, emptyList(), at = atMidHour).desired[hourly.id])
        assertEquals(0, CapacityPolicy.evaluate(settings, nodes, emptyList(), at = launchedAt + 3_300_000L).desired[hourly.id])
    }

    @Test fun `authorized startup replacement is not a Spot reclaim`() {
        at = 4_000_000
        val instance = CapacityInstance("i-overdue", pool.id, launchedAt = at - CapacityStartup.GRACE_MS)
        store.capacityLeases.request(pool.id, 1, 60_000, at)
        sample(listOf(instance))
        val collector = collector()
        collector.collect()
        assertEquals(1, collector.snapshot().decision.desired[pool.id])
        assertEquals(CapacityNodeState.REPLACING, collector.snapshot().nodes.single().state)
        val grant = collector.grant(pool.id)
        val payload = Json.parseToJsonElement(java.util.Base64.getUrlDecoder().decode(grant.payload).toString(Charsets.UTF_8)).jsonObject
        assertEquals(instance.id, payload.getValue("startupRetirements").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content)
        at += 10_000
        sample(listOf(CapacityInstance("replacement", pool.id, launchedAt = at)))
        collector.collect()
        assertTrue(collector.snapshot().spotShortages.isEmpty(), "startup retirement reported as a Spot shortage")
    }

    @Test fun `idleUnqueuedMs retires empty Linux pool when only active job has Mac-pinned accepted preparation`() {
        val quick = pool.copy(idleMs = 300_000, idleUnqueuedMs = 60_000)
        val settings = CapacitySettings(listOf(quick))
        val spec = ExperimentSpec("mac-prepared", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val jobId = store.create(spec.name, "main", emptyList(), experiment = spec)
        val sha = "a".repeat(40)
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("f", "c".repeat(64), 1)),
            Repositories.DEFAULT, sha, "mac", "arm64", "jdk25")
        val arm = PlannedArm(Arm("base", emptyMap()), sha)
        val manifest = WorkManifest("prep-1", "release", spec, listOf(arm), emptyList(), listOf(bundle),
            ResourceBudget(2000, 4096), preparationTimeoutSec = 600)
        val template = NomadBatchJob("lab-$jobId-prepare-prep-1-1", NomadPlatform.MAC, "native",
            NomadCpuCapacity(8000, 8), ResourceBudget(2000, 4096), listOf("/releases/r/bin/eignex-lab", "worker"))
        val token = ExecutionStore.token()
        store.execution.createSession("prep-1", jobId, ExecutionClass.PREPARE, "release", ResourceBudget(2000, 4096),
            token, template.render().toString(), manifest = Json.encodeToString(manifest))
        store.execution.bind("prep-1", token, "alloc-prep-1", "native-node", "release")
        val claim = store.execution.claim("prep-1", token, "alloc-prep-1")!!
        val plan = com.eignex.lab.bench.BenchPlan(listOf(
            com.eignex.lab.bench.BenchCase("c1", resources = com.eignex.lab.bench.BenchResources(1, 1024, 60, setOf("platform:mac", "arch:arm64"))),
        ))
        val prepResult = PreparationResult(listOf(listOf(BenchRuns.problem(plan.cases.single()))), listOf(bundle),
            artifacts = mapOf("preparation/$sha.zip" to bundle.sha256), benchPlan = plan,
            benchDescriptor = com.eignex.lab.bench.BenchDescriptor("d", "d"), armPlans = mapOf("base" to plan))
        store.execution.phase(claim.owner, "preparing")
        store.execution.phase(claim.owner, "uploading")
        store.execution.commit(claim.owner, IterationResult(emptyList(), prepResult.artifacts, preparation = prepResult))

        control.full = buildJsonObject {
            put("ID", "ready-linux"); put("NodeClass", quick.nodeClass); put("Status", "ready"); put("ModifyIndex", 1)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "i-linux") }
        }
        val collector = CapacityCollector(settings, listOf(inventory), tokenFile, state, store, control,
            { true }, setOf("local"), { at }, { nanos })
        sample(listOf(CapacityInstance("i-linux", quick.id)))
        collector.collect()
        assertEquals(1, collector.snapshot().decision.desired[quick.id])
        // After 60s (idleUnqueuedMs, well below 300s idleMs), the Linux node retires because the only active job requires platform:mac.
        at += 60_000; nanos += 60_000_000_000
        sample(listOf(CapacityInstance("i-linux", quick.id)))
        collector.collect()
        assertEquals(0, collector.snapshot().decision.desired[quick.id])
    }

    @Test fun `idleUnqueuedMs keeps empty Linux pool when Mac-pinned auto bench job has Linux source bundles`() {
        val quick = pool.copy(idleMs = 300_000, idleUnqueuedMs = 60_000)
        val settings = CapacitySettings(listOf(quick))
        val spec = ExperimentSpec("mac-prepared-portable", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val jobId = store.create(spec.name, "main", emptyList(), experiment = spec)
        val sha = "a".repeat(40)
        val macBundle = WorkerBundle("b".repeat(64), listOf(InputFile("f", "c".repeat(64), 1)),
            Repositories.DEFAULT, sha, "mac", "arm64", "jdk25")
        val linuxSource = WorkerBundle("d".repeat(64), listOf(InputFile("f", "e".repeat(64), 1)),
            Repositories.DEFAULT, sha, "linux", "amd64", "jdk25", build = WorkerBuild(benchManifest = "bench.json"))
        val arm = PlannedArm(Arm("base", emptyMap()), sha)
        val manifest = WorkManifest("prep-1", "release", spec, listOf(arm), emptyList(), listOf(macBundle, linuxSource),
            ResourceBudget(2000, 4096), preparationTimeoutSec = 600)
        val template = NomadBatchJob("lab-$jobId-prepare-prep-1-1", NomadPlatform.MAC, "native",
            NomadCpuCapacity(8000, 8), ResourceBudget(2000, 4096), listOf("/releases/r/bin/eignex-lab", "worker"))
        val token = ExecutionStore.token()
        store.execution.createSession("prep-1", jobId, ExecutionClass.PREPARE, "release", ResourceBudget(2000, 4096),
            token, template.render().toString(), manifest = Json.encodeToString(manifest))
        store.execution.bind("prep-1", token, "alloc-prep-1", "native-node", "release")
        val claim = store.execution.claim("prep-1", token, "alloc-prep-1")!!
        val plan = com.eignex.lab.bench.BenchPlan(listOf(
            com.eignex.lab.bench.BenchCase("c1", resources = com.eignex.lab.bench.BenchResources(1, 1024, 60, setOf("platform:mac", "arch:arm64"))),
        ))
        val prepResult = PreparationResult(listOf(listOf(BenchRuns.problem(plan.cases.single()))), listOf(macBundle),
            artifacts = mapOf("preparation/$sha.zip" to macBundle.sha256), benchPlan = plan,
            benchDescriptor = com.eignex.lab.bench.BenchDescriptor("d", "d"), armPlans = mapOf("base" to plan))
        store.execution.phase(claim.owner, "preparing")
        store.execution.phase(claim.owner, "uploading")
        store.execution.commit(claim.owner, IterationResult(emptyList(), prepResult.artifacts, preparation = prepResult))

        control.full = buildJsonObject {
            put("ID", "ready-linux"); put("NodeClass", quick.nodeClass); put("Status", "ready"); put("ModifyIndex", 1)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "i-linux") }
        }
        val collector = CapacityCollector(settings, listOf(inventory), tokenFile, state, store, control,
            { true }, setOf("local"), { at }, { nanos })
        sample(listOf(CapacityInstance("i-linux", quick.id)))
        collector.collect()
        assertEquals(1, collector.snapshot().decision.desired[quick.id])
        // After 60s (idleUnqueuedMs), Linux node stays alive because the job can supplementally prepare on Linux.
        at += 60_000; nanos += 60_000_000_000
        sample(listOf(CapacityInstance("i-linux", quick.id)))
        collector.collect()
        assertEquals(1, collector.snapshot().decision.desired[quick.id])
    }

    @Test fun `duplicate Nomad nodes for a recreated instance pick the highest CreateIndex over stale disconnected or down records`() {
        val capacityId = "projects/test/zones/europe-north1-a/instances/lab-gcp-sve2-spot-7c36"
        val readyNode = buildJsonObject {
            put("ID", "node-live"); put("NodeClass", pool.nodeClass); put("Status", "ready")
            put("SchedulingEligibility", "eligible"); put("CreateIndex", 1289473); put("ModifyIndex", 1289506)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, capacityId) }
        }
        val disconnectedNode = buildJsonObject {
            put("ID", "node-old-disconnected"); put("NodeClass", pool.nodeClass); put("Status", "disconnected")
            put("SchedulingEligibility", "ineligible"); put("CreateIndex", 1287381); put("ModifyIndex", 1290063)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, capacityId) }
        }
        val downNode = buildJsonObject {
            put("ID", "node-oldest-down"); put("NodeClass", pool.nodeClass); put("Status", "down")
            put("SchedulingEligibility", "ineligible"); put("CreateIndex", 1285000); put("ModifyIndex", 1286000)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, capacityId) }
        }
        // Nomad returns newest-first, so stale down/disconnected records appear after the live node.
        val multiControl = object : ClusterNodes {
            val all = listOf(readyNode, disconnectedNode, downNode)
            override fun nodes() = all
            override fun node(id: String) = all.firstOrNull { it.getValue("ID").jsonPrimitive.content == id }
            override fun nodeAllocations(id: String) = emptyList<JsonObject>()
            override fun hasActiveAllocation(job: String) = false
        }
        val settings = CapacitySettings(listOf(pool))
        Files.writeString(inventory, Json.encodeToString(CapacityInventory(at, setOf(pool.id), listOf(CapacityInstance(capacityId, pool.id)))))
        val collector = CapacityCollector(settings, listOf(inventory), tokenFile, state, store, multiControl, { true }, setOf("local"), { at }, { nanos })
        collector.collect()
        val observed = collector.snapshot().nodes.single()
        assertEquals(CapacityNodeState.READY, observed.state)
        assertNotNull(observed.emptySince, "ready empty node must track idle retirement")
    }

    @Test fun `a stale provider inventory preserves idleSince instead of resetting idle timers`() {
        val otherPool = pool.copy(id = "other-spot", nodeClass = "other-class")
        val otherInventory = root.resolve("other-inventory.json")
        val settings = CapacitySettings(listOf(pool, otherPool))
        val nodeA = buildJsonObject {
            put("ID", "node-a"); put("NodeClass", pool.nodeClass); put("Status", "ready"); put("ModifyIndex", 1)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "i-a") }
        }
        val nodeB = buildJsonObject {
            put("ID", "node-b"); put("NodeClass", otherPool.nodeClass); put("Status", "ready"); put("ModifyIndex", 1)
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "i-b") }
        }
        val multiControl = object : ClusterNodes {
            val all = listOf(nodeA, nodeB)
            override fun nodes() = all
            override fun node(id: String) = all.firstOrNull { it.getValue("ID").jsonPrimitive.content == id }
            override fun nodeAllocations(id: String) = emptyList<JsonObject>()
            override fun hasActiveAllocation(job: String) = false
        }
        val collector = CapacityCollector(settings, listOf(inventory, otherInventory), tokenFile, state, store,
            multiControl, { true }, setOf("local"), { at }, { nanos })
        val startedIdleAt = at
        Files.writeString(inventory, Json.encodeToString(CapacityInventory(at, setOf(pool.id), emptyList())))
        Files.writeString(otherInventory, Json.encodeToString(CapacityInventory(at, setOf(otherPool.id), listOf(CapacityInstance("i-b", otherPool.id)))))
        collector.collect()
        assertEquals(startedIdleAt, collector.snapshot().nodes.single().emptySince)
        assertEquals(1, collector.snapshot().decision.desired[otherPool.id])

        // Provider B goes transiently stale while provider A remains fresh.
        at += 120_000; nanos += 120_000_000_000
        Files.writeString(inventory, Json.encodeToString(CapacityInventory(at, setOf(pool.id), emptyList())))
        collector.collect()
        assertEquals(1, collector.snapshot().decision.desired[otherPool.id])

        // When provider B recovers at 300s, i-b keeps its original emptySince and retires immediately instead of resetting to 0.
        at += 180_000; nanos += 180_000_000_000
        Files.writeString(inventory, Json.encodeToString(CapacityInventory(at, setOf(pool.id), emptyList())))
        Files.writeString(otherInventory, Json.encodeToString(CapacityInventory(at, setOf(otherPool.id), listOf(CapacityInstance("i-b", otherPool.id)))))
        collector.collect()
        assertEquals(startedIdleAt, collector.snapshot().nodes.single().emptySince)
        assertEquals(0, collector.snapshot().decision.desired[otherPool.id])
    }
}
