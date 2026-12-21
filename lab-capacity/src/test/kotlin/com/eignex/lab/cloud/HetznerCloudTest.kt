package com.eignex.lab.cloud

import com.eignex.lab.cloud.hetzner.HetznerCloud
import com.eignex.lab.cloud.hetzner.HetznerCreateSpec
import com.eignex.lab.cloud.hetzner.HetznerExpiry
import com.eignex.lab.cloud.hetzner.HetznerLabels
import com.eignex.lab.cloud.hetzner.HetznerRestCloud
import com.eignex.lab.cloud.hetzner.HetznerServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.net.URI
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HetznerCloudTest {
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
            return responder(method, uri, text, prepare())
        }
        override fun backoff(attempt: Int) {}
    }

    @Test fun `REST client paginates server listings, creates servers, updates labels and tolerates 404 delete`() {
        val http = StubHttp { method, uri, body, headers ->
            assertEquals("Bearer secret-token", headers["Authorization"])
            when {
                method == "GET" && uri.rawQuery.contains("page=1") -> ProviderResponse(
                    200, emptyMap(),
                    """{"servers": [{"id": 101, "name": "lab-a", "status": "running",
                        "server_type": {"name": "cx43"}, "datacenter": {"location": {"name": "hel1"}},
                        "created": "2026-12-21T10:00:00+00:00",
                        "labels": {"eignex-managed": "true", "eignex-pool": "hetzner-cx43"}}],
                        "meta": {"pagination": {"page": 1, "next_page": 2}}}""".toByteArray(),
                )
                method == "GET" && uri.rawQuery.contains("page=2") -> ProviderResponse(
                    200, emptyMap(),
                    """{"servers": [{"id": 102, "name": "lab-b", "status": "initializing",
                        "server_type": {"name": "cx43"}, "datacenter": {"location": {"name": "hel1"}},
                        "created": "2026-12-21T10:05:00Z", "labels": {"eignex-managed": "true"}}],
                        "meta": {"pagination": {"page": 2, "next_page": null}}}""".toByteArray(),
                )
                method == "POST" && uri.path.endsWith("/servers") -> {
                    val sent = Json.parseToJsonElement(body).jsonObject
                    assertEquals(99999L, sent.getValue("image").jsonPrimitive.long)
                    assertEquals("cx43", sent.getValue("server_type").jsonPrimitive.content)
                    assertEquals(1234L, sent.getValue("firewalls").jsonArray[0].jsonObject.getValue("firewall").jsonPrimitive.long)
                    ProviderResponse(
                        201, emptyMap(),
                        """{"server": {"id": 200, "name": "lab-cx43-1", "status": "initializing",
                            "server_type": {"name": "cx43"}, "datacenter": {"location": {"name": "hel1"}},
                            "created": "2026-12-21T11:00:00Z", "labels": {"eignex-managed": "true"}}}""".toByteArray(),
                    )
                }
                method == "PUT" && uri.path.endsWith("/servers/200") -> ProviderResponse(200, emptyMap(), """{"server": {"id": 200}}""".toByteArray())
                method == "DELETE" && uri.path.endsWith("/servers/200") -> ProviderResponse(404, emptyMap(), """{"error": {"code": "not_found"}}""".toByteArray())
                else -> error("unexpected $method $uri")
            }
        }
        val cloud = HetznerRestCloud({ "secret-token" }, http)
        val listed = cloud.listServers(HetznerLabels.selector("lab-prod", "hetzner-cx43"))
        assertEquals(listOf(101L, 102L), listed.map { it.id })
        assertEquals(Instant.parse("2026-12-21T10:00:00Z").toEpochMilli(), listed[0].createdAt)

        val created = cloud.createServer(
            HetznerCreateSpec(
                name = "lab-cx43-1",
                serverType = "cx43",
                image = "99999",
                location = "hel1",
                userData = "#!/bin/sh\necho hi",
                labels = HetznerLabels.serverLabels("lab-prod", "hetzner-cx43", "own-1", 1000L),
                firewallIds = listOf(1234L),
            )
        )
        assertEquals(200L, created.id)
        cloud.updateLabels(200L, mapOf("eignex-lease-until" to "2000"))
        cloud.deleteServer(200L)
    }

    @Test fun `REST client reports bounded Hetzner error code without leaking response details`() {
        val http = StubHttp { _, _, _, _ ->
            ProviderResponse(
                422, emptyMap(),
                """{"error": {"code": "resource_unavailable", "message": "secret-request-details"}}""".toByteArray(),
            )
        }
        val cloud = HetznerRestCloud({ "token" }, http)
        val error = assertFailsWith<ProviderError> { cloud.listServers("eignex-managed=true") }
        assertEquals("resource_unavailable", error.code)
        assertEquals(422, error.status)
        assertTrue("secret-request-details" !in error.message)
    }

    @Test fun `labels validate syntax and round-trip capacity ids`() {
        assertEquals("eignex-managed=true,eignex-deployment=lab-prod,eignex-pool=cx43", HetznerLabels.selector("lab-prod", "cx43"))
        assertFailsWith<CapacityRejected> { HetznerLabels.requireValue("pool", "-bad") }
        assertFailsWith<CapacityRejected> { HetznerLabels.requireValue("pool", "bad space") }
        assertEquals("hetzner/42", HetznerLabels.capacityId(42L))
        assertEquals(42L, HetznerLabels.parseCapacityId("hetzner/42"))
        assertNull(HetznerLabels.parseCapacityId("i-12345"))
    }

    @Test fun `independent expiry deletes unrenewed, implausible, missing-lease and over-age servers only`() {
        val now = 1_766_300_000L
        fun server(id: Long, leaseUntil: String?, ageSeconds: Long, pool: String = "hetzner-cx43", deployment: String = "lab-prod") =
            HetznerServer(
                id = id,
                name = "lab-$id",
                status = "running",
                serverType = "cx43",
                location = "hel1",
                createdAt = (now - ageSeconds) * 1000L,
                labels = buildMap {
                    put(HetznerLabels.MANAGED, "true")
                    put(HetznerLabels.DEPLOYMENT, deployment)
                    put(HetznerLabels.POOL, pool)
                    if (leaseUntil != null) put(HetznerLabels.LEASE_UNTIL, leaseUntil)
                },
            )

        val inventory = listOf(
            server(1, (now + 900).toString(), ageSeconds = 600), // valid lease, young -> keep
            server(2, (now - 10).toString(), ageSeconds = 600), // expired lease -> delete
            server(3, null, ageSeconds = 600), // missing lease -> delete
            server(4, (now + CapacityGrants.LEASE_SECONDS + 600).toString(), ageSeconds = 600), // too far ahead -> delete
            server(5, (now + 900).toString(), ageSeconds = 6 * 3600L), // valid lease but hit 6h hard cap -> delete
            server(6, (now - 10).toString(), ageSeconds = 600, deployment = "other-dep"), // wrong deployment -> ignore
        )
        val deleted = mutableListOf<Long>()
        val cloud = object : HetznerCloud {
            override fun listServers(labelSelector: String) = inventory
            override fun createServer(spec: HetznerCreateSpec) = error("unused")
            override fun deleteServer(id: Long) { deleted += id }
            override fun updateLabels(id: Long, labels: Map<String, String>) = error("unused")
        }

        val summary = HetznerExpiry.expire(cloud, "lab-prod", nowSeconds = { now })
        assertEquals(6, summary.getValue("checked").jsonPrimitive.int)
        assertEquals(4, summary.getValue("expired").jsonPrimitive.int)
        assertEquals(listOf(2L, 3L, 4L, 5L), deleted)
    }
}
