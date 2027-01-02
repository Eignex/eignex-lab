package com.eignex.lab.capacity

import com.eignex.lab.capacity.CapacityAdapter.optional
import com.eignex.lab.capacity.CapacityAdapter.text
import com.eignex.lab.cloud.CapacityGrants
import com.eignex.lab.cloud.CapacityRejected
import com.eignex.lab.cloud.ProviderError
import com.eignex.lab.cloud.hetzner.HetznerCloud
import com.eignex.lab.cloud.hetzner.HetznerCreateSpec
import com.eignex.lab.cloud.hetzner.HetznerExpiry
import com.eignex.lab.cloud.hetzner.HetznerLabels
import com.eignex.lab.cloud.hetzner.HetznerRestCloud
import com.eignex.lab.cloud.hetzner.HetznerServer
import com.eignex.lab.domain.CapacityWire
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.SecureRandom
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Summary of one Nomad client node, used for safe empty-only scale-in. */
data class NomadNodeSummary(
    val id: String,
    val capacityId: String,
    val status: String?,
    val eligible: Boolean,
    val draining: Boolean,
    val createIndex: Long = 0,
)

/** Narrow Nomad node management port used by self-scaling capacity adapters to drain empty workers before deleting instances. */
interface NomadNodeDrain {
    fun nodes(nodeClass: String): List<NomadNodeSummary>
    fun hasActiveAllocations(nodeId: String): Boolean
    fun setEligibility(nodeId: String, eligible: Boolean)
    fun drain(nodeId: String, deadlineSeconds: Long = 60L)
    fun purge(nodeId: String)
}

typealias HetznerNodeDrain = NomadNodeDrain

