package com.eignex.lab

import com.eignex.lab.capacity.*
import com.eignex.lab.cloud.CapacityGrants
import com.eignex.lab.cloud.CapacityRejected
import com.eignex.lab.cloud.ProviderError
import com.eignex.lab.cloud.gcp.GcpCloud
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.*

class GcpCapacityAdapterTest {
    private val root = testDir("gcp-adapter").also { Files.writeString(it.resolve("key"), "fixture-key-".repeat(4)) }
    private val inventoryFile = root.resolve("gcp-inventory.json")
    private val config = Json.parseToJsonElement("""{
        "PROJECT": "lab-gcp",
        "serviceAccount": "adapter@lab-gcp.iam.gserviceaccount.com",
        "inventoryFile": "$inventoryFile",
        "capacityTokenFile": "${root.resolve("key")}",
        "coordinator": "http://coordinator",
        "pools": [
            {"POOL": "gcp-general-spot", "ZONE": "europe-north1-a", "GROUP": "mig-general", "OWNERSHIP": "eignex-lab:lab:gcp-general-spot", "BUCKET": "b-general", "renewUrl": "https://renew-general.run.app"},
            {"POOL": "gcp-avx2-spot", "ZONE": "europe-north1-b", "GROUP": "mig-avx2", "OWNERSHIP": "eignex-lab:lab:gcp-avx2-spot", "BUCKET": "b-avx2", "renewUrl": "https://renew-avx2.run.app"}
        ]
    }""").jsonObject
    private val invoked = ConcurrentLinkedQueue<String>()
    private val emptyGrant: (String, String) -> JsonElement = { _, _ -> JsonObject(emptyMap()) }

    private class FakeCloud(
        var target: Int,
        var items: String,
        override val config: Map<String, String> = mapOf("POOL" to "gcp-general-spot"),
    ) : GcpCloud {
        override fun owned() = Json.parseToJsonElement("""{"targetSize": $target}""").jsonObject
        override fun managedInstances() = Json.parseToJsonElement(items).jsonArray.map { it.jsonObject }
        override fun signingKey() = error("unused")
        override fun writeLease(until: Long) = error("unused")
        override fun readLease() = error("unused")
        override fun renewIam(until: Long) = error("unused")
        override fun close() = error("unused")
    }

    private fun observation(pool: JsonObject, at: Long = 123) = buildJsonObject {
        val name = pool.getValue("POOL").jsonPrimitive.content
        put("observedAt", at)
        put("pools", Json.parseToJsonElement("""["$name"]"""))
        put("instances", Json.parseToJsonElement("""[{"id": "projects/p/zones/z/instances/$name", "pool": "$name"}]"""))
        put("failures", JsonObject(emptyMap()))
    }

    private fun signed(pool: String, desired: Int = 0, at: Long = System.currentTimeMillis()) = CapacityGrants.sign(
        buildJsonObject {
            put("schemaVersion", 1); put("pool", pool); put("maxNodes", 4); put("desired", desired); put("issuedAt", at)
        }.toString().toByteArray(),
        "fixture-key-".repeat(4),
    )

