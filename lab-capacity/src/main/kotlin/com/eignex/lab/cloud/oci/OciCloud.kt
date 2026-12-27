package com.eignex.lab.cloud.oci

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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID

/** OCI API key credentials used to sign REST requests with HTTP Signature version 1 (`rsa-sha256`). */
data class OciCredentials(
    val tenancyOcid: String,
    val userOcid: String,
    val fingerprint: String,
    val privateKeyPem: String,
    val region: String,
) {
    init {
        OciLabels.requireOcid("tenancyOcid", tenancyOcid)
        OciLabels.requireOcid("userOcid", userOcid)
        if (!FINGERPRINT.matches(fingerprint)) throw CapacityRejected("invalid OCI API key fingerprint")
        if (!REGION.matches(region)) throw CapacityRejected("invalid OCI region")
        if (privateKeyPem.isBlank()) throw CapacityRejected("OCI private key is empty")
    }

    val keyId: String get() = "$tenancyOcid/$userOcid/$fingerprint"

    override fun toString(): String = "OciCredentials(region=$region, fingerprint=$fingerprint)"

    companion object {
        private val FINGERPRINT = Regex("^[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){15}$")
        private val REGION = Regex("^[a-z0-9-]+$")
    }
}

/** One OCI Compute instance as returned by `/20160918/instances`. */
data class OciInstance(
    val id: String,
    val displayName: String,
    val lifecycleState: String,
    val shape: String,
    val availabilityDomain: String,
    val createdAt: Long?,
    val freeformTags: Map<String, String>,
)

/** Parameters to launch one disposable OCI Compute worker instance. */
data class OciCreateSpec(
    val compartmentId: String,
    val availabilityDomain: String,
    val displayName: String,
    val shape: String,
    val ocpus: Double? = null,
    val memoryInGBs: Double? = null,
    val imageId: String,
    val subnetId: String,
    val assignPublicIp: Boolean = true,
    val nsgIds: List<String> = emptyList(),
    val bootVolumeSizeInGBs: Long? = null,
    val preemptible: Boolean = true,
    val userData: String,
    val sshAuthorizedKeys: String? = null,
    val freeformTags: Map<String, String>,
)

/** Narrow OCI Compute API contract used by the self-scaling capacity adapter and independent expiry watchdog. */
interface OciCloud {
    fun listInstances(compartmentId: String): List<OciInstance>
    fun launchInstance(spec: OciCreateSpec): OciInstance
    fun terminateInstance(id: String)
    fun updateFreeformTags(id: String, freeformTags: Map<String, String>)
}

/** Standard ownership and lease freeform tags applied to every OCI Compute instance managed by eignex-lab. */
object OciLabels {
    const val MANAGED = "eignex-managed"
    const val DEPLOYMENT = "eignex-deployment"
    const val POOL = "eignex-pool"
    const val OWNERSHIP = "eignex-ownership"
    const val LEASE_UNTIL = "eignex-lease-until"

    private val TAG_VALUE = Regex("^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$")
    private val OCID = Regex("^ocid1\\.[a-z0-9]+\\.[a-z0-9]+\\.[a-z0-9-]*\\.[a-zA-Z0-9._-]+$")
    private val INSTANCE_OCID = Regex("^ocid1\\.instance\\.[a-z0-9]+\\.[a-z0-9-]*\\.[a-zA-Z0-9._-]+$")

    /** Validate that [value] is a safe ownership/pool/deployment tag value (1..63 chars, alphanumeric ends). */
    fun requireValue(name: String, value: String): String {
        if (!TAG_VALUE.matches(value)) {
            throw CapacityRejected("invalid OCI tag $name")
        }
        return value
    }

    /** Validate that [value] has OCI OCID syntax. */
    fun requireOcid(name: String, value: String): String {
        if (!OCID.matches(value)) {
            throw CapacityRejected("invalid OCI OCID $name")
        }
        return value
    }

    /** Validate that [value] is an OCI Compute instance OCID. */
    fun requireInstanceId(value: String): String {
        if (!INSTANCE_OCID.matches(value)) {
            throw CapacityRejected("invalid OCI instance OCID")
        }
        return value
    }

    /** Complete freeform tag map for a newly launched instance in [deployment]/[pool] with [ownership] and [leaseUntil]. */
    fun instanceTags(deployment: String, pool: String, ownership: String, leaseUntil: Long): Map<String, String> = mapOf(
        MANAGED to "true",
        DEPLOYMENT to requireValue("deployment", deployment),
        POOL to requireValue("pool", pool),
        OWNERSHIP to requireValue("ownership", ownership),
        LEASE_UNTIL to leaseUntil.toString(),
    )

