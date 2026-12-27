package com.eignex.lab.cloud

import com.eignex.lab.cloud.oci.OciCloud
import com.eignex.lab.cloud.oci.OciCreateSpec
import com.eignex.lab.cloud.oci.OciCredentials
import com.eignex.lab.cloud.oci.OciExpiry
import com.eignex.lab.cloud.oci.OciInstance
import com.eignex.lab.cloud.oci.OciLabels
import com.eignex.lab.cloud.oci.OciRestCloud
import com.eignex.lab.cloud.oci.OciSigner
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.net.InetSocketAddress
import java.net.URI
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OciCloudTest {
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pkcs8Pem: String = wrapPem("PRIVATE KEY", keyPair.private.encoded)
    private val tenancy = "ocid1.tenancy.oc1..aaaaaaaatenancy"
    private val user = "ocid1.user.oc1..aaaaaaaauser"
    private val fingerprint = "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"
    private val compartment = "ocid1.compartment.oc1..aaaaaaacompartment"
    private val imageId = "ocid1.image.oc1.eu-frankfurt-1.aaaaaaaimage"
    private val subnetId = "ocid1.subnet.oc1.eu-frankfurt-1.aaaaaaasubnet"
    private val instanceA = "ocid1.instance.oc1.eu-frankfurt-1.aaaaaaainst1"
    private val instanceB = "ocid1.instance.oc1.eu-frankfurt-1.aaaaaaainst2"
    private val instanceC = "ocid1.instance.oc1.eu-frankfurt-1.aaaaaaainst3"

    private fun creds(pem: String = pkcs8Pem) = OciCredentials(tenancy, user, fingerprint, pem, "eu-frankfurt-1")

    private class StubHttp(
        private val responder: (String, URI, String, Map<String, String>) -> ProviderResponse,
    ) : ProviderHttp() {
        val calls = mutableListOf<Triple<String, URI, String>>()
        override fun exchange(
            method: String,
            uri: URI,
            body: ByteArray,
            timeout: Duration,
            transient: (ProviderResponse) -> Boolean,
            prepare: () -> Map<String, String>,
        ): ProviderResponse {
            val text = body.toString(Charsets.UTF_8)
            calls += Triple(method, uri, text)
            val response = responder(method, uri, text, prepare())
            return response
        }
        override fun backoff(attempt: Int) {}
    }

    @Test fun `signer loads PKCS8 and PKCS1 keys, rejects encrypted keys, and signs wire HTTP requests cleanly`() {
        val pkcs1Bytes = unwrapPkcs1FromPkcs8(keyPair.private.encoded)
        val pkcs1Pem = wrapPem("RSA PRIVATE KEY", pkcs1Bytes)
        assertEquals(keyPair.private, OciSigner.loadPrivateKey(pkcs8Pem))
        assertEquals(keyPair.private, OciSigner.loadPrivateKey(pkcs1Pem))
        assertFailsWith<CapacityRejected> {
            OciSigner.loadPrivateKey("-----BEGIN ENCRYPTED PRIVATE KEY-----\nAAA\n-----END ENCRYPTED PRIVATE KEY-----")
        }

        // Verify end-to-end against real JDK HttpClient and a loopback HttpServer (catches restricted-header issues).
        val verifiedRequests = mutableListOf<String>()
        val seenRetryTokens = mutableListOf<String>()
        var postAttempts = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/20160918/instances") { exchange ->
                val method = exchange.requestMethod
                val target = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" }.orEmpty())
                val body = exchange.requestBody.readAllBytes()
                val auth = exchange.requestHeaders.getFirst("Authorization")!!
                val host = exchange.requestHeaders.getFirst("Host")!!
                val date = exchange.requestHeaders.getFirst("Date")!!
                assertTrue(auth.startsWith("""Signature version="1","""))
                assertTrue("""keyId="$tenancy/$user/$fingerprint"""" in auth)
                val headersMatch = Regex("""headers="([^"]+)"""").find(auth)!!.groupValues[1]
                val sigB64 = Regex("""signature="([^"]+)"""").find(auth)!!.groupValues[1]
                val signingLines = headersMatch.split(" ").map { name ->
                    when (name) {
                        "(request-target)" -> "(request-target): ${method.lowercase()} $target"
                        "host" -> "host: $host"
                        "date" -> "date: $date"
                        "content-length" -> "content-length: ${exchange.requestHeaders.getFirst("Content-Length")}"
                        "content-type" -> "content-type: ${exchange.requestHeaders.getFirst("Content-Type")}"
                        "x-content-sha256" -> {
                            val expectedSha = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(body))
                            assertEquals(expectedSha, exchange.requestHeaders.getFirst("X-Content-SHA256"))
                            "x-content-sha256: $expectedSha"
                        }
                        else -> error("unexpected signed header $name")
                    }
                }.joinToString("\n")
                val ok = Signature.getInstance("SHA256withRSA").apply {
                    initVerify(keyPair.public)
                    update(signingLines.toByteArray(Charsets.UTF_8))
                }.verify(Base64.getDecoder().decode(sigB64))
                assertTrue(ok, "RSA-SHA256 signature failed verification for $method $target")
                verifiedRequests += method

                if (method == "POST") {
                    val retryToken = exchange.requestHeaders.getFirst("opc-retry-token")
                    assertTrue(!retryToken.isNullOrBlank(), "LaunchInstance must send opc-retry-token")
                    seenRetryTokens += retryToken
                    postAttempts++
                    if (postAttempts == 1) {
                        val err = """{"code":"ServiceUnavailable","message":"retry"}""".toByteArray()
                        exchange.sendResponseHeaders(503, err.size.toLong())
                        exchange.responseBody.write(err)
                        exchange.close()
                        return@createContext
                    }
                }

                val reply = when (method) {
                    "GET" -> "[]"
                    "POST" -> """{"id":"$instanceA","displayName":"lab-1","lifecycleState":"PROVISIONING","shape":"VM.Standard.E4.Flex","availabilityDomain":"AD-1","timeCreated":"2026-12-21T10:00:00Z","freeformTags":{"eignex-managed":"true"}}"""
                    "DELETE" -> ""
                    else -> "{}"
                }.toByteArray()
                exchange.sendResponseHeaders(200, if (reply.isEmpty()) -1 else reply.size.toLong())
                if (reply.isNotEmpty()) exchange.responseBody.write(reply)
                exchange.close()
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}/20160918"
            val cloud = OciRestCloud(creds(pkcs1Pem), ProviderHttp(), base)
            assertEquals(emptyList(), cloud.listInstances(compartment))
            val launched = cloud.launchInstance(
                OciCreateSpec(
                    compartmentId = compartment,
                    availabilityDomain = "AD-1",
                    displayName = "lab-1",
                    shape = "VM.Standard.E4.Flex",
                    ocpus = 4.0,
                    memoryInGBs = 16.0,
                    imageId = imageId,
                    subnetId = subnetId,
                    userData = "#!/bin/sh\necho hi",
                    freeformTags = OciLabels.instanceTags("lab-prod", "oci-e4", "own-1", 1000L),
                )
            )
            assertEquals(instanceA, launched.id)
            assertEquals(2, seenRetryTokens.size)
            assertEquals(seenRetryTokens[0], seenRetryTokens[1], "retry of LaunchInstance must reuse the same opc-retry-token")
            cloud.terminateInstance(instanceA)
            assertEquals(listOf("GET", "POST", "POST", "DELETE"), verifiedRequests)
        } finally {
            server.stop(0)
        }
    }

    @Test fun `REST client paginates opc-next-page, sends preemptible IMDSv2 launch payload, updates tags and deletes boot volumes`() {
        val http = StubHttp { method, uri, body, headers ->
            assertTrue(headers["authorization"]!!.startsWith("""Signature version="1","""))
            when {
                method == "GET" && uri.rawQuery.contains("page=tok-2") -> ProviderResponse(
                    200,
                    emptyMap(),
                    """[{"id":"$instanceB","displayName":"lab-b","lifecycleState":"PROVISIONING",
                        "shape":"VM.Standard.E4.Flex","availabilityDomain":"AD-2",
                        "timeCreated":"2026-12-21T10:05:00Z","freeformTags":{"eignex-managed":"true"}}]""".toByteArray(),
                )
                method == "GET" && uri.path.endsWith("/instances") -> ProviderResponse(
                    200,
                    mapOf("opc-next-page" to listOf("tok-2")),
                    """[{"id":"$instanceA","displayName":"lab-a","lifecycleState":"RUNNING",
                        "shape":"VM.Standard.E4.Flex","availabilityDomain":"AD-1",
                        "timeCreated":"2026-12-21T10:00:00.123Z",
                        "freeformTags":{"eignex-managed":"true","eignex-pool":"oci-e4"}}]""".toByteArray(),
                )
                method == "POST" && uri.path.endsWith("/instances") -> {
                    val sent = Json.parseToJsonElement(body).jsonObject
                    assertEquals("VM.Standard.E4.Flex", sent.getValue("shape").jsonPrimitive.content)
                    assertEquals(4.0, sent.getValue("shapeConfig").jsonObject.getValue("ocpus").jsonPrimitive.double)
                    assertEquals(16.0, sent.getValue("shapeConfig").jsonObject.getValue("memoryInGBs").jsonPrimitive.double)
                    assertEquals(50L, sent.getValue("sourceDetails").jsonObject.getValue("bootVolumeSizeInGBs").jsonPrimitive.long)
                    assertTrue(sent.getValue("instanceOptions").jsonObject.getValue("areLegacyImdsEndpointsDisabled").jsonPrimitive.boolean)
                    val pre = sent.getValue("preemptibleInstanceConfig").jsonObject.getValue("preemptionAction").jsonObject
                    assertEquals("TERMINATE", pre.getValue("type").jsonPrimitive.content)
                    assertEquals(false, pre.getValue("preserveBootVolume").jsonPrimitive.boolean)
                    val decodedUserData = Base64.getDecoder()
                        .decode(sent.getValue("metadata").jsonObject.getValue("user_data").jsonPrimitive.content)
                        .toString(Charsets.UTF_8)
                    assertEquals("#!/bin/sh\necho hi", decodedUserData)
                    ProviderResponse(
                        200,
                        emptyMap(),
                        """{"id":"$instanceC","displayName":"lab-c","lifecycleState":"PROVISIONING",
                            "shape":"VM.Standard.E4.Flex","availabilityDomain":"AD-1",
                            "timeCreated":"2026-12-21T11:00:00Z","freeformTags":{"eignex-managed":"true"}}""".toByteArray(),
                    )
                }
                method == "PUT" && uri.path.endsWith("/instances/$instanceC") -> ProviderResponse(200, emptyMap(), """{"id":"$instanceC"}""".toByteArray())
                method == "DELETE" && uri.path.endsWith("/instances/$instanceC") -> {
                    assertEquals("preserveBootVolume=false", uri.rawQuery)
                    ProviderResponse(404, emptyMap(), """{"code":"NotAuthorizedOrNotFound","message":"gone"}""".toByteArray())
                }
                else -> error("unexpected $method $uri")
            }
        }
        val cloud = OciRestCloud(creds(), http)
        val listed = cloud.listInstances(compartment)
        assertEquals(listOf(instanceA, instanceB), listed.map { it.id })
        assertEquals(Instant.parse("2026-12-21T10:00:00.123Z").toEpochMilli(), listed[0].createdAt)

        val created = cloud.launchInstance(
            OciCreateSpec(
                compartmentId = compartment,
                availabilityDomain = "AD-1",
                displayName = "lab-c",
                shape = "VM.Standard.E4.Flex",
                ocpus = 4.0,
                memoryInGBs = 16.0,
                imageId = imageId,
                subnetId = subnetId,
                bootVolumeSizeInGBs = 50L,
                preemptible = true,
                userData = "#!/bin/sh\necho hi",
                freeformTags = OciLabels.instanceTags("lab-prod", "oci-e4", "own-1", 1000L),
            )
        )
        assertEquals(instanceC, created.id)
        cloud.updateFreeformTags(instanceC, mapOf("eignex-lease-until" to "2000"))
        cloud.terminateInstance(instanceC)
    }

    @Test fun `REST client classifies Out of host capacity safely without leaking response body`() {
        val http = StubHttp { _, _, _, _ ->
            ProviderResponse(
                500,
                emptyMap(),
                """{"code":"InternalError","message":"Out of host capacity. secret-tenancy-hint"}""".toByteArray(),
            )
        }
        val cloud = OciRestCloud(creds(), http)
        val error = assertFailsWith<ProviderError> {
            cloud.launchInstance(
                OciCreateSpec(
                    compartmentId = compartment,
                    availabilityDomain = "AD-1",
                    displayName = "lab-1",
                    shape = "VM.Standard.E4.Flex",
                    imageId = imageId,
                    subnetId = subnetId,
                    userData = "#!/bin/sh",
                    freeformTags = emptyMap(),
                )
            )
        }
        assertEquals(OciRestCloud.OUT_OF_HOST_CAPACITY, error.code)
        assertEquals(500, error.status)
        assertTrue("secret-tenancy-hint" !in error.message)
    }

    @Test fun `REST client classifies LimitExceeded details safely and does not retry LaunchInstance 429`() {
        assertEquals(
            "LimitExceeded.standard_e3_core_ad_count",
            OciRestCloud.errorCode("""{"code":"LimitExceeded","message":"The following service limits were exceeded: standard-e3-core-ad-count. Request a service limit increase."}"""),
        )
        assertEquals(
            "LimitExceeded.preemptible",
            OciRestCloud.errorCode("""{"code":"LimitExceeded","message":"Cannot launch more preemptible instances on secret-tenancy-hint"}"""),
        )
        assertEquals(
            "LimitExceeded.free_trial",
            OciRestCloud.errorCode("""{"code":"LimitExceeded","message":"Free tier account limit reached for secret-user"}"""),
        )
        assertEquals(
            "LimitExceeded.free_trial",
            OciRestCloud.errorCode("""{"code":"LimitExceeded","message":"Your resource creation limit has been reached. To unblock resource creation, please upgrade to a Pay As You Go or Oracle Universal Credits account."}"""),
        )
        assertEquals(
            OciRestCloud.LIMIT_EXCEEDED,
            OciRestCloud.errorCode("""{"code":"LimitExceeded","message":"Unrecognized opaque error text"}"""),
        )
        assertTrue(OciRestCloud.isLimitExceeded("LimitExceeded"))
        assertTrue(OciRestCloud.isLimitExceeded("LimitExceeded.standard_e3_core_ad_count"))
        assertTrue(!OciRestCloud.isLimitExceeded("TooManyRequests"))

        var attempts = 0
        val http = object : ProviderHttp(attempts = 3) {
            override fun backoff(attempt: Int) {}
            override fun exchange(
                method: String,
                uri: java.net.URI,
                body: ByteArray,
                timeout: java.time.Duration,
                transient: (ProviderResponse) -> Boolean,
                prepare: () -> Map<String, String>,
            ): ProviderResponse {
                var response: ProviderResponse
                var attempt = 0
                while (true) {
                    attempt++
                    attempts++
                    response = ProviderResponse(429, emptyMap(), """{"code":"TooManyRequests","message":"Too many requests for the tenant"}""".toByteArray())
                    if (attempt < 3 && transient(response)) continue
                    return response
                }
            }
        }
        val cloud = OciRestCloud(creds(), http)
        val rateError = assertFailsWith<ProviderError> {
            cloud.launchInstance(
                OciCreateSpec(
                    compartmentId = compartment,
                    availabilityDomain = "AD-1",
                    displayName = "lab-1",
                    shape = "VM.Standard.E3.Flex",
                    imageId = imageId,
                    subnetId = subnetId,
                    userData = "#!/bin/sh",
                    freeformTags = emptyMap(),
                )
            )
        }
        assertEquals(OciRestCloud.TOO_MANY_REQUESTS, rateError.code)
        assertEquals(429, rateError.status)
        assertEquals(1, attempts, "LaunchInstance must fail fast on HTTP 429 instead of retrying inside the same exchange")
    }

    @Test fun `labels validate syntax, OCIDs and capacity ids`() {
        assertFailsWith<CapacityRejected> { OciLabels.requireValue("pool", "-bad") }
        assertFailsWith<CapacityRejected> { OciLabels.requireOcid("compartment", "not-an-ocid") }
        assertEquals("oci/$instanceA", OciLabels.capacityId(instanceA))
        assertEquals(instanceA, OciLabels.parseCapacityId("oci/$instanceA"))
        assertNull(OciLabels.parseCapacityId("hetzner/42"))
        assertNull(OciLabels.parseCapacityId("oci/not-an-instance-ocid"))
    }

    @Test fun `independent expiry terminates unrenewed, missing-lease, implausible and over-age instances only`() {
        val now = 1_766_300_000L
        fun inst(
            suffix: String,
            leaseUntil: String?,
            ageSeconds: Long,
            state: String = "RUNNING",
            pool: String = "oci-e4",
            deployment: String = "lab-prod",
        ) = OciInstance(
            id = "ocid1.instance.oc1.eu-frankfurt-1.aaaaaaa$suffix",
            displayName = "lab-$suffix",
            lifecycleState = state,
            shape = "VM.Standard.E4.Flex",
            availabilityDomain = "AD-1",
            createdAt = (now - ageSeconds) * 1000L,
            freeformTags = buildMap {
                put(OciLabels.MANAGED, "true")
                put(OciLabels.DEPLOYMENT, deployment)
                put(OciLabels.POOL, pool)
                if (leaseUntil != null) put(OciLabels.LEASE_UNTIL, leaseUntil)
            },
        )

        val inventory = listOf(
            inst("1", (now + 900).toString(), ageSeconds = 600), // valid lease, young -> keep
            inst("2", (now - 10).toString(), ageSeconds = 600), // expired lease -> terminate
            inst("3", null, ageSeconds = 600), // missing lease -> terminate
            inst("4", (now + CapacityGrants.LEASE_SECONDS + 600).toString(), ageSeconds = 600), // too far ahead -> terminate
            inst("5", (now + 900).toString(), ageSeconds = 6 * 3600L), // valid lease but hit 6h hard cap -> terminate
            inst("6", (now - 10).toString(), ageSeconds = 600, deployment = "other-dep"), // wrong deployment -> ignore
            inst("7", (now - 10).toString(), ageSeconds = 600, state = "TERMINATED"), // already terminated -> ignore
            inst("8", (now - 10).toString(), ageSeconds = 600, state = "TERMINATING"), // already terminating -> ignore
        )
        val terminated = mutableListOf<String>()
        val cloud = object : OciCloud {
            override fun listInstances(compartmentId: String) = inventory
            override fun launchInstance(spec: OciCreateSpec) = error("unused")
            override fun terminateInstance(id: String) { terminated += id }
            override fun updateFreeformTags(id: String, freeformTags: Map<String, String>) = error("unused")
        }

        val summary = OciExpiry.expire(cloud, compartment, "lab-prod", nowSeconds = { now })
        assertEquals(5, summary.getValue("checked").jsonPrimitive.int)
        assertEquals(4, summary.getValue("expired").jsonPrimitive.int)
        assertEquals(
            listOf("2", "3", "4", "5").map { "ocid1.instance.oc1.eu-frankfurt-1.aaaaaaa$it" },
            terminated,
        )
    }

    private fun wrapPem(label: String, der: ByteArray): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
    }

    /** Extract the inner PKCS#1 RSAPrivateKey OCTET STRING from a standard Java PKCS#8 PrivateKeyInfo DER blob. */
    private fun unwrapPkcs1FromPkcs8(pkcs8: ByteArray): ByteArray {
        var pos = 0
        fun readLen(): Int {
            val first = pkcs8[pos++].toInt() and 0xff
            if (first < 0x80) return first
            var len = 0
            repeat(first and 0x7f) { len = (len shl 8) or (pkcs8[pos++].toInt() and 0xff) }
            return len
        }
        assertEquals(0x30, pkcs8[pos++].toInt() and 0xff) // outer SEQUENCE
        readLen()
        assertEquals(0x02, pkcs8[pos++].toInt() and 0xff) // version INTEGER
        val versionLen = readLen()
        pos += versionLen
        assertEquals(0x30, pkcs8[pos++].toInt() and 0xff) // algorithmIdentifier SEQUENCE
        val algoLen = readLen()
        pos += algoLen
        assertEquals(0x04, pkcs8[pos++].toInt() and 0xff) // privateKey OCTET STRING
        val len = readLen()
        return pkcs8.copyOfRange(pos, pos + len)
    }
}
