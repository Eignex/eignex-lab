package com.eignex.lab.execution

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.name
import com.eignex.lab.execution.CaseChecks

/**
 * Trims ended jobs' directories down to what is worth keeping once their bulk is no longer looked at: a job's logs,
 * its commands' exits and termination reasons ([Termination]), its selections and each case's record (a `.json` file in
 * `cases/<i>`) stay, as do profiled cases' compilation reports and measurement manifests, and everything else goes, raw
 * solver output, case stdout and stderr, profiles' raw captures and `$OUT` among it. The results stay readable either way, since
 * every case's record is in the database too. A job is trimmed [maxAgeMs] after it ended, and sooner, largest first,
 * whenever the volume [jobsDir] is on has less than [targetFreeBytes] free ([freeBytes] reads that volume, not the data
 * directory's). A trimmed job gets a `trimmed` file saying when and how much, and is never trimmed again; its log says so
 * too. When [artifacts] is supplied, trimming also preserves any [keeps] accepted artifacts into the job directory and
 * removes the job's raw artifact directory/pack (and cleans up lingering artifact directories of already-trimmed jobs).
 * Queued and running jobs are never touched, and while [jobsDir] is missing, its volume not mounted, nothing is.
 *
 * A low disk leaves a job alone for [graceMs] after it ended, so a download soon after the end finds every file, unless
 * the disk has less than [criticalFreeBytes] free. A job a download holds ([Hold], [held]) is never trimmed, neither by
 * age nor on a low disk, critically low included: a hold is short and explicit, and lapses on its own, so it bounds how
 * long a job is kept, and the queue is held meanwhile ([DiskGuard]) so no new job fills the disk. Each run names the
 * held jobs it would otherwise have trimmed.
 */
