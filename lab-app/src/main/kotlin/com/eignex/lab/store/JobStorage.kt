package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/** Serialize maintenance and retry across the API, runner and coordinator without holding SQLite during bulk I/O. */
class JobStorage(private val paths: DataPaths, private val store: Store) {
    private fun <T> locked(id: Long, action: () -> T): T {
        val locks = Files.createDirectories(paths.dataDir.resolve("job-storage-locks"))
        // Keep the lock files bounded without ever unlinking a lock another process may hold.
        // Use a dedicated ref-counted path monitor so bulk archive I/O never stalls unrelated artifact writes.
        val lock = locks.resolve("${id % 1024}.lock")
        return withPathLock(lock) { monitor -> withFileLock(lock, monitor, block = action) }
    }

    /** Runs [action] under [id]'s per-job storage lock without requiring a fixed ended timestamp. */
    internal fun <T> withLock(id: Long, action: () -> T): T = locked(id, action)

    /** The candidate list may predate a retry or even a second completion. */
    internal fun <T> ifEnded(id: Long, finished: Long, action: () -> T): T? = locked(id) {
        if (store.endedAt(id) == finished) action() else null
    }

    /**
     * Remove every hot and archived directory, symlink, and worktree belonging to deleted job [id], serialized with
     * archivers and retries. The hot artifact symlink goes before its archived target so readers never see a dangling
     * link. Archive deletions are paced gently so spinning volumes stay responsive to probes and active jobs.
     */
    internal fun deleteFiles(id: Long, gentle: Boolean = true, log: (String) -> Unit = { System.err.println("job delete: $it") }) = locked(id) {
        removeJobFiles(id, gentle, log)
    }

    /**
     * Atomically delete ended job [id] from the database and remove its hot/archived files under the job's storage
     * lock, serialized with retries and archivers.
     */
    internal fun delete(id: Long, respectHolds: Boolean = false, gentle: Boolean = true,
                        log: (String) -> Unit = { System.err.println("job delete: $it") }): Boolean = locked(id) {
        if (!store.deleteJob(id, respectHolds = respectHolds)) return@locked false
        removeJobFiles(id, gentle, log)
        true
    }

    /** Remove orphaned files for [id] only if [stillReferenced] remains false once its storage lock is held. */
    internal fun deleteOrphanedFiles(id: Long, stillReferenced: (Long) -> Boolean, log: (String) -> Unit = { System.err.println("archive orphan cleanup: $it") }): Boolean = locked(id) {
        if (stillReferenced(id)) return@locked false
        removeJobFiles(id, gentle = true, log = log)
        true
    }

    private fun removeJobFiles(id: Long, gentle: Boolean, log: (String) -> Unit) {
        val name = id.toString()
        fun remove(path: Path, archive: Boolean) {
            try {
                if (!Files.exists(path, NOFOLLOW_LINKS)) return
                if (archive && gentle) deleteTreeGentle(path, ignoreMissing = true)
                else deleteTree(path, ignoreMissing = true)
            } catch (failure: Exception) {
                log("job $id could not remove $path: ${failure.javaClass.simpleName}: ${failure.message}")
            }
        }
        // Remove hot links/directories first so no reader resolves through a symlink whose archive target is gone.
        val hotArtifacts = paths.dataDir.resolve("nomad/artifacts")
        remove(hotArtifacts.resolve(name), archive = false)
        remove(hotArtifacts.resolve(".archive-link-$name"), archive = false)
        paths.artifactArchive?.takeIf { Files.isDirectory(it) }?.let { remove(it.resolve(name), archive = true) }
        remove(paths.jobsDir.resolve(name), archive = false)
        remove(paths.jobsDir.resolve(".archived-$name"), archive = false)
        paths.jobsArchive?.takeIf { Files.isDirectory(it) }?.let { remove(it.resolve(name), archive = true) }
        val workParent = paths.dataDir.resolve("work")
        if (Files.isDirectory(workParent)) {
            workParent.toFile().listFiles { f -> f.name == name || f.name.startsWith("$name@") }.orEmpty()
                .forEach { remove(it.toPath(), archive = false) }
        }
    }

