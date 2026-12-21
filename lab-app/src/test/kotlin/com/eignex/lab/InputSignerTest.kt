package com.eignex.lab

import com.eignex.lab.execution.*

import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class InputSignerTest {
    private val sha = "a".repeat(64)
    private fun operation(json: String, provider: String = "gcs") = InputSigner.operation(Json.parseToJsonElement(json), provider)
    private fun refused(json: String, provider: String = "gcs") = assertFailsWith<IllegalArgumentException>(json) { operation(json, provider) }
    private val presigner = GcsPresigner(
        bucket = "eignex-lab-gcp-corpus",
        serviceAccount = "lab-corpus-signer@eignex-lab-gcp.iam.gserviceaccount.com",
        signBlob = { byteArrayOf(0x0a, 0xbc.toByte(), 0x12) },
        clock = Clock.fixed(Instant.parse("2026-12-20T12:00:00Z"), ZoneOffset.UTC),
    )

    @Test fun `can only publish immutable content hashes`() {
        val put = operation("""{"method": "PUT", "key": "input-blobs/$sha", "sha256": "$sha"}""")
        assertEquals("0", put.headers["x-goog-if-generation-match"])
        assertEquals(sha, put.headers["x-goog-meta-sha256"])
        assertEquals(sha, put.headers["x-goog-content-sha256"])
        assertEquals("0", operation("""{"method": "PUT", "key": "corpus-packs/fixture.tar", "sha256": "$sha"}""").headers["x-goog-if-generation-match"])
        for (key in listOf("corpus/model", "../private", "other/key", "input-blobs/bad")) {
            refused("""{"method": "PUT", "key": "$key", "sha256": "$sha"}""")
        }
        refused("""{"method": "PUT", "key": "input-blobs/$sha"}""")
        refused("""{"method": "PUT", "key": "input-blobs/$sha", "sha256": null}""")
        refused("""{"method": "PUT", "key": "corpus-packs/fixture.tar", "sha256": "${sha.uppercase()}"}""")
        refused("""{"method": "PUT", "key": "input-blobs/$sha", "sha256": "$sha"}""", provider = "s3")
    }

    @Test fun `cannot sign other operations or non-input keys`() {
        for (key in listOf("corpus/../../secret", "corpus//model", "builds/private", "corpus\\\\private", "corpus/a\\u0000b",
            "corpus-packs/.tar", "corpus-packs/a/b.tar", "/corpus/model", "corpus/")) {
            refused("""{"method": "GET", "key": "$key"}""")
        }
        for (request in listOf("""{"method": "DELETE", "key": "corpus/model"}""", """{"method": "GET"}""", """{"key": "corpus/model"}""",
            """{"method": "GET", "key": 3}""", """["GET", "corpus/model"]""", "\"GET\"")) {
            refused(request)
        }
        assertEquals(InputSigner.Operation("GET", "corpus/model"), operation("""{"method": "GET", "key": "corpus/model", "bytes": 3}"""))
    }

    @Test fun `build archives and solve outputs are signed by content hash`() {
        val other = "b".repeat(64)
        for (prefix in listOf("build-blobs", "result-blobs")) {
            val put = operation("""{"method": "PUT", "key": "$prefix/$other", "sha256": "$other", "bytes": 12}""")
            assertEquals(listOf("0", other, other),
                listOf(put.headers["x-goog-if-generation-match"], put.headers["x-goog-meta-sha256"], put.headers["x-goog-content-sha256"]))
            assertEquals(InputSigner.Operation("HEAD", "$prefix/$other"), operation("""{"method": "HEAD", "key": "$prefix/$other"}"""))
            assertEquals(InputSigner.Operation("GET", "$prefix/$other"), operation("""{"method": "GET", "key": "$prefix/$other"}"""))
            for ((key, digest) in listOf("$prefix/$other" to "c".repeat(64), "$prefix/bad" to other, "$prefix/$other/x" to other)) {
                refused("""{"method": "PUT", "key": "$key", "sha256": "$digest"}""")
            }
        }
    }

    @Test fun `the coordinator's client gets URLs and its malformed requests are refused`() {
        val failing = InputSigner.serve(0) { error("no credentials") }
        val server = InputSigner.serve(0) { InputSigner.response(it, presigner) }
        try {
            val signer = URI("http://127.0.0.1:${server.address.port}/")
            val signed = signInput(signer, InputSignature("HEAD", "input-blobs/$sha"))
            assertEquals(emptyMap(), signed.headers)
            assertTrue(signed.url.startsWith("https://storage.googleapis.com/eignex-lab-gcp-corpus/input-blobs/$sha?"))
            val put = signInput(signer, InputSignature("PUT", "result-blobs/$sha", sha, bytes = 42))
            assertEquals(sha, put.headers["x-goog-meta-sha256"])
            val client = HttpClient.newHttpClient()
            fun status(method: String, path: String, body: String) = client.send(HttpRequest.newBuilder(signer.resolve(path))
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding()).statusCode()
            assertEquals(400, status("POST", "/", """{"method": "PUT", "key": "input-blobs/$sha"}"""))
            assertEquals(400, status("POST", "/", "not json"))
            assertEquals(400, status("POST", "/", ""))
            assertEquals(400, status("POST", "/", "x".repeat(8193)))
            assertEquals(400, status("POST", "/other", """{"method": "GET", "key": "corpus/model"}"""))
            assertEquals(400, status("POST", "/?q", """{"method": "GET", "key": "corpus/model"}"""))
            assertEquals(501, status("GET", "/", ""))
            assertEquals(503, status("POST", "http://127.0.0.1:${failing.address.port}/", """{"method": "GET", "key": "corpus/model"}"""))
            assertEquals(400, status("POST", "http://127.0.0.1:${failing.address.port}/", """{"method": "GET", "key": "other"}"""))
        } finally {
            server.stop(0); failing.stop(0)
        }
    }

    @Test fun `answers a worker's burst of concurrent checks together`() {
        val burst = 8
        val arrived = CountDownLatch(burst)
        // Each answer waits until the whole burst is being handled: a listener that queued or refused any would time out.
        val server = InputSigner.serve(0) { operation ->
            arrived.countDown(); check(arrived.await(10, TimeUnit.SECONDS)); InputSigner.response(operation, presigner)
        }
        val pool = Executors.newFixedThreadPool(burst)
        try {
            val signer = URI("http://127.0.0.1:${server.address.port}/")
            val answers = (1..burst).map { pool.submit<SignedInput> { signInput(signer, InputSignature("HEAD", "input-blobs/$sha")) } }
            assertEquals(burst, answers.count { it.get(20, TimeUnit.SECONDS).url.startsWith("https://") })
        } finally {
            pool.shutdownNow(); server.stop(0)
        }
    }

    @Test fun `GCS V4 presigner signs path-style URLs and conditional x-goog headers`() {
        var signedPayload = ""
        val gcs = GcsPresigner(
            bucket = "eignex-lab-gcp-corpus",
            serviceAccount = "lab-corpus-signer@eignex-lab-gcp.iam.gserviceaccount.com",
            signBlob = { bytes -> signedPayload = bytes.toString(Charsets.UTF_8); byteArrayOf(0x0a, 0xbc.toByte(), 0x12) },
            clock = Clock.fixed(Instant.parse("2026-12-20T12:00:00Z"), ZoneOffset.UTC),
        )
        val putOp = InputSigner.operation(Json.parseToJsonElement("""{"method": "PUT", "key": "input-blobs/$sha", "sha256": "$sha"}"""), provider = "gcs")
        val expectedPutHeaders = linkedMapOf(
            "x-goog-if-generation-match" to "0",
            "x-goog-meta-sha256" to sha,
            "x-goog-content-sha256" to sha,
        )
        assertEquals(expectedPutHeaders, putOp.headers)
        val reply = Json.decodeFromString<SignedInput>(InputSigner.response(putOp, gcs))
        val uri = URI(reply.url)
        assertEquals("storage.googleapis.com", uri.host)
        assertEquals("/eignex-lab-gcp-corpus/input-blobs/$sha", uri.rawPath)
        val query = uri.rawQuery.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("GOOG4-RSA-SHA256", query["X-Goog-Algorithm"])
        assertEquals("lab-corpus-signer%40eignex-lab-gcp.iam.gserviceaccount.com%2F20261220%2Fauto%2Fstorage%2Fgoog4_request", query["X-Goog-Credential"])
        assertEquals("20261220T120000Z", query["X-Goog-Date"])
        assertEquals("300", query["X-Goog-Expires"])
        assertEquals("host%3Bx-goog-content-sha256%3Bx-goog-if-generation-match%3Bx-goog-meta-sha256", query["X-Goog-SignedHeaders"])
        assertEquals("0abc12", query["X-Goog-Signature"])
        val expectedCanonicalPut = listOf(
            "PUT",
            "/eignex-lab-gcp-corpus/input-blobs/$sha",
            "X-Goog-Algorithm=GOOG4-RSA-SHA256" +
                "&X-Goog-Credential=lab-corpus-signer%40eignex-lab-gcp.iam.gserviceaccount.com%2F20261220%2Fauto%2Fstorage%2Fgoog4_request" +
                "&X-Goog-Date=20261220T120000Z&X-Goog-Expires=300" +
                "&X-Goog-SignedHeaders=host%3Bx-goog-content-sha256%3Bx-goog-if-generation-match%3Bx-goog-meta-sha256",
            "host:storage.googleapis.com\nx-goog-content-sha256:$sha\nx-goog-if-generation-match:0\nx-goog-meta-sha256:$sha\n",
            "host;x-goog-content-sha256;x-goog-if-generation-match;x-goog-meta-sha256",
            sha,
        ).joinToString("\n")
        assertEquals(
            "GOOG4-RSA-SHA256\n20261220T120000Z\n20261220/auto/storage/goog4_request\n${com.eignex.lab.util.sha256Hex(expectedCanonicalPut.toByteArray())}",
            signedPayload,
        )
        assertEquals(expectedPutHeaders, reply.headers)

        val getUrl = gcs.presign("GET", "corpus/a b+c", emptyMap(), 300)
        assertTrue(getUrl.startsWith("https://storage.googleapis.com/eignex-lab-gcp-corpus/corpus/a%20b%2Bc?"))
        assertTrue("X-Goog-SignedHeaders=host&" in getUrl)
        val expectedCanonicalGet = listOf(
            "GET",
            "/eignex-lab-gcp-corpus/corpus/a%20b%2Bc",
            "X-Goog-Algorithm=GOOG4-RSA-SHA256" +
                "&X-Goog-Credential=lab-corpus-signer%40eignex-lab-gcp.iam.gserviceaccount.com%2F20261220%2Fauto%2Fstorage%2Fgoog4_request" +
                "&X-Goog-Date=20261220T120000Z&X-Goog-Expires=300&X-Goog-SignedHeaders=host",
            "host:storage.googleapis.com\n",
            "host",
            "UNSIGNED-PAYLOAD",
        ).joinToString("\n")
        assertEquals(
            "GOOG4-RSA-SHA256\n20261220T120000Z\n20261220/auto/storage/goog4_request\n${com.eignex.lab.util.sha256Hex(expectedCanonicalGet.toByteArray())}",
            signedPayload,
        )

        val server = InputSigner.serve(0, provider = "gcs") { InputSigner.response(it, gcs) }
        try {
            val signed = signInput(URI("http://127.0.0.1:${server.address.port}/"), InputSignature("PUT", "build-blobs/$sha", sha))
            assertEquals("0", signed.headers["x-goog-if-generation-match"])
            assertEquals(sha, signed.headers["x-goog-meta-sha256"])
            assertEquals(sha, signed.headers["x-goog-content-sha256"])
            assertTrue(signed.url.startsWith("https://storage.googleapis.com/eignex-lab-gcp-corpus/build-blobs/$sha?"))
        } finally {
            server.stop(0)
        }
    }
}
