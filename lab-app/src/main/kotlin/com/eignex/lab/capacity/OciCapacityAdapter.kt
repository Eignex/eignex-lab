package com.eignex.lab.capacity

import com.eignex.lab.capacity.CapacityAdapter.optional
import com.eignex.lab.capacity.CapacityAdapter.text
import com.eignex.lab.cloud.CapacityGrants
import com.eignex.lab.cloud.CapacityRejected
import com.eignex.lab.cloud.ProviderError
import com.eignex.lab.cloud.oci.OciCloud
import com.eignex.lab.cloud.oci.OciCreateSpec
import com.eignex.lab.cloud.oci.OciCredentials
import com.eignex.lab.cloud.oci.OciExpiry
import com.eignex.lab.cloud.oci.OciInstance
import com.eignex.lab.cloud.oci.OciLabels
import com.eignex.lab.cloud.oci.OciRestCloud
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Self-scaling Oracle Cloud Infrastructure (OCI) Compute adapter (`capacity-adapter oci CONFIG [--once]`).
 *
 * Uses the same self-scaling architecture as [HetznerCapacityAdapter]:
 * - Every 10 seconds it observes OCI Compute instances tagged for each pool in the compartment and writes
 *   [CapacityInventory] atomically (`TERMINATED` instances are excluded).
 * - Independently, every 10 seconds it asks the coordinator for each pool's signed grant (`/capacity/grant/POOL`),
 *   verifies the grant with [CapacityGrants.verify], renews `eignex-lease-until` freeform tags on active instances,
 *   launches preemptible (or on-demand) instances up to `desired` (capped at `maxNodes`) with a fresh one-time
 *   coordinator bootstrap token for Nomad mTLS, fails over across configured availability domains on
 *   `OutOfHostCapacity`, retires stuck unregistered instances authorized by schema-2 startup retirement grants,
 *   and drains+terminates (always with `preserveBootVolume=false`) only Nomad-empty nodes on scale-in.
 */
object OciCapacityAdapter {
    class ReconcileError(message: String) : RuntimeException(message)

    /** Renew an instance's `eignex-lease-until` tag whenever fewer than 20 minutes remain on its 30-minute lease. */
    const val LEASE_RENEW_THRESHOLD_SECONDS = 1200L
    const val DRAIN_DEADLINE_SECONDS = 60L
    /** Proactively stop placing new rows on an OCI instance 10 minutes before its 6h lifetime cap. */
    const val LIFETIME_DRAIN_MARGIN_MS = 10 * 60_000L
    /** Pause scale-out launches after OCI reports a service limit so repeated 10s ticks do not trip 429 rate limits. */
    const val LIMIT_BACKOFF_MS = 120_000L
    /** Pause scale-out launches after OCI reports HTTP 429 TooManyRequests so the tenant bucket refills. */
    const val RATE_LIMIT_BACKOFF_MS = 60_000L
    /** Wait before terminating a previously-ready instance whose Nomad node disappeared (e.g. purged after going down). */
    const val LOST_NODE_REAP_GRACE_MS = 120_000L

    private val CAPACITY_EXHAUSTION_CODES = setOf(
        OciRestCloud.OUT_OF_HOST_CAPACITY,
        "InsufficientCapacity",
    )

    private val DRAINING_STATES = setOf("STOPPING", "STOPPED", "TERMINATING")
    private val GONE_STATES = setOf("TERMINATED")

    private val random = SecureRandom()

    data class PoolDefinition(
        val pool: String,
        val nodeClass: String,
        val deploymentId: String,
        val ownership: String,
        val compartmentId: String,
        val availabilityDomains: List<String>,
        val shape: String,
        val ocpus: Double?,
        val memoryInGBs: Double?,
        val imageId: String,
        val subnetId: String,
        val nsgIds: List<String>,
        val assignPublicIp: Boolean,
        val bootVolumeSizeInGBs: Long?,
        val preemptible: Boolean,
        val vcpus: Int,
        val memoryMiB: Int,
        val bootstrapMemoryMiB: Int,
        val maxNodes: Int,
        val architecture: String,
        val minimumFeatures: List<String>,
        val cpuFamily: String?,
        val reservedMHz: Int,
        val workerImage: String,
        val workerEndpoint: String,
        val nomadServers: List<String>,
        val datacenter: String,
        val sshAuthorizedKeys: String? = null,
    )