    /** Publish complete hot copies before the database makes the job runnable. */
    internal fun retry(id: Long, placement: ((Job) -> HostPlacement)? = null): Boolean = locked(id) {
        val job = store.jobsByIds(listOf(id)).singleOrNull() ?: return@locked false
        if (job.backend != Backend.NOMAD || job.status !in setOf(Status.FAILED, Status.CANCELLED)) return@locked false
        checkVolume(VolumeProbes.JOB_FILES, paths.jobsDir)
        val hotJobDir = paths.jobsDir.resolve("$id")
        val retiredJobDir = paths.jobsDir.resolve(".archived-$id")
        val needsJobsArchive = paths.jobsArchive != null &&
            (!Files.isDirectory(hotJobDir, NOFOLLOW_LINKS) || Files.isDirectory(retiredJobDir, NOFOLLOW_LINKS))
        val artifacts = paths.dataDir.resolve("nomad/artifacts")
        val blobs = artifacts.resolve("$id")
        val retiredBlobs = artifacts.resolve(".archive-link-$id")
        val needsArtifactArchive = paths.artifactArchive != null &&
            (Files.isSymbolicLink(blobs) || Files.isDirectory(retiredBlobs, NOFOLLOW_LINKS))
        if (needsJobsArchive) checkVolume("job archive", checkNotNull(paths.jobsArchive), archive = true)
        if (needsArtifactArchive) checkVolume("artifact archive", checkNotNull(paths.artifactArchive), archive = true)
        // An admitted job already has a frozen recipe. Only resolve a new host before first admission.
        val host = if (placement != null && !job.planned && !store.executionRead { store.execution.started(it, id) })
            placement(job) else null
        val hot = Files.createDirectories(paths.jobsDir)
        val directory = hot.resolve("$id")
        if (needsJobsArchive) {
            val archive = checkNotNull(paths.jobsArchive)
            JobDirArchiver(hot, archive, store::ended).finishRetirement(id)
            val source = archive.resolve("$id")
            if (!Files.exists(directory, NOFOLLOW_LINKS) && Files.isDirectory(source, NOFOLLOW_LINKS)) {
                restore(source, directory)
                // Future archive passes must not merge a stale trim marker or old projections.
                deleteTree(source)
            }
        }
        if (needsArtifactArchive) {
            val archive = checkNotNull(paths.artifactArchive)
            ArtifactArchiver(artifacts, archive, store::ended, { false }).finishRetirement(id)
        }
        if (Files.isSymbolicLink(blobs)) restore(blobs.toRealPath(), blobs)
        val marker = directory.resolve(JobFileNames.TRIMMED)
        if (Files.exists(marker)) {
            // Record the boundary before removing the marker, even if a crash delays the actual retry.
            store.execution.markTrimmed(id)
            Files.delete(marker)
        }
        store.retry(id, host)
    }

    private fun checkVolume(label: String, directory: Path, archive: Boolean = false) {
        VolumeProbes.problem(label, directory, paths.volumesRoot, paths.volumeAccess, archive = archive)?.let { throw IOException(it) }
    }

    private fun restore(source: Path, destination: Path) {
        val staged = Files.createTempDirectory(destination.parent, ".restore-${destination.fileName}-")
        try {
            copyTreePortably(source, staged) { if (Thread.currentThread().isInterrupted) throw InterruptedException() }
            when {
                !Files.isSymbolicLink(destination) -> Files.move(staged, destination, ATOMIC_MOVE)
                MacRenameSwap.supported -> MacRenameSwap.swap(staged, destination)
                else -> {
                    // Only macOS currently archives artifacts. Also support reading such a store on other hosts.
                    val link = Files.readSymbolicLink(destination)
                    Files.delete(destination)
                    try { Files.move(staged, destination, ATOMIC_MOVE) }
                    catch (failure: Exception) {
                        Files.createSymbolicLink(destination, link)
                        throw failure
                    }
                }
            }
            if (MacVolumeSync.supported) MacVolumeSync.flush(destination) {}
        } finally { deleteTree(staged, ignoreMissing = true) }
    }
}