/** [NomadNodeDrain] over Nomad's mTLS HTTP API using the autoscaler ACL token (`node { policy = "write" }`). */
class NomadHttpNodeDrain(
    private val address: URI,
    private val tokenFile: Path,
    private val client: HttpClient,
    private val namespace: String = "default",
    private val requestTimeout: Duration = Duration.ofSeconds(10),
) : HetznerNodeDrain {
    init {
        require(address.scheme == "https" || (address.scheme == "http" && address.host in setOf("127.0.0.1", "localhost", "::1"))) {
            "Nomad mTLS required"
        }
    }

    override fun nodes(nodeClass: String): List<NomadNodeSummary> {
        val briefs = request("GET", "/v1/nodes")?.jsonArray.orEmpty().map { it.jsonObject }
            .filter { it["NodeClass"]?.jsonPrimitive?.contentOrNull == nodeClass }
        return briefs.mapNotNull { brief ->
            val id = brief["ID"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val full = request("GET", "/v1/node/${encode(id)}", allowMissing = true)?.jsonObject ?: return@mapNotNull null
            val capacityId = (full["Meta"] as? JsonObject)?.get(CapacityWire.CAPACITY_ID_META)?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            NomadNodeSummary(
                id = id,
                capacityId = capacityId,
                status = full["Status"]?.jsonPrimitive?.contentOrNull,
                eligible = full["SchedulingEligibility"]?.jsonPrimitive?.contentOrNull != "ineligible",
                draining = full["Drain"]?.jsonPrimitive?.booleanOrNull == true ||
                    full["DrainStrategy"]?.let { it != JsonNull } == true,
                createIndex = full["CreateIndex"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }
    }

    override fun hasActiveAllocations(nodeId: String): Boolean {
        val escaped = nodeId.replace("\\", "\\\\").replace("\"", "\\\"")
        val filter = "NodeID == \"$escaped\" and (ClientStatus == \"pending\" or ClientStatus == \"running\" or ClientStatus == \"unknown\")"
        val rows = try {
            requestAllocationRows(
                "/v1/allocations",
                query = "task_states=false&resources=false&filter=${encode(filter)}",
            )
        } catch (error: ProviderError) {
            // Fall back to streaming /v1/node/<id>/allocations if the ACL token lacks namespace:read-job.
            if (error.status == 403) {
                requestAllocationRows("/v1/node/${encode(nodeId)}/allocations")
            } else {
                throw error
            }
        }
        return rows.any { it.ClientStatus in ACTIVE_CLIENT_STATUSES }
    }

    override fun setEligibility(nodeId: String, eligible: Boolean) {
        request(
            "POST",
            "/v1/node/${encode(nodeId)}/eligibility",
            buildJsonObject {
                put("NodeID", nodeId)
                put("Eligibility", if (eligible) "eligible" else "ineligible")
            },
        )
    }

    override fun drain(nodeId: String, deadlineSeconds: Long) {
        request(
            "POST",
            "/v1/node/${encode(nodeId)}/drain",
            buildJsonObject {
                put("NodeID", nodeId)
                put("DrainSpec", buildJsonObject {
                    put("Deadline", deadlineSeconds * 1_000_000_000L)
                    put("IgnoreSystemJobs", false)
                })
            },
        )
    }

    override fun purge(nodeId: String) {
        request("POST", "/v1/node/${encode(nodeId)}/purge", allowMissing = true)
    }

    private fun request(
        method: String,
        path: String,
        body: JsonElement? = null,
        allowMissing: Boolean = false,
        query: String? = null,
    ): JsonElement? {
        val raw = requestRaw(method, path, body, allowMissing, query) ?: return null
        return raw.takeIf { it.isNotBlank() }?.let(Json::parseToJsonElement)
    }

    private fun buildUri(path: String, query: String? = null): URI = URI.create(
        address.toString().trimEnd('/') + path + "?namespace=${encode(namespace)}" +
            (query?.takeIf { it.isNotEmpty() }?.let { "&$it" } ?: "")
    )

    @OptIn(ExperimentalSerializationApi::class)
    private fun requestAllocationRows(path: String, query: String? = null): List<AllocationStatusRow> {
        val deadlineNanos = System.nanoTime() + requestTimeout.toNanos()
        val req = HttpRequest.newBuilder(buildUri(path, query))
            .timeout(requestTimeout)
            .header("X-Nomad-Token", Files.readString(tokenFile).trim())
            .header("Content-Type", "application/json")
            .GET()
            .build()
        val response = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
        val stream = response.body()
        val timedOut = AtomicBoolean(false)
        val remainingNanos = (deadlineNanos - System.nanoTime()).coerceAtLeast(1L)
        val timeoutTask = BODY_TIMEOUT_SCHEDULER.schedule({
            timedOut.set(true)
            try { stream.close() } catch (_: Exception) {}
        }, remainingNanos, TimeUnit.NANOSECONDS)
        try {
            stream.use { input ->
                val status = response.statusCode()
                if (status == 404) return emptyList()
                if (status !in 200..299) {
                    val errBody = String(input.readNBytes(4096), Charsets.UTF_8)
                    if (timedOut.get()) throw HttpTimeoutException("Nomad response body timed out")
                    if (isNodeNotFound(status, errBody)) return emptyList()
                    throw ProviderError("NOMAD_HTTP_$status", status)
                }
                val buffered = input.buffered()
                buffered.mark(1)
                if (buffered.read() == -1) {
                    if (timedOut.get()) throw HttpTimeoutException("Nomad response body timed out")
                    return emptyList()
                }
                buffered.reset()
                val rows = COMPACT_JSON.decodeFromStream<List<AllocationStatusRow>>(buffered)
                if (timedOut.get()) throw HttpTimeoutException("Nomad response body timed out")
                return rows
            }
        } catch (error: Exception) {
            if (timedOut.get()) throw HttpTimeoutException("Nomad response body timed out").apply { initCause(error) }
            throw error
        } finally {
            timeoutTask.cancel(false)
        }
    }

    private fun requestRaw(
        method: String,
        path: String,
        body: JsonElement? = null,
        allowMissing: Boolean = false,
        query: String? = null,
    ): String? {
        val req = HttpRequest.newBuilder(buildUri(path, query))
            .timeout(requestTimeout)
            .header("X-Nomad-Token", Files.readString(tokenFile).trim())
            .header("Content-Type", "application/json")
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it.toString()) } ?: HttpRequest.BodyPublishers.noBody())
            .build()
        val response = client.send(req, HttpResponse.BodyHandlers.ofString())
        val notFound = isNodeNotFound(response.statusCode(), response.body())
        if (allowMissing && notFound) return null
        if (notFound) throw ProviderError(NODE_NOT_FOUND_CODE, 404)
        if (response.statusCode() !in 200..299) throw ProviderError("NOMAD_HTTP_${response.statusCode()}", response.statusCode())
        return response.body()
    }

    @Serializable
    private data class AllocationStatusRow(
        val ClientStatus: String? = null,
    )

    companion object {
        const val NODE_NOT_FOUND_CODE = "NOMAD_NODE_NOT_FOUND"
        private val ACTIVE_CLIENT_STATUSES = setOf("pending", "running", "unknown")
        private val COMPACT_JSON = Json { ignoreUnknownKeys = true }
        private val BODY_TIMEOUT_SCHEDULER = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "nomad-drain-body-timeout").apply { isDaemon = true }
        }

        /** Nomad returns HTTP 500 with body `node not found` (not 404) on POST /v1/node/<id>/{drain,eligibility,purge}. */
        internal fun isNodeNotFound(status: Int, body: String): Boolean =
            status == 404 || (status == 500 && body.trim().equals("node not found", ignoreCase = true))

        fun fromConfig(nomad: JsonObject): NomadHttpNodeDrain {
            val address = URI.create(nomad.text("address"))
            val tokenFile = Path.of(nomad.text("tokenFile"))
            val namespace = nomad.optional("namespace") ?: "default"
            val httpClient = if (address.scheme == "https") {
                tlsClient(
                    Path.of(nomad.text("keyStore")),
                    Path.of(nomad.text("trustStore")),
                    Path.of(nomad.text("passwordFile")),
                )
            } else {
                HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build()
            }
            return NomadHttpNodeDrain(address, tokenFile, httpClient, namespace)
        }

        private fun tlsClient(keys: Path, trust: Path, passwordFile: Path): HttpClient {
            val password = Files.readString(passwordFile).trimEnd('\r', '\n').toCharArray()
            try {
                fun load(path: Path) = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(path).use { load(it, password) } }
                val key = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(load(keys), password) }
                val ca = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(load(trust)) }
                val tls = SSLContext.getInstance("TLS").apply { init(key.keyManagers, ca.trustManagers, null) }
                return HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .sslContext(tls)
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build()
            } finally {
                password.fill('\u0000')
            }
        }

        private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
    }
}

