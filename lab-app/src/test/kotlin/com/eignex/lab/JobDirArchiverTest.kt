package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.store.*

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class JobDirArchiverTest {
    private val root = testDir("job-archiver")
    private val hot = Files.createDirectories(root.resolve("hot"))
    private val archive = Files.createDirectories(root.resolve("archive"))
    private val paths = DataPaths(root, hot, root.resolve("corpus"), volumesRoot = root.resolve("volumes"), jobsArchive = archive)
    private val logs = mutableListOf<String>()

    private fun archiver(ended: List<Pair<Long, Long>>, at: Long = 10_000_000, urgent: Boolean = false) =
        JobDirArchiver(hot, archive, { ended }, graceMs = 60_000, urgent = { urgent }, flush = { }, clock = { at }, log = { logs += it })

    private fun job(id: Long, vararg files: Pair<String, String>): Path = Files.createDirectories(hot.resolve("$id")).also { dir ->
        for ((name, body) in files) Files.createDirectories(dir.resolve(name).parent).also { Files.writeString(dir.resolve(name), body) }
    }

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun `an ended job's whole tree moves to the archive and its directory then resolves there`() {
        job(7, "job.log" to "log", "cases/0/out" to "solved", "nomad/workers/s.log" to "worker", "cases/0/out.lock" to "")
        assertEquals(hot.resolve("7"), paths.jobDir(7))

        assertEquals(listOf(7L), archiver(listOf(7L to 0L)).pass())

        assertFalse(Files.exists(hot.resolve("7")), "the hot copy is gone")
        assertEquals(archive.resolve("7"), paths.jobDir(7))
        assertEquals("solved", Files.readString(paths.jobDir(7).resolve("cases/0/out")))
        assertEquals("worker", Files.readString(paths.jobDir(7).resolve("nomad/workers/s.log")))
        assertFalse(Files.exists(archive.resolve("7/cases/0/out.lock")), "locks are recreated on demand")
        assertTrue(Files.list(hot).use { it.toList() }.isEmpty(), "nothing is left behind on the hot volume")
    }

    @Test fun `an archived job keeps its links to prepared sources and corpus but none into the hot volume`() {
        val corpus = Files.createDirectories(root.resolve("data/.lab-inputs/views/abc"))
        Files.writeString(corpus.resolve("model.wcnf"), "h 1 0\n")
        val dir = job(8, "job.log" to "log")
        Files.createDirectories(dir.resolve("nomad/prepared-source"))
        Files.createSymbolicLink(dir.resolve("nomad/prepared-corpus"), corpus.toAbsolutePath())
        Files.createSymbolicLink(dir.resolve("nomad/prepared-source/abc123"), corpus.toAbsolutePath())
        Files.createSymbolicLink(dir.resolve("relative"), Path.of("job.log"))
        Files.createSymbolicLink(dir.resolve("hot-log"), dir.resolve("job.log").toAbsolutePath())

        assertEquals(listOf(8L), archiver(listOf(8L to 0L)).pass())

        val archived = paths.jobDir(8)
        assertEquals(archive.resolve("8"), archived)
        assertEquals(corpus.toAbsolutePath(), Files.readSymbolicLink(archived.resolve("nomad/prepared-corpus")))
        assertEquals("h 1 0\n", Files.readString(archived.resolve("nomad/prepared-corpus/model.wcnf")))
        assertTrue(Files.isSymbolicLink(archived.resolve("nomad/prepared-source/abc123")))
        assertEquals("log", Files.readString(archived.resolve("relative")))
        assertFalse(Files.exists(archived.resolve("hot-log"), java.nio.file.LinkOption.NOFOLLOW_LINKS), "it would dangle")
    }

    @Test fun `a running job, one inside its grace or one without a hot directory is left alone`() {
        job(1, "job.log" to "running")
        job(2, "job.log" to "just ended")
        assertEquals(emptyList(), archiver(listOf(2L to 9_990_000L, 3L to 0L)).pass())
        assertEquals(hot.resolve("1"), paths.jobDir(1))
        assertEquals(hot.resolve("2"), paths.jobDir(2))
    }

    @Test fun `a hot volume short of space archives an ended job inside its grace`() {
        job(2, "job.log" to "just ended")
        assertEquals(emptyList(), archiver(listOf(2L to 9_990_000L)).pass())
        assertEquals(listOf(2L), archiver(listOf(2L to 9_990_000L), urgent = true).pass())
        assertEquals(archive.resolve("2"), paths.jobDir(2))
    }

    @Test fun `a new job and one never archived are created on the hot volume, an archived one is written in place`() {
        Files.createDirectories(archive.resolve("5")).also { Files.writeString(it.resolve("job.log"), "old") }

        assertEquals(hot.resolve("9"), paths.createJobDir(9))
        assertEquals(archive.resolve("5"), paths.createJobDir(5), "a late write to an archived job does not split it")
    }

    @Test fun `a retried archive completes files a failed pass left partial`() {
        job(4, "a" to "complete", "b" to "full body")
        Files.createDirectories(archive.resolve("4")).also { Files.writeString(it.resolve("b"), "part") }

        assertEquals(listOf(4L), archiver(listOf(4L to 0L)).pass())

        assertEquals("complete", Files.readString(archive.resolve("4/a")))
        assertEquals("full body", Files.readString(archive.resolve("4/b")))
    }

    @Test fun `the final copy picks up a same-length rewrite`() {
        val dir = job(7, "job.log" to "old")
        val archiver = JobDirArchiver(hot, archive, { listOf(7L to 0L) }, flush = {
            if (Files.exists(dir)) Files.writeString(dir.resolve("job.log"), "new")
        })
        assertEquals(listOf(7L), archiver.pass())
        assertEquals("new", Files.readString(paths.jobDir(7).resolve("job.log")))
    }

    @Test fun `a new pass recovers a failed copy after cutover`() {
        val dir = job(7, "job.log" to "old")
        var count = 0
        val archiver = JobDirArchiver(hot, archive, { listOf(7L to 0L) }, flush = {
            if (++count == 1) {
                Files.writeString(dir.resolve("late"), "new")
                Files.createDirectory(it.resolve("late"))
            }
        })
        assertEquals(emptyList(), archiver.pass())
        Files.delete(archive.resolve("7/late"))
        assertEquals(listOf(7L), archiver(listOf(7L to 0L)).pass())
        assertEquals("new", Files.readString(paths.jobDir(7).resolve("late")))
        assertFalse(Files.exists(hot.resolve(".archived-7")))
    }

    @Test fun `redundant accepted artifacts and unneeded prepared trees are omitted without leaving empty shells`() {
        val dir = job(
            10,
            "job.log" to "log",
            "0.termination" to "1 timeout\n",
            "0.out" to "duplicate stdout",
            "cases/0/out/cli.stdout" to "duplicate case output",
            "nomad/prepared-trees/abc/tree/app.jar" to "jar bytes",
            "nomad/prepared-trees/abc/tree/gradle.lock" to "consumer lock",
        )
        Files.createDirectories(dir.resolve("empty-kept"))
        val skip = JobDirArchiver(
            hot, archive, { listOf(10L to 0L) }, graceMs = 0, flush = {},
            skipPreparedTrees = { true },
            redundantFiles = { setOf("0.out", "cases/0/out/cli.stdout") },
        )
        assertEquals(listOf(10L), skip.pass())
        val archived = paths.jobDir(10)
        assertEquals(archive.resolve("10"), archived)
        assertFalse(Files.exists(hot.resolve("10")))
        assertEquals("log", Files.readString(archived.resolve("job.log")))
        assertEquals("1 timeout\n", Files.readString(archived.resolve("0.termination")))
        assertTrue(Files.isDirectory(archived.resolve("empty-kept")), "genuinely empty directories are preserved")
        assertFalse(Files.exists(archived.resolve("0.out")))
        assertFalse(Files.exists(archived.resolve("cases")), "directories emptied solely by skipping redundant files are not created")
        assertFalse(Files.exists(archived.resolve("nomad")), "skipped prepared-trees does not leave an empty nomad shell")

        // When prepared-trees is still needed (skipPreparedTrees = false), sealed tree files including consumer locks are kept.
        job(11, "job.log" to "log", "nomad/prepared-trees/abc/tree/gradle.lock" to "consumer lock")
        val keep = JobDirArchiver(hot, archive, { listOf(11L to 0L) }, graceMs = 0, flush = {}, skipPreparedTrees = { false })
        assertEquals(listOf(11L), keep.pass())
        assertEquals("consumer lock", Files.readString(archive.resolve("11/nomad/prepared-trees/abc/tree/gradle.lock")))
    }

    @Test fun `deferred jobs stay hot until defer clears and urgent archiving moves largest first`() {
        job(1, "job.log" to "small")
        job(2, "job.log" to "x".repeat(64 * 1024))
        var deferred = setOf(2L)
        val archiver = JobDirArchiver(
            hot, archive, { listOf(1L to 100L, 2L to 200L) }, graceMs = 0,
            urgent = { true }, flush = {}, defer = { it in deferred },
        )
        // Job 2 is larger but deferred, so only job 1 moves.
        assertEquals(listOf(1L), archiver.pass(limit = 1))
        assertEquals(archive.resolve("1"), paths.jobDir(1))
        assertEquals(hot.resolve("2"), paths.jobDir(2))
        assertEquals(emptyList(), archiver.pass(limit = 1))

        // Once defer clears, job 2 moves ahead of smaller older job 3 under urgent pressure.
        job(3, "job.log" to "tiny")
        deferred = emptySet()
        val urgentAgain = JobDirArchiver(
            hot, archive, { listOf(3L to 50L, 2L to 200L) }, graceMs = 0,
            urgent = { true }, flush = {}, defer = { it in deferred },
        )
        assertEquals(listOf(2L), urgentAgain.pass(limit = 1))
        assertEquals(archive.resolve("2"), paths.jobDir(2))
        assertEquals(hot.resolve("3"), paths.jobDir(3))
    }

    @Test fun `a source traversal failure aborts archiving and keeps the hot directory intact`() {
        val dir = job(12, "job.log" to "log", "blocked/secret.txt" to "keep")
        val blocked = dir.resolve("blocked")
        val original = Files.getPosixFilePermissions(blocked)
        Files.setPosixFilePermissions(blocked, emptySet())
        // Root (UID 0 in some containers) bypasses mode 000; skip only if unreadable check cannot be enforced.
        val unreadable = try { Files.list(blocked).use { it.toList() }; false } catch (_: Exception) { true }
        try {
            org.junit.jupiter.api.Assumptions.assumeTrue(unreadable, "filesystem allows reading mode-000 directory")
            assertEquals(emptyList(), archiver(listOf(12L to 0L)).pass())
            assertTrue(Files.isDirectory(hot.resolve("12")), "hot directory stays intact on traversal error")
            assertFalse(Files.exists(hot.resolve(".archived-12")), "cutover must not occur after traversal error")
            assertTrue(logs.any { "job 12 kept on the hot volume" in it }, logs.joinToString())
        } finally {
            Files.setPosixFilePermissions(blocked, original)
        }
    }
}
