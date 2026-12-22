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

    @Test fun `an unmounted archive holds admission`() {
        val volumes = root.resolve("volumes")
        val paths = config.paths.copy(volumesRoot = volumes, corpusDir = root.resolve("corpus"))
        for (configured in listOf(paths.copy(jobsArchive = volumes.resolve("Ros/jobs")),
            paths.copy(artifactArchive = volumes.resolve("Ros/artifacts")))) {
            val hold = Volumes.hold(configured, 1, { VolumeSpace("/", 100, 200) }, mounted = { false })
            assertContains(assertNotNull(hold), "Ros is not mounted")
        }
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
}