    /** Parse and validate every OCI pool definition from [config], inheriting shared top-level fields. */
    fun definitions(config: JsonObject): List<PoolDefinition> {
        val shared = config.filterKeys { it != "pools" && it != "nomad" }
        val rawPools = (config["pools"] as? JsonArray)?.map { JsonObject(shared + (it as JsonObject)) }
            ?: listOf(shared.let(::JsonObject))
        if (rawPools.isEmpty()) throw CapacityRejected("configure at least one OCI pool")
        val contract = config.optional("contract")
        val parsed = rawPools.map { entry ->
            val pool = OciLabels.requireValue("pool", entry.text("pool"))
            val deployment = OciLabels.requireValue("deploymentId", entry.text("deploymentId"))
            val ownership = OciLabels.requireValue("ownership", entry.optional("ownership") ?: "eignex-$deployment-$pool")
            val compartmentId = OciLabels.requireOcid("compartmentId", entry.text("compartmentId"))
            val imageId = OciLabels.requireOcid("imageId", entry.text("imageId"))
            val subnetId = OciLabels.requireOcid("subnetId", entry.text("subnetId"))
            val nsgIds = entry.optionalStringList("nsgIds").orEmpty().map { OciLabels.requireOcid("nsgId", it) }
            val availabilityDomains = entry.optionalStringList("availabilityDomains")?.filter { it.isNotBlank() }
                ?: listOfNotNull(entry.optional("availabilityDomain")?.takeIf { it.isNotBlank() })
            if (availabilityDomains.isEmpty()) {
                throw CapacityRejected("configure at least one availabilityDomain for OCI pool $pool")
            }
            val shape = entry.text("shape").trim()
            if (shape.isEmpty()) throw CapacityRejected("shape is required")
            val ocpus = (entry["ocpus"] as? JsonPrimitive)?.doubleOrNull
            val memoryInGBs = (entry["memoryInGBs"] as? JsonPrimitive)?.doubleOrNull
            if (shape.endsWith(".Flex", ignoreCase = true)) {
                if (ocpus == null || ocpus <= 0.0 || memoryInGBs == null || memoryInGBs <= 0.0) {
                    throw CapacityRejected("Flex shape $shape requires positive ocpus and memoryInGBs")
                }
            } else {
                if (ocpus != null && ocpus <= 0.0) throw CapacityRejected("ocpus must be positive")
                if (memoryInGBs != null && memoryInGBs <= 0.0) throw CapacityRejected("memoryInGBs must be positive")
            }
            val bootVolumeSizeInGBs = (entry["bootVolumeSizeInGBs"] as? JsonPrimitive)?.longOrNull
            if (bootVolumeSizeInGBs != null && bootVolumeSizeInGBs < 50L) {
                throw CapacityRejected("bootVolumeSizeInGBs must be at least 50")
            }
            val maxNodes = entry.int("maxNodes")
            val vcpus = entry.int("vcpus")
            val memoryMiB = entry.int("memoryMiB")
            val bootstrapMemoryMiB = (entry["bootstrapMemoryMiB"] as? JsonPrimitive)?.intOrNull ?: memoryMiB
            if (maxNodes !in 1..1000 || vcpus <= 0 || memoryMiB <= 0 || bootstrapMemoryMiB <= 0) {
                throw CapacityRejected("invalid OCI pool limits")
            }
            val workerImage = entry.text("workerImage")
            if (!Regex("^[^\\s]+@sha256:[0-9a-f]{64}$").matches(workerImage)) {
                throw CapacityRejected("immutable workerImage digest required")
            }
            val workerEndpoint = entry.text("workerEndpoint")
            if (!workerEndpoint.startsWith("https://") && !workerEndpoint.startsWith("http://127.0.0.1")) {
                throw CapacityRejected("workerEndpoint must use HTTPS")
            }
            val nomadServers = entry.stringList("nomadServers")
            if (nomadServers.isEmpty()) throw CapacityRejected("explicit nomadServers required")
            val nodeClass = entry.optional("nodeClass") ?: pool
            val architecture = entry.optional("architecture") ?: "x86_64"
            val defaultFeatures = if (architecture == "arm64") listOf("asimd") else listOf("avx2")
            CapacityAdapter.checkContract(
                contract,
                pool,
                mapOf("maxNodes" to maxNodes, "vcpus" to vcpus, "memoryMiB" to memoryMiB),
                expectedStrings = mapOf("nodeClass" to nodeClass),
            )
            PoolDefinition(
                pool = pool,
                nodeClass = nodeClass,
                deploymentId = deployment,
                ownership = ownership,
                compartmentId = compartmentId,
                availabilityDomains = availabilityDomains,
                shape = shape,
                ocpus = ocpus,
                memoryInGBs = memoryInGBs,
                imageId = imageId,
                subnetId = subnetId,
                nsgIds = nsgIds,
                assignPublicIp = (entry["assignPublicIp"] as? JsonPrimitive)?.booleanOrNull ?: true,
                bootVolumeSizeInGBs = bootVolumeSizeInGBs,
                preemptible = (entry["preemptible"] as? JsonPrimitive)?.booleanOrNull ?: true,
                vcpus = vcpus,
                memoryMiB = memoryMiB,
                bootstrapMemoryMiB = bootstrapMemoryMiB,
                maxNodes = maxNodes,
                architecture = architecture,
                minimumFeatures = entry.optionalStringList("minimumFeatures") ?: defaultFeatures,
                cpuFamily = entry.optional("cpuFamily"),
                reservedMHz = (entry["reservedMHz"] as? JsonPrimitive)?.intOrNull ?: 2000,
                workerImage = workerImage,
                workerEndpoint = workerEndpoint.trimEnd('/'),
                nomadServers = nomadServers,
                datacenter = entry.optional("datacenter") ?: "lab",
                sshAuthorizedKeys = entry.optional("sshAuthorizedKeys"),
            )
        }
        if (parsed.map { it.pool }.toSet().size != parsed.size) {
            throw CapacityRejected("configure distinct pools")
        }
        return parsed
    }

    /** Load [OciCredentials] from adapter [config], reading the private key PEM from `privateKeyFile`. */
    fun credentials(config: JsonObject): OciCredentials {
        val keyPath = Path.of(config.text("privateKeyFile"))
        return OciCredentials(
            tenancyOcid = config.text("tenancyOcid").trim(),
            userOcid = config.text("userOcid").trim(),
            fingerprint = config.text("fingerprint").trim(),
            privateKeyPem = Files.readString(keyPath),
            region = config.text("region").trim(),
        )
    }