    /** Parse `eignex-lease-until` epoch seconds from [tags], or 0 when absent/unreadable. */
    fun leaseUntil(tags: Map<String, String>): Long = tags[LEASE_UNTIL]?.trim()?.toLongOrNull() ?: 0L

    /** The capacity instance ID that both the adapter inventory and host bootstrap use for instance [id]. */
    fun capacityId(id: String): String = "oci/$id"

    /** Extract OCI instance OCID from a capacity instance ID (`oci/<ocid>`), or null. */
    fun parseCapacityId(capacityId: String): String? =
        capacityId.removePrefix("oci/").takeIf { it != capacityId && INSTANCE_OCID.matches(it) }
}

/**
 * Pure-JDK OCI REST API HTTP Signature v1 (`rsa-sha256`) request signer.
 *
 * Supports both PKCS#8 (`BEGIN PRIVATE KEY`) and PKCS#1 (`BEGIN RSA PRIVATE KEY`, as downloaded from the OCI Console)
 * unencrypted RSA PEM keys without external cryptography libraries. Returns only headers permitted by JDK `HttpClient`
 * (`date`, `authorization`, and for body requests `content-type` and `x-content-sha256`), while signing the `host` and
 * `content-length` values that `HttpClient` emits on the wire.
 */
class OciSigner(
    private val keyId: String,
    private val privateKey: PrivateKey,
    private val now: () -> Instant = Instant::now,
) {
    constructor(credentials: OciCredentials, now: () -> Instant = Instant::now) :
        this(credentials.keyId, loadPrivateKey(credentials.privateKeyPem), now)

    fun signHeaders(
        method: String,
        uri: URI,
        body: ByteArray = ByteArray(0),
        contentType: String = "application/json",
    ): Map<String, String> {
        val upperMethod = method.uppercase(Locale.US)
        val date = RFC_1123_GMT.format(now())
        val targetPath = (uri.rawPath.ifEmpty { "/" }) + (uri.rawQuery?.let { "?$it" }.orEmpty())
        val requestTarget = "${upperMethod.lowercase(Locale.US)} $targetPath"
        val host = if (uri.port != -1) "${uri.host}:${uri.port}" else uri.host

        val hasBody = upperMethod in BODY_METHODS
        val signingLines = mutableListOf(
            "date: $date",
            "(request-target): $requestTarget",
            "host: $host",
        )
        val headers = linkedMapOf("date" to date)
        val signedHeaderNames: String
        if (hasBody) {
            val contentSha256 = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(body))
            signingLines += "content-length: ${body.size}"
            signingLines += "content-type: $contentType"
            signingLines += "x-content-sha256: $contentSha256"
            headers["content-type"] = contentType
            headers["x-content-sha256"] = contentSha256
            signedHeaderNames = "date (request-target) host content-length content-type x-content-sha256"
        } else {
            signedHeaderNames = "date (request-target) host"
        }

        val signingString = signingLines.joinToString("\n")
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(privateKey)
            update(signingString.toByteArray(Charsets.UTF_8))
        }.sign()
        val encodedSignature = Base64.getEncoder().encodeToString(signature)
        headers["authorization"] =
            """Signature version="1",headers="$signedHeaderNames",keyId="$keyId",algorithm="rsa-sha256",signature="$encodedSignature""""
        return headers
    }

    companion object {
        private val BODY_METHODS = setOf("POST", "PUT", "PATCH")
        private val RFC_1123_GMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)

        private val PKCS8_RSA_VERSION = byteArrayOf(0x02, 0x01, 0x00)
        private val PKCS8_RSA_ALGO_ID = byteArrayOf(
            0x30, 0x0d,
            0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01,
            0x05, 0x00,
        )

        /** Parse an unencrypted PKCS#8 or PKCS#1 RSA private key PEM string into a [PrivateKey]. */
        fun loadPrivateKey(pem: String): PrivateKey {
            if ("ENCRYPTED" in pem) {
                throw CapacityRejected("encrypted OCI private keys are not supported; decrypt the key to an unencrypted PEM file")
            }
            val pkcs8 = extractPem(pem, "PRIVATE KEY")
            if (pkcs8 != null) {
                return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            }
            val pkcs1 = extractPem(pem, "RSA PRIVATE KEY")
            if (pkcs1 != null) {
                return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(wrapPkcs1AsPkcs8(pkcs1)))
            }
            throw CapacityRejected("OCI private key must be an unencrypted RSA PRIVATE KEY or PRIVATE KEY PEM")
        }

        private fun extractPem(pem: String, label: String): ByteArray? {
            val begin = "-----BEGIN $label-----"
            val end = "-----END $label-----"
            val start = pem.indexOf(begin)
            if (start < 0) return null
            val stop = pem.indexOf(end, start + begin.length)
            if (stop < 0) return null
            val body = pem.substring(start + begin.length, stop).replace(Regex("\\s+"), "")
            return Base64.getDecoder().decode(body)
        }

        private fun wrapPkcs1AsPkcs8(pkcs1: ByteArray): ByteArray {
            val octetString = derTlv(0x04, pkcs1)
            val inner = ByteArrayOutputStream().apply {
                write(PKCS8_RSA_VERSION)
                write(PKCS8_RSA_ALGO_ID)
                write(octetString)
            }.toByteArray()
            return derTlv(0x30, inner)
        }

        private fun derTlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len < 0x100 -> {
                    out.write(0x81)
                    out.write(len)
                }
                len < 0x10000 -> {
                    out.write(0x82)
                    out.write((len shr 8) and 0xff)
                    out.write(len and 0xff)
                }
                len < 0x1000000 -> {
                    out.write(0x83)
                    out.write((len shr 16) and 0xff)
                    out.write((len shr 8) and 0xff)
                    out.write(len and 0xff)
                }
                else -> {
                    out.write(0x84)
                    out.write((len shr 24) and 0xff)
                    out.write((len shr 16) and 0xff)
                    out.write((len shr 8) and 0xff)
                    out.write(len and 0xff)
                }
            }
            out.write(content)
            return out.toByteArray()
        }
    }
}

