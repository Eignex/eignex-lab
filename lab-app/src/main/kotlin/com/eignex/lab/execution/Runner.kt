package com.eignex.lab.execution

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import com.eignex.lab.checker.SourceChecker

/**
 * The local maintenance process: it queues schedules' runs ([Schedules]), runs the lab's analysis jobs ([AnalysisJobs])
 * between native workers, and keeps the machine tidy (job trim, database compaction, docker cleanup, self-update).
 * Experiment execution belongs exclusively to Nomad.
 */
class Runner(
    private val config: Config,
    private val store: Store,
    sourceChecker: () -> SourceChecker = { Checkers.of(config.paths) },
    private val selfUpdater: SelfUpdater? = null,
    sourceUrl: (String) -> String = { Repositories.source(it) },
) {
    internal val checks = CaseChecks(store, sourceChecker, ::log)
    @Volatile private var stopping = false
    private val schedules = Schedules(config.paths, config.workers, config.retry, store, sourceUrl) { stopping }
    private val analysis = AnalysisJobs(config.paths, config.archives, store, checks)
    private val updater by lazy { selfUpdater ?: SelfUpdater(
        config.sourceDir, config.updateCheckSec * 1000,
        config.dataDir.resolve("logs/update.log").toFile(), requestFile = config.updateRequest.toFile()) }
    private val dockerCleanup by lazy {
        dockerCleanupByRepo(config.paths, config.docker, config.jobsTargetFreeBytes, store) { repository, pattern, revision ->
            val mirror = checkerMirror(config.paths, repository)
            withMirrorLock(mirror) { mirrorGrep(mirror.toFile())(pattern, revision) }
        }
    }
    internal val disk = DiskGuard { Volumes.hold(config.paths, config.minFreeBytes) }
    @Volatile internal var recovered = false
        private set

    fun loop() {
        config.dataDir.createDirectories()
        disk.allowsWork()
        thread(isDaemon = true, name = "bind-references") {
            runCatching { store.references.retireStale() }
                .onSuccess { if (it > 0) println("references: retired $it stale rows") }
                .onFailure { println("references: ${describeFailure(it)}") }
            runCatching { store.references.bindLabSources(store.plans::scoringCases) }
        }
        // Ended jobs live on the archive volume once archived; keep trimming both the archive and, as a low-disk safety
        // net in case archiving pauses or falls behind, the hot jobs directory on the internal SSD.
        val trimmed = config.jobsArchive ?: config.jobsDir
        val storage = JobStorage(config.paths, store)
        val localArtifacts = LocalArtifactStore(config.dataDir.resolve("nomad/artifacts"))
        val archiveTrimmer = JobArtifactTrimmer(config.paths, store, localArtifacts, includeArchiveBytes = true)
        val heldForTrim = { store.holds.active().mapTo(HashSet()) { it.job } }
        val protectedForTrim = { store.executionMaintenance.replayProtectedJobIds() }
        JobTrim(trimmed, store::ended, { freeBytes(trimmed) }, ::log,
            held = heldForTrim, replayProtected = protectedForTrim, graceMs = config.trimGraceMs,
            criticalFreeBytes = config.trimCriticalFreeBytes, targetFreeBytes = config.jobsTargetFreeBytes,
            maxAgeMs = config.trimAgeMs, storage = storage, gentle = config.jobsArchive != null,
            volumesRoot = config.volumesRoot, artifacts = archiveTrimmer).start()
        if (config.jobsArchive != null) {
            JobTrim(config.jobsDir, store::ended, { freeBytes(config.jobsDir) }, ::log,
                held = heldForTrim, replayProtected = protectedForTrim, graceMs = config.trimGraceMs,
                criticalFreeBytes = config.trimCriticalFreeBytes, targetFreeBytes = config.jobsTargetFreeBytes,
                maxAgeMs = config.trimAgeMs, storage = storage, gentle = false,
                volumesRoot = config.volumesRoot,
                artifacts = JobArtifactTrimmer(config.paths, store, localArtifacts, includeArchiveBytes = false)).start("job-trim-hot")
        }
        if (config.jobRetentionMs > 0) JobRetention(store::ended, config.jobRetentionMs,
            held = { store.holds.active().mapTo(HashSet()) { it.job } },
            forget = { id -> storage.delete(id, respectHolds = true, log = ::println) }).start()
        ArchiveOrphanCleanup(config.paths, store::referencedJobIds, store::isJobReferenced, storage).start()
        DbCompaction(store, { freeBytes(config.dataDir) }, { store.activeJobs().any { it.status == Status.RUNNING } }).start()
        periodic("wal-checkpoint", 60_000L) { if (!stopping) runCatching { store.checkpointWal() }.onFailure { println("wal checkpoint: ${it.message}") } }
        periodic("schedules", SCHEDULE_POLL_MS) { if (!stopping) enqueueScheduled() }
        periodic("session-manifests", MS_PER_HOUR) {
            val moved = drain(200) { store.executionMaintenance.moveManifests() }
            if (moved > 0) println("moved $moved session manifests to their own table")
            val now = System.currentTimeMillis()
            val dropped = drain(200) {
                store.executionMaintenance.dropEndedManifests(
                    doneBefore = now - MS_PER_DAY,
                    cancelledBefore = now - CANCELLED_MANIFEST_RETENTION_MS,
                    failedBefore = now - FAILED_MANIFEST_RETENTION_MS,
                )
            }
            if (dropped > 0) println("dropped the manifests of $dropped stopped sessions of ended jobs")
            val deadSelections = drain(200) { store.executionMaintenance.dropDeadSelections() }
            if (deadSelections > 0) println("dropped $deadSelections dead preparation selections")
            // One-time legacy backfill for committed attempts from before results were kept slim: their case records already live in `cases`.
            if (!store.executionMaintenance.isBackfillDone(ExecutionMaintenance.SLIM_RESULTS_BACKFILL)) {
                val slimmed = drainCursor { store.executionMaintenance.slimAcceptedResults(it) }
                if (slimmed > 0) println("slimmed $slimmed batches of committed results to their metadata")
                if (!stopping) store.executionMaintenance.markBackfillDone(ExecutionMaintenance.SLIM_RESULTS_BACKFILL)
            }
            val deferredStage2 = HashSet<Long>()
            val prunedResults = drain(50) {
                store.executionMaintenance.pruneEndedResults(
                    doneBefore = now - MS_PER_DAY,
                    artifactsBefore = if (archiveTrimmer.volumesReady()) now - maxOf(config.trimAgeMs, MS_PER_DAY) else null,
                    now = now,
                    pauseMs = 20L,
                    idle = { !stopping },
                    aroundArtifactPrune = { id, prune ->
                        if (id in deferredStage2) 0
                        else storage.withLock(id) {
                            if (archiveTrimmer.prepareForArtifactPrune(id)) prune()
                            else {
                                deferredStage2 += id
                                0
                            }
                        }
                    },
                )
            }
            if (prunedResults > 0) println("pruned committed attempt results for $prunedResults done jobs")
            // Provenances stored whole before their shared parts were kept once.
            val split = drainCursor { store.plans.splitProvenances(it) }
            if (split > 0) println("split the shared parts out of $split batches of provenances")
            val droppedProvenances = store.plans.dropUnusedProvenances(idle = { !stopping }, graceMs = PROVENANCE_ORPHAN_GRACE_MS)
            if (droppedProvenances > 0) println("dropped $droppedProvenances provenances no kept case names")
            val droppedParts = store.plans.dropUnusedProvenanceParts()
            if (droppedParts > 0) println("dropped $droppedParts provenance parts no kept provenance names")
            val manifests = drainCursor { store.executionMaintenance.splitManifests(it) }
            if (manifests > 0) println("split the shared parts out of $manifests batches of session manifests")
            if (!store.executionMaintenance.isBackfillDone(ExecutionMaintenance.SPLIT_PREPARATIONS_BACKFILL)) {
                val preparations = drainCursor { store.executionMaintenance.splitPreparationResults(it) }
                if (preparations > 0) println("split the shared parts out of $preparations batches of preparation results")
                if (!stopping) store.executionMaintenance.markBackfillDone(ExecutionMaintenance.SPLIT_PREPARATIONS_BACKFILL)
            }
            val unused = store.executionMaintenance.dropUnusedManifestParts()
            if (unused > 0) println("dropped $unused manifest parts no kept manifest names")
        }
        while (!stopping) {
            val ownership = NativeExecutionLock.tryAcquire(config.nativeExecutionLock)
            if (ownership == null) {
                if (updater.due()) { config.nativeYield.parent.createDirectories(); config.nativeYield.writeText("update pending\n") }
                Thread.sleep(IDLE_POLL_MS)
                continue
            }
            var idle = true
            try {
                runCatching { updater.maybeUpdate() }.onFailure { println("self update: ${it.message}") }
                try { Files.deleteIfExists(config.nativeYield) } catch (_: Throwable) {}
                runCatching { dockerCleanup.maybeRun() }.onFailure { println("docker cleanup: ${it.message}") }
                if (disk.allowsWork() && recover()) store.nextAnalysis()?.let { idle = false; runJob(it) }
            } finally {
                try { Files.deleteIfExists(config.nativeYield) } catch (_: Throwable) {}
                ownership.close()
            }
            if (idle) Thread.sleep(IDLE_POLL_MS)
        }
    }

    /** The maintenance runner accepts analysis only; builds, solves and profiles cannot enter this process. */
    internal fun runJob(job: Job): Boolean {
        require(job.experiment.isAnalysis == true) { "experiment execution requires Nomad" }
        runCatching { analyze(job) }.onFailure { failure ->
            if (stopping) return false
            if (store.cancelRequested(job.id)) cancel(job.id)
            else { log(job.id, "analysis failed: ${failure.message}"); store.finish(job.id, Status.FAILED, failure.message) }
        }
        return !stopping
    }

    internal fun recover(): Boolean {
        if (recovered) return true
        if (Volumes.jobFiles(config.paths) != null) return false
        for (job in store.activeJobs().filter { it.experiment.isAnalysis == true }) {
            if (job.cancelRequested) cancel(job.id)
            else if (job.status == Status.RUNNING) store.requeue(job.id)
        }
        recovered = true
        return true
    }

    internal fun enqueueScheduled() = schedules.enqueue()
    internal fun analyze(job: Job) = analysis.analyze(job)
    internal fun cancel(jobId: Long) = analysis.cancel(jobId)
    internal fun log(jobId: Long, message: String) = logJob(config.paths, jobId, message)

    fun installShutdownHook() { Runtime.getRuntime().addShutdownHook(Thread { stop() }) }
    internal fun stop() { stopping = true }

    /** Run [batch] until it does nothing or the runner stops, pausing [pauseMs] between batches: the rows it did. */
    private inline fun drain(pauseMs: Long, batch: () -> Int): Int {
        var done = 0
        while (!stopping) { val rows = batch(); if (rows == 0) break; done += rows; Thread.sleep(pauseMs) }
        return done
    }

    /** Run [batch] from cursor 0, on each cursor it returns, until it returns none or the runner stops: the batches it did. */
    private inline fun drainCursor(batch: (Long) -> Long?): Int {
        var cursor = 0L
        return drain(100) { batch(cursor)?.let { next -> cursor = next; 1 } ?: 0 }
    }

    private companion object {
        const val IDLE_POLL_MS = 2000L
        const val SCHEDULE_POLL_MS = 10_000L
        const val CANCELLED_MANIFEST_RETENTION_MS = 6L * 3_600_000L
        const val FAILED_MANIFEST_RETENTION_MS = 48L * 3_600_000L
        const val PROVENANCE_ORPHAN_GRACE_MS = MS_PER_DAY
    }
}
