package com.eignex.lab.cloud.hetzner

import com.eignex.lab.cloud.CapacityGrants
import com.eignex.lab.cloud.CapacityRejected
import com.eignex.lab.cloud.ProviderError
import com.eignex.lab.cloud.ProviderHttp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.time.Instant

/** One Hetzner Cloud server as returned by the REST API. */
data class HetznerServer(
    val id: Long,
    val name: String,
    val status: String,
    val serverType: String,
    val location: String,
    val createdAt: Long?,
    val labels: Map<String, String>,
)

/** Parameters to create one disposable Hetzner Cloud worker server. */
data class HetznerCreateSpec(
    val name: String,
    val serverType: String,
    val image: String,
    val location: String,
    val userData: String,
    val labels: Map<String, String>,
    val firewallIds: List<Long> = emptyList(),
    val networkIds: List<Long> = emptyList(),
    val sshKeys: List<String> = emptyList(),
    val enableIpv4: Boolean = true,
    val enableIpv6: Boolean = true,
)

/** Narrow Hetzner Cloud API contract used by the self-scaling capacity adapter and independent expiry watchdog. */
interface HetznerCloud {
    fun listServers(labelSelector: String): List<HetznerServer>
    fun createServer(spec: HetznerCreateSpec): HetznerServer
    fun deleteServer(id: Long)
    fun updateLabels(id: Long, labels: Map<String, String>)
}

/** Standard ownership and lease labels applied to every Hetzner Cloud server managed by eignex-lab. */
object HetznerLabels {
    const val MANAGED = "eignex-managed"
    const val DEPLOYMENT = "eignex-deployment"
    const val POOL = "eignex-pool"
    const val OWNERSHIP = "eignex-ownership"
    const val LEASE_UNTIL = "eignex-lease-until"

    private val LABEL_VALUE = Regex("^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$")

    /** Validate that [value] is a legal Hetzner Cloud label value (1..63 chars, alphanumeric ends). */
    fun requireValue(name: String, value: String): String {
        if (!LABEL_VALUE.matches(value)) {
            throw CapacityRejected("invalid Hetzner label $name")
        }
        return value
    }

    /** Label selector matching all managed servers in [deployment], optionally restricted to [pool]. */
    fun selector(deployment: String, pool: String? = null): String {
        val dep = requireValue("deployment", deployment)
        val base = "$MANAGED=true,$DEPLOYMENT=$dep"
        return if (pool == null) base else "$base,$POOL=${requireValue("pool", pool)}"
    }

    /** Complete label map for a newly created server belonging to [deployment]/[pool] with [ownership] and [leaseUntil]. */
    fun serverLabels(deployment: String, pool: String, ownership: String, leaseUntil: Long): Map<String, String> = mapOf(
        MANAGED to "true",
        DEPLOYMENT to requireValue("deployment", deployment),
        POOL to requireValue("pool", pool),
        OWNERSHIP to requireValue("ownership", ownership),
        LEASE_UNTIL to leaseUntil.toString(),
    )

    /** Parse `eignex-lease-until` epoch seconds from [labels], or 0 when absent/unreadable. */
    fun leaseUntil(labels: Map<String, String>): Long = labels[LEASE_UNTIL]?.trim()?.toLongOrNull() ?: 0L

    /** The capacity instance ID that both the adapter inventory and host bootstrap use for server [id]. */
    fun capacityId(id: Long): String = "hetzner/$id"

    /** Extract numeric Hetzner server ID from a capacity instance ID (`hetzner/<id>`), or null. */
    fun parseCapacityId(capacityId: String): Long? =
        capacityId.removePrefix("hetzner/").takeIf { it != capacityId }?.toLongOrNull()
}