/**
 * Self-scaling Hetzner Cloud adapter (`capacity-adapter hetzner CONFIG [--once]`).
 *
 * Because Hetzner Cloud has no managed instance groups, Cloud Functions, or Secrets Manager:
 * - Every 10 seconds it observes Hetzner servers labeled for each pool and writes [CapacityInventory] atomically.
 * - Independently, every 10 seconds it asks the coordinator for each pool's signed grant (`/capacity/grant/POOL`),
 *   verifies the grant with [CapacityGrants.verify], renews `eignex-lease-until` labels on active servers, creates
 *   servers up to `desired` (capped at `maxNodes`) using a fresh single-use coordinator bootstrap token for Nomad mTLS,
 *   retires any stuck unregistered server authorized by a schema-2 startup retirement grant, and drains+deletes only
 *   Nomad-empty nodes when scaling in.
 */
object HetznerCapacityAdapter {
    class ReconcileError(message: String) : RuntimeException(message)

    /** Renew a server's `eignex-lease-until` label whenever fewer than 20 minutes remain on its 30-minute lease. */
    const val LEASE_RENEW_THRESHOLD_SECONDS = 1200L
    const val DRAIN_DEADLINE_SECONDS = 60L
    /** Proactively stop placing new rows on a Hetzner server 10 minutes before its 6h lifetime cap. */
    const val LIFETIME_DRAIN_MARGIN_MS = 10 * 60_000L
    /** Hetzner Cloud bills servers in full started 1-hour increments. */
    const val BILLING_INCREMENT_MS = 3_600_000L
    /** Wait before deleting a previously-ready server whose Nomad node disappeared (e.g. purged after going down). */
    const val LOST_NODE_REAP_GRACE_MS = 120_000L

    /** Remaining milliseconds in the current [incrementMs] billing block, or [Long.MAX_VALUE] when unknown. */
    internal fun billingRemainingMs(createdAt: Long?, at: Long, incrementMs: Long = BILLING_INCREMENT_MS): Long {
        if (createdAt == null || createdAt <= 0L || incrementMs <= 0L) return Long.MAX_VALUE
        val elapsed = (at - createdAt).coerceAtLeast(0L)
        return incrementMs - (elapsed % incrementMs)
    }

    private val CAPACITY_EXHAUSTION_CODES = setOf(
        "resource_unavailable",
        "placement_error",
        "no_space_left_in_location",
    )

    private val random = SecureRandom()

    data class PoolDefinition(
        val pool: String,
        val nodeClass: String,
        val deploymentId: String,
        val ownership: String,
        val location: String,
        val serverType: String,
        val image: String,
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
        val firewallIds: List<Long>,
        val networkIds: List<Long>,
        val sshKeys: List<String>,
        val enableIpv4: Boolean,
        val enableIpv6: Boolean,
        val billingIncrementMs: Long = BILLING_INCREMENT_MS,
    )

