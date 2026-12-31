package com.eignex.lab

import com.eignex.lab.store.*
import com.eignex.lab.util.*

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.test.*

class ArtifactArchiverTest {
    private val root = testDir("archiver")
    private val hot = Files.createDirectories(root.resolve("hot"))
    private val archive = Files.createDirectories(root.resolve("archive"))
    private val sha = ExecutionStore.digest("result")
    private val other = ExecutionStore.digest("new")
    private val lateSha = ExecutionStore.digest("late")
    private val logs = mutableListOf<String>()

    /** Portable stand-in for renamex_np(RENAME_SWAP): the test only needs its end state. */
    private fun swap(first: Path, second: Path) {
        val parked = first.resolveSibling(".swap-${first.fileName}")
        Files.move(first, parked); Files.move(second, first); Files.move(parked, second)
    }

    private fun archiver(ended: List<Pair<Long, Long>>, pending: Set<Long> = emptySet(), at: Long = 10_000_000, swap: (Path, Path) -> Unit = ::swap,
                         urgent: Boolean = false) =
        ArtifactArchiver(hot, archive, { ended }, { it in pending }, graceMs = 60_000, urgent = { urgent }, swap = swap, flush = { }, clock = { at }, log = { logs += it })

    private fun job(id: Long, vararg files: Pair<String, String>): Path = Files.createDirectories(hot.resolve("$id")).also { dir ->
        for ((name, body) in files) Files.writeString(dir.resolve(name), body)
    }

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun `a hot store short of space archives an ended job inside its grace`() {
        job(7, sha to "result")
        assertEquals(emptyList(), archiver(listOf(7L to 9_990_000L)).pass())
        assertEquals(listOf(7L), archiver(listOf(7L to 9_990_000L), urgent = true).pass())
        assertTrue(Files.isSymbolicLink(hot.resolve("7")))
    }

    @Test fun `urgent archiving moves the largest hot job first while normal archiving moves the oldest first`() {
        val smallBody = "tiny"
        val bigBody = "x".repeat(64 * 1024)
        val smallSha = ExecutionStore.digest(smallBody)
        val bigSha = ExecutionStore.digest(bigBody)
        job(1, smallSha to smallBody)
        job(2, bigSha to bigBody)
        assertEquals(listOf(2L), archiver(listOf(1L to 100L, 2L to 200L), urgent = true).pass(limit = 1))
        assertTrue(Files.isSymbolicLink(hot.resolve("2")))
        assertTrue(Files.isDirectory(hot.resolve("1"), NOFOLLOW_LINKS))

        job(3, smallSha to smallBody)
        job(4, bigSha to bigBody)
        assertEquals(listOf(1L), archiver(listOf(1L to 100L, 3L to 300L, 4L to 400L), urgent = false).pass(limit = 1))
        assertTrue(Files.isSymbolicLink(hot.resolve("1")))
        assertTrue(Files.isDirectory(hot.resolve("4"), NOFOLLOW_LINKS))
    }

    @Test fun `an ended job packs blobs into one tar archive and its hot path becomes a link`() {
        job(7, sha to "result", other to "new", "$sha.lock" to "")
        assertEquals(listOf(7L), archiver(listOf(7L to 0L)).pass())
        val path = hot.resolve("7")
        assertTrue(Files.isSymbolicLink(path))
        assertEquals(archive.resolve("7"), Files.readSymbolicLink(path))
        assertTrue(Files.isRegularFile(archive.resolve("7/${ArtifactPack.TAR_NAME}")), "blobs are packed into one sequential tar")
        assertTrue(Files.isRegularFile(archive.resolve("7/${ArtifactPack.INDEX_NAME}")), "pack index is published")
        assertFalse(Files.exists(archive.resolve("7/$sha")), "packed blobs are not duplicated as loose files")
        assertFalse(Files.exists(archive.resolve("7/$other")))
        assertFalse(Files.exists(archive.resolve("7/$sha.lock")), "lock files are recreated on demand, not archived")
        assertFalse(Files.exists(hot.resolve(".archive-link-7"), NOFOLLOW_LINKS), "the former hot directory is removed")

        val store = LocalArtifactStore(hot)
        assertTrue(store.contains(7, sha))
        assertTrue(store.contains(7, other))
        assertEquals(6L, store.size(7, sha))
        assertEquals(3L, store.size(7, other))
        assertEquals(mapOf(sha to 6L, other to 3L), store.sizes(7, setOf(sha, other)))
        assertEquals(6L, store.offset(7, sha))
        assertEquals("result", store.open(7, sha, verify = true).use { String(it.readAllBytes()) })
        assertEquals("new", store.open(7, other, verify = true).use { String(it.readAllBytes()) })
        assertEquals("ult", store.blob(7, sha).readTail(3))
        store.verify(7, sha)
        // Retrying an identical put against a packed blob is idempotent and does not write a loose copy.
        assertEquals(6L, store.put(7, sha, 6L, 0L, "result".byteInputStream()))
        assertFalse(Files.exists(archive.resolve("7/$sha")))
        // Verify archive.tar is valid standard USTAR readable by system tar.
        val tarList = ProcessBuilder("tar", "-tf", archive.resolve("7/${ArtifactPack.TAR_NAME}").toString())
            .redirectErrorStream(true).start()
        val entries = tarList.inputStream.bufferedReader().readLines().filter { it.isNotBlank() }.sorted()
        assertEquals(0, tarList.waitFor(), "tar -tf output: $entries")
        assertEquals(listOf(sha, other).sorted(), entries)
    }

