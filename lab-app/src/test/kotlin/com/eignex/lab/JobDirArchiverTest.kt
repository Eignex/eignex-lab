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
}