    /** Parse and validate every Hetzner pool definition from [config], inheriting shared top-level fields. */
    fun definitions(config: JsonObject): List<PoolDefinition> {
        val shared = config.filterKeys { it != "pools" && it != "nomad" }
        val rawPools = (config["pools"] as? JsonArray)?.map { JsonObject(shared + (it as JsonObject)) }
            ?: listOf(shared.let(::JsonObject))
        if (rawPools.isEmpty()) throw CapacityRejected("configure at least one Hetzner pool")
        val contract = config.optional("contract")
        val parsed = rawPools.map { entry ->
            val pool = HetznerLabels.requireValue("pool", entry.text("pool"))
            val deployment = HetznerLabels.requireValue("deploymentId", entry.text("deploymentId"))
            val ownership = HetznerLabels.requireValue("ownership", entry.optional("ownership") ?: "eignex-$deployment-$pool")
            val maxNodes = entry.int("maxNodes")
            val vcpus = entry.int("vcpus")
            val memoryMiB = entry.int("memoryMiB")
            val bootstrapMemoryMiB = (entry["bootstrapMemoryMiB"] as? JsonPrimitive)?.intOrNull ?: memoryMiB
            if (maxNodes !in 1..1000 || vcpus <= 0 || memoryMiB <= 0 || bootstrapMemoryMiB <= 0) {
                throw CapacityRejected("invalid Hetzner pool limits")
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
            CapacityAdapter.checkContract(contract, pool, mapOf("maxNodes" to maxNodes, "vcpus" to vcpus, "memoryMiB" to memoryMiB),
                expectedStrings = mapOf("nodeClass" to nodeClass))
            PoolDefinition(
                pool = pool,
                nodeClass = nodeClass,
                deploymentId = deployment,
                ownership = ownership,
                location = entry.text("location"),
                serverType = entry.text("serverType"),
                image = entry.text("image"),
                vcpus = vcpus,
                memoryMiB = memoryMiB,
                bootstrapMemoryMiB = bootstrapMemoryMiB,
                maxNodes = maxNodes,
                architecture = entry.optional("architecture") ?: "x86_64",
                minimumFeatures = entry.optionalStringList("minimumFeatures") ?: listOf("avx2"),
                cpuFamily = entry.optional("cpuFamily"),
                reservedMHz = (entry["reservedMHz"] as? JsonPrimitive)?.intOrNull ?: 2000,
                workerImage = workerImage,
                workerEndpoint = workerEndpoint.trimEnd('/'),
                nomadServers = nomadServers,
                datacenter = entry.optional("datacenter") ?: "lab",
                firewallIds = entry.optionalLongList("firewallIds"),
                networkIds = entry.optionalLongList("networkIds"),
                sshKeys = entry.optionalStringList("sshKeys").orEmpty(),
                enableIpv4 = (entry["enableIpv4"] as? JsonPrimitive)?.booleanOrNull ?: true,
                enableIpv6 = (entry["enableIpv6"] as? JsonPrimitive)?.booleanOrNull ?: true,
                billingIncrementMs = ((entry["billingIncrementMs"] as? JsonPrimitive)?.longOrNull ?: BILLING_INCREMENT_MS).also {
                    if (it <= 0L) throw CapacityRejected("billingIncrementMs must be positive")
                },
            )
        }
        if (parsed.map { it.pool }.toSet().size != parsed.size) {
            throw CapacityRejected("configure distinct pools")
        }
        return parsed
    }

    /** Build one pool's [CapacityInventory] JSON from its currently listed Hetzner [servers]. */
    fun inventory(
        pool: PoolDefinition,
        servers: List<HetznerServer>,
        drainingIds: Set<Long> = emptySet(),
        failure: String? = null,
        shortageAt: Long? = null,
        at: () -> Long = System::currentTimeMillis,
    ): JsonObject {
        val owned = ownedServers(pool, servers)
        val instances = owned.map { server ->
            val draining = server.id in drainingIds || server.status in setOf("deleting", "off")
            HetznerLabels.capacityId(server.id) to draining
        }
        val activeCount = instances.count { !it.second }
        val now = at()
        val base = CapacityAdapter.observation(pool.pool, instances, activeCount, failure, now)
        val launchedById = owned.mapNotNull { s -> s.createdAt?.let { HetznerLabels.capacityId(s.id) to it } }.toMap()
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

    /** Render the cloud-init user-data script for one Hetzner worker using a single-use coordinator [bootstrapToken]. */
    fun renderUserData(pool: PoolDefinition, bootstrapToken: String): String {
        val nodeJson = buildJsonObject {
            put("provider", "hetzner")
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
            appendLine("exec /opt/eignex-lab/bootstrap-hetzner.sh '${shellSingleQuoted(pool.workerEndpoint)}' /etc/eignex-lab/node.json <<'EIGNEX_BOOTSTRAP_TOKEN'")
            appendLine(bootstrapToken)
            appendLine("EIGNEX_BOOTSTRAP_TOKEN")
        }
    }

    /** Result of one pool reconciliation pass. */
    data class ReconcileOutcome(
        val launched: List<Long> = emptyList(),
        val deleted: List<Long> = emptyList(),
        val renewed: List<Long> = emptyList(),
        val capacityExhausted: Boolean = false,
        val failure: String? = null,
    )

    /**
     * Reconcile one Hetzner pool against a fresh signed coordinator [grant]:
     * 1. Verify grant signature, pool, `maxNodes`, and freshness.
     * 2. Renew `eignex-lease-until` labels on live servers nearing threshold.
     * 3. Delete any stuck unregistered server authorized by schema-2 `startupRetirements`.
     * 4. Scale out by creating servers up to `desired` (each with a fresh one-time bootstrap token).
     * 5. Scale in by draining and deleting only empty Nomad nodes when `active > desired`.
     */
    fun reconcilePool(
        pool: PoolDefinition,
        grant: JsonElement,
        key: String,
        cloud: HetznerCloud,
        nomad: HetznerNodeDrain,
        issueBootstrapToken: (String) -> String,
        drainingIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        drainingNodes: MutableMap<Long, String> = ConcurrentHashMap(),
        seenReadyIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        missingSinceMs: MutableMap<Long, Long> = ConcurrentHashMap(),
        nowMs: () -> Long = System::currentTimeMillis,
        serverNameSuffix: () -> String = ::randomHexSuffix,
        seenNonces: MutableMap<String, Long>? = null,
        drainWaitMs: Long = 10_000L,
        sleepMs: (Long) -> Unit = Thread::sleep,
    ): ReconcileOutcome {
        val at = nowMs()
        val verified = CapacityGrants.verify(grant, key, pool.pool, pool.maxNodes, at, seenNonces = seenNonces)
        val desired = CapacityGrants.integer(verified["desired"])!!.toInt()
        val retirements = CapacityGrants.startupRetirements(verified)
        val nowSec = at / 1000L
        val leaseUntil = nowSec + CapacityGrants.LEASE_SECONDS

        val allServers = ownedServers(pool, cloud.listServers(HetznerLabels.selector(pool.deploymentId, pool.pool)))
        val presentIds = allServers.map { it.id }.toSet()
        drainingIds.retainAll(presentIds)
        drainingNodes.keys.retainAll(presentIds)
        seenReadyIds.retainAll(presentIds)
        missingSinceMs.keys.retainAll(presentIds)

        val renewed = mutableListOf<Long>()
        val deleted = mutableListOf<Long>()
        val launched = mutableListOf<Long>()

        fun awaitEmptyDrain(nodeId: String) {
            if (drainWaitMs <= 0L) return
            var waited = 0L
            while (waited < drainWaitMs && nomad.hasActiveAllocations(nodeId)) {
                val step = minOf(500L, drainWaitMs - waited)
                sleepMs(step)
                waited += step
            }
        }

        // 0. Finish any previously committed retirements (scale-in or startup) regardless of recalculated desired count.
        for (server in allServers.filter { it.id in drainingIds && it.status != "deleting" }) {
            val nodeId = drainingNodes[server.id]
            var missing = false
            if (nodeId != null && server.status != "off") {
                missing = try {
                    nomad.drain(nodeId, DRAIN_DEADLINE_SECONDS)
                    false
                } catch (error: ProviderError) {
                    if (error.status == 404) true else throw error
                }
                if (!missing) awaitEmptyDrain(nodeId)
            }
            cloud.deleteServer(server.id)
            if (nodeId != null) {
                if (!missing) {
                    try { nomad.purge(nodeId) } catch (_: Exception) {}
                }
                drainingNodes.remove(server.id)
            }
            seenReadyIds.remove(server.id)
            missingSinceMs.remove(server.id)
            deleted += server.id
        }

        // 0b. Reap powered-off Hetzner servers: Hetzner still bills `off` servers and they otherwise starve maxNodes.
        val offServers = allServers.filter { it.status == "off" && it.id !in drainingIds }
        if (offServers.isNotEmpty()) {
            val nomadByCap = runCatching { latestNomadNodes(nomad, pool.nodeClass) }.getOrDefault(emptyMap())
            for (server in offServers) {
                drainingIds += server.id
                cloud.deleteServer(server.id)
                nomadByCap[HetznerLabels.capacityId(server.id)]?.let { node ->
                    try { nomad.purge(node.id) } catch (_: Exception) {}
                }
                seenReadyIds.remove(server.id)
                missingSinceMs.remove(server.id)
                deleted += server.id
            }
        }

        val liveServers = allServers.filter { it.status !in setOf("deleting", "off") && it.id !in drainingIds }.toMutableList()

        // 1. Renew leases on servers staying active, enforce the 6h lifetime cap, proactively cordon aging servers,
        //    and reap previously-ready servers whose Nomad node has disappeared (e.g. purged after going down).
        val maxAgeMs = HetznerExpiry.DEFAULT_MAX_AGE_SECONDS * 1000L
        val lifetimeDrainAtMs = maxAgeMs - LIFETIME_DRAIN_MARGIN_MS
        val expiredIds = liveServers.filter { s -> s.createdAt != null && at - s.createdAt!! >= maxAgeMs }.mapTo(hashSetOf()) { it.id }
        val agingIds = liveServers.filter { s -> s.createdAt != null && at - s.createdAt!! >= lifetimeDrainAtMs }.mapTo(hashSetOf()) { it.id }
        if (desired > 0) {
            for (server in liveServers) {
                if (server.id in expiredIds) continue
                val currentLease = HetznerLabels.leaseUntil(server.labels)
                if (currentLease < nowSec + LEASE_RENEW_THRESHOLD_SECONDS) {
                    val updated = server.labels + HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, leaseUntil)
                    cloud.updateLabels(server.id, updated)
                    renewed += server.id
                }
            }
        }
        val nomadByCapForHealth = if (liveServers.isNotEmpty()) {
            runCatching { latestNomadNodes(nomad, pool.nodeClass) }.getOrNull()
        } else null
        if (nomadByCapForHealth != null) {
            for (server in liveServers) {
                val node = nomadByCapForHealth[HetznerLabels.capacityId(server.id)]
                if (node != null) {
                    missingSinceMs.remove(server.id)
                    if (node.status == "ready") seenReadyIds += server.id
                }
            }
        }

        fun retireServer(server: HetznerServer, node: NomadNodeSummary?, drainLive: Boolean) {
            val drainNode = node?.takeIf { drainLive && it.status != "down" }
            if (drainNode != null) drainingNodes[server.id] = drainNode.id
            drainingIds += server.id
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
            cloud.deleteServer(server.id)
            if (node != null && !missing) {
                try { nomad.purge(node.id) } catch (_: Exception) {}
            }
            drainingNodes.remove(server.id)
            seenReadyIds.remove(server.id)
            missingSinceMs.remove(server.id)
            liveServers.removeAll { it.id == server.id }
            deleted += server.id
        }

        for (server in liveServers.toList()) {
            val node = nomadByCapForHealth?.get(HetznerLabels.capacityId(server.id))
            if (server.id in expiredIds) {
                if (node != null && node.status != "down" && node.eligible && !node.draining) {
                    try { nomad.setEligibility(node.id, false) } catch (_: Exception) {}
                }
                retireServer(server, node, drainLive = true)
            } else if (nomadByCapForHealth != null) {
                if (server.id in agingIds) {
                    if (node == null || node.status == "down") {
                        retireServer(server, node, drainLive = false)
                    } else {
                        if (node.eligible && !node.draining) {
                            try {
                                nomad.setEligibility(node.id, false)
                            } catch (error: ProviderError) {
                                if (error.status == 404) {
                                    retireServer(server, null, drainLive = false)
                                }
                                continue
                            } catch (_: Exception) { continue }
                        }
                        // Once an aging server drains empty (verified after cordoning), retire it immediately so Step 3
                        // can launch a fresh replacement instead of stranding the pool at maxNodes until hard expiry.
                        if (!nomad.hasActiveAllocations(node.id)) {
                            retireServer(server, node, drainLive = true)
                        }
                    }
                } else if (node == null && server.id in seenReadyIds) {
                    val missingSince = missingSinceMs.putIfAbsent(server.id, at) ?: at
                    if (at - missingSince >= LOST_NODE_REAP_GRACE_MS) {
                        retireServer(server, null, drainLive = false)
                    }
                } else if (node != null && desired >= liveServers.size && node.status == "ready" && !node.eligible && !node.draining) {
                    // Recover a zombie ineligible node left behind if the adapter crashed between cordoning and rollback.
                    try { nomad.setEligibility(node.id, true) } catch (_: Exception) {}
                }
            }
        }

        // 2. Apply authorized schema-2 startup retirements (stuck servers that never joined Nomad).
        for ((capacityId, expectedLaunchMs) in retirements) {
            val serverId = HetznerLabels.parseCapacityId(capacityId) ?: continue
            val server = liveServers.firstOrNull { it.id == serverId } ?: continue
            val createdAt = server.createdAt
            if (createdAt != null && kotlin.math.abs(createdAt - expectedLaunchMs) > 60_000L) continue
            drainingIds += server.id
            cloud.deleteServer(server.id)
            liveServers.removeAll { it.id == server.id }
            deleted += server.id
        }

        // 3. Scale out up to desired, never exceeding pool.maxNodes across all existing provider servers.
        var capacityExhausted = false
        var failure: String? = null
        var totalServers = allServers.size - deleted.size
        val toLaunch = minOf(
            (desired - liveServers.size).coerceAtLeast(0),
            (pool.maxNodes - totalServers).coerceAtLeast(0),
        )
        for (i in 0 until toLaunch) {
            try {
                val token = issueBootstrapToken(pool.pool)
                val userData = renderUserData(pool, token)
                val name = serverName(pool.pool, serverNameSuffix())
                val created = cloud.createServer(
                    HetznerCreateSpec(
                        name = name,
                        serverType = pool.serverType,
                        image = pool.image,
                        location = pool.location,
                        userData = userData,
                        labels = HetznerLabels.serverLabels(pool.deploymentId, pool.pool, pool.ownership, leaseUntil),
                        firewallIds = pool.firewallIds,
                        networkIds = pool.networkIds,
                        sshKeys = pool.sshKeys,
                        enableIpv4 = pool.enableIpv4,
                        enableIpv6 = pool.enableIpv6,
                    )
                )
                liveServers += created
                totalServers++
                launched += created.id
            } catch (error: ProviderError) {
                if (error.code in CAPACITY_EXHAUSTION_CODES) {
                    capacityExhausted = true
                    failure = "Hetzner capacity unavailable (${error.code})"
                    break
                }
                throw error
            }
        }

        // 4. Scale in: only drain and delete registered Nomad nodes that are completely empty.
        val excess = (liveServers.size - desired).coerceAtLeast(0)
        if (excess > 0) {
            val nomadByCapacityId = latestNomadNodes(nomad, pool.nodeClass)
            // The grant may have dropped unused launches. Unregistered servers cannot substitute for
            // the registered workers the policy kept, including those still inside a paid billing block.
            val registered = liveServers.count { HetznerLabels.capacityId(it.id) in nomadByCapacityId }
            val removable = (registered - desired).coerceAtLeast(0)
            var removed = 0
            // Prefer servers closest to their hourly billing boundary first, breaking ties by oldest launch then id.
            val candidates = liveServers.sortedWith(
                compareBy<HetznerServer> { billingRemainingMs(it.createdAt, at, pool.billingIncrementMs) }
                    .thenBy { it.createdAt ?: Long.MAX_VALUE }
                    .thenBy { it.id }
            )
            for (server in candidates) {
                if (removed >= removable) break
                val capacityId = HetznerLabels.capacityId(server.id)
                val node = nomadByCapacityId[capacityId] ?: continue
                if (nomad.hasActiveAllocations(node.id)) continue
                var nodeMissing = false
                // Fence new placements first, then re-verify emptiness before deleting the server.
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
                        // Commit before drain or delete. Step 0 retries either operation regardless of desired.
                        drainingNodes[server.id] = node.id
                        drainingIds += server.id
                    } finally {
                        // An allocation race or a failed recheck must undo only our own eligibility change.
                        if (node.eligible && server.id !in drainingIds) {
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
                    cloud.deleteServer(server.id)
                    if (!missing) {
                        try { nomad.purge(node.id) } catch (_: Exception) {}
                    }
                    drainingNodes.remove(server.id)
                } else {
                    drainingIds += server.id
                    cloud.deleteServer(server.id)
                }
                seenReadyIds.remove(server.id)
                missingSinceMs.remove(server.id)
                deleted += server.id
                removed++
            }
        }

        return ReconcileOutcome(launched, deleted, renewed, capacityExhausted, failure)
    }

    /** Publish every configured pool's inventory atomically. */
    fun publish(config: JsonObject, observe: (PoolDefinition) -> JsonObject) {
        val started = System.nanoTime()
        val observations = CapacityAdapter.parallel(definitions(config), observe)
        val value = CapacityAdapter.merge(observations)
        if (System.nanoTime() - started > CapacityAdapter.FRESHNESS_MS * 1_000_000) {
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
        val tokenPath = Path.of(config.text("tokenFile"))
        val cloud = HetznerRestCloud({ Files.readString(tokenPath).trim() })
        val nomad = NomadHttpNodeDrain.fromConfig(config.getValue("nomad").jsonObject)
        val coordinator = config.text("coordinator")
        val capacityTokenFile = Path.of(config.text("capacityTokenFile"))
        val drainingByPool = ConcurrentHashMap<String, MutableSet<Long>>()
        val drainingNodesByPool = ConcurrentHashMap<String, MutableMap<Long, String>>()
        val seenReadyByPool = ConcurrentHashMap<String, MutableSet<Long>>()
        val missingSinceByPool = ConcurrentHashMap<String, MutableMap<Long, Long>>()
        val failuresByPool = ConcurrentHashMap<String, String>()
        val shortagesByPool = ConcurrentHashMap<String, Long>()
        val latestServers = ConcurrentHashMap<String, List<HetznerServer>>()
        val seenNonces = ConcurrentHashMap<String, Long>()
        val observedAt = AtomicReference<Long?>(null)

        // Retain prior shortage timestamps across restarts so repeated observations do not extend them.
        runCatching { Json.decodeFromString<CapacityInventory>(Files.readString(Path.of(config.text("inventoryFile")))) }
            .getOrNull()?.capacityErrors?.forEach { (pool, error) ->
                if (error.code == "UnfulfillableCapacity") shortagesByPool[pool] = error.at
            }

        val inventoryLock = Any()
        fun publishInventory() = synchronized(inventoryLock) {
            publish(config) { pool ->
                val servers = cloud.listServers(HetznerLabels.selector(pool.deploymentId, pool.pool))
                latestServers[pool.pool] = servers
                val draining = drainingByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap.newKeySet() }
                val entry = inventory(
                    pool,
                    servers,
                    drainingIds = draining,
                    failure = failuresByPool[pool.pool],
                    shortageAt = shortagesByPool[pool.pool],
                )
                val recorded = ((entry["capacityErrors"] as? JsonObject)?.get(pool.pool) as? JsonObject)
                    ?.get("at")?.jsonPrimitive?.longOrNull
                if (recorded != null) shortagesByPool[pool.pool] = recorded else shortagesByPool.remove(pool.pool)
                entry
            }
            observedAt.set(System.nanoTime())
        }

        return CapacityAdapter.loop(
            "Hetzner",
            once,
            inventory = ::publishInventory,
            renewal = {
                val last = observedAt.get()?.takeIf { System.nanoTime() - it in 0..CapacityAdapter.FRESHNESS_MS * 1_000_000 }
                    ?: throw CapacityRejected("provider inventory not fresh for reconciliation")
                val key = Files.readString(capacityTokenFile).trim()
                var mutated = false
                val failed = pools.mapNotNull { pool ->
                    try {
                        val grant = CapacityAdapter.grant(coordinator, pool.pool, key)
                        val draining = drainingByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap.newKeySet() }
                        val drainingNodes = drainingNodesByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap() }
                        val seenReady = seenReadyByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap.newKeySet() }
                        val missingSince = missingSinceByPool.computeIfAbsent(pool.pool) { ConcurrentHashMap() }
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
                        )
                        if (outcome.deleted.isNotEmpty() || outcome.launched.isNotEmpty()) mutated = true
                        if (outcome.capacityExhausted) {
                            shortagesByPool.putIfAbsent(pool.pool, System.currentTimeMillis())
                            outcome.failure?.let { failuresByPool[pool.pool] = it }
                        } else {
                            failuresByPool.remove(pool.pool)
                            if (outcome.launched.isNotEmpty()) shortagesByPool.remove(pool.pool)
                        }
                        null
                    } catch (error: Exception) {
                        pool.pool to CapacityAdapter.code(error)
                    }
                }
                if (mutated) {
                    // Refresh inventory immediately after launches or deletions so the coordinator does not evaluate
                    // stale pre-deletion instances as UNAVAILABLE and bounce desired back up before the next 10s poll.
                    runCatching { publishInventory() }.onFailure { error ->
                        println("Hetzner capacity adapter post-reconcile inventory refresh failed: ${describe(error)}")
                    }
                }
                if (failed.isNotEmpty()) {
                    throw ReconcileError("capacity reconciliation held for " + failed.joinToString(", ") { (p, r) -> "$p=$r" })
                }
            },
            describe = ::describe,
        )
    }

    private fun latestNomadNodes(nomad: HetznerNodeDrain, nodeClass: String): Map<String, NomadNodeSummary> =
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

    private fun ownedServers(pool: PoolDefinition, servers: List<HetznerServer>): List<HetznerServer> =
        servers.filter {
            it.labels[HetznerLabels.MANAGED] == "true" &&
                it.labels[HetznerLabels.DEPLOYMENT] == pool.deploymentId &&
                it.labels[HetznerLabels.POOL] == pool.pool &&
                it.labels[HetznerLabels.OWNERSHIP] == pool.ownership
        }

    internal fun serverName(pool: String, suffix: String): String {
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

    private fun JsonObject.optionalLongList(name: String): List<Long> =
        (this[name] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content.toLong() }
}