    /** Build one pool's [CapacityInventory] JSON from its currently listed OCI [instances]. */
    fun inventory(
        pool: PoolDefinition,
        instances: List<OciInstance>,
        drainingIds: Set<String> = emptySet(),
        failure: String? = null,
        shortageAt: Long? = null,
        at: () -> Long = System::currentTimeMillis,
    ): JsonObject {
        val owned = ownedInstances(pool, instances)
        val entries = owned.map { instance ->
            val draining = instance.id in drainingIds || instance.lifecycleState in DRAINING_STATES
            OciLabels.capacityId(instance.id) to draining
        }
        val activeCount = entries.count { !it.second }
        val now = at()
        val base = CapacityAdapter.observation(pool.pool, entries, activeCount, failure, now)
        val launchedById = owned.mapNotNull { i -> i.createdAt?.let { OciLabels.capacityId(i.id) to it } }.toMap()
        val enrichedInstances = JsonArray((base.getValue("instances") as JsonArray).map { element ->
            val obj = element.jsonObject
            val id = obj.getValue("id").jsonPrimitive.content
            val launchedAt = launchedById[id]
            if (launchedAt != null) JsonObject(obj + ("launchedAt" to JsonPrimitive(launchedAt))) else obj
        })
        val retainedShortage = shortageAt?.takeIf { now - it in 0..SpotFallback.RETRY_SPOT_MS }
        val capacityErrors = if (retainedShortage != null) {
            buildJsonObject { put(pool.pool, buildJsonObject { put("code", "UnfulfillableCapacity"); put("at", retainedShortage) }) }
        } else JsonObject(emptyMap())
        return JsonObject(base + ("instances" to enrichedInstances) + ("capacityErrors" to capacityErrors))
    }

    /** Render the cloud-init user-data script for one OCI worker using a single-use coordinator [bootstrapToken]. */
    fun renderUserData(pool: PoolDefinition, bootstrapToken: String): String {
        val nodeJson = buildJsonObject {
            put("provider", "oci")
            put("pool", pool.pool)
            put("nodeClass", pool.nodeClass)
            put("datacenter", pool.datacenter)
            put("architecture", pool.architecture)
            put("minimumFeatures", buildJsonArray { pool.minimumFeatures.forEach { add(JsonPrimitive(it)) } })
            if (pool.cpuFamily != null) put("cpuFamily", pool.cpuFamily)
            put("vcpus", pool.vcpus)
            put("memoryMiB", pool.bootstrapMemoryMiB)
            put("reservedMHz", pool.reservedMHz)
            put("servers", buildJsonArray { pool.nomadServers.forEach { add(JsonPrimitive(it)) } })
            put("workerImage", pool.workerImage)
        }.toString()
        return buildString {
            appendLine("#!/usr/bin/env bash")
            appendLine("set -euo pipefail")
            appendLine("umask 077")
            appendLine("# Arm the emergency lifetime bound even when secret retrieval or bootstrap validation fails.")
            appendLine("systemctl enable --now lab-lifetime.timer")
            appendLine("mkdir -p /etc/eignex-lab")
            appendLine("cat > /etc/eignex-lab/node.json <<'EIGNEX_NODE_CONFIG'")
            appendLine(nodeJson)
            appendLine("EIGNEX_NODE_CONFIG")
            appendLine("exec /opt/eignex-lab/bootstrap-oci.sh '${shellSingleQuoted(pool.workerEndpoint)}' /etc/eignex-lab/node.json <<'EIGNEX_BOOTSTRAP_TOKEN'")
            appendLine(bootstrapToken)
            appendLine("EIGNEX_BOOTSTRAP_TOKEN")
        }
    }

    /** Result of one pool reconciliation pass. */
    data class ReconcileOutcome(
        val launched: List<String> = emptyList(),
        val deleted: List<String> = emptyList(),
        val renewed: List<String> = emptyList(),
        val capacityExhausted: Boolean = false,
        val failure: String? = null,
        val backoffMs: Long = 0L,
        val launchDeferred: Boolean = false,
    )

