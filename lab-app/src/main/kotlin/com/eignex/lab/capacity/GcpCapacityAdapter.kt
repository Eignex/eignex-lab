package com.eignex.lab.capacity

import com.eignex.lab.capacity.CapacityAdapter.optional
import com.eignex.lab.capacity.CapacityAdapter.text
import com.eignex.lab.cloud.CapacityGrants
import com.eignex.lab.cloud.CapacityRejected
import com.eignex.lab.cloud.ProviderError
import com.eignex.lab.cloud.ProviderHttp
import com.eignex.lab.cloud.gcp.GcpCloud
import com.eignex.lab.cloud.gcp.GcpRestCloud
import com.eignex.lab.cloud.gcp.GoogleTokens
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * The GCP adapter (`capacity-adapter gcp CONFIG`): Application Default Credentials impersonating the adapter's
 * service account (`serviceAccount`), never a downloaded key. The configuration names `inventoryFile`,
 * `capacityTokenFile`, `coordinator`, optionally the lab's `contract`, and either one pool (`PROJECT`, `ZONE`,
 * `GROUP`, `POOL`, `OWNERSHIP`, `BUCKET`, `renewUrl`, `serviceAccount`, optional `MAX_NODES`) or a fleet of them
 * under `pools`, each entry overriding the shared settings.
 */
object GcpCapacityAdapter {
    /** Renewal failures by pool: only pool names and bounded codes, never grants, credentials or provider bodies. */
    class RenewalError(message: String) : RuntimeException(message)

    /** A managed instance group's observed size, used to skip unnecessary renewals of idle closed pools. */
    data class GroupState(val targetSize: Int, val instanceCount: Int)

    /** How long a renewal invocation may take: a cold Java Cloud Run function starts within a few seconds. */
    val INVOKE_TIMEOUT: Duration = Duration.ofSeconds(30)
    /** Debounce steady-state GCP IAM lease renewals (10m of the 30m lease, leaving a 20m safety margin). */
    const val RENEW_DEBOUNCE_MS = 10 * 60_000L

    private val SPOT_SHORTAGE_CODES = setOf(
        "ZONE_RESOURCE_POOL_EXHAUSTED",
        "ZONE_RESOURCE_POOL_EXHAUSTED_WITH_DETAILS",
        "RESOURCE_POOL_EXHAUSTED",
    )
    private val DRAINING_ACTIONS = setOf("DELETING", "ABANDONING", "RECREATING")
    private val DRAINING_INSTANCE_STATUSES = setOf("STOPPING", "STOPPED", "SUSPENDING", "SUSPENDED", "TERMINATED")

    /** The pool definitions of [config]: each `pools` entry over the shared settings, or the one pool it names. */
    fun definitions(config: JsonObject): List<JsonObject> {
        val shared = config.filterKeys { it != "pools" }
        val pools = (config["pools"] as? JsonArray)?.map { JsonObject(shared + (it as JsonObject)) } ?: listOf(config)
        val distinctPools = pools.map { it.text("POOL") }.toSet().size == pools.size
        val distinctGroups = pools.map { Triple(it.text("PROJECT"), it.text("ZONE"), it.text("GROUP")) }.toSet().size == pools.size
        if (pools.isEmpty() || !distinctPools || !distinctGroups) {
            throw CapacityRejected("configure distinct pools and groups")
        }
        // With the lab's pool contract (`eignex-lab capacity-export`), every pool configured here must be one of its pools.
        val contract = config.optional("contract")
        for (pool in pools) {
            val expected = (pool["MAX_NODES"] as? JsonPrimitive)?.content?.toInt()?.let { mapOf("maxNodes" to it) } ?: emptyMap()
            CapacityAdapter.checkContract(contract, pool.text("POOL"), expected)
        }
        return pools
    }

