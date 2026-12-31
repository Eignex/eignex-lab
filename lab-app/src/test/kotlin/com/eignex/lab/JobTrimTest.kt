package com.eignex.lab

import com.eignex.lab.util.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.execution.*
import com.eignex.lab.worker.*
import com.eignex.lab.nomad.*
import com.eignex.lab.web.*
import com.eignex.lab.cli.*

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JobTrimTest {
    private val day = 24 * 3_600_000L

    private fun job(jobs: Path, id: Long, bulk: Int): Path = jobs.resolve(id.toString()).also { dir ->
        Files.createDirectories(dir.resolve("cases/0/out/sub"))
        Files.writeString(dir.resolve("job.log"), "log\n")
        Files.writeString(dir.resolve("setup.log"), "setup\n")
        Files.writeString(dir.resolve("0.exit"), "0")
        Files.writeString(dir.resolve("selection-0.jsonl"), "{}\n")
        Files.write(dir.resolve("0.out"), ByteArray(bulk))
        Files.writeString(dir.resolve("cases/0/record.json"), "{}")
        Files.write(dir.resolve("cases/0/p.sol"), ByteArray(bulk))
        Files.write(dir.resolve("cases/0/out/sub/profile.jfr"), ByteArray(bulk))
    }

    @Test
    fun `a trim keeps logs, exits, termination reasons, selections and records, and nothing else`() {
        for (kept in listOf("job.log", "setup.log", "sha", "3.exit", "3.termination", "selection-1.jsonl", "cases/4/record.json", "trimmed")) {
            assertTrue(JobTrim.keeps(Path(kept)), kept)
        }
        for (gone in listOf("0.out", "0.err", "0.pid", "cases/0/p.sol", "cases/0/out/timings.json", "cases/0/out/a/b.json", "aws-instances")) {
            assertFalse(JobTrim.keeps(Path(gone)), gone)
        }
    }

    @Test
    fun `a job a week ended is trimmed once, a recent one is not, and the log says so`() {
        val jobs = testDir("jobs")
        val old = job(jobs, 1, 1000)
        val recent = job(jobs, 2, 1000)
        val now = 30 * day
        val logged = mutableListOf<Long>()
        val trim = JobTrim(jobs, { listOf(1L to now - 8 * day, 2L to now - day) }, { Long.MAX_VALUE }, { id, _ -> logged += id }, { now })

        assertEquals(3000L, trim.run())
        assertEquals(0L, trim.run())
        assertEquals(listOf(1L), logged)
        assertFalse(Files.exists(old.resolve("0.out")))
        assertFalse(Files.exists(old.resolve("cases/0/out")))
        assertTrue(Files.exists(old.resolve("cases/0/record.json")) && Files.exists(old.resolve("job.log")))
        assertTrue(Files.exists(old.resolve(JobTrim.MARKER)))
        assertTrue(Files.exists(recent.resolve("0.out")))
    }

    @Test
    fun `on a short disk the largest ended jobs go first, until enough is free`() {
        val jobs = testDir("jobs")
        job(jobs, 1, 100)
        val big = job(jobs, 2, 5000)
        val small = job(jobs, 3, 10)
        val now = 30 * day
        var free = JobTrim.TARGET_FREE_BYTES - 1
        val trim = JobTrim(jobs, { listOf(1L to now - day, 2L to now - day, 3L to now - day) }, { free }, { _, _ -> free += 1 }, { now })

        trim.run()

        assertTrue(Files.exists(big.resolve(JobTrim.MARKER)))
        assertFalse(Files.exists(small.resolve(JobTrim.MARKER)))
        assertTrue(Files.exists(jobs.resolve("1/0.out")))
    }

    @Test
    fun `a held job is not trimmed by age, and is once its hold ends, the trim's log naming it while held`() {
        val jobs = testDir("jobs")
        val old = job(jobs, 1, 1000)
        val now = 30 * day
        var held = setOf(1L)
        val reports = mutableListOf<String>()
        val trim = JobTrim(jobs, { listOf(1L to now - 8 * day) }, { Long.MAX_VALUE }, { _, _ -> }, { now }, held = { held }, report = { reports += it })

        assertEquals(0L, trim.run())
        assertTrue(Files.exists(old.resolve("0.out")))
        assertEquals(listOf("job trim: skipped held job 1: held for download"), reports)

        held = emptySet()
        assertEquals(3000L, trim.run())
        assertTrue(Files.exists(old.resolve(JobTrim.MARKER)))
    }

    @Test
    fun `a low disk leaves a held job and one within its grace alone, and trims them once the hold ends or the grace passes`() {
        val jobs = testDir("jobs")
        val heldJob = job(jobs, 1, 5000)
        val recent = job(jobs, 2, 4000)
        val past = job(jobs, 3, 10)
        var now = 30 * day
        var held = setOf(1L)
        val reports = mutableListOf<String>()
        val free = JobTrim.TARGET_FREE_BYTES - 1
        val trim = JobTrim(
            jobs, { listOf(1L to 30 * day - 8 * 3_600_000L, 2L to 30 * day - 3_600_000L, 3L to 30 * day - 7 * 3_600_000L) },
            { free }, { _, _ -> }, { now }, held = { held }, graceMs = 6 * 3_600_000L, criticalFreeBytes = 5 * BYTES_PER_GB,
            report = { reports += it },
        )

        trim.run()
        assertFalse(Files.exists(heldJob.resolve(JobTrim.MARKER)))
        assertFalse(Files.exists(recent.resolve(JobTrim.MARKER)))
        assertTrue(Files.exists(past.resolve(JobTrim.MARKER)))
        assertEquals(listOf("job trim: skipped held job 1: held for download"), reports)

        held = emptySet()
        trim.run()
        assertTrue(Files.exists(heldJob.resolve(JobTrim.MARKER)))
        assertFalse(Files.exists(recent.resolve(JobTrim.MARKER)))

        now += 6 * 3_600_000L
        trim.run()
        assertTrue(Files.exists(recent.resolve(JobTrim.MARKER)))
    }

    @Test
    fun `a critically low disk trims a job within its grace, but never a held one`() {
        val jobs = testDir("jobs")
        val heldJob = job(jobs, 1, 5000)
        val recent = job(jobs, 2, 4000)
        val now = 30 * day
        val reports = mutableListOf<String>()
        val trim = JobTrim(
            jobs, { listOf(1L to now - 60_000L, 2L to now - 60_000L) }, { BYTES_PER_GB }, { _, _ -> }, { now },
            held = { setOf(1L) }, graceMs = 6 * 3_600_000L, criticalFreeBytes = 5 * BYTES_PER_GB, report = { reports += it },
        )

        trim.run()

        assertFalse(Files.exists(heldJob.resolve(JobTrim.MARKER)))
        assertTrue(Files.exists(heldJob.resolve("0.out")))
        assertTrue(Files.exists(recent.resolve(JobTrim.MARKER)))
        assertEquals(listOf("job trim: skipped held job 1: held for download"), reports)
    }

    @Test
    fun `LAB_TRIM_AGE_DAYS and LAB_JOBS_TARGET_FREE_GB set when a job is old and when the job files' volume is short`() {
        val jobs = testDir("jobs")
        val month = job(jobs, 1, 1000)
        val now = 100 * day
        val ended = { listOf(1L to now - 30 * day) }
        val reasons = mutableListOf<String>()

        // A 90-day age keeps a month-old job on a volume with room; the short one below the target trims it.
        JobTrim(jobs, ended, { 200 * BYTES_PER_GB }, { _, why -> reasons += why }, { now },
            targetFreeBytes = 100 * BYTES_PER_GB, maxAgeMs = 90 * day).run()
        assertFalse(Files.exists(month.resolve(JobTrim.MARKER)))
        JobTrim(jobs, ended, { 99 * BYTES_PER_GB }, { _, why -> reasons += why }, { now },
            targetFreeBytes = 100 * BYTES_PER_GB, maxAgeMs = 90 * day).run()
        assertTrue(Files.exists(month.resolve(JobTrim.MARKER)))
        assertTrue("under 100 GB free" in reasons.single(), reasons.single())

        val old = job(jobs, 2, 1000)
        JobTrim(jobs, { listOf(2L to now - 91 * day) }, { Long.MAX_VALUE }, { _, why -> reasons += why }, { now }, maxAgeMs = 90 * day).run()
        assertTrue(Files.exists(old.resolve(JobTrim.MARKER)))
        assertTrue("over 90 days ago" in reasons.last(), reasons.last())
    }

    @Test
    fun `the trim's settings come from the environment's defaults, the job files from LAB_JOBS`() {
        val data = testDir("lab")
        val config = Config(dataDir = data, auth = Auth.Disabled)

        assertEquals(JobTrim.MAX_AGE_MS, config.trimAgeMs)
        assertEquals(25 * BYTES_PER_GB, config.jobsTargetFreeBytes)
        assertEquals(data.resolve("jobs"), config.jobsDir)
    }

    @Test
    fun `a jobs directory that is not there is left alone, not made`() {
        val jobs = testDir("lab").resolve("gone/jobs")

        assertEquals(0L, JobTrim(jobs, { listOf(1L to 0L) }, { 0L }, { _, _ -> }, { 100 * day }).run())
        assertFalse(Files.exists(jobs.parent))
    }

    @Test
    fun `the critical floor defaults to the queue's, so a held queue never waits on a grace`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled, minFreeBytes = 12 * BYTES_PER_GB)
        assertEquals(config.minFreeBytes, config.trimCriticalFreeBytes)
        assertEquals(JobTrim.DEFAULT_CRITICAL_FREE_BYTES, Config(dataDir = testDir("lab"), auth = Auth.Disabled).trimCriticalFreeBytes)
        assertEquals(JobTrim.DEFAULT_GRACE_MS, Config(dataDir = testDir("lab"), auth = Auth.Disabled).trimGraceMs)
    }

    @Test
    fun `gentle trim removes files and skips an unmounted archive volume`() {
        val jobs = testDir("gentle-jobs")
        val old = job(jobs, 1, 500)
        val now = 30 * day
        assertEquals(1500L, JobTrim(jobs, { listOf(1L to now - 8 * day) }, { Long.MAX_VALUE }, { _, _ -> }, { now }, gentle = true).run())
        assertTrue(Files.exists(old.resolve(JobTrim.MARKER)))
        assertFalse(Files.exists(old.resolve("0.out")))

        val volumes = testDir("volumes")
        val unmounted = Files.createDirectories(volumes.resolve("Ros/jobs"))
        val untouched = job(unmounted, 2, 500)
        assertEquals(0L, JobTrim(unmounted, { listOf(2L to now - 8 * day) }, { Long.MAX_VALUE }, { _, _ -> }, { now },
            gentle = true, volumesRoot = volumes, mounted = { false }).run())
        assertFalse(Files.exists(untouched.resolve(JobTrim.MARKER)))
        assertTrue(Files.exists(untouched.resolve("0.out")))
    }

    @Test
    fun `replay-protected jobs are never trimmed until protection clears`() {
        val jobs = testDir("protected-jobs")
        val replaySource = job(jobs, 1, 5000)
        Files.createDirectories(replaySource.resolve("nomad/prepared-trees/abc/tree"))
        Files.writeString(replaySource.resolve("nomad/prepared-trees/abc/tree/app.jar"), "jar")
        val other = job(jobs, 2, 1000)
        val now = 30 * day
        var replayProtected = setOf(1L)
        val reports = mutableListOf<String>()
        val trim = JobTrim(
            jobs, { listOf(1L to now - 8 * day, 2L to now - 60_000L) }, { BYTES_PER_GB }, { _, _ -> }, { now },
            replayProtected = { replayProtected }, graceMs = 6 * 3_600_000L, criticalFreeBytes = 5 * BYTES_PER_GB,
            report = { reports += it },
        )

        trim.run()

        assertFalse(Files.exists(replaySource.resolve(JobTrim.MARKER)))
        assertTrue(Files.exists(replaySource.resolve("nomad/prepared-trees/abc/tree/app.jar")))
        assertTrue(Files.exists(other.resolve(JobTrim.MARKER)))
        assertEquals(listOf("job trim: skipped replay-protected job 1: needed for replay"), reports)

        replayProtected = emptySet()
        trim.run()
        assertTrue(Files.exists(replaySource.resolve(JobTrim.MARKER)))
        assertFalse(Files.exists(replaySource.resolve("nomad/prepared-trees/abc/tree/app.jar")))
    }

    @Test
    fun `trimming removes archived artifact packs and loose dirs, cleans already-trimmed leftovers, and respects unmounted archives`() {
        val root = testDir("trim-artifacts")
        val volumes = Files.createDirectories(root.resolve("volumes"))
        val jobsArchive = Files.createDirectories(volumes.resolve("Ros/jobs"))
        val artArchive = Files.createDirectories(volumes.resolve("Ros/artifacts"))
        val config = Config(dataDir = Files.createDirectories(root.resolve("data")), jobsArchive = jobsArchive, artifactArchive = artArchive, volumesRoot = volumes)
        val store = Store(config.database)
        val localArtifacts = LocalArtifactStore(config.dataDir.resolve("nomad/artifacts"))
        val now = 100 * day

        fun createArchivedJob(name: String, rawBody: String, recordBody: String): Triple<Long, String, String> {
            val id = store.create(name, "main", emptyList(), experiment = ExperimentSpec(name))
            val rawSha = ExecutionStore.digest(rawBody)
            val recordSha = ExecutionStore.digest(recordBody)
            localArtifacts.put(id, rawSha, rawBody.length.toLong(), 0, rawBody.byteInputStream())
            localArtifacts.put(id, recordSha, recordBody.length.toLong(), 0, recordBody.byteInputStream())
            val token = ExecutionStore.token()
            store.execution.createSession("prep-$id", id, ExecutionClass.PREPARE, "release", ResourceBudget(1000, 1024), token, "{}", 1000)
            store.execution.bind("prep-$id", token, "alloc", "node", "release", 1001)
            val owner = store.execution.claim("prep-$id", token, "alloc", 1002)!!.owner
            store.execution.phase(owner, "uploading", 1003)
            val artMap = mapOf("cases/0/out/solver.out" to rawSha, "cases/0/record.json" to recordSha)
            store.execution.commit(owner, IterationResult(emptyList(), artMap,
                preparation = PreparationResult(emptyList(), emptyList(), artifacts = artMap)), 1004)
            store.finish(id, Status.DONE)
            val jobDir = Files.createDirectories(jobsArchive.resolve("$id"))
            Files.writeString(jobDir.resolve("job.log"), "done\n")
            val archiver = ArtifactArchiver(config.dataDir.resolve("nomad/artifacts"), artArchive, { listOf(id to 0L) }, { false }, graceMs = 0,
                swap = { first, second ->
                    val parked = first.resolveSibling(".swap-${first.fileName}")
                    Files.move(first, parked); Files.move(second, first); Files.move(parked, second)
                }, flush = {})
            assertEquals(listOf(id), archiver.pass())
            return Triple(id, rawSha, recordSha)
        }

        // 1. Age-expired packed job with 0 loose removable files in jobs/<id>: record.json is preserved and archive.tar is removed.
        val (agedId, _, _) = createArchivedJob("aged", "solver bulk\n".repeat(200), """{"ok":true}""")
        // 2. Recent job whose bulk lives only in archive.tar: trimmed under low disk space on archive volume.
        val (lowDiskId, _, _) = createArchivedJob("low-disk", "large output\n".repeat(500), """{"ok":2}""")
        // 3. Already-trimmed job (e.g. from before this release) with lingering archived artifacts.
        val (leftoverId, _, _) = createArchivedJob("leftover", "stale bulk\n".repeat(200), """{"ok":3}""")
        Files.writeString(jobsArchive.resolve("$leftoverId/${JobTrim.MARKER}"), "1000 0\n")

        var rosMounted = false
        val storage = JobStorage(config.paths, store)
        val archiveTrimmer = JobArtifactTrimmer(config.paths, store, localArtifacts, includeArchiveBytes = true, mounted = { rosMounted })
        java.sql.DriverManager.getConnection("jdbc:sqlite:${config.database}").use { conn ->
            conn.prepareStatement("UPDATE jobs SET finished_at = ? WHERE id = ?").use { ps ->
                for ((jid, at) in listOf(agedId to now - 95 * day, lowDiskId to now - day, leftoverId to now - day)) {
                    ps.setLong(1, at); ps.setLong(2, jid); ps.executeUpdate()
                }
            }
        }
        val ended = store::ended

        // While /Volumes/Ros is unmounted, hot-trim must not unlink symlinks or touch /Volumes/Ros.
        val hotTrimmer = JobArtifactTrimmer(config.paths, store, localArtifacts, includeArchiveBytes = false, mounted = { rosMounted })
        assertFalse(hotTrimmer.exists(agedId))
        assertEquals(0L, hotTrimmer.bytes(agedId))

        // Mount /Volumes/Ros: age trim handles agedId and leftoverId, while lowDiskId stays (plenty of free space).
        rosMounted = true
        val trimByAge = JobTrim(jobsArchive, ended, { Long.MAX_VALUE }, { _, _ -> }, { now },
            maxAgeMs = 90 * day, storage = storage, volumesRoot = volumes, mounted = { rosMounted }, artifacts = archiveTrimmer)
        assertTrue(trimByAge.run() > 0L)
        assertTrue(Files.exists(jobsArchive.resolve("$agedId/${JobTrim.MARKER}")))
        assertEquals("""{"ok":true}""", Files.readString(jobsArchive.resolve("$agedId/cases/0/record.json")), "kept record is preserved before deleting archive.tar")
        assertFalse(Files.exists(config.dataDir.resolve("nomad/artifacts/$agedId"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(artArchive.resolve("$agedId")))

        assertEquals("""{"ok":3}""", Files.readString(jobsArchive.resolve("$leftoverId/cases/0/record.json")))
        assertFalse(Files.exists(config.dataDir.resolve("nomad/artifacts/$leftoverId"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(artArchive.resolve("$leftoverId")))

        assertFalse(Files.exists(jobsArchive.resolve("$lowDiskId/${JobTrim.MARKER}")))
        assertTrue(Files.exists(artArchive.resolve("$lowDiskId/${ArtifactPack.TAR_NAME}")))

        // Under low disk space on /Volumes/Ros, lowDiskId is trimmed even though jobs/<id> has 0 loose removable bytes.
        var free = JobTrim.TARGET_FREE_BYTES - 1
        val trimLowDisk = JobTrim(jobsArchive, ended, { free }, { _, _ -> free = JobTrim.TARGET_FREE_BYTES }, { now },
            maxAgeMs = 90 * day, storage = storage, volumesRoot = volumes, mounted = { rosMounted }, artifacts = archiveTrimmer)
        assertTrue(trimLowDisk.run() > 0L)
        assertTrue(Files.exists(jobsArchive.resolve("$lowDiskId/${JobTrim.MARKER}")))
        assertEquals("""{"ok":2}""", Files.readString(jobsArchive.resolve("$lowDiskId/cases/0/record.json")))
        assertFalse(Files.exists(artArchive.resolve("$lowDiskId")))
        assertEquals(0L, trimLowDisk.run(), "subsequent pass is a no-op once both job and artifacts are gone")

        // Hot SSD trimmer (includeArchiveBytes = false) does not count or trim a job whose artifacts are already archived on Ros.
        val (hotOnlyJob, _, _) = createArchivedJob("already-archived-arts", "bulk\n".repeat(300), """{"ok":4}""")
        java.sql.DriverManager.getConnection("jdbc:sqlite:${config.database}").use { conn ->
            conn.prepareStatement("UPDATE jobs SET finished_at = ? WHERE id = ?").use { ps ->
                ps.setLong(1, now - day); ps.setLong(2, hotOnlyJob); ps.executeUpdate()
            }
        }
        Files.createDirectories(config.jobsDir.resolve("$hotOnlyJob"))
        Files.writeString(config.jobsDir.resolve("$hotOnlyJob/job.log"), "hot log\n")
        assertEquals(0L, hotTrimmer.bytes(hotOnlyJob), "archived artifacts on Ros free 0 bytes on SSD")
        val trimHotLowDisk = JobTrim(config.jobsDir, store::ended, { JobTrim.TARGET_FREE_BYTES - 1 },
            { _, _ -> }, { now }, maxAgeMs = 90 * day, storage = storage, volumesRoot = volumes, mounted = { rosMounted }, artifacts = hotTrimmer)
        assertEquals(0L, trimHotLowDisk.run())
        assertTrue(Files.exists(artArchive.resolve("$hotOnlyJob/${ArtifactPack.TAR_NAME}")), "SSD pressure must not delete an already-archived tarball on Ros")

        // Retired .archive-link-<id> (left by an interrupted post-swap archive) still has its kept records rescued before deletion.
        val lateJob = store.create("late-retired", "main", emptyList(), experiment = ExperimentSpec("late-retired"))
        val lateRaw = "late raw\n".repeat(100); val lateRawSha = ExecutionStore.digest(lateRaw)
        val lateRecord = """{"late":true}"""; val lateRecordSha = ExecutionStore.digest(lateRecord)
        localArtifacts.put(lateJob, lateRawSha, lateRaw.length.toLong(), 0, lateRaw.byteInputStream())
        val lateToken = ExecutionStore.token()
        store.execution.createSession("prep-$lateJob", lateJob, ExecutionClass.PREPARE, "release", ResourceBudget(1000, 1024), lateToken, "{}", 1000)
        store.execution.bind("prep-$lateJob", lateToken, "alloc", "node", "release", 1001)
        val lateOwner = store.execution.claim("prep-$lateJob", lateToken, "alloc", 1002)!!.owner
        store.execution.phase(lateOwner, "uploading", 1003)
        val lateMap = mapOf("cases/0/out/raw.out" to lateRawSha, "cases/0/record.json" to lateRecordSha)
        store.execution.commit(lateOwner, IterationResult(emptyList(), lateMap, preparation = PreparationResult(emptyList(), emptyList(), artifacts = lateMap)), 1004)
        store.finish(lateJob, Status.DONE)
        java.sql.DriverManager.getConnection("jdbc:sqlite:${config.database}").use { conn ->
            conn.prepareStatement("UPDATE jobs SET finished_at = ? WHERE id = ?").use { ps ->
                ps.setLong(1, now - 95 * day); ps.setLong(2, lateJob); ps.executeUpdate()
            }
        }
        Files.createDirectories(jobsArchive.resolve("$lateJob"))
        Files.writeString(jobsArchive.resolve("$lateJob/job.log"), "done\n")
        // Pack only lateRaw into archive, then simulate a post-swap crash leaving lateRecord only in .archive-link-<id>.
        val lateCold = Files.createDirectories(artArchive.resolve("$lateJob"))
        ArtifactPack.write(lateCold, listOf(config.dataDir.resolve("nomad/artifacts/$lateJob/$lateRawSha")))
        val retiredDir = config.dataDir.resolve("nomad/artifacts/.archive-link-$lateJob")
        Files.move(config.dataDir.resolve("nomad/artifacts/$lateJob"), retiredDir)
        Files.writeString(retiredDir.resolve(lateRecordSha), lateRecord)
        Files.createSymbolicLink(config.dataDir.resolve("nomad/artifacts/$lateJob"), lateCold)
        assertTrue(trimByAge.run() > 0L)
        assertEquals(lateRecord, Files.readString(jobsArchive.resolve("$lateJob/cases/0/record.json")), "late kept record in .archive-link-<id> must be rescued")
        assertFalse(Files.exists(retiredDir))
        assertFalse(Files.exists(lateCold))

        // Retryable FAILED/CANCELLED jobs keep their artifact store intact on trim so retry can still serve preparation bundles.
        val failedJob = store.create("retryable-failed", "main", emptyList(), experiment = ExperimentSpec("retryable-failed"))
        val bundleBody = "prepared zip".repeat(100); val bundleSha = ExecutionStore.digest(bundleBody)
        localArtifacts.put(failedJob, bundleSha, bundleBody.length.toLong(), 0, bundleBody.byteInputStream())
        store.finish(failedJob, Status.FAILED, "boom")
        java.sql.DriverManager.getConnection("jdbc:sqlite:${config.database}").use { conn ->
            conn.prepareStatement("UPDATE jobs SET finished_at = ? WHERE id = ?").use { ps ->
                ps.setLong(1, now - 95 * day); ps.setLong(2, failedJob); ps.executeUpdate()
            }
        }
        val failedDir = Files.createDirectories(jobsArchive.resolve("$failedJob"))
        Files.writeString(failedDir.resolve("0.out"), "bulk")
        trimByAge.run()
        assertTrue(Files.exists(failedDir.resolve(JobTrim.MARKER)))
        assertFalse(Files.exists(failedDir.resolve("0.out")), "loose job dir bulk is still trimmed")
        assertTrue(localArtifacts.contains(failedJob, bundleSha), "retryable FAILED job retains its artifact store")

        // Stage-2 result pruning preserves kept artifacts into jobs/<id> before dropping DB mappings, and defers while unmounted.
        val (prunedFirstId, _, _) = createArchivedJob("pruned-first", "prune raw\n".repeat(200), """{"prunedFirst":true}""")
        store.execution.markIngested(prunedFirstId, ExecutionStore.PREPARATION)
        java.sql.DriverManager.getConnection("jdbc:sqlite:${config.database}").use { conn ->
            conn.prepareStatement("UPDATE jobs SET finished_at = ? WHERE id = ?").use { ps ->
                ps.setLong(1, now - 95 * day); ps.setLong(2, prunedFirstId); ps.executeUpdate()
            }
        }
        rosMounted = false
        val deferred = store.executionMaintenance.pruneEndedResults(
            doneBefore = now - day,
            artifactsBefore = now - 90 * day,
            now = now,
            aroundArtifactPrune = { id, prune -> storage.withLock(id) { if (archiveTrimmer.prepareForArtifactPrune(id)) prune() else 0 } },
        )
        assertEquals(1, deferred, "stage-1 metadata pruning still runs while stage-2 defers for unmounted archive")
        assertTrue(store.execution.acceptedArtifacts(prunedFirstId).isNotEmpty(), "artifact mappings stay intact until archive is mounted")

        rosMounted = true
        val stage2 = store.executionMaintenance.pruneEndedResults(
            doneBefore = now - day,
            artifactsBefore = now - 90 * day,
            now = now,
            aroundArtifactPrune = { id, prune -> storage.withLock(id) { if (archiveTrimmer.prepareForArtifactPrune(id)) prune() else 0 } },
        )
        assertEquals(1, stage2)
        assertTrue(store.execution.acceptedArtifacts(prunedFirstId).isEmpty(), "stage-2 dropped DB mappings")
        assertEquals("""{"prunedFirst":true}""", Files.readString(jobsArchive.resolve("$prunedFirstId/cases/0/record.json")),
            "kept record was preserved into jobs/<id> before stage-2 dropped mappings")
        // Now JobTrim retires archive.tar cleanly even though acceptedArtifacts() is empty, leaving the preserved record intact.
        assertTrue(trimByAge.run() > 0L)
        assertFalse(Files.exists(artArchive.resolve("$prunedFirstId")))
        assertEquals("""{"prunedFirst":true}""", Files.readString(jobsArchive.resolve("$prunedFirstId/cases/0/record.json")))

        // A failing older stage-2 candidate does not head-of-line block pruning a newer healthy job.
        val (blockedId, _, _) = createArchivedJob("blocked-stage2", "b\n".repeat(200), """{"blocked":true}""")
        val (healthyId, _, _) = createArchivedJob("healthy-stage2", "h\n".repeat(200), """{"healthy":true}""")
        store.execution.markIngested(blockedId, ExecutionStore.PREPARATION)
        store.execution.markIngested(healthyId, ExecutionStore.PREPARATION)
        java.sql.DriverManager.getConnection("jdbc:sqlite:${config.database}").use { conn ->
            conn.prepareStatement("UPDATE jobs SET finished_at = ? WHERE id = ?").use { ps ->
                ps.setLong(1, now - 96 * day); ps.setLong(2, blockedId); ps.executeUpdate()
                ps.setLong(1, now - 95 * day); ps.setLong(2, healthyId); ps.executeUpdate()
            }
        }
        val skipped = store.executionMaintenance.pruneEndedResults(
            doneBefore = now - day,
            artifactsBefore = now - 90 * day,
            now = now,
            aroundArtifactPrune = { id, prune ->
                if (id == blockedId) 0 else storage.withLock(id) { if (archiveTrimmer.prepareForArtifactPrune(id)) prune() else 0 }
            },
        )
        assertEquals(1, skipped)
        assertTrue(store.execution.acceptedArtifacts(blockedId).isNotEmpty(), "deferred older job stays eligible for later retry")
        assertTrue(store.execution.acceptedArtifacts(healthyId).isEmpty(), "newer healthy job still completes stage-2 pruning")
        assertEquals("""{"healthy":true}""", Files.readString(jobsArchive.resolve("$healthyId/cases/0/record.json")))
    }
}
