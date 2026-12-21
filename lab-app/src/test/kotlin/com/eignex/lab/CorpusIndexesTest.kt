package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.web.*
import com.github.luben.zstd.ZstdOutputStreamNoFinalizer
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

class CorpusIndexesTest {
    private val root = testDir("corpus-indexes")
    private val sha = "a".repeat(64)
    private fun index(id: String, path: String = "PB24/family/model.opb.xz") =
        """{"version":1,"collection":"$id","files":[{"path":"$path","sha256":"$sha","bytes":42}]}"""

    private fun archive(text: String, name: String = "index.json", extra: Boolean = false): ByteArray {
        val output = ByteArrayOutputStream()
        TarArchiveOutputStream(output).use { tar ->
            val bytes = text.toByteArray()
            tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
            tar.write(bytes)
            tar.closeArchiveEntry()
            if (extra) {
                tar.putArchiveEntry(TarArchiveEntry("unexpected"))
                tar.closeArchiveEntry()
            }
        }
        return output.toByteArray()
    }

    @Test
    fun `all collections use only their signed index key and preserve packed checksums`() {
        val signed = mutableListOf<InputSignature>()
        val fetched = mutableListOf<String>()
        for (id in listOf("pb-comp-2024", "pb-comp-2025", "another-collection")) {
            val indexes = CorpusIndexes(root, mapOf("LAB_SHARED_INPUT_URL" to "https://store.invalid",
                "LAB_SHARED_INPUT_SIGNER" to "http://127.0.0.1:8093/"),
                sign = { _, request -> signed += request; SignedInput("https://signed.invalid/${request.key}") },
                download = { request -> fetched += request.url; archive(index(id)) })
            val metadata = assertNotNull(indexes.get(id))
            assertEquals(id, metadata.collection)
            assertEquals(CorpusIndex.Entry("PB24/family/model.opb.xz", sha, 42), metadata.files.single())
        }
        assertEquals(listOf("pb-comp-2024", "pb-comp-2025", "another-collection").map {
            InputSignature("GET", "corpus-packs/$it.index.tar")
        }, signed)
        assertTrue(fetched.all { it.endsWith(".index.tar") })
        assertEquals(0L, Files.list(root).use { it.count() })
    }

    @Test
    fun `unsigned mirrors need no signer and a confirmed missing index is distinct from transport failures`() {
        val environment = mapOf("LAB_CORPUS_MIRROR" to "https://mirror.invalid/packs")
        val indexes = CorpusIndexes(root, environment, sign = { _, _ -> error("unexpected signer") }, download = {
            assertEquals("https://mirror.invalid/packs/pb-comp-2024.index.tar", it.url)
            null
        })
        assertNull(indexes.get("pb-comp-2024"))
        val broken = CorpusIndexes(root, environment, download = { throw IOException("secret URL") })
        val failure = assertFailsWith<ApiError.Unavailable> { broken.get("pb-comp-2024") }
        assertFalse("secret" in failure.message.orEmpty())
        val signing = CorpusIndexes(root, environment + ("LAB_SHARED_INPUT_SIGNER" to "http://127.0.0.1:8093/"),
            sign = { _, _ -> throw IOException("secret signer") }, download = { error("must not download") })
        assertFailsWith<ApiError.Unavailable> { signing.get("pb-comp-2024") }
    }

    @Test
    fun `malformed wrong-collection duplicate and unsafe indexes fail as backend errors`() {
        for (bytes in listOf(
            archive("not json"), archive(index("wrong")), archive(index("sample", "../escape")),
            archive(index("sample"), "other.json"), archive(index("sample"), extra = true),
            archive(index("sample").replace(sha, "bad")), archive(index("sample").replace("42", "-1")),
            archive(index("sample").replace("\"version\":1", "\"version\":2")),
            archive("""{"collection":"sample","files":[{"path":"x","sha256":"$sha","bytes":1},{"path":"x","sha256":"$sha","bytes":1}]}"""),
            archive(index("sample")).copyOf(520),
        )) {
            val indexes = CorpusIndexes(root, mapOf("LAB_CORPUS_MIRROR" to "https://mirror.invalid"), download = { bytes })
            assertFailsWith<ApiError.Unavailable> { indexes.get("sample") }
        }
    }