class JobTrim(
    private val jobsDir: Path,
    /** Every ended job: its id and when it ended. */
    private val ended: () -> List<Pair<Long, Long>>,
    private val freeBytes: () -> Long,
    private val log: (Long, String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The jobs a download holds now; asked again just before each trim, so a hold taken meanwhile still counts. */
    private val held: () -> Set<Long> = { emptySet() },
    /** Jobs kept untrimmed for active replays or confirmations; asked again just before each trim. */
    private val replayProtected: () -> Set<Long> = { emptySet() },
    private val graceMs: Long = DEFAULT_GRACE_MS,
    private val criticalFreeBytes: Long = DEFAULT_CRITICAL_FREE_BYTES,
    /** Below this much free, ended jobs past their grace are trimmed early, largest first: `LAB_JOBS_TARGET_FREE_GB`. */
    private val targetFreeBytes: Long = TARGET_FREE_BYTES,
    /** How long after its end a job is trimmed whatever the free space: `LAB_TRIM_AGE_DAYS`. */
    private val maxAgeMs: Long = MAX_AGE_MS,
    private val storage: JobStorage? = null,
    /** Pace deletions when trimming on a spinning archive volume so concurrent readers and probes stay responsive. */
    private val gentle: Boolean = false,
    private val volumesRoot: Path = Path.of("/Volumes"),
    private val mounted: (Path) -> Boolean = VolumeProbes::isMounted,
    /** The trim's own log: the runner's output. */
    private val report: (String) -> Unit = ::println,
    /** Optional artifact storage paired with each job directory, retired alongside [jobsDir] when trimming. */
    private val artifacts: ArtifactTrimmer? = null,
) {
    /** Coordinates retiring a job's artifact blobs/packs (`nomad/artifacts/<id>` and archive) alongside [JobTrim]. */
    interface ArtifactTrimmer {
        /** Whether removable artifact storage still exists for [id] on a mounted volume. */
        fun exists(id: Long): Boolean
        /** Estimated removable artifact bytes for [id] on the volume [JobTrim] is freeing, for largest-first sorting. */
        fun bytes(id: Long): Long
        /** Copies any [JobTrim.keeps] accepted artifacts for [id] into [jobDir] before removing raw artifact storage. */
        fun preserveKept(id: Long, jobDir: Path)
        /** Removes [id]'s artifact storage (hot symlink/dir first, then archived dir gently), returning freed bytes. */
        fun remove(id: Long): Long
    }

    /** Trim what is due now; returns the bytes freed. */
    fun run(): Long {
        if (VolumeProbes.mountPointOf(jobsDir, volumesRoot)?.let(mounted) == false) return 0
        if (!Files.isDirectory(jobsDir)) return 0
        val now = clock()
        val skipped = sortedSetOf<Long>()
        val skippedProtected = sortedSetOf<Long>()
        val candidates = ended().filter { (id, _) ->
            val dir = jobDir(id)
            Files.isDirectory(dir) && (!Files.exists(dir.resolve(MARKER)) || artifacts?.exists(id) == true)
        }
        fun trimEnded(id: Long, finished: Long, why: String): Long {
            if (id in held()) { skipped += id; return 0L }
            if (id in replayProtected()) { skippedProtected += id; return 0L }
            if (storage == null) return trim(id, why)
            return storage.ifEnded(id, finished) {
                if (id in held()) { skipped += id; return@ifEnded 0L }
                if (id in replayProtected()) { skippedProtected += id; return@ifEnded 0L }
                val dir = jobDir(id)
                if (Files.isDirectory(dir) && (!Files.exists(dir.resolve(MARKER)) || artifacts?.exists(id) == true)) trim(id, why) else 0L
            } ?: 0L
        }
        var freed = candidates.filter { (id, at) -> now - at >= maxAgeMs || Files.exists(jobDir(id).resolve(MARKER)) }
            .sumOf { (id, finished) ->
                val why = if (Files.exists(jobDir(id).resolve(MARKER))) "its job directory was already trimmed"
                else "it ended over ${maxAgeMs / MS_PER_DAY} days ago"
                trimEnded(id, finished, why)
            }
        if (freeBytes() < targetFreeBytes) {
            val (past, recent) = candidates.filter { (id, _) -> !Files.exists(jobDir(id).resolve(MARKER)) }
                .map { (id, at) -> Triple(id, at, removable(jobDir(id)).sumOf { size(it) } + (artifacts?.bytes(id) ?: 0L)) }
                .filter { it.third > 0 }
                .sortedByDescending { it.third }
                .partition { (_, at, _) -> now - at >= graceMs }
            for ((id, finished, _) in past) {
                if (freeBytes() >= targetFreeBytes) break
                freed += trimEnded(id, finished, "the disk had under ${targetFreeBytes / BYTES_PER_GB} GB free")
            }
            // Jobs that ended within the grace go only when the disk is critically low, and then only until it is not.
            for ((id, finished, _) in recent) {
                if (freeBytes() >= criticalFreeBytes) break
                freed += trimEnded(id, finished, "the disk had under ${criticalFreeBytes / BYTES_PER_GB} GB free, too little to wait out its grace")
            }
        }
        if (skipped.isNotEmpty()) report("job trim: skipped held job${if (skipped.size == 1) "" else "s"} ${skipped.joinToString()}: held for download")
        if (skippedProtected.isNotEmpty()) report("job trim: skipped replay-protected job${if (skippedProtected.size == 1) "" else "s"} ${skippedProtected.joinToString()}: needed for replay")
        return freed
    }

    /** Run [run] now and then every [INTERVAL_MIN] minutes, on a daemon thread. */
    fun start(threadName: String = "job-trim") {
        Executors.newSingleThreadScheduledExecutor { Thread(it, threadName).apply { isDaemon = true } }
            .scheduleWithFixedDelay({ runCatching { run() }.onFailure { println("job trim: ${it.message}") } }, 1, INTERVAL_MIN, TimeUnit.MINUTES)
    }
    private fun jobDir(id: Long) = jobsDir.resolve(id.toString())

    private fun trim(id: Long, why: String): Long {
        val dir = jobDir(id)
        val alreadyTrimmed = Files.exists(dir.resolve(MARKER))
        val hasArtifacts = artifacts?.exists(id) == true
        if (alreadyTrimmed && !hasArtifacts) return 0L
        val jobStart = System.nanoTime()
        var bytes = 0L
        if (!alreadyTrimmed) {
            val files = removable(dir)
            bytes += files.sumOf { size(it) }
            var deleted = 0
            var batchStart = System.nanoTime()
            fun pace() {
                if (!gentle || ++deleted < GENTLE_BATCH_SIZE) return
                val elapsedMs = (System.nanoTime() - batchStart) / 1_000_000L
                val sleepMs = minOf(500L, maxOf(GENTLE_PAUSE_MS, elapsedMs))
                if (sleepMs > 0) Thread.sleep(sleepMs)
                deleted = 0
                batchStart = System.nanoTime()
            }
            for (file in files) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                Files.deleteIfExists(file)
                pace()
            }
            // Directories the removed files leave empty go too, deepest first.
            Files.walk(dir).use { paths -> paths.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) && it != dir }.toList() }
                .sortedByDescending { it.nameCount }
                .forEach {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    runCatching { Files.delete(it) }
                    pace()
                }
            if (hasArtifacts) artifacts.preserveKept(id, dir)
            val at = clock()
            Files.writeString(dir.resolve(MARKER), "$at $bytes\n")
            val artifactBytes = if (hasArtifacts) artifacts.remove(id) else 0L
            bytes += artifactBytes
            if (artifactBytes > 0L) Files.writeString(dir.resolve(MARKER), "$at $bytes\n")
            log(id, "trimmed to its logs and records because $why: ${bytes / BYTES_PER_MB} MB freed")
        } else {
            artifacts!!.preserveKept(id, dir)
            bytes += artifacts.remove(id)
            log(id, "trimmed archived artifacts because $why: ${bytes / BYTES_PER_MB} MB freed")
        }
        if (gentle && !Thread.currentThread().isInterrupted) {
            val jobElapsedMs = (System.nanoTime() - jobStart) / 1_000_000L
            Thread.sleep(minOf(500L, maxOf(100L, jobElapsedMs)))
        }
        return bytes
    }

    private fun size(path: Path): Long = runCatching { Files.size(path) }.getOrDefault(0)

    /** The files of job directory [dir] a trim removes: everything but what [keeps] keeps. Links are removed, never followed. */
    internal fun removable(dir: Path): List<Path> = Files.walk(dir).use { paths ->
        paths.filter { !Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) && !keeps(dir.relativize(it)) }.toList()
    }

    internal companion object {
        const val MARKER = JobFileNames.TRIMMED
        /** `LAB_TRIM_AGE_DAYS`'s default ([Defaults]). */
        const val MAX_AGE_MS = Defaults.TRIM_AGE_DAYS * MS_PER_DAY
        /** `LAB_JOBS_TARGET_FREE_GB`'s default ([Defaults]). */
        const val TARGET_FREE_BYTES = Defaults.JOBS_TARGET_FREE_GB * BYTES_PER_GB
        const val INTERVAL_MIN = 30L
        /** `LAB_TRIM_GRACE_HOURS`'s default ([Defaults]). */
        const val DEFAULT_GRACE_MS = Defaults.TRIM_GRACE_HOURS * MS_PER_HOUR
        /** `LAB_TRIM_CRITICAL_FREE_GB`'s default, that of `LAB_MIN_FREE_GB` ([Defaults]). */
        const val DEFAULT_CRITICAL_FREE_BYTES = Defaults.MIN_FREE_GB * BYTES_PER_GB
        /** How long a download's hold lasts, unless renewed: both its default and the longest one may ask for. */
        const val HOLD_MS = 2 * 3_600_000L
        private const val GENTLE_BATCH_SIZE = 15
        private const val GENTLE_PAUSE_MS = 30L

        /**
         * Whether a trim keeps [relative], a path inside a job directory. A profiled case's compilation report and its
         * measurement manifest stay with its records, while its raw captures go: an analysis job then refuses it.
         */
        fun keeps(relative: Path): Boolean {
            val name = relative.name
            val reports = setOf(CompilationReports.REPORT, CompilationReports.TASKS, CliMeasurements.MANIFEST)
            // An archive analysis's reports, at their captures' paths in the archive.
            if (relative.nameCount >= 4 && relative.getName(0).toString() == CaptureArchives.ROOT) {
                return relative.parent.name.startsWith("profile-") && name in reports
            }
            return when (relative.nameCount) {
                1 -> name in setOf("job.log", "setup.log", "sha", MARKER, CompilationReports.ANALYSIS, CaptureArchives.MANIFEST,
                    CaseChecks.RESULT) ||
                    name.endsWith(".exit") || name.endsWith(".termination") || (name.startsWith("selection-") && name.endsWith(".jsonl"))
                3 -> relative.getName(0).toString() == "cases" && name.endsWith(".json")
                4 -> relative.getName(0).toString() == "cases" && relative.getName(2).toString().startsWith("profile-") && name in reports
                else -> false
            }
        }
    }
}

