package com.eignex.lab

import com.eignex.lab.domain.ExecutionFenced
import com.eignex.lab.execution.SharedInputs
import com.eignex.lab.util.*
import com.eignex.lab.worker.*
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class GradleDistributionSeedTest {
    private val bytes = "verified distribution fixture".toByteArray()
    private val sha = sha256Hex(bytes)
    private val name = "gradle-9.7.1-bin.zip"
    private val metadata = """{"assets":[{"name":"$name","id":123,"size":${bytes.size},"digest":"sha256:$sha"}]}"""
    private fun wrapper(root: Path) {
        val properties = root.resolve("gradle/wrapper/gradle-wrapper.properties")
        Files.createDirectories(properties.parent)
        Files.writeString(properties, "distributionUrl=https\\://services.gradle.org/distributions/$name\ndistributionSha256Sum=$sha\n")
    }
    private fun target(root: Path) = root.resolve("home/wrapper/dists/gradle-9.7.1-bin/1w1c7tv4s851m17nbqdsro2tv/$name")
    private fun source(metadata: String = this.metadata, content: ByteArray = bytes,
                       seen: MutableList<Pair<URI, String>> = mutableListOf()) = GradleDistributionSeed { uri, accept, path, _, _ ->
        seen.add(uri to accept)
        Files.write(path, if (uri.path.contains("/tags/")) metadata.toByteArray() else content)
        true
    }

    @Test fun `a pinned distribution is verified before the normal wrapper cache is populated`() {
        val root = testDir("gradle-seed")
        try {
            wrapper(root); val seen = mutableListOf<Pair<URI, String>>()
            val receipt = source(seen = seen).stage(root, root.resolve("home")) { 10_000L }
            assertEquals(GradleDistributionSeed.Receipt(bytes.size.toLong(), sha, true), receipt)
            assertContentEquals(bytes, Files.readAllBytes(target(root)))
            assertEquals(listOf("application/vnd.github+json", "application/octet-stream"), seen.map { it.second })
            assertEquals("https://api.github.com/repos/gradle/gradle-distributions/releases/assets/123", seen.last().first.toString())
        } finally { deleteTree(root) }
    }

    @Test fun `a verified staged archive requires no further download`() {
        val root = testDir("gradle-seed-cached")
        try {
            wrapper(root); val zip = target(root); Files.createDirectories(zip.parent); Files.write(zip, bytes)
            val seed = GradleDistributionSeed { _, _, _, _, _ -> error("download") }
            assertEquals(GradleDistributionSeed.Receipt(bytes.size.toLong(), sha, false), seed.stage(root, root.resolve("home")) { 10_000L })
        } finally { deleteTree(root) }
    }

    @Test fun `a published digest mismatch cannot replace an existing archive`() {
        val root = testDir("gradle-seed-digest")
        try {
            wrapper(root); val zip = target(root); Files.createDirectories(zip.parent); Files.writeString(zip, "old")
            assertFailsWith<IllegalArgumentException> {
                source(metadata.replace(sha, "0".repeat(64))).stage(root, root.resolve("home")) { 10_000L }
            }
            assertEquals("old", Files.readString(zip))
            assertEquals(listOf(name), Files.list(zip.parent).use { it.map { path -> path.fileName.toString() }.sorted().toList() })
        } finally { deleteTree(root) }
    }

    @Test fun `corrupt downloaded bytes cannot be published`() {
        val root = testDir("gradle-seed-corrupt")
        try {
            wrapper(root)
            assertFailsWith<IllegalArgumentException> { source(content = ByteArray(bytes.size)).stage(root, root.resolve("home")) { 10_000L } }
            assertFalse(Files.exists(target(root)))
            assertEquals(0, Files.list(target(root).parent).use { it.count().toInt() })
        } finally { deleteTree(root) }
    }

    @Test fun `an expired preparation cannot start a distribution download`() {
        val root = testDir("gradle-seed-expired")
        try {
            wrapper(root)
            val seed = GradleDistributionSeed { _, _, _, _, _ -> error("download") }
            assertFailsWith<java.util.concurrent.CancellationException> { seed.stage(root, root.resolve("home")) { 0L } }
            assertFalse(Files.exists(target(root)))
        } finally { deleteTree(root) }
    }

    @Test fun `custom distribution URLs retain the wrapper download path`() {
        val root = testDir("gradle-seed-custom")
        try {
            wrapper(root); val properties = root.resolve("gradle/wrapper/gradle-wrapper.properties")
            Files.writeString(properties, Files.readString(properties).replace("services.gradle.org", "example.invalid"))
            assertNull(GradleDistributionSeed { _, _, _, _, _ -> error("download") }.stage(root, root.resolve("home")) { 10_000L })
        } finally { deleteTree(root) }
    }

    @Test fun `a wrapper without a pinned checksum is not seeded`() {
        val root = testDir("gradle-seed-unpinned")
        try {
            wrapper(root)
            val properties = root.resolve("gradle/wrapper/gradle-wrapper.properties")
            Files.writeString(properties, Files.readString(properties).substringBefore("distributionSha256Sum"))
            assertNull(GradleDistributionSeed { _, _, _, _, _ -> error("download") }.stage(root, root.resolve("home")) { 10_000L })
        } finally { deleteTree(root) }
    }

    @Test fun `an unavailable release leaves the original wrapper path usable`() {
        val root = testDir("gradle-seed-unavailable")
        try {
            wrapper(root)
            assertNull(GradleDistributionSeed { _, _, _, _, _ -> false }.stage(root, root.resolve("home")) { 10_000L })
            assertFalse(Files.exists(target(root)))
            assertEquals(0, Files.list(target(root).parent).use { it.count().toInt() })
        } finally { deleteTree(root) }
    }

    @Test fun `malformed release metadata leaves the original wrapper path usable`() {
        val root = testDir("gradle-seed-malformed")
        try {
            wrapper(root)
            for (bad in listOf("not json", "[]", """{"assets":[{"name":"$name","id":{}}]}""")) {
                assertNull(source(metadata = bad).stage(root, root.resolve("home")) { 10_000L })
            }
            assertFalse(Files.exists(target(root)))
        } finally { deleteTree(root) }
    }

    @Test fun `a regional store hit avoids GitHub downloads and verifies the checksum`() {
        val root = testDir("gradle-seed-store-hit")
        try {
            wrapper(root)
            val published = mutableListOf<String>()
            val store = object : GradleDistributionStore {
                override fun fetch(sha256: String, target: Path, maxBytes: Long, remainingMs: () -> Long): Boolean {
                    assertEquals(sha, sha256)
                    Files.write(target, bytes)
                    return true
                }
                override fun publish(sha256: String, source: Path, remainingMs: () -> Long) { published += sha256 }
            }
            val seed = GradleDistributionSeed(store = store) { _, _, _, _, _ -> error("GitHub should not be called on regional hit") }
            val receipt = seed.stage(root, root.resolve("home")) { 10_000L }
            assertEquals(GradleDistributionSeed.Receipt(bytes.size.toLong(), sha, true), receipt)
            assertContentEquals(bytes, Files.readAllBytes(target(root)))
            assertTrue(published.isEmpty())
        } finally { deleteTree(root) }
    }

    @Test fun `a regional store miss downloads from GitHub and publishes back to the regional store`() {
        val root = testDir("gradle-seed-store-miss")
        try {
            wrapper(root)
            val published = mutableMapOf<String, ByteArray>()
            val store = object : GradleDistributionStore {
                override fun fetch(sha256: String, target: Path, maxBytes: Long, remainingMs: () -> Long) = false
                override fun publish(sha256: String, source: Path, remainingMs: () -> Long) {
                    published[sha256] = Files.readAllBytes(source)
                }
            }
            val seen = mutableListOf<Pair<URI, String>>()
            val seed = GradleDistributionSeed(store = store) { uri, accept, path, _, _ ->
                seen.add(uri to accept)
                Files.write(path, if (uri.path.contains("/tags/")) metadata.toByteArray() else bytes)
                true
            }
            val receipt = seed.stage(root, root.resolve("home")) { 10_000L }
            assertEquals(GradleDistributionSeed.Receipt(bytes.size.toLong(), sha, true), receipt)
            assertEquals(2, seen.size)
            assertContentEquals(bytes, published[sha])
        } finally { deleteTree(root) }
    }

    @Test fun `a corrupt or failing regional store keeps the staging file present and empty for GitHub fallback`() {
        val root = testDir("gradle-seed-store-corrupt")
        try {
            wrapper(root)
            val store = object : GradleDistributionStore {
                override fun fetch(sha256: String, target: Path, maxBytes: Long, remainingMs: () -> Long): Boolean {
                    Files.writeString(target, "corrupt regional bytes")
                    return true
                }
                override fun publish(sha256: String, source: Path, remainingMs: () -> Long) =
                    throw java.io.IOException("regional upload unavailable")
            }
            val seed = GradleDistributionSeed(store = store) { uri, _, path, _, _ ->
                if (!uri.path.contains("/tags/")) {
                    // Production downloadGradleAsset() polls Files.size(target) before sendAsync writes anything.
                    assertTrue(Files.exists(path), "staging file must exist before fallback download")
                    assertEquals(0L, Files.size(path), "staging file must be truncated before fallback download")
                }
                Files.write(path, if (uri.path.contains("/tags/")) metadata.toByteArray() else bytes)
                true
            }
            val receipt = seed.stage(root, root.resolve("home")) { 10_000L }
            assertEquals(GradleDistributionSeed.Receipt(bytes.size.toLong(), sha, true), receipt)
            assertContentEquals(bytes, Files.readAllBytes(target(root)))
        } finally { deleteTree(root) }
    }

    @Test fun `SharedInputs distribution store round-trips input-blobs by sha256`() {
        val root = testDir("gradle-seed-shared-inputs")
        try {
            wrapper(root)
            val blobs = mutableMapOf<String, ByteArray>()
            val transport = object : com.eignex.lab.execution.InputTransport {
                override fun matches(key: String, file: com.eignex.lab.domain.InputFile, md5: String) = false
                override fun stored(key: String, sha: String) = blobs[key]?.size?.toLong()
                override fun put(key: String, source: Path, sha: String) { blobs[key] = Files.readAllBytes(source) }
                override fun get(key: String, destination: Path, maxBytes: Long) { Files.write(destination, blobs.getValue(key)) }
            }
            val shared = com.eignex.lab.execution.SharedInputs(root.resolve("corpus"), transport)
            val store = shared.asDistributionStore()
            // First VM misses GCS, fetches from GitHub, and populates input-blobs/<sha>.
            val first = GradleDistributionSeed(store = store) { uri, _, path, _, _ ->
                Files.write(path, if (uri.path.contains("/tags/")) metadata.toByteArray() else bytes)
                true
            }.stage(root, root.resolve("home-1")) { 10_000L }
            assertEquals(GradleDistributionSeed.Receipt(bytes.size.toLong(), sha, true), first)
            assertTrue(blobs.containsKey("input-blobs/$sha"))
            // Second VM hits input-blobs/<sha> without touching GitHub.
            val second = GradleDistributionSeed(store = store) { _, _, _, _, _ -> error("unexpected GitHub fetch") }
                .stage(root, root.resolve("home-2")) { 10_000L }
            assertEquals(GradleDistributionSeed.Receipt(bytes.size.toLong(), sha, true), second)
            assertContentEquals(bytes, Files.readAllBytes(root.resolve("home-2/wrapper/dists/gradle-9.7.1-bin/1w1c7tv4s851m17nbqdsro2tv/$name")))
        } finally { deleteTree(root) }
    }

    @Test fun `a stalled regional transfer stops promptly when the staging deadline expires`() {
        val root = testDir("gradle-seed-store-stall")
        try {
            wrapper(root)
            val interrupted = java.util.concurrent.CountDownLatch(1)
            val transport = object : com.eignex.lab.execution.InputTransport {
                override fun matches(key: String, file: com.eignex.lab.domain.InputFile, md5: String) = false
                override fun stored(key: String, sha: String) = bytes.size.toLong()
                override fun put(key: String, source: Path, sha: String) = Unit
                override fun get(key: String, destination: Path, maxBytes: Long) {
                    try { Thread.sleep(30_000L) } catch (_: InterruptedException) { interrupted.countDown() }
                }
            }
            val shared = com.eignex.lab.execution.SharedInputs(root.resolve("corpus"), transport)
            val deadline = System.nanoTime() + 250_000_000L
            val started = System.nanoTime()
            assertFailsWith<LeaseLost> {
                GradleDistributionSeed(store = shared.asDistributionStore()) { _, _, _, _, _ -> error("unexpected GitHub fetch") }
                    .stage(root, root.resolve("home")) { (deadline - System.nanoTime()) / 1_000_000L }
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue(elapsedMs < 3_000L, "stalled transfer took ${elapsedMs}ms")
            assertTrue(interrupted.await(2, java.util.concurrent.TimeUnit.SECONDS), "stalled worker thread was not interrupted")
        } finally { deleteTree(root) }
    }

    @Test fun `a fenced signing request stops distribution staging without falling back to GitHub`() {
        val root = testDir("gradle-seed-store-fenced")
        try {
            wrapper(root)
            val fenced = ExecutionFenced("worker allocation fenced")
            val shared = requireNotNull(SharedInputs.environment(
                mapOf("LAB_SHARED_INPUT_ROOT" to root.resolve("corpus").toString(),
                    "LAB_SHARED_INPUT_URL" to "https://bucket.example",
                    "LAB_SHARED_INPUT_SIGNED_READS" to "true"),
                publishSignature = { throw fenced }))
            val seed = GradleDistributionSeed(store = shared.asDistributionStore()) { _, _, _, _, _ ->
                error("fenced worker attempted a fallback download")
            }
            assertSame(fenced, assertFailsWith<ExecutionFenced> { seed.stage(root, root.resolve("home")) { 10_000L } })
            assertFalse(Files.exists(target(root)))
        } finally { deleteTree(root) }
    }

    @Test fun `run deadline exhaustion from the regional store is not swallowed`() {
        val root = testDir("gradle-seed-store-deadline")
        try {
            wrapper(root)
            val store = object : GradleDistributionStore {
                override fun fetch(sha256: String, target: Path, maxBytes: Long, remainingMs: () -> Long): Boolean =
                    throw RunDeadlineExceeded()
                override fun publish(sha256: String, source: Path, remainingMs: () -> Long) = Unit
            }
            assertFailsWith<RunDeadlineExceeded> {
                GradleDistributionSeed(store = store) { _, _, _, _, _ -> error("unexpected GitHub fetch") }
                    .stage(root, root.resolve("home")) { 10_000L }
            }
        } finally { deleteTree(root) }
    }
}