    @Test fun `corrupted bytes in a packed tar archive fail verification`() {
        job(12, sha to "result")
        assertEquals(listOf(12L), archiver(listOf(12L to 0L)).pass())
        val tar = archive.resolve("12/${ArtifactPack.TAR_NAME}")
        val raw = Files.readAllBytes(tar)
        // Flip the first payload byte right after the 512-byte USTAR header.
        raw[512] = (raw[512].toInt() xor 0xFF).toByte()
        Files.write(tar, raw)
        val store = LocalArtifactStore(hot)
        assertFailsWith<IllegalStateException> { store.verify(12, sha) }
        assertFailsWith<IllegalStateException> { store.open(12, sha, verify = true) }
        assertFailsWith<IllegalStateException> { store.blob(12, sha) }
    }

    @Test fun `same-size tar mutation with restored mtime invalidates cached packed checksum proof`() {
        job(13, sha to "result")
        assertEquals(listOf(13L), archiver(listOf(13L to 0L)).pass())
        val store = LocalArtifactStore(hot)
        // Warm the packed proof cache first.
        store.verify(13, sha)
        val tar = archive.resolve("13/${ArtifactPack.TAR_NAME}")
        val mtime = Files.getLastModifiedTime(tar)
        val raw = Files.readAllBytes(tar)
        raw[512] = (raw[512].toInt() xor 0xFF).toByte()
        Files.write(tar, raw)
        Files.setLastModifiedTime(tar, mtime)
        assertFailsWith<IllegalStateException> { store.verify(13, sha) }
        assertFailsWith<IllegalStateException> { store.open(13, sha, verify = true) }
        assertFailsWith<IllegalStateException> { store.blob(13, sha) }
    }

    @Test fun `unreliable metadata disables packed proof caching and re-verifies every read`() {
        job(14, sha to "result")
        assertEquals(listOf(14L), archiver(listOf(14L to 0L)).pass())
        val store = LocalArtifactStore(hot, ArtifactFileVerification(observe = { null }))
        store.verify(14, sha)
        val tar = archive.resolve("14/${ArtifactPack.TAR_NAME}")
        val mtime = Files.getLastModifiedTime(tar)
        val raw = Files.readAllBytes(tar)
        raw[512] = (raw[512].toInt() xor 0xFF).toByte()
        Files.write(tar, raw)
        Files.setLastModifiedTime(tar, mtime)
        assertFailsWith<IllegalStateException> { store.verify(14, sha) }
        assertFailsWith<IllegalStateException> { store.open(14, sha, verify = true) }
        assertFailsWith<IllegalStateException> { store.blob(14, sha) }
    }

    @Test fun `recent, pending, linked and nested jobs stay on the hot store`() {
        job(1, sha to "x"); job(2, sha to "x"); job(4, sha to "x")
        Files.createDirectories(hot.resolve("4/nested"))
        Files.createDirectories(archive.resolve("3")); Files.createSymbolicLink(hot.resolve("3"), archive.resolve("3"))
        val archived = archiver(listOf(1L to 9_990_000L, 2L to 0L, 3L to 0L, 4L to 0L), pending = setOf(2L)).pass()
        assertEquals(emptyList(), archived)
        listOf(1, 2, 4).forEach { assertTrue(Files.isDirectory(hot.resolve("$it"), NOFOLLOW_LINKS)) }
        assertTrue(logs.any { "job 4 kept" in it })
    }