/**
 * Default [JobTrim.ArtifactTrimmer] backed by local CAS (`nomad/artifacts/<id>`) and optional [DataPaths.artifactArchive].
 *
 * Preserves any [JobTrim.keeps] accepted artifacts into the job directory before deleting raw artifact blobs/packs,
 * removes hot symlinks before deleting their archive targets, and never touches unmounted archive volumes or swapped
 * directories waiting for an unmounted archive to return.
 */
internal class JobArtifactTrimmer(
    private val paths: DataPaths,
    private val store: Store,
    private val artifacts: ArtifactStore,
    /** Whether [bytes] counts archived artifact bytes on [DataPaths.artifactArchive] (true for archive trim, false for hot SSD trim). */
    private val includeArchiveBytes: Boolean = true,
    private val mounted: (Path) -> Boolean = VolumeProbes::isMounted,
    private val report: (String) -> Unit = ::println,
) : JobTrim.ArtifactTrimmer {
    private val hotArtifacts: Path = paths.dataDir.resolve("nomad/artifacts")

    private fun archiveMounted(): Boolean =
        paths.artifactArchive?.let { VolumeProbes.mountPointOf(it, paths.volumesRoot)?.let(mounted) != false } ?: false

    private fun jobsArchiveMounted(): Boolean =
        paths.jobsArchive?.let { VolumeProbes.mountPointOf(it, paths.volumesRoot)?.let(mounted) != false } ?: true

    /** Whether every configured archive volume needed for kept-artifact preservation is currently mounted. */
    internal fun volumesReady(): Boolean =
        jobsArchiveMounted() && (paths.artifactArchive == null || archiveMounted())

    /**
     * Preserves any [JobTrim.keeps] accepted artifacts into [id]'s job directory before stage-2 result pruning drops
     * the job's DB artifact mappings. Returns false if a required archive volume is unmounted or an I/O failure
     * prevented preservation so stage-2 pruning defers until preservation succeeds.
     */
    internal fun prepareForArtifactPrune(id: Long): Boolean {
        if (store.jobStatus(id) != Status.DONE) return true
        if (!volumesReady()) return false
        if (!exists(id)) return true
        val dir = paths.jobDir(id)
        if (!Files.isDirectory(dir)) return true
        return try {
            preserveKept(id, dir)
            true
        } catch (failure: Exception) {
            report("job trim: deferred result-mapping prune for job $id: ${failure.javaClass.simpleName}: ${failure.message}")
            false
        }
    }

    override fun exists(id: Long): Boolean {
        val name = id.toString()
        val hotEntry = hotArtifacts.resolve(name)
        val hotRetired = hotArtifacts.resolve(".archive-link-$name")
        val canTouchArchive = archiveMounted()
        if (Files.isSymbolicLink(hotEntry) && !canTouchArchive) return false
        val hasFiles = Files.isDirectory(hotEntry, LinkOption.NOFOLLOW_LINKS) ||
            Files.isDirectory(hotRetired, LinkOption.NOFOLLOW_LINKS) ||
            (canTouchArchive && (Files.exists(hotEntry, LinkOption.NOFOLLOW_LINKS) ||
                paths.artifactArchive?.resolve(name)?.let { Files.exists(it, LinkOption.NOFOLLOW_LINKS) } == true))
        // Only DONE jobs retire their artifact store: FAILED/CANCELLED jobs remain retryable and may reuse preparation/source bundles.
        return hasFiles && store.jobStatus(id) == Status.DONE
    }

    override fun bytes(id: Long): Long {
        if (store.jobStatus(id) != Status.DONE) return 0L
        val name = id.toString()
        val hotEntry = hotArtifacts.resolve(name)
        val hotRetired = hotArtifacts.resolve(".archive-link-$name")
        val canTouchArchive = archiveMounted()
        if (Files.isSymbolicLink(hotEntry) && !canTouchArchive) return 0L
        var total = 0L
        if (Files.isDirectory(hotEntry, LinkOption.NOFOLLOW_LINKS)) total += dirBytes(hotEntry)
        if (Files.isDirectory(hotRetired, LinkOption.NOFOLLOW_LINKS)) total += dirBytes(hotRetired)
        if (includeArchiveBytes && canTouchArchive) {
            val cold = paths.artifactArchive?.resolve(name)
            if (cold != null && Files.isDirectory(cold, LinkOption.NOFOLLOW_LINKS)) total += dirBytes(cold)
        }
        return total
    }

    override fun preserveKept(id: Long, jobDir: Path) {
        if (store.jobStatus(id) != Status.DONE) return
        val nameId = id.toString()
        val hotEntry = hotArtifacts.resolve(nameId)
        val hotRetired = hotArtifacts.resolve(".archive-link-$nameId")
        val canTouchArchive = archiveMounted()
        if (Files.isSymbolicLink(hotEntry) && !canTouchArchive) return
        val accepted = store.execution.acceptedArtifacts(id)
        if (accepted.isEmpty()) return
        val sourceStore = when {
            Files.exists(hotEntry, LinkOption.NOFOLLOW_LINKS) -> artifacts
            canTouchArchive -> paths.artifactArchive?.let(::LocalArtifactStore)
            else -> null
        }
        val normalizedRoot = jobDir.toAbsolutePath().normalize()
        artifactLoop@ for ((name, sha) in accepted) {
            if (!sha.matches(SHA256)) continue
            val relative = runCatching { safeRelative(name) }.getOrNull() ?: continue
            if (!JobTrim.keeps(relative)) continue
            val target = normalizedRoot.resolve(relative).normalize()
            if (!target.startsWith(normalizedRoot)) continue
            var parent = target.parent
            while (parent != null && parent != normalizedRoot) {
                if (Files.isSymbolicLink(parent)) continue@artifactLoop
                parent = parent.parent
            }
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) continue
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && runCatching { hashFile(target) == sha }.getOrDefault(false)) continue
            val fromStore = sourceStore != null && sourceStore.contains(id, sha)
            val retiredBlob = if (fromStore) null else hotRetired.resolve(sha).takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
            if (!fromStore && retiredBlob == null) continue
            Files.createDirectories(target.parent)
            val staging = target.parent.resolve(".trim-keep-${UUID.randomUUID()}.tmp")
            try {
                if (fromStore) {
                    sourceStore.open(id, sha, verify = true).use { input -> Files.copy(input, staging, REPLACE_EXISTING) }
                } else {
                    val actual = hashFile(retiredBlob!!)
                    check(actual == sha) { "retired artifact checksum mismatch for $id/$sha" }
                    Files.copy(retiredBlob, staging, REPLACE_EXISTING)
                }
                Files.move(staging, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (failure: IllegalStateException) {
                report("job trim: skipped corrupt kept artifact $id/$name ($sha): ${failure.message}")
            } finally {
                Files.deleteIfExists(staging)
            }
        }
    }

    override fun remove(id: Long): Long {
        if (store.jobStatus(id) != Status.DONE) return 0L
        val name = id.toString()
        val hotEntry = hotArtifacts.resolve(name)
        val hotRetired = hotArtifacts.resolve(".archive-link-$name")
        val canTouchArchive = archiveMounted()
        if (Files.isSymbolicLink(hotEntry) && !canTouchArchive) return 0L
        var freed = 0L
        if (Files.isDirectory(hotEntry, LinkOption.NOFOLLOW_LINKS)) {
            freed += dirBytes(hotEntry)
            deleteTree(hotEntry, ignoreMissing = true)
        } else if (canTouchArchive && Files.exists(hotEntry, LinkOption.NOFOLLOW_LINKS)) {
            // Remove the hot symlink before deleting its archive target so readers never see a dangling link.
            Files.deleteIfExists(hotEntry)
        }
        if (Files.isDirectory(hotRetired, LinkOption.NOFOLLOW_LINKS)) {
            freed += dirBytes(hotRetired)
            deleteTree(hotRetired, ignoreMissing = true)
        }
        if (canTouchArchive) {
            val cold = paths.artifactArchive?.resolve(name)
            if (cold != null && Files.exists(cold, LinkOption.NOFOLLOW_LINKS)) {
                freed += dirBytes(cold)
                // Always delete gently on the spinning archive volume even when triggered from hot-volume trim.
                deleteTreeGentle(cold, ignoreMissing = true)
            }
        }
        return freed
    }

    private fun dirBytes(dir: Path): Long {
        val tar = dir.resolve(ArtifactPack.TAR_NAME)
        if (Files.isRegularFile(tar, LinkOption.NOFOLLOW_LINKS)) {
            val tarBytes = runCatching { Files.size(tar) }.getOrDefault(0L)
            val indexBytes = runCatching { Files.size(dir.resolve(ArtifactPack.INDEX_NAME)) }.getOrDefault(0L)
            return tarBytes + indexBytes
        }
        return runCatching {
            val bulk = MacDirectoryEntries.read(dir) { if (Thread.currentThread().isInterrupted) throw InterruptedException() }
            if (bulk != null) bulk.sumOf { if (it.regular) it.bytes else 0L }
            else Files.list(dir).use { entries ->
                var sum = 0L
                for (entry in entries) if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) sum += Files.size(entry)
                sum
            }
        }.getOrDefault(0L)
    }
}