    /**
     * The pool's inventory as the managed group lists it, observed at [at] milliseconds.
     * Spot capacity exhaustion errors map to `UnfulfillableCapacity`, retaining [previousShortageAt] within
     * [SpotFallback.RETRY_SPOT_MS] so repeated observations do not endlessly extend the shortage window.
     */
    fun inventory(cloud: GcpCloud, at: () -> Long = System::currentTimeMillis): JsonObject =
        inventory(cloud, previousShortageAt = null, at = at).first

    internal fun inventory(cloud: GcpCloud, previousShortageAt: Long?, at: () -> Long = System::currentTimeMillis): Pair<JsonObject, GroupState> {
        val group = cloud.owned()
        val items = cloud.managedInstances()
        val targetSize = group.getValue("targetSize").jsonPrimitive.content.toInt()
        val launchedById = HashMap<String, Long>()
        val instances = items.mapIndexed { index, item ->
            fun text(name: String) = (item[name] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }
            val id = (text("instance") ?: ("booting-" + (text("name") ?: index.toString()))).removePrefix("https://www.googleapis.com/compute/v1/")
            val draining = text("currentAction") in DRAINING_ACTIONS || text("instanceStatus") in DRAINING_INSTANCE_STATUSES
            val createdRaw = text("creationTimestamp")
                ?: ((item["version"] as? JsonObject)?.get("creationTimestamp") as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }
            createdRaw?.let { raw -> runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrNull() }
                ?.let { launchedById[id] = it }
            id to draining
        }
        val attemptErrors = items.flatMap { item ->
            val attempt = item["lastAttempt"] as? JsonObject
            ((attempt?.get("errors") as? JsonObject)?.get("errors") as? JsonArray).orEmpty().map { it as JsonObject }
        }
        val messages = attemptErrors.map { error ->
            ((error["message"] as? JsonPrimitive)?.content ?: "capacity unavailable").take(500)
        }
        val hasSpotShortage = attemptErrors.any { error ->
            (error["code"] as? JsonPrimitive)?.content in SPOT_SHORTAGE_CODES
        }
        val now = at()
        val pool = cloud.config.getValue("POOL")
        val observed = CapacityAdapter.observation(pool, instances, targetSize, messages.joinToString("; "), now)
        val enrichedInstances = if (launchedById.isEmpty()) observed.getValue("instances") else JsonArray(
            (observed.getValue("instances") as JsonArray).map { element ->
                val obj = element.jsonObject
                val id = obj.getValue("id").jsonPrimitive.content
                val launchedAt = launchedById[id]
                if (launchedAt != null) JsonObject(obj + ("launchedAt" to JsonPrimitive(launchedAt))) else obj
            }
        )
        val retainedShortage = previousShortageAt?.takeIf { now - it in 0..SpotFallback.RETRY_SPOT_MS }
        val shortageAt = when {
            hasSpotShortage -> retainedShortage ?: now
            targetSize == 0 -> retainedShortage
            else -> null
        }
        val capacityErrors = if (shortageAt != null) {
            buildJsonObject { put(pool, buildJsonObject { put("code", "UnfulfillableCapacity"); put("at", shortageAt) }) }
        } else JsonObject(emptyMap())
        return JsonObject(observed + ("instances" to enrichedInstances) + ("capacityErrors" to capacityErrors)) to GroupState(targetSize, items.size)
    }

    fun publish(cloud: GcpCloud, inventoryFile: Path) {
        val started = System.nanoTime()
        val value = inventory(cloud)
        check(System.nanoTime() - started <= CapacityAdapter.FRESHNESS_MS * 1_000_000) { "inventory freshness bound exceeded" }
        CapacityAdapter.writeAtomic(inventoryFile, value)
    }

    /**
     * Publish every configured pool's inventory as one, observed concurrently so a larger fleet does not age past the
     * coordinator's freshness bound; a pool that cannot be observed publishes nothing.
     */
    fun publish(config: JsonObject, observe: (JsonObject) -> JsonObject) {
        val started = System.nanoTime()
        val observations = CapacityAdapter.parallel(definitions(config), observe)
        val value = CapacityAdapter.merge(observations)
        if (System.nanoTime() - started > CapacityAdapter.FRESHNESS_MS * 1_000_000) {
            throw CapacityRejected("inventory request exceeded freshness bound")
        }
        CapacityAdapter.writeAtomic(Path.of(config.text("inventoryFile")), value)
    }