/** [HetznerCloud] over `https://api.hetzner.cloud/v1`, authenticated with a project Bearer API token. */
class HetznerRestCloud(
    private val token: () -> String,
    private val http: ProviderHttp = ProviderHttp.shared,
    baseUrl: String = "https://api.hetzner.cloud/v1",
) : HetznerCloud {
    private val base = baseUrl.trimEnd('/')

    override fun listServers(labelSelector: String): List<HetznerServer> {
        val result = mutableListOf<HetznerServer>()
        var page = 1
        while (true) {
            val response = request(
                "GET",
                "/servers",
                mapOf("label_selector" to labelSelector, "per_page" to "50", "page" to page.toString()),
            )
            (response["servers"] as? JsonArray).orEmpty().forEach { element ->
                result += parseServer(element.jsonObject)
            }
            val next = ((response["meta"] as? JsonObject)?.get("pagination") as? JsonObject)
                ?.get("next_page")?.jsonPrimitive?.intOrNull
            if (next == null || next <= page) break
            page = next
        }
        return result
    }

    override fun createServer(spec: HetznerCreateSpec): HetznerServer {
        val body = buildJsonObject {
            put("name", spec.name)
            put("server_type", spec.serverType)
            val imageId = spec.image.toLongOrNull()
            if (imageId != null) put("image", imageId) else put("image", spec.image)
            put("location", spec.location)
            put("start_after_create", true)
            put("user_data", spec.userData)
            put("labels", JsonObject(spec.labels.mapValues { JsonPrimitive(it.value) }))
            put("public_net", buildJsonObject {
                put("enable_ipv4", spec.enableIpv4)
                put("enable_ipv6", spec.enableIpv6)
            })
            if (spec.firewallIds.isNotEmpty()) {
                put("firewalls", buildJsonArray {
                    spec.firewallIds.forEach { id -> add(buildJsonObject { put("firewall", id) }) }
                })
            }
            if (spec.networkIds.isNotEmpty()) {
                put("networks", buildJsonArray { spec.networkIds.forEach { add(JsonPrimitive(it)) } })
            }
            if (spec.sshKeys.isNotEmpty()) {
                put("ssh_keys", buildJsonArray { spec.sshKeys.forEach { add(JsonPrimitive(it)) } })
            }
        }.toString()
        val response = request("POST", "/servers", body = body)
        return parseServer(response.getValue("server").jsonObject)
    }

    override fun deleteServer(id: Long) {
        val response = exchange("DELETE", "/servers/$id", emptyMap(), null)
        if (response.status == 404) return
        if (response.status !in 200..299) throw ProviderError(errorCode(response.text), response.status)
    }

    override fun updateLabels(id: Long, labels: Map<String, String>) {
        val body = buildJsonObject {
            put("labels", JsonObject(labels.mapValues { JsonPrimitive(it.value) }))
        }.toString()
        request("PUT", "/servers/$id", body = body)
    }

    private fun request(method: String, path: String, query: Map<String, String> = emptyMap(), body: String? = null): JsonObject {
        val response = exchange(method, path, query, body)
        if (response.status !in 200..299) throw ProviderError(errorCode(response.text), response.status)
        return if (response.body.isEmpty()) JsonObject(emptyMap()) else Json.parseToJsonElement(response.text).jsonObject
    }

    private fun exchange(method: String, path: String, query: Map<String, String>, body: String?) =
        http.exchange(
            method,
            URI(base + path + if (query.isEmpty()) "" else "?" + query.entries.joinToString("&") { (k, v) -> encode(k) + "=" + encode(v) }),
            body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0),
            transient = { it.status == 429 || it.status >= 500 },
        ) {
            mapOf("Authorization" to "Bearer ${token().trim()}") +
                if (body != null) mapOf("Content-Type" to "application/json") else emptyMap()
        }

    companion object {
        internal fun parseServer(obj: JsonObject): HetznerServer {
            val id = obj.getValue("id").jsonPrimitive.long
            val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val status = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val serverType = (obj["server_type"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
            val location = ((obj["datacenter"] as? JsonObject)?.get("location") as? JsonObject)
                ?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
            val createdAt = obj["created"]?.jsonPrimitive?.contentOrNull?.let { raw ->
                runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
            }
            val labels = (obj["labels"] as? JsonObject).orEmpty()
                .mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull.orEmpty() }
            return HetznerServer(id, name, status, serverType, location, createdAt, labels)
        }

        internal fun errorCode(text: String): String? = try {
            ((Json.parseToJsonElement(text) as? JsonObject)?.get("error") as? JsonObject)
                ?.get("code")?.jsonPrimitive?.contentOrNull
        } catch (_: Exception) {
            null
        }

        private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
    }
}

/**
 * Independent expiry for Hetzner Cloud servers: deletes any `eignex-managed=true` server of [deployment] whose
 * `eignex-lease-until` label has expired (or is missing/implausible) OR whose age exceeds [maxAgeSeconds].
 *
 * Unlike AWS/GCP where powered-off Spot instances stop billing or are managed by an ASG/MIG, Hetzner bills for
 * powered-off servers until they are deleted. Run this periodically from an independent scheduler (such as GitHub
 * Actions or an external cloud function) so an offline Mac cannot leave servers running indefinitely.
 */
object HetznerExpiry {
    /** Secondary hard lifetime ceiling (6 hours, matching `lab-lifetime.timer`). */
    const val DEFAULT_MAX_AGE_SECONDS = 6L * 3600L

    fun expire(
        cloud: HetznerCloud,
        deployment: String,
        pool: String? = null,
        maxAgeSeconds: Long = DEFAULT_MAX_AGE_SECONDS,
        nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    ): JsonObject {
        require(maxAgeSeconds > 0) { "maxAgeSeconds must be positive" }
        val selector = HetznerLabels.selector(deployment, pool)
        val servers = cloud.listServers(selector)
        val now = nowSeconds()
        val deleted = mutableListOf<Long>()
        for (server in servers) {
            if (server.labels[HetznerLabels.MANAGED] != "true" || server.labels[HetznerLabels.DEPLOYMENT] != deployment) continue
            if (pool != null && server.labels[HetznerLabels.POOL] != pool) continue
            val leaseUntil = HetznerLabels.leaseUntil(server.labels)
            val leaseValid = CapacityGrants.leaseCurrent(leaseUntil, now, CapacityGrants.EXTERNAL_LEASE_SKEW_SECONDS)
            val createdSec = server.createdAt?.let { it / 1000 }
            val tooOld = createdSec != null && now - createdSec >= maxAgeSeconds
            if (!leaseValid || tooOld) {
                cloud.deleteServer(server.id)
                deleted += server.id
            }
        }
        return buildJsonObject {
            put("deployment", deployment)
            if (pool != null) put("pool", pool)
            put("checked", servers.size)
            put("expired", deleted.size)
            put("deleted", JsonArray(deleted.map { JsonPrimitive(it) }))
        }
    }
}