    /**
     * Reconcile one OCI pool against a fresh signed coordinator [grant]:
     * 1. Verify grant signature, pool, `maxNodes`, and freshness.
     * 2. Finish any previously committed drains/terminations and reap `STOPPED` instances.
     * 3. Renew `eignex-lease-until` tags on live instances nearing threshold and cordon aging instances.
     * 4. Terminate any stuck unregistered instance authorized by schema-2 `startupRetirements`.
     * 5. Scale out up to `desired` (failing over across availability domains on `OutOfHostCapacity`).
     * 6. Scale in by draining and terminating only Nomad-empty nodes when `active > desired`.
     */
    fun reconcilePool(
        pool: PoolDefinition,
        grant: JsonElement,
        key: String,
        cloud: OciCloud,
        nomad: NomadNodeDrain,
        issueBootstrapToken: (String) -> String,
        drainingIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        drainingNodes: MutableMap<String, String> = ConcurrentHashMap(),
        seenReadyIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        missingSinceMs: MutableMap<String, Long> = ConcurrentHashMap(),
        nowMs: () -> Long = System::currentTimeMillis,
        instanceNameSuffix: () -> String = ::randomHexSuffix,
        seenNonces: MutableMap<String, Long>? = null,
        drainWaitMs: Long = 10_000L,
        sleepMs: (Long) -> Unit = Thread::sleep,
        launchAllowed: Boolean = true,
    ): ReconcileOutcome {
        val at = nowMs()
        val verified = CapacityGrants.verify(grant, key, pool.pool, pool.maxNodes, at, seenNonces = seenNonces)
        val desired = CapacityGrants.integer(verified["desired"])!!.toInt()
        val retirements = CapacityGrants.startupRetirements(verified)
        val nowSec = at / 1000L
        val leaseUntil = nowSec + CapacityGrants.LEASE_SECONDS

        val allInstances = ownedInstances(pool, cloud.listInstances(pool.compartmentId))
        val presentIds = allInstances.map { it.id }.toSet()
        drainingIds.retainAll(presentIds)
        drainingNodes.keys.retainAll(presentIds)
        seenReadyIds.retainAll(presentIds)
        missingSinceMs.keys.retainAll(presentIds)

        val renewed = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val launched = mutableListOf<String>()

        fun awaitEmptyDrain(nodeId: String) {
            if (drainWaitMs <= 0L) return
            var waited = 0L
            while (waited < drainWaitMs && nomad.hasActiveAllocations(nodeId)) {
                val step = minOf(500L, drainWaitMs - waited)
                sleepMs(step)
                waited += step
            }
        }

        // 0. Finish any previously committed retirements regardless of recalculated desired count.
        for (instance in allInstances.filter { it.id in drainingIds && it.lifecycleState != "TERMINATING" }) {
            val nodeId = drainingNodes[instance.id]
            var missing = false
            if (nodeId != null && instance.lifecycleState != "STOPPED") {
                missing = try {
                    nomad.drain(nodeId, DRAIN_DEADLINE_SECONDS)
                    false
                } catch (error: ProviderError) {
                    if (error.status == 404) true else throw error
                }
                if (!missing) awaitEmptyDrain(nodeId)
            }
            cloud.terminateInstance(instance.id)
            if (nodeId != null) {
                if (!missing) {
                    try { nomad.purge(nodeId) } catch (_: Exception) {}
                }
                drainingNodes.remove(instance.id)
            }
            seenReadyIds.remove(instance.id)
            missingSinceMs.remove(instance.id)
            deleted += instance.id
        }

        // 0b. Reap STOPPED instances so powered-off hosts do not retain boot volumes or starve maxNodes.
        val stoppedInstances = allInstances.filter { it.lifecycleState == "STOPPED" && it.id !in drainingIds }
        if (stoppedInstances.isNotEmpty()) {
            val nomadByCap = runCatching { latestNomadNodes(nomad, pool.nodeClass) }.getOrDefault(emptyMap())
            for (instance in stoppedInstances) {
                drainingIds += instance.id
                cloud.terminateInstance(instance.id)
                nomadByCap[OciLabels.capacityId(instance.id)]?.let { node ->
                    try { nomad.purge(node.id) } catch (_: Exception) {}
                }
                seenReadyIds.remove(instance.id)
                missingSinceMs.remove(instance.id)
                deleted += instance.id
            }
        }

        val liveInstances = allInstances.filter { it.lifecycleState !in DRAINING_STATES && it.id !in drainingIds }.toMutableList()

        // 1. Renew leases on instances staying active, enforce the 6h lifetime cap, proactively cordon aging
        //    instances, and reap previously-ready instances whose Nomad node has disappeared (e.g. purged after down).
        val maxAgeMs = OciExpiry.DEFAULT_MAX_AGE_SECONDS * 1000L
        val lifetimeDrainAtMs = maxAgeMs - LIFETIME_DRAIN_MARGIN_MS
        val expiredIds = liveInstances.filter { i -> i.createdAt != null && at - i.createdAt!! >= maxAgeMs }.mapTo(hashSetOf()) { it.id }
        val agingIds = liveInstances.filter { i -> i.createdAt != null && at - i.createdAt!! >= lifetimeDrainAtMs }.mapTo(hashSetOf()) { it.id }
        if (desired > 0) {
            for (instance in liveInstances) {
                if (instance.id in expiredIds) continue
                val currentLease = OciLabels.leaseUntil(instance.freeformTags)
                if (currentLease < nowSec + LEASE_RENEW_THRESHOLD_SECONDS) {
                    val updated = instance.freeformTags + OciLabels.instanceTags(pool.deploymentId, pool.pool, pool.ownership, leaseUntil)
                    cloud.updateFreeformTags(instance.id, updated)
                    renewed += instance.id
                }
            }
        }
        val nomadByCapForHealth = if (liveInstances.isNotEmpty()) {
            runCatching { latestNomadNodes(nomad, pool.nodeClass) }.getOrNull()
        } else null
        if (nomadByCapForHealth != null) {
            for (instance in liveInstances) {
                val node = nomadByCapForHealth[OciLabels.capacityId(instance.id)]
                if (node != null) {
                    missingSinceMs.remove(instance.id)
                    if (node.status == "ready") seenReadyIds += instance.id
                }
            }
        }

        fun retireInstance(instance: OciInstance, node: NomadNodeSummary?, drainLive: Boolean) {
            val drainNode = node?.takeIf { drainLive && it.status != "down" }
            if (drainNode != null) drainingNodes[instance.id] = drainNode.id
            drainingIds += instance.id
            var missing = false
            if (drainNode != null) {
                missing = try {
                    nomad.drain(drainNode.id, DRAIN_DEADLINE_SECONDS)
                    false
                } catch (error: ProviderError) {
                    if (error.status == 404) true else throw error
                }
                if (!missing) awaitEmptyDrain(drainNode.id)
            }
            cloud.terminateInstance(instance.id)
            if (node != null && !missing) {
                try { nomad.purge(node.id) } catch (_: Exception) {}
            }
            drainingNodes.remove(instance.id)
            seenReadyIds.remove(instance.id)
            missingSinceMs.remove(instance.id)
            liveInstances.removeAll { it.id == instance.id }
            deleted += instance.id
        }

        for (instance in liveInstances.toList()) {
            val node = nomadByCapForHealth?.get(OciLabels.capacityId(instance.id))
            if (instance.id in expiredIds) {
                if (node != null && node.status != "down" && node.eligible && !node.draining) {
                    try { nomad.setEligibility(node.id, false) } catch (_: Exception) {}
                }
                retireInstance(instance, node, drainLive = true)
            } else if (nomadByCapForHealth != null) {
                if (instance.id in agingIds) {
                    if (node == null || node.status == "down") {
                        retireInstance(instance, node, drainLive = false)
                    } else {
                        if (node.eligible && !node.draining) {
                            try {
                                nomad.setEligibility(node.id, false)
                            } catch (error: ProviderError) {
                                if (error.status == 404) {
                                    retireInstance(instance, null, drainLive = false)
                                }
                                continue
                            } catch (_: Exception) { continue }
                        }
                        if (!nomad.hasActiveAllocations(node.id)) {
                            retireInstance(instance, node, drainLive = true)
                        }
                    }
                } else if (node == null && instance.id in seenReadyIds) {
                    val missingSince = missingSinceMs.putIfAbsent(instance.id, at) ?: at
                    if (at - missingSince >= LOST_NODE_REAP_GRACE_MS) {
                        retireInstance(instance, null, drainLive = false)
                    }
                } else if (node != null && desired >= liveInstances.size && node.status == "ready" && !node.eligible && !node.draining) {
                    try { nomad.setEligibility(node.id, true) } catch (_: Exception) {}
                }
            }
        }

        // 2. Apply authorized schema-2 startup retirements (stuck instances that never joined Nomad).
        for ((capacityId, expectedLaunchMs) in retirements) {
            val instanceId = OciLabels.parseCapacityId(capacityId) ?: continue
            val instance = liveInstances.firstOrNull { it.id == instanceId } ?: continue
            val createdAt = instance.createdAt
            if (createdAt != null && kotlin.math.abs(createdAt - expectedLaunchMs) > 60_000L) continue
            drainingIds += instance.id
            cloud.terminateInstance(instance.id)
            liveInstances.removeAll { it.id == instance.id }
            deleted += instance.id
        }

        // 3. Scale out up to desired, never exceeding pool.maxNodes across all non-terminated provider instances.
        var capacityExhausted = false
        var failure: String? = null
        var backoffMs = 0L
        var totalInstances = allInstances.size - deleted.size
        val toLaunch = minOf(
            (desired - liveInstances.size).coerceAtLeast(0),
            (pool.maxNodes - totalInstances).coerceAtLeast(0),
        )
        val launchDeferred = toLaunch > 0 && !launchAllowed
        if (launchAllowed) {
            for (i in 0 until toLaunch) {
                val token = issueBootstrapToken(pool.pool)
                val userData = renderUserData(pool, token)
                val name = instanceName(pool.pool, instanceNameSuffix())
                val startAd = (liveInstances.size + i) % pool.availabilityDomains.size
                var created: OciInstance? = null
                var lastCapacityError: ProviderError? = null
                var lastLimitError: ProviderError? = null
                var rateLimited: ProviderError? = null
                for (offset in pool.availabilityDomains.indices) {
                    val ad = pool.availabilityDomains[(startAd + offset) % pool.availabilityDomains.size]
                    try {
                        created = cloud.launchInstance(
                            OciCreateSpec(
                                compartmentId = pool.compartmentId,
                                availabilityDomain = ad,
                                displayName = name,
                                shape = pool.shape,
                                ocpus = pool.ocpus,
                                memoryInGBs = pool.memoryInGBs,
                                imageId = pool.imageId,
                                subnetId = pool.subnetId,
                                assignPublicIp = pool.assignPublicIp,
                                nsgIds = pool.nsgIds,
                                bootVolumeSizeInGBs = pool.bootVolumeSizeInGBs,
                                preemptible = pool.preemptible,
                                userData = userData,
                                sshAuthorizedKeys = pool.sshAuthorizedKeys,
                                freeformTags = OciLabels.instanceTags(pool.deploymentId, pool.pool, pool.ownership, leaseUntil),
                            )
                        )
                        break
                    } catch (error: ProviderError) {
                        when {
                            error.code in CAPACITY_EXHAUSTION_CODES -> {
                                lastCapacityError = error
                                continue
                            }
                            OciRestCloud.isLimitExceeded(error.code) -> {
                                lastLimitError = error
                                if ("_ad_" in error.code) continue else break
                            }
                            error.code == OciRestCloud.TOO_MANY_REQUESTS || error.status == 429 -> {
                                rateLimited = error
                                break
                            }
                            else -> throw error
                        }
                    }
                }
                if (created != null) {
                    liveInstances += created
                    totalInstances++
                    launched += created.id
                } else if (rateLimited != null) {
                    backoffMs = RATE_LIMIT_BACKOFF_MS
                    failure = "OCI launch rate-limited (${rateLimited.code})"
                    break
                } else if (lastLimitError != null) {
                    capacityExhausted = true
                    backoffMs = LIMIT_BACKOFF_MS
                    failure = "OCI limit exceeded (${lastLimitError.code})"
                    break
                } else {
                    capacityExhausted = true
                    failure = "OCI capacity unavailable (${lastCapacityError?.code ?: OciRestCloud.OUT_OF_HOST_CAPACITY})"
                    break
                }
            }
        }

        // 4. Scale in: only drain and terminate registered Nomad nodes that are completely empty.
        val excess = (liveInstances.size - desired).coerceAtLeast(0)
        if (excess > 0) {
            val nomadByCapacityId = latestNomadNodes(nomad, pool.nodeClass)
            val registered = liveInstances.count { OciLabels.capacityId(it.id) in nomadByCapacityId }
            val removable = (registered - desired).coerceAtLeast(0)
            var removed = 0
            // OCI bills per second (60s minimum); retire oldest instances first to refresh lifetime headroom.
            val candidates = liveInstances.sortedWith(
                compareBy<OciInstance> { it.createdAt ?: Long.MAX_VALUE }.thenBy { it.id }
            )
            for (instance in candidates) {
                if (removed >= removable) break
                val capacityId = OciLabels.capacityId(instance.id)
                val node = nomadByCapacityId[capacityId] ?: continue
                if (nomad.hasActiveAllocations(node.id)) continue
                var nodeMissing = false
                if (node.eligible) {
                    try {
                        nomad.setEligibility(node.id, false)
                    } catch (error: ProviderError) {
                        if (error.status == 404) nodeMissing = true else throw error
                    }
                }
                if (!nodeMissing) {
                    try {
                        if (nomad.hasActiveAllocations(node.id)) continue
                        drainingNodes[instance.id] = node.id
                        drainingIds += instance.id
                    } finally {
                        if (node.eligible && instance.id !in drainingIds) {
                            try { nomad.setEligibility(node.id, true) } catch (error: ProviderError) {
                                if (error.status != 404) throw error
                            }
                        }
                    }
                    val missing = try {
                        nomad.drain(node.id, DRAIN_DEADLINE_SECONDS)
                        false
                    } catch (error: ProviderError) {
                        if (error.status == 404) true else throw error
                    }
                    if (!missing) awaitEmptyDrain(node.id)
                    cloud.terminateInstance(instance.id)
                    if (!missing) {
                        try { nomad.purge(node.id) } catch (_: Exception) {}
                    }
                    drainingNodes.remove(instance.id)
                } else {
                    drainingIds += instance.id
                    cloud.terminateInstance(instance.id)
                }
                seenReadyIds.remove(instance.id)
                missingSinceMs.remove(instance.id)
                deleted += instance.id
                removed++
            }
        }

        return ReconcileOutcome(launched, deleted, renewed, capacityExhausted, failure, backoffMs, launchDeferred)
    }

