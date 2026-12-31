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
}