/**
 * Standalone Hetzner server expiry CLI (`eignex-lab hetzner-expire --deployment ID [--pool POOL] [--max-age-hours 6] [--token-file FILE]`).
 * Reads the Hetzner API token from `--token-file` or `HCLOUD_TOKEN`. Designed for an independent scheduled watchdog
 * (for example GitHub Actions or an external cron/cloud function) when the Mac coordinator goes offline.
 */
object HetznerExpireCli {
    fun main(args: List<String>): Int = runCatching {
        var deployment: String? = null
        var pool: String? = null
        var maxAgeHours = 6L
        var tokenFile: String? = null
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--deployment" -> deployment = args.getOrNull(++i) ?: error("--deployment requires a value")
                "--pool" -> pool = args.getOrNull(++i) ?: error("--pool requires a value")
                "--max-age-hours" -> maxAgeHours = (args.getOrNull(++i) ?: error("--max-age-hours requires a value")).toLong()
                "--token-file" -> tokenFile = args.getOrNull(++i) ?: error("--token-file requires a value")
                else -> error("unknown option ${args[i]}")
            }
            i++
        }
        val dep = requireNotNull(deployment?.takeIf { it.isNotBlank() }) {
            "usage: eignex-lab hetzner-expire --deployment ID [--pool POOL] [--max-age-hours 6] [--token-file FILE]"
        }
        val token = tokenFile?.let { Files.readString(Path.of(it)).trim() }
            ?: System.getenv("HCLOUD_TOKEN")?.trim()
        require(!token.isNullOrBlank()) { "provide --token-file or HCLOUD_TOKEN" }
        val cloud = HetznerRestCloud({ token })
        val summary = HetznerExpiry.expire(cloud, dep, pool, maxAgeSeconds = maxAgeHours * 3600L)
        println(summary.toString())
        0
    }.getOrElse { error ->
        System.err.println("hetzner-expire: ${error.message}")
        2
    }
}