    @Test
    fun `local sidecars require no corpus tree and missing storage is not missing metadata`() {
        val sidecar = root.resolve(".index").createDirectories().resolve("sample.json")
        sidecar.writeText(index("sample"))
        val indexes = CorpusIndexes(root, emptyMap(), download = { error("must not fetch") })
        assertEquals(sha, assertNotNull(indexes.get("sample")).files.single().sha256)
        assertNull(indexes.get("absent"))
        sidecar.writeText("broken")
        assertFailsWith<ApiError.Unavailable> { indexes.get("sample") }
        val outside = testFile("outside-index", ".json").apply { writeText(index("linked")) }
        Files.createSymbolicLink(root.resolve(".index/linked.json"), outside)
        assertFailsWith<ApiError.Unavailable> { indexes.get("linked") }
        assertFailsWith<ApiError.Unavailable> { CorpusIndexes(root.resolve("missing"), emptyMap()).get("sample") }
    }

    @Test
    fun `HTTP distinguishes absent indexes invalid requests and failed backends`() = testApplication {
        val indexes = CorpusIndexes(root, emptyMap())
        root.resolve(".index").createDirectories().resolve("sample.json").writeText(index("sample"))
        application {
            install(ContentNegotiation) { json() }
            installApiErrors()
            routing { corpusRoutes(indexes) }
        }
        val success = client.get("/corpus/indexes/sample")
        assertEquals(HttpStatusCode.OK, success.status)
        assertEquals("no-store", success.headers["Cache-Control"])
        assertEquals("sample", Json.decodeFromString<CorpusIndex>(success.bodyAsText()).collection)
        assertTrue("\"version\":1" in success.bodyAsText())
        val missing = client.get("/corpus/indexes/absent")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals("no published corpus index for absent", Json.decodeFromString<ErrorBody>(missing.bodyAsText()).error)
        root.resolve(".index/broken.json").writeText("broken")
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/corpus/indexes/broken").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/corpus/indexes/bad,id").status)
    }

    @Test
    fun `API wires metadata routing behind the existing password gate`() = testApplication {
        val config = Config(dataDir = testDir("index-api"), corpusDir = root)
        val store = Store(config.database)
        application { api(config, store, HostReport("Test/arm64", 4, "java")) }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/corpus/indexes/sample").status)
        assertEquals(HttpStatusCode.Unauthorized, client.put("/corpus/blobs/$sha") { setBody(ByteArray(0)) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.put("/corpus/indexes/sample") { setBody("{}") }.status)
    }

    private fun zstd(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZstdOutputStreamNoFinalizer(out).use { it.write(plain) }
        return out.toByteArray()
    }

    @Test
    fun `publish blobs and immutable index over remote signer with readback and rejection checks`() = testApplication {
        val stored = linkedMapOf<String, ByteArray>()
        val signed = mutableListOf<InputSignature>()
        val indexes = CorpusIndexes(
            root,
            mapOf("LAB_SHARED_INPUT_URL" to "https://store.invalid", "LAB_SHARED_INPUT_SIGNER" to "http://127.0.0.1:8093/"),
            sign = { _, req -> signed += req; SignedInput("https://signed.invalid/${req.key}") },
            download = { req -> stored[req.url.removePrefix("https://signed.invalid/")] },
            exists = { req -> req.url.removePrefix("https://signed.invalid/") in stored },
            upload = { req, file ->
                val key = req.url.removePrefix("https://signed.invalid/")
                if (key in stored) false else { stored[key] = Files.readAllBytes(file); true }
            },
            downloadFile = { req, dest, _ ->
                val bytes = stored[req.url.removePrefix("https://signed.invalid/")] ?: return@CorpusIndexes false
                Files.write(dest, bytes); true
            },
        )
        application {
            install(ContentNegotiation) { json() }
            installApiErrors()
            routing { corpusRoutes(indexes) }
        }

        val plainA = "* #variable= 2 #constraint= 1\n+1 x1 >= 1 ;\n".toByteArray()
        val blobA = zstd(plainA)
        val shaA = sha256Hex(blobA)
        val plainB = "* #variable= 3 #constraint= 1\n+1 x2 >= 1 ;\n".toByteArray()
        val blobB = zstd(plainB)
        val shaB = sha256Hex(blobB)

        // Mismatched sha256 is rejected before storing anything.
        val wrongHash = client.put("/corpus/blobs/$shaB") { setBody(blobA) }
        assertEquals(HttpStatusCode.BadRequest, wrongHash.status)
        assertTrue("checksum mismatch" in wrongHash.bodyAsText())
        assertTrue(stored.isEmpty())

        // Non-zstd, truncated-frame, and trailing-garbage blobs are rejected even when their sha256 matches the URL.
        val plainSha = sha256Hex(plainA)
        assertEquals(HttpStatusCode.BadRequest, client.put("/corpus/blobs/$plainSha") { setBody(plainA) }.status)
        val truncated = blobA.copyOf(blobA.size - 2)
        assertEquals(HttpStatusCode.BadRequest, client.put("/corpus/blobs/${sha256Hex(truncated)}") { setBody(truncated) }.status)
        val trailing = blobA + "garbage".toByteArray()
        assertEquals(HttpStatusCode.BadRequest, client.put("/corpus/blobs/${sha256Hex(trailing)}") { setBody(trailing) }.status)
        assertTrue(stored.isEmpty())

        // Valid upload stores once and returns verified stored + decoded readback; re-upload is idempotent.
        val firstA = client.put("/corpus/blobs/$shaA") { setBody(blobA) }
        assertEquals(HttpStatusCode.OK, firstA.status)
        val receiptA = Json.decodeFromString<CorpusBlobReceipt>(firstA.bodyAsText())
        assertEquals("input-blobs/$shaA", receiptA.key)
        assertEquals(shaA, receiptA.sha256)
        assertEquals(blobA.size.toLong(), receiptA.bytes)
        assertEquals(sha256Hex(plainA), receiptA.decodedSha256)
        assertEquals(plainA.size.toLong(), receiptA.decodedBytes)
        assertTrue(receiptA.created)

        val secondA = client.put("/corpus/blobs/$shaA") { setBody(blobA) }
        assertEquals(HttpStatusCode.OK, secondA.status)
        assertFalse(Json.decodeFromString<CorpusBlobReceipt>(secondA.bodyAsText()).created)

        // Publishing an index referencing an unpublished blob or non-.zst path or wrong size is refused.
        val missingBlob = client.put("/corpus/indexes/cohort-1") {
            contentType(ContentType.Application.Json)
            setBody("""{"version":1,"collection":"cohort-1","files":[{"path":"b.opb.zst","sha256":"$shaB","bytes":${blobB.size}}]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, missingBlob.status)
        assertTrue("not published" in missingBlob.bodyAsText())

        val wrongExt = client.put("/corpus/indexes/cohort-1") {
            contentType(ContentType.Application.Json)
            setBody("""{"version":1,"collection":"cohort-1","files":[{"path":"a.opb","sha256":"$shaA","bytes":${blobA.size}}]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, wrongExt.status)

        val wrongBytes = client.put("/corpus/indexes/cohort-1") {
            contentType(ContentType.Application.Json)
            setBody("""{"version":1,"collection":"cohort-1","files":[{"path":"a.opb.zst","sha256":"$shaA","bytes":${blobA.size + 1}}]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, wrongBytes.status)

        // Upload second blob, then publish the collection index (unsorted input gets canonicalized).
        assertEquals(HttpStatusCode.OK, client.put("/corpus/blobs/$shaB") { setBody(blobB) }.status)
        val publish = client.put("/corpus/indexes/cohort-1") {
            contentType(ContentType.Application.Json)
            setBody("""{"version":1,"collection":"cohort-1","files":[
                {"path":"sub/b.opb.zst","sha256":"$shaB","bytes":${blobB.size}},
                {"path":"a.opb.zst","sha256":"$shaA","bytes":${blobA.size}}
            ]}""")
        }
        assertEquals(HttpStatusCode.OK, publish.status)
        val receipt = Json.decodeFromString<CorpusPublishReceipt>(publish.bodyAsText())
        assertEquals("cohort-1", receipt.collection)
        assertEquals("corpus-packs/cohort-1.index.tar", receipt.indexKey)
        assertNotNull(receipt.archiveBytes)
        assertNotNull(receipt.archiveSha256)
        assertEquals(listOf("a.opb.zst", "sub/b.opb.zst"), receipt.files.map { it.path })
        assertEquals(listOf("cohort-1/a.opb.zst", "cohort-1/sub/b.opb.zst"), receipt.files.map { it.declaredPath })
        assertEquals(sha256Hex(plainA), receipt.files[0].decodedSha256)
        assertEquals(plainA.size.toLong(), receipt.files[0].decodedBytes)
        assertEquals(sha256Hex(plainB), receipt.files[1].decodedSha256)
        assertEquals(plainB.size.toLong(), receipt.files[1].decodedBytes)

        // GET /corpus/indexes/cohort-1 now serves the published index.
        val readback = client.get("/corpus/indexes/cohort-1")
        assertEquals(HttpStatusCode.OK, readback.status)
        val fetched = Json.decodeFromString<CorpusIndex>(readback.bodyAsText())
        assertEquals(listOf("a.opb.zst", "sub/b.opb.zst"), fetched.files.map { it.path })

        // Republishing an existing collection is rejected with 409 Conflict.
        val duplicate = client.put("/corpus/indexes/cohort-1") {
            contentType(ContentType.Application.Json)
            setBody("""{"version":1,"collection":"cohort-1","files":[{"path":"a.opb.zst","sha256":"$shaA","bytes":${blobA.size}}]}""")
        }
        assertEquals(HttpStatusCode.Conflict, duplicate.status)
        assertTrue(InputSignature("PUT", "input-blobs/$shaA", shaA) in signed)
        assertTrue(signed.any { it.method == "PUT" && it.key == "corpus-packs/cohort-1.index.tar" && it.sha256 == receipt.archiveSha256 })
    }

    @Test
    fun `publish blobs and immutable index works against local storage and rejects unsigned mirrors`() = testApplication {
        val localRoot = testDir("corpus-publish-local")
        val indexes = CorpusIndexes(localRoot, emptyMap())
        application {
            install(ContentNegotiation) { json() }
            installApiErrors()
            routing { corpusRoutes(indexes) }
        }
        val plain = "p cnf 2 1\n1 2 0\n".toByteArray()
        val blob = zstd(plain)
        val blobSha = sha256Hex(blob)

        val putBlob = client.put("/corpus/blobs/$blobSha") { setBody(blob) }
        assertEquals(HttpStatusCode.OK, putBlob.status)
        assertTrue(Files.isRegularFile(localRoot.resolve(".lab-inputs/blobs/$blobSha")))

        val putIndex = client.put("/corpus/indexes/local-cohort") {
            contentType(ContentType.Application.Json)
            setBody("""{"version":1,"collection":"local-cohort","files":[{"path":"x.cnf.zst","sha256":"$blobSha","bytes":${blob.size}}]}""")
        }
        assertEquals(HttpStatusCode.OK, putIndex.status)
        val receipt = Json.decodeFromString<CorpusPublishReceipt>(putIndex.bodyAsText())
        assertEquals(".index/local-cohort.json", receipt.indexKey)
        assertNull(receipt.archiveBytes)
        assertEquals("local-cohort/x.cnf.zst", receipt.files.single().declaredPath)
        assertEquals(sha256Hex(plain), receipt.files.single().decodedSha256)
        assertEquals(HttpStatusCode.OK, client.get("/corpus/indexes/local-cohort").status)
        assertEquals(HttpStatusCode.Conflict, client.put("/corpus/indexes/local-cohort") {
            contentType(ContentType.Application.Json)
            setBody("""{"version":1,"collection":"local-cohort","files":[{"path":"x.cnf.zst","sha256":"$blobSha","bytes":${blob.size}}]}""")
        }.status)

        // Unsigned remote mirror cannot publish.
        val unsigned = CorpusIndexes(localRoot, mapOf("LAB_CORPUS_MIRROR" to "https://mirror.invalid/packs"))
        assertFailsWith<ApiError.Unavailable> { unsigned.publishBlob(blobSha, blob.inputStream()) }
    }

    @Test
    fun `remote blob readback enforces its timeout across stalled response bodies`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/stall") { exchange ->
            exchange.sendResponseHeaders(200, 1024)
            exchange.responseBody.write("partial".toByteArray())
            exchange.responseBody.flush()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            exchange.close()
        }
        server.executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        server.start()
        val dest = testFile("stalled-blob", ".partial")
        val started = System.nanoTime()
        try {
            assertFailsWith<java.net.http.HttpTimeoutException> {
                downloadRemoteFile(
                    SignedInput("http://127.0.0.1:${server.address.port}/stall"),
                    dest,
                    limit = 1024 * 1024,
                    timeout = java.time.Duration.ofMillis(300),
                    allowHttp = true,
                )
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsedMs < 2500, "expected stalled body timeout well before 5s server release, took ${elapsedMs}ms")
        } finally {
            release.countDown()
            server.stop(0)
        }
    }
}
