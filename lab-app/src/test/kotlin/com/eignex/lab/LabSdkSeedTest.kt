package com.eignex.lab

import com.eignex.lab.util.LeaseLost
import com.eignex.lab.util.deleteTree
import com.eignex.lab.util.sha256Hex
import com.eignex.lab.worker.GradleDistributionStore
import com.eignex.lab.worker.LabSdkSeed
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class LabSdkSeedTest {
    private val moduleBytes = """{"formatVersion":"1.1","component":{"group":"com.eignex","module":"lab-bench","version":"0.1.1"}}""".toByteArray()
    private val jarBytes = "lab-bench-jar-fixture".toByteArray()
    private val pomBytes = "<project/>".toByteArray()
    private val assets = mapOf(
        "module" to (moduleBytes to sha256Hex(moduleBytes)),
        "jar" to (jarBytes to sha256Hex(jarBytes)),
        "pom" to (pomBytes to sha256Hex(pomBytes)),
    )

    private fun writeSpec(root: Path, version: String = "0.1.1") {
        val file = root.resolve("buildSrc/src/main/kotlin/com/eignex/gradle/LabSdkRepository.kt")
        Files.createDirectories(file.parent)
        Files.writeString(file, """
            package com.eignex.gradle
            class LabSdkRepository {
                fun stage(repository: java.nio.file.Path) = repository.resolve("lab-bench-v$version")
                companion object {
                    private val PINNED_ASSETS = listOf(
                        Asset("module", 754307582, "${assets.getValue("module").second}"),
                        Asset("jar", 754307577, "${assets.getValue("jar").second}"),
                        Asset("pom", 754307580, "${assets.getValue("pom").second}"),
                    )
                }
            }
        """.trimIndent())
    }

    private fun stagedFile(home: Path, ext: String, version: String = "0.1.1"): Path =
        home.resolve("caches/eignex/lab-bench-sdk/lab-bench-v$version/lab-bench-$version.$ext")

    private fun memoryStore(initial: Map<String, ByteArray> = emptyMap()): Pair<GradleDistributionStore, MutableMap<String, ByteArray>> {
        val blobs = initial.toMutableMap()
        val store = object : GradleDistributionStore {
            override fun fetch(sha256: String, target: Path, maxBytes: Long, remainingMs: () -> Long): Boolean {
                val bytes = blobs[sha256] ?: return false
                Files.write(target, bytes)
                return true
            }
            override fun publish(sha256: String, source: Path, remainingMs: () -> Long) {
                blobs[sha256] = Files.readAllBytes(source)
            }
        }
        return store to blobs
    }

    @Test fun `stages pinned lab SDK assets from the regional blob store without GitHub requests`() {
        val root = testDir("lab-sdk-seed-store")
        try {
            writeSpec(root)
            val (store, _) = memoryStore(assets.values.associate { (bytes, sha) -> sha to bytes })
            val seed = LabSdkSeed(store = store) { _, _, _, _ -> error("should not hit GitHub when regional store holds blobs") }
            val home = root.resolve("home")
            val receipt = seed.stage(root, home) { 10_000L }
            assertEquals(LabSdkSeed.Receipt("0.1.1", 3, assets.values.sumOf { it.first.size.toLong() }, 3), receipt)
            for ((ext, pair) in assets) assertContentEquals(pair.first, Files.readAllBytes(stagedFile(home, ext)))
        } finally { deleteTree(root) }
    }

    @Test fun `downloads from public release URLs on store miss and publishes back to store`() {
        val root = testDir("lab-sdk-seed-download")
        try {
            writeSpec(root)
            val (store, blobs) = memoryStore()
            val requested = mutableListOf<URI>()
            val seed = LabSdkSeed(store = store) { uri, target, _, _ ->
                requested += uri
                val ext = uri.path.substringAfterLast('.')
                Files.write(target, assets.getValue(ext).first)
                true
            }
            val home = root.resolve("home")
            val receipt = seed.stage(root, home) { 10_000L }
            assertEquals(LabSdkSeed.Receipt("0.1.1", 3, assets.values.sumOf { it.first.size.toLong() }, 3), receipt)
            assertEquals(
                listOf(
                    "https://github.com/Eignex/eignex-lab/releases/download/lab-bench-v0.1.1/lab-bench-0.1.1.module",
                    "https://github.com/Eignex/eignex-lab/releases/download/lab-bench-v0.1.1/lab-bench-0.1.1.jar",
                    "https://github.com/Eignex/eignex-lab/releases/download/lab-bench-v0.1.1/lab-bench-0.1.1.pom",
                ),
                requested.map(URI::toString),
            )
            assertEquals(assets.values.map { it.second }.toSet(), blobs.keys)

            // A second run against the same Gradle home reuses cached files with zero network or store calls.
            val cached = LabSdkSeed(store = null) { _, _, _, _ -> error("already cached") }.stage(root, home) { 10_000L }
            assertEquals(LabSdkSeed.Receipt("0.1.1", 3, assets.values.sumOf { it.first.size.toLong() }, 0), cached)
        } finally { deleteTree(root) }
    }

    @Test fun `rejects corrupt downloaded bytes without overwriting an existing cache file`() {
        val root = testDir("lab-sdk-seed-corrupt")
        try {
            writeSpec(root)
            val home = root.resolve("home")
            val existing = stagedFile(home, "module")
            Files.createDirectories(existing.parent)
            Files.writeString(existing, "stale")
            val seed = LabSdkSeed { _, target, _, _ -> Files.writeString(target, "corrupt"); true }
            assertFailsWith<IllegalArgumentException> { seed.stage(root, home) { 10_000L } }
            assertEquals("stale", Files.readString(existing))
            assertEquals(listOf("lab-bench-0.1.1.module"), Files.list(existing.parent).use { it.map { p -> p.fileName.toString() }.toList() })
        } finally { deleteTree(root) }
    }

    @Test fun `corrupt store blob falls back to public release download`() {
        val root = testDir("lab-sdk-seed-corrupt-store")
        try {
            writeSpec(root)
            val (store, blobs) = memoryStore(mapOf(assets.getValue("module").second to "bad".toByteArray()))
            val downloaded = mutableListOf<String>()
            val seed = LabSdkSeed(store = store) { uri, target, _, _ ->
                val ext = uri.path.substringAfterLast('.')
                downloaded += ext
                Files.write(target, assets.getValue(ext).first)
                true
            }
            val home = root.resolve("home")
            val receipt = seed.stage(root, home) { 10_000L }
            assertEquals(3, receipt?.downloaded)
            assertEquals(listOf("module", "jar", "pom"), downloaded)
            assertContentEquals(moduleBytes, blobs[assets.getValue("module").second])
        } finally { deleteTree(root) }
    }

    @Test fun `returns null when repository has no LabSdkRepository or download is unavailable`() {
        val root = testDir("lab-sdk-seed-absent")
        try {
            assertNull(LabSdkSeed { _, _, _, _ -> error("should not run") }.stage(root, root.resolve("home")) { 10_000L })
            writeSpec(root)
            assertNull(LabSdkSeed { _, _, _, _ -> false }.stage(root, root.resolve("home")) { 10_000L })
        } finally { deleteTree(root) }
    }

    @Test fun `stops before downloading when the lease is already expired`() {
        val root = testDir("lab-sdk-seed-expired")
        try {
            writeSpec(root)
            assertFailsWith<LeaseLost> {
                LabSdkSeed { _, _, _, _ -> error("must not download") }.stage(root, root.resolve("home")) { 0L }
            }
        } finally { deleteTree(root) }
    }
}