    @Test fun `fleet definitions inherit shared fields and reject duplicate pools or groups`() {
        val pools = GcpCapacityAdapter.definitions(config)
        assertEquals(listOf("gcp-general-spot", "gcp-avx2-spot"), pools.map { it.getValue("POOL").jsonPrimitive.content })
        assertTrue(pools.all { it.getValue("PROJECT").jsonPrimitive.content == "lab-gcp" && "pools" !in it })

        val duplicateGroup = Json.parseToJsonElement("""{"PROJECT": "p", "ZONE": "z", "pools": [
            {"POOL": "a", "GROUP": "same"}, {"POOL": "b", "GROUP": "same"}
        ]}""").jsonObject
        assertEquals("configure distinct pools and groups", assertFailsWith<CapacityRejected> {
            GcpCapacityAdapter.definitions(duplicateGroup)
        }.message)

        val contract = root.resolve("contract.json")
        Files.writeString(contract, """{"schemaVersion": 1, "pools": [
            {"id": "gcp-general-spot", "maxNodes": 4}, {"id": "gcp-avx2-spot", "maxNodes": 8}
        ]}""")
        val withContract = Json.parseToJsonElement("""{
            "PROJECT": "p", "ZONE": "z", "contract": "$contract",
            "pools": [{"POOL": "gcp-general-spot", "GROUP": "g1", "MAX_NODES": 4}, {"POOL": "gcp-avx2-spot", "GROUP": "g2", "MAX_NODES": "8"}]
        }""").jsonObject
        assertEquals(2, GcpCapacityAdapter.definitions(withContract).size)

        val mismatch = Json.parseToJsonElement("""{
            "PROJECT": "p", "ZONE": "z", "contract": "$contract",
            "pools": [{"POOL": "gcp-general-spot", "GROUP": "g1", "MAX_NODES": 6}]
        }""").jsonObject
        assertContains(assertFailsWith<CapacityRejected> { GcpCapacityAdapter.definitions(mismatch) }.message.orEmpty(), "maxNodes 6 here, 4 there")

        val single = Json.parseToJsonElement("""{"PROJECT": "p", "ZONE": "z", "GROUP": "g", "POOL": "general-spot"}""").jsonObject
        assertEquals(listOf(single), GcpCapacityAdapter.definitions(single))
    }

    @Test fun `fleet publication merges concurrently and withholds partial inventories on error`() {
        val barrier = CyclicBarrier(2)
        GcpCapacityAdapter.publish(config) { pool ->
            barrier.await(2, TimeUnit.SECONDS)
            observation(pool, at = 456)
        }
        val published = Json.parseToJsonElement(Files.readString(inventoryFile)).jsonObject
        assertEquals(456, published.getValue("observedAt").jsonPrimitive.long)
        assertEquals(listOf("gcp-general-spot", "gcp-avx2-spot"), published.getValue("pools").jsonArray.map { it.jsonPrimitive.content })

        Files.delete(inventoryFile)
        assertFailsWith<CapacityRejected> {
            GcpCapacityAdapter.publish(config) { pool ->
                if (pool.getValue("POOL").jsonPrimitive.content == "gcp-avx2-spot") throw CapacityRejected("pool group missing")
                observation(pool)
            }
        }
        assertFalse(Files.exists(inventoryFile))
    }

    @Test fun `verified zero demand skips idle GCP renewals but never active or unknown pools`() {
        val empty = GcpCapacityAdapter.GroupState(targetSize = 0, instanceCount = 0)
        val key = "fixture-key-".repeat(4)
        assertFalse(GcpCapacityAdapter.needsRenewal(empty, signed("gcp-general-spot"), key, "gcp-general-spot"))
        for (state in listOf(null, GcpCapacityAdapter.GroupState(1, 0), GcpCapacityAdapter.GroupState(0, 1))) {
            assertTrue(GcpCapacityAdapter.needsRenewal(state, signed("gcp-general-spot"), key, "gcp-general-spot"))
        }
        for (grant in listOf(signed("gcp-general-spot", desired = 1), signed("gcp-general-spot", at = 1000), signed("other"), JsonObject(emptyMap()))) {
            assertTrue(GcpCapacityAdapter.needsRenewal(empty, grant, key, "gcp-general-spot"))
        }

        val groups = mapOf("gcp-general-spot" to empty, "gcp-avx2-spot" to empty)
        GcpCapacityAdapter.renew(config, { pool, _ -> invoked += pool.getValue("POOL").jsonPrimitive.content },
            grant = { pool, _ -> signed(pool) }, groups = groups)
        assertTrue(invoked.isEmpty())

        GcpCapacityAdapter.renew(config, { pool, _ -> invoked += pool.getValue("POOL").jsonPrimitive.content },
            grant = { pool, _ -> signed(pool, if (pool == "gcp-avx2-spot") 1 else 0) }, groups = groups)
        assertEquals(listOf("gcp-avx2-spot"), invoked.toList())
    }

    @Test fun `independent renewals report bounded codes without starving other pools`() {
        val error = assertFailsWith<GcpCapacityAdapter.RenewalError> {
            GcpCapacityAdapter.renew(config, { pool, _ ->
                val name = pool.getValue("POOL").jsonPrimitive.content
                invoked += name
                if (name == "gcp-general-spot") throw ProviderError("secret body", 403)
            }, grant = emptyGrant)
        }
        assertEquals("capacity renewal held for gcp-general-spot=HTTP_403", error.message)
        assertEquals(setOf("gcp-general-spot", "gcp-avx2-spot"), invoked.toSet())
        assertTrue("secret" !in error.message!!)
    }