    /** Publish every configured pool's inventory atomically, rejecting observations older than [CapacityAdapter.FRESHNESS_MS]. */
    fun publish(
        config: JsonObject,
        startedNanos: Long = System.nanoTime(),
        observe: (PoolDefinition) -> JsonObject,
    ) {
        val observations = CapacityAdapter.parallel(definitions(config), observe)
        val value = CapacityAdapter.merge(observations)
        if (System.nanoTime() - startedNanos > CapacityAdapter.FRESHNESS_MS * 1_000_000) {
            throw CapacityRejected("inventory request exceeded freshness bound")
        }
        CapacityAdapter.writeAtomic(Path.of(config.text("inventoryFile")), value)
    }

    fun describe(error: Throwable): String = when (error) {
        is ReconcileError, is CapacityRejected -> "${error.javaClass.simpleName}: ${error.message}"
        else -> CapacityAdapter.code(error)
    }

    fun run(config: JsonObject, once: Boolean): Int {
        val pools = definitions(config)
        val cloud = OciRestCloud(credentials(config))
        val nomad = NomadHttpNodeDrain.fromConfig(config.getValue("nomad").jsonObject)
        val coordinator = config.text("coordinator")
        val capacityTokenFile = Path.of(config.text("capacityTokenFile"))
        val drainingByPool = ConcurrentHashMap<String, MutableSet<String>>()
        val drainingNodesByPool = ConcurrentHashMap<String, MutableMap<String, String>>()
        val seenReadyByPool = ConcurrentHashMap<String, MutableSet<String>>()
        val missingSinceByPool = ConcurrentHashMap<String, MutableMap<String, Long>>()
        val failuresByPool = ConcurrentHashMap<String, String>()
        val shortagesByPool = ConcurrentHashMap<String, Long>()
        val launchBackoffUntilByPool = ConcurrentHashMap<String, Long>()
        val seenNonces = ConcurrentHashMap<String, Long>()
        val observedAt = AtomicReference<Long?>(null)

        // Retain prior shortage timestamps across restarts so repeated observations do not extend them.
        runCatching { Json.decodeFromString<CapacityInventory>(Files.readString(Path.of(config.text("inventoryFile")))) }
            .getOrNull()?.capacityErrors?.forEach { (pool, error) ->
                if (error.code == "UnfulfillableCapacity") shortagesByPool[pool] = error.at
            }

        val inventoryLock = Any()
        fun publishInventory() = synchronized(inventoryLock) {
            val startedNanos = System.nanoTime()
            val observedStartMs = System.currentTimeMillis()
            // Fetch each distinct compartment once per poll so multi-pool configs share one listing call,
            // while charging the full listing duration against the freshness deadline and observedAt timestamp.
            val compartments = pools.map { it.compartmentId }.distinct()
            val byCompartment = CapacityAdapter.parallel(compartments) { id -> id to cloud.listInstances(id) }.toMap()
            publish(config, startedNanos = startedNanos) { pool ->
                val instances = byCompartment[pool.compartmentId].orEmpty()
                val draining = drainingByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap.newKeySet() }
                val entry = inventory(
                    pool,
                    instances,
                    drainingIds = draining,
                    failure = failuresByPool[pool.pool],
                    shortageAt = shortagesByPool[pool.pool],
                    at = { observedStartMs },
                )
                val recorded = ((entry["capacityErrors"] as? JsonObject)?.get(pool.pool) as? JsonObject)
                    ?.get("at")?.jsonPrimitive?.longOrNull
                if (recorded != null) shortagesByPool[pool.pool] = recorded else shortagesByPool.remove(pool.pool)
                entry
            }
            observedAt.set(startedNanos)
        }