    @Test fun `a failing older job does not block archiving a later job when limit is 1`() {
        job(4, sha to "result")
        Files.createDirectories(hot.resolve("4/nested"))
        job(8, other to "new")
        assertEquals(listOf(8L), archiver(listOf(4L to 0L, 8L to 1L)).pass(limit = 1))
        assertTrue(Files.isDirectory(hot.resolve("4"), NOFOLLOW_LINKS))
        assertTrue(Files.isSymbolicLink(hot.resolve("8")))
    }

    @Test fun `an existing archive copy is completed rather than replaced`() {
        val completeSha = ExecutionStore.digest("complete")
        job(9, completeSha to "complete", other to "new")
        Files.createDirectories(archive.resolve("9")); Files.writeString(archive.resolve("9/$completeSha"), "complete")
        assertEquals(listOf(9L), archiver(listOf(9L to 0L)).pass())
        val store = LocalArtifactStore(hot)
        assertEquals("complete", store.open(9, completeSha, verify = true).use { String(it.readAllBytes()) })
        assertEquals("new", store.open(9, other, verify = true).use { String(it.readAllBytes()) })
        assertEquals(mapOf(completeSha to 8L, other to 3L), store.sizes(9, setOf(completeSha, other)))
    }

    @Test fun `files written during the copy are carried over before the hot directory is removed`() {
        job(5, sha to "result")
        val late: (Path, Path) -> Unit = { first, second -> Files.writeString(first.resolve(lateSha), "late"); swap(first, second) }
        assertEquals(listOf(5L), archiver(listOf(5L to 0L), swap = late).pass())
        assertEquals("late", Files.readString(archive.resolve("5/$lateSha")))
        val store = LocalArtifactStore(hot)
        assertEquals("result", store.open(5, sha, verify = true).use { String(it.readAllBytes()) })
        assertEquals("late", store.open(5, lateSha, verify = true).use { String(it.readAllBytes()) })
    }

    @Test fun `a failed post-swap flush is retried before deleting the original blobs`() {
        job(5, sha to "result")
        var flushes = 0
        val archiver = ArtifactArchiver(hot, archive, { listOf(5L to 0L) }, { false },
            swap = { first, second -> Files.writeString(first.resolve(lateSha), "late"); swap(first, second) },
            flush = { if (++flushes == 2) error("volume unavailable") })
        assertTrue(archiver.pass().isEmpty())
        assertTrue(Files.isDirectory(hot.resolve(".archive-link-5")))
        assertEquals(listOf(5L), archiver.pass())
        assertEquals(3, flushes)
        assertEquals("late", Files.readString(hot.resolve("5/$lateSha")))
        assertFalse(Files.exists(hot.resolve(".archive-link-5")))
    }

    @Test fun `a failed exchange keeps the hot directory`() {
        job(6, sha to "result")
        assertEquals(emptyList(), archiver(listOf(6L to 0L), swap = { _, _ -> throw java.io.IOException("unsupported") }).pass())
        assertTrue(Files.isDirectory(hot.resolve("6"), NOFOLLOW_LINKS))
        assertEquals("result", Files.readString(hot.resolve("6/$sha")))
    }