    @Test fun `Spot zone exhaustion maps to UnfulfillableCapacity while quota errors do not`() {
        val exhausted = """[{"name": "vm-1", "instance": "", "currentAction": "CREATING",
            "lastAttempt": {"errors": {"errors": [{"code": "ZONE_RESOURCE_POOL_EXHAUSTED_WITH_DETAILS", "message": "zone out of spot"}]}}}]"""
        val (first, state) = GcpCapacityAdapter.inventory(FakeCloud(1, exhausted), previousShortageAt = null) { 10_000 }
        assertEquals(GcpCapacityAdapter.GroupState(1, 1), state)
        assertEquals(CapacityError("UnfulfillableCapacity", 10_000),
            Json.decodeFromString<CapacityInventory>(first.toString()).capacityErrors["gcp-general-spot"])

        // Repeated observation keeps the original timestamp rather than extending the shortage window forever.
        val (second, _) = GcpCapacityAdapter.inventory(FakeCloud(1, exhausted), previousShortageAt = 10_000) { 60_000 }
        assertEquals(CapacityError("UnfulfillableCapacity", 10_000),
            Json.decodeFromString<CapacityInventory>(second.toString()).capacityErrors["gcp-general-spot"])

        // Scaling back to zero keeps the recent shortage timestamp until RETRY_SPOT_MS elapses.
        val (scaledZero, _) = GcpCapacityAdapter.inventory(FakeCloud(0, "[]"), previousShortageAt = 10_000) { 120_000 }
        assertEquals(CapacityError("UnfulfillableCapacity", 10_000),
            Json.decodeFromString<CapacityInventory>(scaledZero.toString()).capacityErrors["gcp-general-spot"])

        val (expired, _) = GcpCapacityAdapter.inventory(FakeCloud(0, "[]"), previousShortageAt = 10_000) { 10_000 + SpotFallback.RETRY_SPOT_MS + 1 }
        assertTrue(Json.decodeFromString<CapacityInventory>(expired.toString()).capacityErrors.isEmpty())

        // Quota errors stay in failures, never capacityErrors.
        val quota = """[{"name": "vm-1", "instance": "", "currentAction": "CREATING",
            "lastAttempt": {"errors": {"errors": [{"code": "QUOTA_EXCEEDED", "message": "CPUS quota exceeded"}]}}}]"""
        val (quotaInv, _) = GcpCapacityAdapter.inventory(FakeCloud(1, quota), previousShortageAt = null) { 20_000 }
        val decoded = Json.decodeFromString<CapacityInventory>(quotaInv.toString())
        assertTrue(decoded.capacityErrors.isEmpty())
        assertEquals("CPUS quota exceeded", decoded.failures["gcp-general-spot"])
    }

    @Test fun `the GCP fleet example is a valid adapter configuration`() {
        val example = Json.parseToJsonElement(Files.readString(repositoryFile("deploy/infra/gcp-fleet/adapter-fleet.example.json"))).jsonObject
        val pools = GcpCapacityAdapter.definitions(example)
        assertEquals(listOf("gcp-general-spot", "gcp-general-small-spot"), pools.map { it.getValue("POOL").jsonPrimitive.content })
    }

    @Test fun `the single-pool examples name that pool alike`() {
        fun load(path: String) = Json.parseToJsonElement(Files.readString(repositoryFile(path))).jsonObject
        fun ids(path: String, list: String, key: String) = load(path).getValue(list).jsonArray.map { it.jsonObject.getValue(key).jsonPrimitive.content }.toSet()
        val single = ids("deploy/nomad/capacity.example.json", "pools", "id")
        assertEquals(single, ids("deploy/nomad/autoscaler.example.json", "targets", "pool"))
        assertEquals(single, setOf(load("deploy/infra/gcp/adapter.example.json").getValue("POOL").jsonPrimitive.content))
        assertEquals(1, GcpCapacityAdapter.definitions(load("deploy/infra/gcp/adapter.example.json")).size)
    }
}