    /** Ask the coordinator for one pool's grant and post it to its renewal function with a fresh identity token. */
    fun renew(config: JsonObject, idToken: () -> String, http: ProviderHttp = ProviderHttp.shared) {
        val key = Files.readString(Path.of(config.text("capacityTokenFile"))).trim()
        val grant = CapacityAdapter.grant(config.text("coordinator"), config.text("POOL"), key)
        postGrant(config.text("renewUrl"), grant, idToken, http)
    }

    /**
     * Ask the coordinator for each pool's grant and post it to its renewal function: distinct projects run concurrently
     * while pools sharing a GCP project renew sequentially so their project IAM policy etags do not contend; one pool's
     * failure never holds another's renewal. Idle pools at size zero with a verified zero-demand grant skip the cloud call.
     */
    fun renew(config: JsonObject, invoke: (JsonObject, JsonElement) -> Unit,
              grant: (String, String) -> JsonElement = { pool, key -> CapacityAdapter.grant(config.text("coordinator"), pool, key) },
              groups: Map<String, GroupState> = emptyMap(),
              lastRenewed: MutableMap<String, Pair<Long, Long>>? = null,
              nowMs: () -> Long = System::currentTimeMillis) {
        val pools = definitions(config)
        val key = Files.readString(Path.of(config.text("capacityTokenFile"))).trim()
        val byProject = pools.groupBy { it.text("PROJECT") }.values.toList()
        val failed = CapacityAdapter.parallel(byProject, CapacityAdapter.renewalPool) { projectPools ->
            projectPools.mapNotNull { pool ->
                val name = pool.text("POOL")
                try {
                    val now = nowMs()
                    val authorization = grant(name, key)
                    val desired = verifiedDesired(authorization, key, name, now)
                    if (!needsRenewal(groups[name], authorization, key, name, now)) return@mapNotNull null
                    if (lastRenewed != null && desired != null && desired.second.isEmpty()) {
                        val prior = lastRenewed[name]
                        if (prior != null && now - prior.first in 0 until RENEW_DEBOUNCE_MS && desired.first <= prior.second) {
                            return@mapNotNull null
                        }
                    }
                    invoke(pool, authorization)
                    if (lastRenewed != null && desired != null) {
                        lastRenewed[name] = now to desired.first
                    }
                    null
                } catch (error: Exception) {
                    name to CapacityAdapter.code(error)
                }
            }
        }.flatten()
        if (failed.isNotEmpty()) {
            throw RenewalError("capacity renewal held for " + failed.joinToString(", ") { (pool, reason) -> "$pool=$reason" })
        }
    }

    private fun verifiedDesired(grant: JsonElement, key: String, pool: String, at: Long): Pair<Long, List<Pair<String, Long>>>? = try {
        val envelope = grant as JsonObject
        val raw = Base64.getUrlDecoder().decode((envelope.getValue("payload") as JsonPrimitive).content)
        val fields = Json.parseToJsonElement(raw.toString(Charsets.UTF_8)) as JsonObject
        val maximum = CapacityGrants.integer(fields["maxNodes"])?.takeIf { it in 1..1000 }?.toInt() ?: return null
        val verified = CapacityGrants.verify(grant, key, pool, maximum, at)
        val desired = CapacityGrants.integer(verified["desired"]) ?: return null
        desired to CapacityGrants.startupRetirements(verified)
    } catch (_: Exception) {
        null
    }