    @Test fun `the native rename swap exchanges a directory and a symlink`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(MacRenameSwap.supported, "renamex_np is macOS-only")
        val dir = job(11, sha to "hot")
        val target = Files.createDirectories(archive.resolve("11"))
        val link = Files.createSymbolicLink(hot.resolve(".archive-link-11"), target)
        MacRenameSwap.swap(dir, link)
        assertTrue(Files.isSymbolicLink(hot.resolve("11")))
        assertEquals("hot", Files.readString(hot.resolve(".archive-link-11/$sha")))
    }

    @Test fun `compressible blobs pack as per-entry gzip while tiny, precompressed and random blobs stay raw`() {
        val logText = buildString { repeat(1500) { append("iteration $it: nodes=12345 objective=42 status=SAT\n") } }
        val logBytes = logText.toByteArray()
        val logSha = sha256Hex(logBytes)

        val tinyBytes = "tiny".toByteArray()
        val tinySha = sha256Hex(tinyBytes)

        val preCompressed = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(logBytes) }
        }.toByteArray()
        val preCompressedSha = sha256Hex(preCompressed)

        val randomBytes = ByteArray(8192).also { java.util.Random(42).nextBytes(it) }
        // Avoid accidentally matching a compressed magic prefix.
        randomBytes[0] = 'R'.code.toByte(); randomBytes[1] = 'N'.code.toByte()
        val randomSha = sha256Hex(randomBytes)

        val dir = Files.createDirectories(hot.resolve("21"))
        Files.write(dir.resolve(logSha), logBytes)
        Files.write(dir.resolve(tinySha), tinyBytes)
        Files.write(dir.resolve(preCompressedSha), preCompressed)
        Files.write(dir.resolve(randomSha), randomBytes)

        assertEquals(listOf(21L), archiver(listOf(21L to 0L)).pass())
        val pack = assertNotNull(ArtifactPack.load(archive.resolve("21")))
        assertEquals(2, pack.index.version)
        val logEntry = assertNotNull(pack.index.entries[logSha])
        assertTrue(logEntry.gzip, "compressible text blob should be gzipped")
        assertEquals(logBytes.size.toLong(), logEntry.bytes)
        assertTrue(assertNotNull(logEntry.storedBytes) < logBytes.size / 4, "gzip should compress repetitive logs significantly")

        val tinyEntry = assertNotNull(pack.index.entries[tinySha])
        assertFalse(tinyEntry.gzip, "single-block blobs stay raw")
        assertNull(tinyEntry.storedBytes)

        val preEntry = assertNotNull(pack.index.entries[preCompressedSha])
        assertFalse(preEntry.gzip, "already-gzipped blobs stay raw")

        val randomEntry = assertNotNull(pack.index.entries[randomSha])
        assertFalse(randomEntry.gzip, "incompressible blobs fall back to raw")

        // Standard tar lists `<sha>.gz` for compressed members and `<sha>` for raw members.
        val tarPath = archive.resolve("21/${ArtifactPack.TAR_NAME}")
        val tarList = ProcessBuilder("tar", "-tf", tarPath.toString()).redirectErrorStream(true).start()
        val tarNames = tarList.inputStream.bufferedReader().readLines().filter { it.isNotBlank() }.sorted()
        assertEquals(0, tarList.waitFor(), "tar -tf output: $tarNames")
        assertEquals(listOf("$logSha.gz", preCompressedSha, randomSha, tinySha).sorted(), tarNames)

        // Extracting the `.gz` member with standard tar + gunzip yields the exact uncompressed blob.
        val extract = ProcessBuilder("tar", "-xOf", tarPath.toString(), "$logSha.gz").start()
        val extractedGz = extract.inputStream.readAllBytes()
        assertEquals(0, extract.waitFor())
        val gunzipped = java.util.zip.GZIPInputStream(extractedGz.inputStream()).use { it.readAllBytes() }
        assertContentEquals(logBytes, gunzipped)

        val store = LocalArtifactStore(hot)
        assertEquals(logBytes.size.toLong(), store.size(21, logSha))
        assertEquals(
            mapOf(logSha to logBytes.size.toLong(), tinySha to tinyBytes.size.toLong(),
                preCompressedSha to preCompressed.size.toLong(), randomSha to randomBytes.size.toLong()),
            store.sizes(21, setOf(logSha, tinySha, preCompressedSha, randomSha)),
        )
        assertContentEquals(logBytes, store.open(21, logSha, verify = true).use { it.readAllBytes() })
        assertContentEquals(preCompressed, store.open(21, preCompressedSha, verify = true).use { it.readAllBytes() })
        assertContentEquals(randomBytes, store.open(21, randomSha, verify = true).use { it.readAllBytes() })
        // Tail reads across ring-buffer wrap-around, exact length, and oversized request.
        assertEquals(logText.takeLast(37), store.blob(21, logSha).readTail(37))
        assertEquals(logText.takeLast(5000), store.blob(21, logSha).readTail(5000))
        assertEquals(logText, store.blob(21, logSha).readTail(logBytes.size.toLong() + 100))
        assertEquals("", store.blob(21, logSha).readTail(0))
        // Retrying put is idempotent against a gzipped packed blob.
        assertEquals(logBytes.size.toLong(), store.put(21, logSha, logBytes.size.toLong(), 0L, logBytes.inputStream()))
        assertFalse(Files.exists(archive.resolve("21/$logSha")))
    }

    @Test fun `large compressible blobs spill compression buffer to disk cleanly and verify`() {
        val text = buildString {
            val rnd = java.util.Random(7)
            repeat(6000) { append("case=$it val=${rnd.nextInt(10000)} ok\n") }
        }
        val bytes = text.toByteArray()
        val digest = sha256Hex(bytes)
        val src = Files.createDirectories(root.resolve("spill-src"))
        val blob = src.resolve(digest).also { Files.write(it, bytes) }
        val target = Files.createDirectories(root.resolve("spill-pack"))
        assertEquals(1, ArtifactPack.write(target, listOf(blob), inMemoryCompressLimit = 512))
        val loaded = assertNotNull(ArtifactPack.load(target))
        val entry = assertNotNull(loaded.index.entries[digest])
        assertTrue(entry.gzip)
        assertTrue(assertNotNull(entry.storedBytes) > 512L, "compressed bytes should exceed the test memory limit to exercise disk spill")
        ArtifactPack.verify(loaded.tar, entry, digest)
        assertContentEquals(bytes, ArtifactPack.open(loaded.tar, entry).use { it.readAllBytes() })
        assertEquals(text.takeLast(123), ArtifactPack.readTail(loaded.tar, entry, 123))
    }

    @Test fun `corrupted or length-tampered gzipped pack entries fail closed`() {
        val body = "solver output line\n".repeat(400)
        val bytes = body.toByteArray()
        val digest = sha256Hex(bytes)
        job(22, digest to body)
        assertEquals(listOf(22L), archiver(listOf(22L to 0L)).pass())
        val store = LocalArtifactStore(hot)
        store.verify(22, digest)

        // Mutating a byte inside the gzipped slice with restored mtime invalidates proof cache and fails verification.
        val tar = archive.resolve("22/${ArtifactPack.TAR_NAME}")
        val mtime = Files.getLastModifiedTime(tar)
        val raw = Files.readAllBytes(tar)
        val entry = assertNotNull(ArtifactPack.load(archive.resolve("22"))?.index?.entries?.get(digest))
        assertTrue(entry.gzip)
        val flipAt = (entry.offset + entry.sliceBytes / 2).toInt()
        raw[flipAt] = (raw[flipAt].toInt() xor 0xFF).toByte()
        Files.write(tar, raw)
        Files.setLastModifiedTime(tar, mtime)
        assertFailsWith<IllegalStateException> { store.verify(22, digest) }
        assertFailsWith<IllegalStateException> { store.open(22, digest, verify = true) }
        assertFailsWith<IllegalStateException> { store.blob(22, digest) }

        // Restore valid tar, then tamper index `bytes` (too small and too large) — both must fail closed.
        raw[flipAt] = (raw[flipAt].toInt() xor 0xFF).toByte()
        Files.write(tar, raw)
        val indexFile = archive.resolve("22/${ArtifactPack.INDEX_NAME}")
        val originalIndex = Files.readString(indexFile)
        Files.writeString(indexFile, originalIndex.replace("\"bytes\":${bytes.size}", "\"bytes\":${bytes.size - 10}"))
        assertFailsWith<IllegalStateException> { LocalArtifactStore(hot).verify(22, digest) }
        Files.writeString(indexFile, originalIndex.replace("\"bytes\":${bytes.size}", "\"bytes\":${bytes.size + 10}"))
        assertFailsWith<IllegalStateException> { LocalArtifactStore(hot).verify(22, digest) }
    }

    @Test fun `v1 uncompressed pack indexes remain readable while rejecting invalid v1 gzip fields`() {
        job(23, sha to "result")
        assertEquals(listOf(23L), archiver(listOf(23L to 0L)).pass())
        val indexFile = archive.resolve("23/${ArtifactPack.INDEX_NAME}")
        val v1Json = """{"version":1,"entries":{"$sha":{"offset":512,"bytes":6}}}"""
        Files.writeString(indexFile, v1Json)
        val store = LocalArtifactStore(hot)
        assertEquals("result", store.open(23, sha, verify = true).use { String(it.readAllBytes()) })
        assertEquals("ult", store.blob(23, sha).readTail(3))

        Files.writeString(indexFile, """{"version":1,"entries":{"$sha":{"offset":512,"bytes":6,"storedBytes":6,"gzip":true}}}""")
        assertFailsWith<IllegalArgumentException> { ArtifactPack.load(archive.resolve("23")) }
    }
}
