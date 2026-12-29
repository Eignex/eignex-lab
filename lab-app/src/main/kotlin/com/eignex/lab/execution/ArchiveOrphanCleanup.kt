package com.eignex.lab.execution

import com.eignex.lab.domain.DataPaths
import com.eignex.lab.store.JobStorage
import com.eignex.lab.util.MS_PER_DAY
import com.eignex.lab.util.VolumeProbes

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Gently removes orphaned numeric job/artifact directories and dangling artifact symlinks whose job IDs are no longer
 * present in the database (for example left behind by crashes or older releases).
 *
 * Keeps I/O bounded for spinning archive volumes: at most [maxPerPass] job IDs are cleaned per pass, oldest first,
 * pausing [pauseMs] between jobs. Non-numeric entries (locks, `.reuse`, probes) are never touched, and nothing is
 * removed when [referencedIds] returns empty (guarding against an uninitialized database).
 */
class ArchiveOrphanCleanup(
    private val paths: DataPaths,
    private val referencedIds: () -> Set<Long>,
    private val stillReferenced: (Long) -> Boolean,
    private val storage: JobStorage,
    private val maxPerPass: Int = MAX_PER_PASS,
    private val graceMs: Long = MS_PER_DAY,
    private val pauseMs: Long = PAUSE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val report: (String) -> Unit = ::println,
) {
    /** Sweep at most [maxPerPass] orphaned job IDs now; returns how many IDs were cleaned. */
    fun run(): Int {
        val keep = referencedIds()
        if (keep.isEmpty()) return 0
        val minId = keep.min()
        val maxId = keep.max()
        val cutoff = clock() - graceMs
        val candidates = sortedSetOf<Long>()
        val roots = listOfNotNull(
            paths.dataDir.resolve("nomad/artifacts"),
            paths.artifactArchive,
            paths.jobsArchive,
        )
        for (root in roots) {
            if (VolumeProbes.mountPointOf(root, paths.volumesRoot)?.let(VolumeProbes::isMounted) == false) continue
            if (!Files.isDirectory(root)) continue
            runCatching {
                Files.newDirectoryStream(root).use { stream ->
                    for (entry in stream) {
                        val name = entry.fileName.toString()
                        val id = name.toLongOrNull()?.takeIf { name.all(Char::isDigit) } ?: continue
                        if (id in keep || id >= maxId) continue
                        if (id >= minId) {
                            val mtime = runCatching { Files.getLastModifiedTime(entry, NOFOLLOW_LINKS).toMillis() }.getOrNull() ?: continue
                            if (mtime >= cutoff) continue
                        }
                        candidates += id
                    }
                }
            }.onFailure { report("archive orphan cleanup: could not scan $root: ${it.message}") }
        }
        var cleaned = 0
        for (id in candidates.take(maxPerPass)) {
            if (Thread.currentThread().isInterrupted) break
            val started = System.nanoTime()
            val removed = runCatching { storage.deleteOrphanedFiles(id, stillReferenced, report) }
                .onFailure { report("archive orphan cleanup: job $id failed: ${it.message}") }
                .getOrDefault(false)
            if (removed) cleaned++
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            val sleepMs = minOf(500L, maxOf(pauseMs, elapsedMs))
            if (sleepMs > 0) Thread.sleep(sleepMs)
        }
        if (cleaned > 0) report("archive orphan cleanup: removed files for $cleaned orphaned job${if (cleaned == 1) "" else "s"}")
        return cleaned
    }

    /** Run [run] periodically on a daemon thread, starting after an initial delay. */
    fun start() {
        Executors.newSingleThreadScheduledExecutor { Thread(it, "archive-orphan-cleanup").apply { isDaemon = true } }
            .scheduleWithFixedDelay({ runCatching { run() }.onFailure { report("archive orphan cleanup: ${it.message}") } }, 5, INTERVAL_MIN, TimeUnit.MINUTES)
    }

    internal companion object {
        const val INTERVAL_MIN = 60L
        const val MAX_PER_PASS = 25
        const val PAUSE_MS = 100L
    }
}