    /** Idle zero-sized pools need no IAM lease renewal. Unknown observations or grants still go to the cloud verifier. */
    internal fun needsRenewal(state: GroupState?, grant: JsonElement, key: String, pool: String, at: Long = System.currentTimeMillis()): Boolean {
        if (state == null || state.targetSize != 0 || state.instanceCount != 0) return true
        return try {
            val envelope = grant as JsonObject
            val raw = Base64.getUrlDecoder().decode((envelope.getValue("payload") as JsonPrimitive).content)
            val fields = Json.parseToJsonElement(raw.toString(Charsets.UTF_8)) as JsonObject
            val maximum = CapacityGrants.integer(fields["maxNodes"])?.takeIf { it in 1..1000 }?.toInt() ?: return true
            val verified = CapacityGrants.verify(grant, key, pool, maximum, at)
            CapacityGrants.integer(verified["desired"]) != 0L || CapacityGrants.startupRetirements(verified).isNotEmpty()
        } catch (_: Exception) {
            true
        }
    }

    /** What is safe to log of [error]: its bounded code, and the message of this adapter's own refusals. */
    fun describe(error: Throwable): String = when (error) {
        is RenewalError, is CapacityRejected -> "${error.javaClass.simpleName}: ${error.message}"
        else -> CapacityAdapter.code(error)
    }

    private fun postGrant(renewUrl: String, grant: JsonElement, idToken: () -> String, http: ProviderHttp = ProviderHttp.shared) {
        val token = idToken()
        val response = http.exchange("POST", URI(renewUrl), grant.toString().toByteArray(), INVOKE_TIMEOUT, attemptsOnce) {
            mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json")
        }
        if (response.status !in 200..299) throw ProviderError(null, response.status)
        Json.parseToJsonElement(response.text)
    }

    /** Renewal posts once per round; the next round, ten seconds later, is its retry. */
    private val attemptsOnce = { _: com.eignex.lab.cloud.ProviderResponse -> false }

    fun run(config: JsonObject, once: Boolean): Int {
        val pools = definitions(config)
        val sourceTokens = GoogleTokens.application()
        val impersonated = pools.map { it.text("serviceAccount") }.distinct()
            .associateWith { account -> GoogleTokens.Impersonated(sourceTokens, account) }
        val clouds = pools.associate { pool ->
            val values = pool.mapValues { (_, value) -> (value as? JsonPrimitive)?.content ?: value.toString() }
            pool.text("POOL") to GcpRestCloud(values, impersonated.getValue(pool.text("serviceAccount")))
        }
        val observed = AtomicReference<Pair<Long, Map<String, GroupState>>?>()
        val shortages = ConcurrentHashMap<String, Long>()
        val lastRenewed = ConcurrentHashMap<String, Pair<Long, Long>>()
        // Keep the original shortage timestamp across restarts; repeatedly observing a pool must not extend it.
        runCatching { Json.decodeFromString<CapacityInventory>(Files.readString(Path.of(config.text("inventoryFile")))) }.getOrNull()
            ?.capacityErrors?.forEach { (pool, error) ->
                if (error.code == "UnfulfillableCapacity") shortages[pool] = error.at
            }
        return CapacityAdapter.loop("GCP", once,
            {
                val states = ConcurrentHashMap<String, GroupState>()
                publish(config) { pool ->
                    val name = pool.text("POOL")
                    val (entry, state) = inventory(clouds.getValue(name), shortages[name])
                    states[name] = state
                    val recorded = ((entry["capacityErrors"] as? JsonObject)?.get(name) as? JsonObject)?.get("at")?.jsonPrimitive?.longOrNull
                    if (recorded != null) shortages[name] = recorded else shortages.remove(name)
                    entry
                }
                observed.set(System.nanoTime() to states.toMap())
            },
            {
                val sample = observed.get()?.takeIf { System.nanoTime() - it.first in 0..CapacityAdapter.FRESHNESS_MS * 1_000_000 }
                    ?: throw CapacityRejected("provider inventory not fresh for renewal")
                renew(config, { pool, grant ->
                    val url = pool.text("renewUrl")
                    postGrant(url, grant, { impersonated.getValue(pool.text("serviceAccount")).idToken(url) })
                }, groups = sample.second, lastRenewed = if (once) null else lastRenewed)
            }, ::describe)
    }
}