        return CapacityAdapter.loop(
            "OCI",
            once,
            inventory = ::publishInventory,
            renewal = {
                val fresh = observedAt.get()?.let { System.nanoTime() - it in 0..CapacityAdapter.FRESHNESS_MS * 1_000_000 } == true
                if (!fresh) throw CapacityRejected("provider inventory not fresh for reconciliation")
                val key = Files.readString(capacityTokenFile).trim()
                var mutated = false
                val failed = pools.mapNotNull { pool ->
                    try {
                        val grant = CapacityAdapter.grant(coordinator, pool.pool, key)
                        val draining = drainingByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap.newKeySet() }
                        val drainingNodes = drainingNodesByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap() }
                        val seenReady = seenReadyByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap.newKeySet() }
                        val missingSince = missingSinceByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap() }
                        val now = System.currentTimeMillis()
                        val launchAllowed = now >= (launchBackoffUntilByPool[pool.pool] ?: 0L)
                        val outcome = reconcilePool(
                            pool = pool,
                            grant = grant,
                            key = key,
                            cloud = cloud,
                            nomad = nomad,
                            issueBootstrapToken = { targetPool ->
                                CapacityAdapter.issueBootstrapToken(coordinator, targetPool, key)
                            },
                            drainingIds = draining,
                            drainingNodes = drainingNodes,
                            seenReadyIds = seenReady,
                            missingSinceMs = missingSince,
                            seenNonces = seenNonces,
                            launchAllowed = launchAllowed,
                        )
                        if (outcome.deleted.isNotEmpty() || outcome.launched.isNotEmpty()) mutated = true
                        if (outcome.backoffMs > 0L) {
                            launchBackoffUntilByPool[pool.pool] = System.currentTimeMillis() + outcome.backoffMs
                        }
                        if (outcome.capacityExhausted) {
                            shortagesByPool.putIfAbsent(pool.pool, System.currentTimeMillis())
                            outcome.failure?.let { failuresByPool[pool.pool] = it }
                        } else if (outcome.failure != null) {
                            failuresByPool[pool.pool] = outcome.failure
                        } else if (!outcome.launchDeferred) {
                            failuresByPool.remove(pool.pool)
                            if (outcome.launched.isNotEmpty()) {
                                shortagesByPool.remove(pool.pool)
                                launchBackoffUntilByPool.remove(pool.pool)
                            }
                        }
                        null
                    } catch (error: Exception) {
                        pool.pool to CapacityAdapter.code(error)
                    }
                }
                if (mutated) {
                    // Refresh inventory immediately after launches or terminations so the coordinator does not evaluate
                    // stale pre-termination instances as UNAVAILABLE and bounce desired back up before the next 10s poll.
                    runCatching { publishInventory() }.onFailure { error ->
                        println("OCI capacity adapter post-reconcile inventory refresh failed: ${describe(error)}")
                    }
                }
                if (failed.isNotEmpty()) {
                    throw ReconcileError("capacity reconciliation held for " + failed.joinToString(", ") { (p, r) -> "$p=$r" })
                }
            },
            describe = ::describe,
        )
    }

    private fun latestNomadNodes(nomad: NomadNodeDrain, nodeClass: String): Map<String, NomadNodeSummary> =
        nomad.nodes(nodeClass).groupBy { it.capacityId }.mapValues { (_, matches) ->
            matches.maxWith(compareBy<NomadNodeSummary>({ it.createIndex }, {
                when {
                    it.status == "ready" && it.eligible && !it.draining -> 4
                    it.status == "ready" -> 3
                    it.status == "initializing" -> 2
                    it.status == "disconnected" -> 1
                    else -> 0
                }
            }))
        }

    private fun ownedInstances(pool: PoolDefinition, instances: List<OciInstance>): List<OciInstance> =
        instances.filter {
            it.lifecycleState !in GONE_STATES &&
                it.freeformTags[OciLabels.MANAGED] == "true" &&
                it.freeformTags[OciLabels.DEPLOYMENT] == pool.deploymentId &&
                it.freeformTags[OciLabels.POOL] == pool.pool &&
                it.freeformTags[OciLabels.OWNERSHIP] == pool.ownership
        }

    internal fun instanceName(pool: String, suffix: String): String {
        val cleanPool = pool.lowercase().replace(Regex("[^a-z0-9-]"), "-").trim('-').take(44).ifEmpty { "pool" }
        val cleanSuffix = suffix.lowercase().replace(Regex("[^a-z0-9]"), "").take(12).ifEmpty { "0" }
        return "lab-$cleanPool-$cleanSuffix"
    }

    private fun randomHexSuffix(): String {
        val bytes = ByteArray(4)
        random.nextBytes(bytes)
        return HexFormat.of().formatHex(bytes)
    }

    private fun shellSingleQuoted(value: String): String = value.replace("'", "'\\''")

    private fun JsonObject.int(name: String): Int =
        requireNotNull((this[name] as? JsonPrimitive)?.content?.toIntOrNull()) { "configuration lacks integer $name" }

    private fun JsonObject.stringList(name: String): List<String> =
        optionalStringList(name) ?: throw IllegalArgumentException("configuration lacks $name")

    private fun JsonObject.optionalStringList(name: String): List<String>? =
        (this[name] as? JsonArray)?.map { (it as JsonPrimitive).content }
}

