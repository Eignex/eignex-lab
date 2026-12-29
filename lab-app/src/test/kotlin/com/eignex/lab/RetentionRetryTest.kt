package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.store.*
import com.eignex.lab.web.*
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class RetentionRetryTest {
    private val root = testDir("retry-retention")
    private val config = Config(dataDir = root, auth = Auth.Disabled)
    private val store = Store(config.database)
    private val id = store.create("retry", "main", emptyList(), experiment = ExperimentSpec("retry"),
        origin = JobOrigin.Scheduled("retry"))

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun `an unmounted archive does not hold hot admission, stays reported, and pauses archiving`() {
        val volumes = root.resolve("volumes")
        val paths = config.paths.copy(volumesRoot = volumes, corpusDir = root.resolve("corpus"))
        for ((label, configured) in listOf(
            "job archive" to paths.copy(jobsArchive = volumes.resolve("Ros/jobs")),
            "artifact archive" to paths.copy(artifactArchive = volumes.resolve("Ros/artifacts")),
        )) {
            assertNull(Volumes.hold(configured, 1, { VolumeSpace("/", 100, 200) }, mounted = { false }))
            val reported = Volumes.report(configured, { VolumeSpace("/", 100, 200) }, mounted = { false })
                .single { it.mount.endsWith("/Ros") }
            assertContains(assertNotNull(reported.problem), "Ros is not mounted")
            val archiveDir = configured.jobsArchive ?: configured.artifactArchive!!
            val archiveProblem = Volumes.archiveProblem(configured, label, archiveDir, 1, { VolumeSpace("/", 100, 200) }, mounted = { false })
            assertContains(assertNotNull(archiveProblem), "Ros is not mounted")
        }
        assertFalse(Files.exists(volumes))
    }

    @Test fun `retry of a hot job succeeds even when archive volumes are unmounted`() {
        val volumes = root.resolve("volumes")
        val archived = config.copy(
            volumesRoot = volumes,
            jobsArchive = volumes.resolve("Ros/jobs"),
            artifactArchive = volumes.resolve("Ros/artifacts"),
        )
        val hotDir = archived.createJobDir(id)
        Files.writeString(hotDir.resolve("job.log"), "hot\n")
        assertEquals(CancelOutcome.CANCELLED, store.requestCancel(id))
        val service = JobService(archived, store, PlacementPolicy(archived.workers, store.schedules::all))
        assertIs<Action.Done>(runBlocking { service.retry(id) })
        assertEquals(Status.QUEUED, store.jobStatus(id))
        assertFalse(Files.exists(volumes))
    }

    @Test fun `retry with an unmounted archive leaves the job stopped and creates no files`() {
        val volumes = root.resolve("volumes")
        val archived = config.copy(volumesRoot = volumes, jobsArchive = volumes.resolve("Ros/jobs"))
        assertEquals(CancelOutcome.CANCELLED, store.requestCancel(id))
        val service = JobService(archived, store, PlacementPolicy(archived.workers, store.schedules::all))
        assertFailsWith<ApiError.Unavailable> { runBlocking { service.retry(id) } }
        assertEquals(Status.CANCELLED, store.jobStatus(id))
        assertFalse(Files.exists(volumes))
        assertFalse(Files.exists(config.jobsDir.resolve("$id")))
    }

    @Test fun `a placement refusal cannot leave a cancelled job queued`() {
        val submitted = store.create("submitted", "main", emptyList(), experiment = ExperimentSpec("submitted"))
        assertEquals(CancelOutcome.CANCELLED, store.requestCancel(submitted))
        val service = JobService(config, store, PlacementPolicy(config.workers, store.schedules::all))
        assertFailsWith<IllegalArgumentException> { runBlocking { service.retry(submitted) } }
        assertEquals(Status.CANCELLED, store.jobStatus(submitted))
    }

    @Test fun `retry after trimming exposes new output`() {
        val dir = config.createJobDir(id)
        Files.writeString(dir.resolve("old.out"), "before")
        assertEquals(CancelOutcome.CANCELLED, store.requestCancel(id))
        JobTrim(config.jobsDir, store::ended, { Long.MAX_VALUE }, { _, _ -> }, maxAgeMs = 0).run()
        assertTrue(Files.exists(dir.resolve(JobFileNames.TRIMMED)))
        val stale = store.ended()
        val storage = JobStorage(config.paths, store)
        assertTrue(storage.retry(id))
        val output = "cases/0/out/new.txt"
        val file = config.createJobDir(id).resolve(output)
        Files.createDirectories(file.parent)
        Files.writeString(file, "after")
        JobTrim(config.jobsDir, { stale }, { Long.MAX_VALUE }, { _, _ -> }, maxAgeMs = 0, storage = storage).run()
        val reader = AcceptedArtifactFiles(config, store, LocalArtifactStore(root.resolve("blobs")))
        assertTrue(reader.entries(id, jobFiles(dir)).any { it.path == output }, "new retry output is hidden")
    }

    @Test fun `retry restores archived files to hot storage before admission`() {
        val archive = Files.createDirectories(root.resolve("archive"))
        val archived = config.copy(jobsArchive = archive, artifactArchive = root.resolve("artifacts"))
        val cold = Files.createDirectories(archived.artifactArchive!!.resolve("$id"))
        Files.writeString(cold.resolve("blob"), "result")
        val blobs = Files.createDirectories(root.resolve("nomad/artifacts")).resolve("$id")
        Files.createSymbolicLink(blobs, cold)
        val dir = archived.createJobDir(id)
        Files.writeString(dir.resolve("job.log"), "before")
        assertEquals(CancelOutcome.CANCELLED, store.requestCancel(id))
        assertEquals(listOf(id), JobDirArchiver(archived.jobsDir, archive, store::ended, graceMs = 0, flush = {}).pass())
        val stale = store.ended()
        val storage = JobStorage(archived.paths, store)
        val service = JobService(archived, store, PlacementPolicy(archived.workers, store.schedules::all))
        assertIs<Action.Done>(runBlocking { service.retry(id) })
        assertEquals(Experiments.LAB_HOST, store.job(id)!!.experiment.host)
        assertFalse(Files.isSymbolicLink(blobs))
        assertEquals("result", Files.readString(blobs.resolve("blob")))
        Files.writeString(blobs.resolve("fresh"), "new")
        assertFalse(Files.exists(cold.resolve("fresh")))
        assertEquals("before", Files.readString(archived.jobDir(id).resolve("job.log")))
        assertTrue(JobDirArchiver(archived.jobsDir, archive, { stale }, graceMs = 0, flush = {}, storage = storage).pass().isEmpty())
        assertEquals(archived.jobsDir.resolve(id.toString()), archived.createJobDir(id))
    }

    @Test fun `delete removes hot and archived job dirs, artifact symlinks, and archived artifacts`() {
        val jobsArchive = Files.createDirectories(root.resolve("jobs-archive"))
        val artArchive = Files.createDirectories(root.resolve("artifact-archive"))
        val archived = config.copy(jobsArchive = jobsArchive, artifactArchive = artArchive)
        val hotJob = Files.createDirectories(archived.jobsDir.resolve("$id")).also { Files.writeString(it.resolve("job.log"), "hot") }
        val coldJob = Files.createDirectories(jobsArchive.resolve("$id")).also { Files.writeString(it.resolve("job.log"), "cold") }
        val coldArt = Files.createDirectories(artArchive.resolve("$id")).also { Files.writeString(it.resolve("blob"), "data") }
        val hotArt = Files.createDirectories(root.resolve("nomad/artifacts")).resolve("$id")
        Files.createSymbolicLink(hotArt, coldArt)
        val worktree = Files.createDirectories(root.resolve("work/$id@deadbeef"))
        Files.writeString(worktree.resolve("file"), "x")

        assertEquals(CancelOutcome.CANCELLED, store.requestCancel(id))
        val service = JobService(archived, store, PlacementPolicy(archived.workers, store.schedules::all))
        assertIs<Action.Done>(runBlocking { service.delete(id) })

        assertFalse(Files.exists(hotJob, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(coldJob, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(hotArt, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(coldArt, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(worktree, java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun `archive orphan cleanup removes only unreferenced numeric IDs within pass limit`() {
        val jobsArchive = Files.createDirectories(root.resolve("jobs-archive"))
        val artArchive = Files.createDirectories(root.resolve("artifact-archive"))
        val hotArtifacts = Files.createDirectories(root.resolve("nomad/artifacts"))
        val archived = config.copy(jobsArchive = jobsArchive, artifactArchive = artArchive)
        val keepId = 100L
        val old1 = 90L
        val old2 = 91L
        val old3 = 92L
        val nonNumeric = Files.createDirectories(artArchive.resolve(".reuse"))
        Files.writeString(nonNumeric.resolve("keep"), "x")
        for (orphan in listOf(old1, old2, old3)) {
            val coldArt = Files.createDirectories(artArchive.resolve("$orphan")).also { Files.writeString(it.resolve("b"), "1") }
            Files.createSymbolicLink(hotArtifacts.resolve("$orphan"), coldArt)
            Files.createDirectories(jobsArchive.resolve("$orphan")).also { Files.writeString(it.resolve("j"), "1") }
        }
        val keepColdArt = Files.createDirectories(artArchive.resolve("$keepId")).also { Files.writeString(it.resolve("b"), "keep") }
        Files.createSymbolicLink(hotArtifacts.resolve("$keepId"), keepColdArt)

        val storage = JobStorage(archived.paths, store)
        val cleanup = ArchiveOrphanCleanup(
            paths = archived.paths,
            referencedIds = { setOf(keepId) },
            stillReferenced = { it == keepId },
            storage = storage,
            maxPerPass = 2,
            pauseMs = 0L,
            report = {},
        )
        assertEquals(2, cleanup.run())
        assertFalse(Files.exists(hotArtifacts.resolve("$old1"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(artArchive.resolve("$old1")))
        assertFalse(Files.exists(jobsArchive.resolve("$old1")))
        assertFalse(Files.exists(artArchive.resolve("$old2")))
        assertTrue(Files.exists(artArchive.resolve("$old3")), "respects maxPerPass")
        assertTrue(Files.exists(keepColdArt), "keeps referenced job")
        assertTrue(Files.exists(nonNumeric.resolve("keep")), "never touches non-numeric entries")

        // Empty referenced set aborts without deleting anything.
        val emptyCleanup = ArchiveOrphanCleanup(archived.paths, { emptySet() }, { false }, storage, maxPerPass = 10, pauseMs = 0L, report = {})
        assertEquals(0, emptyCleanup.run())
        assertTrue(Files.exists(artArchive.resolve("$old3")))
    }
}
