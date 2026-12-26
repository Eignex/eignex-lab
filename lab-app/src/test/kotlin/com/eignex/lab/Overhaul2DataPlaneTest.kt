package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class Overhaul2DataPlaneTest {
    private val root = testDir("overhaul2-dataplane")

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun `input signer caches immutable read URLs with single-flight coalescing and never caches PUT`() {
        var nowMs = 1_000L
        val calls = AtomicInteger(0)
        val raw = ObjectPresigner { method, key, _, _ ->
            val n = calls.incrementAndGet()
            "https://storage.googleapis.com/bucket/$key?m=$method&n=$n"
        }
        val cached = InputSigner.caching(raw, ttlMs = 240_000L, maxEntries = 16, clock = { nowMs })

        // 8 concurrent callers for the same immutable GET coalesce into a single presign call.
        val barrier = CyclicBarrier(8)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val urls = (1..8).map {
                pool.submit<String> {
                    barrier.await(5, TimeUnit.SECONDS)
                    cached.presign("GET", "input-blobs/" + "a".repeat(64), emptyMap(), 300)
                }
            }.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, calls.get(), "concurrent identical GET presigns must coalesce")
            assertEquals(1, urls.toSet().size)
        } finally {
            pool.shutdownNow()
        }

        // PUT is never cached.
        val put1 = cached.presign("PUT", "input-blobs/" + "a".repeat(64), emptyMap(), 300)
        val put2 = cached.presign("PUT", "input-blobs/" + "a".repeat(64), emptyMap(), 300)
        assertNotEquals(put1, put2)
        assertEquals(3, calls.get())

        // After TTL elapses, GET refreshes cleanly.
        nowMs += 240_001L
        val refreshed = cached.presign("GET", "input-blobs/" + "a".repeat(64), emptyMap(), 300)
        assertTrue(refreshed.endsWith("&n=4"))
        assertEquals(4, calls.get())
    }

    @Test fun `shared inputs resolves distinct blobs concurrently across threads without global mutex stall`() {
        val cacheRoot = Files.createDirectories(root.resolve("shared-root"))
        val aBytes = "blob-alpha-content".toByteArray()
        val bBytes = "blob-beta-content".toByteArray()
        val aSha = sha256Hex(aBytes)
        val bSha = sha256Hex(bBytes)
        val inputs = listOf(
            SharedInput(InputFile("a.txt", aSha, aBytes.size.toLong()), "input-blobs/$aSha"),
            SharedInput(InputFile("b.txt", bSha, bBytes.size.toLong()), "input-blobs/$bSha"),
        )
        val barrier = CyclicBarrier(2)
        val transport = object : InputTransport {
            override fun matches(key: String, file: InputFile, md5: String) = false
            override fun stored(key: String, sha: String): Long? = null
            override fun put(key: String, source: Path, sha: String) = Unit
            override fun get(key: String, destination: Path, maxBytes: Long) {
                // Both distinct blob downloads must enter get() simultaneously; a JVM-wide mutex would deadlock here.
                barrier.await(5, TimeUnit.SECONDS)
                Files.write(destination, if (key.endsWith(aSha)) aBytes else bBytes)
            }
        }
        val shared = SharedInputs(cacheRoot, transport)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 = pool.submit<Path> { shared.resolve(inputs, required = listOf("a.txt")) }
            val f2 = pool.submit<Path> { shared.resolve(inputs, required = listOf("b.txt")) }
            val v1 = f1.get(10, TimeUnit.SECONDS)
            val v2 = f2.get(10, TimeUnit.SECONDS)
            assertEquals("blob-alpha-content", Files.readString(v1.resolve("a.txt")))
            assertEquals("blob-beta-content", Files.readString(v2.resolve("b.txt")))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `streaming gradle cache proxy transfers via disk without heap buffering and cleans up temp files`() {
        val staging = root.resolve("proxy-staging")
        val backing = Files.createDirectories(root.resolve("backing"))
        val key = "0123456789abcdef0123456789abcdef"
        val http = HttpClient.newHttpClient()

        GradleCacheProxy.streaming(
            stagingDir = staging,
            maxEntryBytes = 1024L,
            fetch = { k, dest ->
                val f = backing.resolve(k)
                if (!Files.isRegularFile(f)) 404 else { Files.copy(f, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING); 200 }
            },
            store = { k, src ->
                Files.copy(src, backing.resolve(k), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                201
            },
        ).use { proxy ->
            val miss = http.send(HttpRequest.newBuilder(URI.create(proxy.url + key)).GET().build(), HttpResponse.BodyHandlers.ofByteArray())
            assertEquals(404, miss.statusCode())

            val payload = ByteArray(512) { (it % 127).toByte() }
            val putOk = http.send(HttpRequest.newBuilder(URI.create(proxy.url + key)).PUT(HttpRequest.BodyPublishers.ofByteArray(payload)).build(), HttpResponse.BodyHandlers.discarding())
            assertEquals(201, putOk.statusCode())

            val hit = http.send(HttpRequest.newBuilder(URI.create(proxy.url + key)).GET().build(), HttpResponse.BodyHandlers.ofByteArray())
            assertEquals(200, hit.statusCode())
            assertContentEquals(payload, hit.body())

            val tooLarge = http.send(HttpRequest.newBuilder(URI.create(proxy.url + key)).PUT(HttpRequest.BodyPublishers.ofByteArray(ByteArray(2048))).build(), HttpResponse.BodyHandlers.discarding())
            assertEquals(413, tooLarge.statusCode())

            assertEquals(0, Files.list(staging).use { it.count() }, "streaming proxy must leave no temp files behind")
        }
    }

    @Test fun `shared inputs serializes concurrent linking of the same existing corpus file`() {
        val cacheRoot = Files.createDirectories(root.resolve("shared-existing"))
        val content = "same-blob-existing-content".toByteArray()
        val sha = sha256Hex(content)
        Files.write(cacheRoot.resolve("model.txt"), content)
        val inputs = listOf(SharedInput(InputFile("model.txt", sha, content.size.toLong()), "input-blobs/$sha"))
        val transport = object : InputTransport {
            override fun matches(key: String, file: InputFile, md5: String) = false
            override fun stored(key: String, sha: String): Long? = null
            override fun put(key: String, source: Path, sha: String) = error("unexpected put")
            override fun get(key: String, destination: Path, maxBytes: Long) = error("unexpected get")
        }
        val shared = SharedInputs(cacheRoot, transport)
        val threads = 8
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val views = (1..threads).map {
                pool.submit<Path> {
                    barrier.await(5, TimeUnit.SECONDS)
                    shared.resolve(inputs)
                }
            }.map { it.get(10, TimeUnit.SECONDS) }
            for (view in views) {
                assertEquals("same-blob-existing-content", Files.readString(view.resolve("model.txt")))
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