/** [OciCloud] over OCI Core Compute REST API (`https://iaas.<region>.oraclecloud.com/20160918`). */
class OciRestCloud(
    private val signer: OciSigner,
    private val http: ProviderHttp = ProviderHttp.shared,
    baseUrl: String,
) : OciCloud {
    constructor(
        credentials: OciCredentials,
        http: ProviderHttp = ProviderHttp.shared,
        baseUrl: String = "https://iaas.${credentials.region}.oraclecloud.com/20160918",
        now: () -> Instant = Instant::now,
    ) : this(OciSigner(credentials, now), http, baseUrl)

    private val base = baseUrl.trimEnd('/')

    override fun listInstances(compartmentId: String): List<OciInstance> {
        OciLabels.requireOcid("compartmentId", compartmentId)
        val result = mutableListOf<OciInstance>()
        val seenPages = mutableSetOf<String>()
        var page: String? = null
        while (true) {
            val query = linkedMapOf("compartmentId" to compartmentId, "limit" to "100")
            if (page != null) query["page"] = page
            val response = exchange("GET", "/instances", query, null)
            if (response.status !in 200..299) throw ProviderError(errorCode(response.text), response.status)
            val parsed = Json.parseToJsonElement(response.text).jsonArray
            parsed.forEach { element -> result += parseInstance(element.jsonObject) }
            val next = response.header("opc-next-page")?.trim()?.takeIf { it.isNotEmpty() }
            if (next == null || !seenPages.add(next)) break
            page = next
        }
        return result
    }

    override fun launchInstance(spec: OciCreateSpec): OciInstance {
        OciLabels.requireOcid("compartmentId", spec.compartmentId)
        OciLabels.requireOcid("imageId", spec.imageId)
        OciLabels.requireOcid("subnetId", spec.subnetId)
        spec.nsgIds.forEach { OciLabels.requireOcid("nsgId", it) }

        val encodedUserData = Base64.getEncoder().encodeToString(spec.userData.toByteArray(Charsets.UTF_8))
        val body = buildJsonObject {
            put("compartmentId", spec.compartmentId)
            put("availabilityDomain", spec.availabilityDomain)
            put("displayName", spec.displayName)
            put("shape", spec.shape)
            if (spec.ocpus != null || spec.memoryInGBs != null) {
                put("shapeConfig", buildJsonObject {
                    spec.ocpus?.let { put("ocpus", it) }
                    spec.memoryInGBs?.let { put("memoryInGBs", it) }
                })
            }
            put("sourceDetails", buildJsonObject {
                put("sourceType", "image")
                put("imageId", spec.imageId)
                spec.bootVolumeSizeInGBs?.let { put("bootVolumeSizeInGBs", it) }
            })
            put("createVnicDetails", buildJsonObject {
                put("subnetId", spec.subnetId)
                put("assignPublicIp", spec.assignPublicIp)
                if (spec.nsgIds.isNotEmpty()) {
                    put("nsgIds", buildJsonArray { spec.nsgIds.forEach { add(JsonPrimitive(it)) } })
                }
            })
            put("instanceOptions", buildJsonObject {
                put("areLegacyImdsEndpointsDisabled", true)
            })
            if (spec.preemptible) {
                put("preemptibleInstanceConfig", buildJsonObject {
                    put("preemptionAction", buildJsonObject {
                        put("type", "TERMINATE")
                        put("preserveBootVolume", false)
                    })
                })
            }
            put("metadata", buildJsonObject {
                put("user_data", encodedUserData)
                spec.sshAuthorizedKeys?.takeIf { it.isNotBlank() }?.let { put("ssh_authorized_keys", it) }
            })
            put("freeformTags", JsonObject(spec.freeformTags.mapValues { JsonPrimitive(it.value) }))
        }.toString()

        // Supply one stable opc-retry-token across HTTP retries so a lost response never launches a duplicate instance.
        val retryToken = UUID.randomUUID().toString().replace("-", "")
        val response = exchange("POST", "/instances", emptyMap(), body, extraHeaders = mapOf("opc-retry-token" to retryToken))
        if (response.status !in 200..299) throw ProviderError(errorCode(response.text), response.status)
        return parseInstance(Json.parseToJsonElement(response.text).jsonObject)
    }

    override fun terminateInstance(id: String) {
        val instanceId = OciLabels.requireInstanceId(id)
        // Always delete the boot volume on termination so orphaned block volumes never accumulate or bill.
        val response = exchange("DELETE", "/instances/${encode(instanceId)}", mapOf("preserveBootVolume" to "false"), null)
        if (response.status == 404) return
        if (response.status !in 200..299) throw ProviderError(errorCode(response.text), response.status)
    }

    override fun updateFreeformTags(id: String, freeformTags: Map<String, String>) {
        val instanceId = OciLabels.requireInstanceId(id)
        val body = buildJsonObject {
            put("freeformTags", JsonObject(freeformTags.mapValues { JsonPrimitive(it.value) }))
        }.toString()
        val response = exchange("PUT", "/instances/${encode(instanceId)}", emptyMap(), body)
        if (response.status !in 200..299) throw ProviderError(errorCode(response.text), response.status)
    }

    private fun exchange(
        method: String,
        path: String,
        query: Map<String, String>,
        body: String?,
        extraHeaders: Map<String, String> = emptyMap(),
    ) = run {
        val uri = URI(
            base + path + if (query.isEmpty()) "" else "?" + query.entries.joinToString("&") { (k, v) -> encode(k) + "=" + encode(v) }
        )
        val bytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        http.exchange(
            method,
            uri,
            bytes,
            // OCI reports "Out of host capacity." with HTTP 500 InternalError; fail fast so AD failover runs immediately.
            // Never retry HTTP 429 on LaunchInstance inside a single exchange: retrying immediately drains Free Trial
            // tenant rate limits; the adapter backs off across reconcile ticks instead.
            transient = {
                (it.status == 429 && !(method == "POST" && path == "/instances")) ||
                    (it.status >= 500 && !isOutOfHostCapacity(it.text))
            },
        ) {
            signer.signHeaders(method, uri, bytes) + extraHeaders
        }
    }

    companion object {
        const val OUT_OF_HOST_CAPACITY = "OutOfHostCapacity"
        const val LIMIT_EXCEEDED = "LimitExceeded"
        const val TOO_MANY_REQUESTS = "TooManyRequests"

        fun isLimitExceeded(code: String): Boolean = code == LIMIT_EXCEEDED || code.startsWith("$LIMIT_EXCEEDED.")

        internal fun parseInstance(obj: JsonObject): OciInstance {
            val id = obj.getValue("id").jsonPrimitive.content
            val displayName = obj["displayName"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val lifecycleState = obj["lifecycleState"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val shape = obj["shape"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val availabilityDomain = obj["availabilityDomain"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val createdAt = obj["timeCreated"]?.jsonPrimitive?.contentOrNull?.let { raw ->
                runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
            }
            val tags = (obj["freeformTags"] as? JsonObject).orEmpty()
                .mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull.orEmpty() }
            return OciInstance(id, displayName, lifecycleState, shape, availabilityDomain, createdAt, tags)
        }

        internal fun isOutOfHostCapacity(text: String): Boolean = try {
            val obj = Json.parseToJsonElement(text) as? JsonObject
            val message = obj?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty()
            message.contains("out of host capacity", ignoreCase = true) ||
                message.contains("out of capacity", ignoreCase = true)
        } catch (_: Exception) {
            false
        }

        internal fun errorCode(text: String): String? = try {
            if (isOutOfHostCapacity(text)) OUT_OF_HOST_CAPACITY
            else {
                val obj = Json.parseToJsonElement(text) as? JsonObject
                val code = obj?.get("code")?.jsonPrimitive?.contentOrNull
                if (code == LIMIT_EXCEEDED) classifyLimitExceeded(obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty())
                else code
            }
        } catch (_: Exception) {
            null
        }

        internal fun classifyLimitExceeded(message: String): String {
            val serviceLimit = Regex("service limits? (?:were|was) exceeded:\\s*([a-z0-9][a-z0-9-]{0,60})", RegexOption.IGNORE_CASE)
                .find(message)?.groupValues?.get(1)?.lowercase()?.replace('-', '_')
            if (serviceLimit != null) return "$LIMIT_EXCEEDED.$serviceLimit".take(80)
            val lower = message.lowercase()
            val detail = when {
                "preemptible" in lower -> "preemptible"
                "ephemeral" in lower -> "ephemeral_ip"
                "public ip" in lower || "public_ip" in lower -> "public_ip"
                "boot volume" in lower || "boot_volume" in lower -> "boot_volume"
                "block volume" in lower || "storage" in lower -> "storage"
                "memory" in lower -> "memory"
                "ocpu" in lower || "core" in lower -> "cores"
                "vnic" in lower -> "vnic"
                "free tier" in lower || "always free" in lower || "trial" in lower ||
                    "resource creation limit" in lower || "pay as you go" in lower -> "free_trial"
                "instance" in lower -> "instances"
                else -> null
            }
            return if (detail != null) "$LIMIT_EXCEEDED.$detail" else LIMIT_EXCEEDED
        }

        private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
    }
}

/**
 * Independent expiry for OCI Compute instances: terminates (with `preserveBootVolume=false`) any
 * `eignex-managed=true` instance of [deployment] in [compartmentId] whose `eignex-lease-until` freeform tag has
 * expired (or is missing/implausible) OR whose age exceeds [maxAgeSeconds].
 */
object OciExpiry {
    /** Secondary hard lifetime ceiling (6 hours, matching `lab-lifetime.timer`). */
    const val DEFAULT_MAX_AGE_SECONDS = 6L * 3600L

    private val ALREADY_TERMINATED_STATES = setOf("TERMINATING", "TERMINATED")

    fun expire(
        cloud: OciCloud,
        compartmentId: String,
        deployment: String,
        pool: String? = null,
        maxAgeSeconds: Long = DEFAULT_MAX_AGE_SECONDS,
        nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    ): JsonObject {
        require(maxAgeSeconds > 0) { "maxAgeSeconds must be positive" }
        OciLabels.requireOcid("compartmentId", compartmentId)
        OciLabels.requireValue("deployment", deployment)
        if (pool != null) OciLabels.requireValue("pool", pool)

        val instances = cloud.listInstances(compartmentId)
        val now = nowSeconds()
        var checked = 0
        val deleted = mutableListOf<String>()
        for (instance in instances) {
            if (instance.lifecycleState in ALREADY_TERMINATED_STATES) continue
            if (instance.freeformTags[OciLabels.MANAGED] != "true" ||
                instance.freeformTags[OciLabels.DEPLOYMENT] != deployment
            ) continue
            if (pool != null && instance.freeformTags[OciLabels.POOL] != pool) continue
            checked++
            val leaseUntil = OciLabels.leaseUntil(instance.freeformTags)
            val leaseValid = CapacityGrants.leaseCurrent(leaseUntil, now, CapacityGrants.EXTERNAL_LEASE_SKEW_SECONDS)
            val createdSec = instance.createdAt?.let { it / 1000 }
            val tooOld = createdSec != null && now - createdSec >= maxAgeSeconds
            if (!leaseValid || tooOld) {
                cloud.terminateInstance(instance.id)
                deleted += instance.id
            }
        }
        return buildJsonObject {
            put("deployment", deployment)
            if (pool != null) put("pool", pool)
            put("checked", checked)
            put("expired", deleted.size)
            put("deleted", JsonArray(deleted.map { JsonPrimitive(it) }))
        }
    }
}