/**
 * Standalone OCI instance expiry CLI (`eignex-lab oci-expire --deployment ID [--compartment OCID] [--region REGION]
 * [--pool POOL] [--max-age-hours 6] [--config-file FILE] [--tenancy OCID] [--user OCID] [--fingerprint FP]
 * [--private-key-file FILE]`).
 *
 * Reads missing credentials/parameters from `--config-file` (an OCI adapter JSON config) or environment variables
 * (`OCI_TENANCY_OCID`, `OCI_USER_OCID`, `OCI_FINGERPRINT`, `OCI_PRIVATE_KEY_FILE` or `OCI_PRIVATE_KEY_PEM`,
 * `OCI_REGION`, `OCI_COMPARTMENT_ID`). Designed for an independent scheduled watchdog when the Mac goes offline.
 */
object OciExpireCli {
    fun main(args: List<String>): Int = runCatching {
        var deployment: String? = null
        var compartmentId: String? = null
        var region: String? = null
        var pool: String? = null
        var maxAgeHours = 6L
        var configFile: String? = null
        var tenancy: String? = null
        var user: String? = null
        var fingerprint: String? = null
        var privateKeyFile: String? = null
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--deployment" -> deployment = args.getOrNull(++i) ?: error("--deployment requires a value")
                "--compartment" -> compartmentId = args.getOrNull(++i) ?: error("--compartment requires a value")
                "--region" -> region = args.getOrNull(++i) ?: error("--region requires a value")
                "--pool" -> pool = args.getOrNull(++i) ?: error("--pool requires a value")
                "--max-age-hours" -> maxAgeHours = (args.getOrNull(++i) ?: error("--max-age-hours requires a value")).toLong()
                "--config-file" -> configFile = args.getOrNull(++i) ?: error("--config-file requires a value")
                "--tenancy" -> tenancy = args.getOrNull(++i) ?: error("--tenancy requires a value")
                "--user" -> user = args.getOrNull(++i) ?: error("--user requires a value")
                "--fingerprint" -> fingerprint = args.getOrNull(++i) ?: error("--fingerprint requires a value")
                "--private-key-file" -> privateKeyFile = args.getOrNull(++i) ?: error("--private-key-file requires a value")
                else -> error("unknown option ${args[i]}")
            }
            i++
        }
        val fileConfig = configFile?.let { Json.parseToJsonElement(Files.readString(Path.of(it))) as JsonObject }
        fun resolve(explicit: String?, jsonKey: String, envKey: String): String? =
            explicit?.takeIf { it.isNotBlank() }
                ?: fileConfig?.optional(jsonKey)?.takeIf { it.isNotBlank() }
                ?: System.getenv(envKey)?.trim()?.takeIf { it.isNotBlank() }

        val dep = requireNotNull(resolve(deployment, "deploymentId", "OCI_EXPIRY_DEPLOYMENT_ID")) {
            "usage: eignex-lab oci-expire --deployment ID --compartment OCID --region REGION [--pool POOL] [--max-age-hours 6] [--config-file FILE]"
        }
        val comp = requireNotNull(resolve(compartmentId, "compartmentId", "OCI_COMPARTMENT_ID")) {
            "provide --compartment, --config-file, or OCI_COMPARTMENT_ID"
        }
        val reg = requireNotNull(resolve(region, "region", "OCI_REGION")) {
            "provide --region, --config-file, or OCI_REGION"
        }
        val ten = requireNotNull(resolve(tenancy, "tenancyOcid", "OCI_TENANCY_OCID")) {
            "provide --tenancy, --config-file, or OCI_TENANCY_OCID"
        }
        val usr = requireNotNull(resolve(user, "userOcid", "OCI_USER_OCID")) {
            "provide --user, --config-file, or OCI_USER_OCID"
        }
        val fp = requireNotNull(resolve(fingerprint, "fingerprint", "OCI_FINGERPRINT")) {
            "provide --fingerprint, --config-file, or OCI_FINGERPRINT"
        }
        val keyPem = resolve(privateKeyFile, "privateKeyFile", "OCI_PRIVATE_KEY_FILE")
            ?.let { Files.readString(Path.of(it)) }
            ?: System.getenv("OCI_PRIVATE_KEY_PEM")?.takeIf { it.isNotBlank() }
            ?: error("provide --private-key-file, --config-file, OCI_PRIVATE_KEY_FILE, or OCI_PRIVATE_KEY_PEM")

        val cloud = OciRestCloud(OciCredentials(ten, usr, fp, keyPem, reg))
        val summary = OciExpiry.expire(cloud, comp, dep, pool, maxAgeSeconds = maxAgeHours * 3600L)
        println(summary.toString())
        0
    }.getOrElse { error ->
        System.err.println("oci-expire: ${error.message}")
        2
    }
}
