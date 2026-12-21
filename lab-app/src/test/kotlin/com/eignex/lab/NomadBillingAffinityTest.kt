package com.eignex.lab

import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
import com.eignex.lab.nomad.*
import kotlinx.serialization.json.*
import kotlin.test.*

class NomadBillingAffinityTest {
    private val pool = CapacityPool(
        id = "hetzner-ccx33-hel1",
        nodeClass = "hetzner-linux-amd64-ccx33",
        vcpus = 8,
        memoryMiB = 32768,
        maxNodes = 3,
        tags = setOf("arch:x86_64", "simd:avx2"),
        idleMs = 60_000,
        billingIncrementMs = 3_600_000,
        billingRolloverBufferMs = 300_000,
    )

    private fun renderedJob(nodeClass: String = pool.nodeClass, platform: NomadPlatform = NomadPlatform.LINUX): JsonObject =
        NomadBatchJob(
            id = "lab-1-solve-s1-1",
            platform = platform,
            nodeClass = nodeClass,
            cpuCapacity = NomadCpuCapacity(14_000, 8),
            budget = ResourceBudget(2000, 4096),
            command = listOf("worker"),
            image = if (platform == NomadPlatform.LINUX) "registry/worker@sha256:" + "0".repeat(64) else null,
            datacenter = "lab",
        ).render()

    private fun snapshot(nodes: List<CapacityNode>, pools: List<CapacityPool> = listOf(pool), ageMs: Long = 1000L, healthy: Boolean = true) =
        CapacitySnapshot(
            generatedAt = 10_000_000L,
            ageMs = ageMs,
            decision = CapacityDecision(emptyMap(), emptyList(), emptyList(), emptyMap()),
            nodes = nodes,
            failures = emptyMap(),
            pools = pools,
            healthy = healthy,
        )

    @Test fun `adds soft negative affinities only for ready nodes in their billing retirement window`() {
        val now = 10_000_000L
        val nearA = CapacityNode("${pool.id}:hetzner/20", pool.id, CapacityNodeState.READY, launchedAt = now - 3_360_000L) // 4m left
        val nearB = CapacityNode("${pool.id}:hetzner/10", pool.id, CapacityNodeState.READY, launchedAt = now - 3_500_000L) // 1m40s left
        val fresh = CapacityNode("${pool.id}:hetzner/30", pool.id, CapacityNodeState.READY, launchedAt = now - 1_200_000L) // 40m left
        val booting = CapacityNode("${pool.id}:hetzner/40", pool.id, CapacityNodeState.BOOTING, launchedAt = now - 3_500_000L)
        val snap = snapshot(listOf(nearA, nearB, fresh, booting))
        val affinity = NomadBillingAffinity({ snap }, { now })

        val updated = affinity.apply(renderedJob())
        val affinities = assertNotNull(updated["Affinities"]).jsonArray.map { it.jsonObject }
        assertEquals(listOf("hetzner/10", "hetzner/20"), affinities.map { it.getValue("RTarget").jsonPrimitive.content })
        assertTrue(affinities.all {
            it.getValue("LTarget").jsonPrimitive.content == "\${meta.${CapacityWire.CAPACITY_ID_META}}" &&
                it.getValue("Operand").jsonPrimitive.content == "=" &&
                it.getValue("Weight").jsonPrimitive.int == NomadBillingAffinity.RETIREMENT_WINDOW_WEIGHT
        })

        // Once near-rollover nodes are gone, billing affinities are stripped cleanly while unrelated affinities remain.
        val unrelated = buildJsonObject { put("LTarget", "\${node.datacenter}"); put("Operand", "="); put("RTarget", "lab"); put("Weight", 50) }
        val withExtra = JsonObject(updated + ("Affinities" to JsonArray(updated.getValue("Affinities").jsonArray + unrelated)))
        val cleared = NomadBillingAffinity({ snapshot(listOf(fresh)) }, { now }).apply(withExtra)
        assertEquals(listOf(unrelated), cleared.getValue("Affinities").jsonArray.map { it.jsonObject })
    }

    @Test fun `skips native jobs, pools without billingIncrementMs, and stale snapshots`() {
        val now = 10_000_000L
        val near = CapacityNode("${pool.id}:hetzner/10", pool.id, CapacityNodeState.READY, launchedAt = now - 3_400_000L)

        // Native job is untouched.
        val nativeJob = renderedJob(nodeClass = "lab-native", platform = NomadPlatform.MAC)
        assertEquals(nativeJob, NomadBillingAffinity({ snapshot(listOf(near)) }, { now }).apply(nativeJob))

        // Pool without billingIncrementMs adds no affinities.
        val perSecond = pool.copy(billingIncrementMs = null)
        val job = renderedJob()
        assertEquals(job, NomadBillingAffinity({ snapshot(listOf(near), pools = listOf(perSecond)) }, { now }).apply(job))

        // Stale snapshot preserves existing job affinities without flapping.
        val withExisting = NomadBillingAffinity({ snapshot(listOf(near)) }, { now }).apply(job)
        val stale = snapshot(emptyList(), ageMs = CapacityCollector.FRESH_MS + 10_000L)
        assertEquals(withExisting, NomadBillingAffinity({ stale }, { now }).apply(withExisting))
    }
}
