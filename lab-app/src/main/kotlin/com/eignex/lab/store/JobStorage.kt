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
        return withFileLock(locks.resolve("${id % 1024}.lock"), block = action)
    }

    /** The candidate list may predate a retry or even a second completion. */
    internal fun <T> ifEnded(id: Long, finished: Long, action: () -> T): T? = locked(id) {
        if (store.endedAt(id) == finished) action() else null
    }

    /** Publish complete hot copies before the database makes the job runnable. */
    internal fun retry(id: Long, placement: ((Job) -> HostPlacement)? = null): Boolean = locked(id) {
        val job = store.jobsByIds(listOf(id)).singleOrNull() ?: return@locked false
        if (job.backend != Backend.NOMAD || job.status !in setOf(Status.FAILED, Status.CANCELLED)) return@locked false
        checkVolume(VolumeProbes.JOB_FILES, paths.jobsDir)
        paths.jobsArchive?.let { checkVolume("job archive", it) }
        paths.artifactArchive?.let { checkVolume("artifact archive", it) }
        // An admitted job already has a frozen recipe. Only resolve a new host before first admission.
        val host = if (placement != null && !job.planned && !store.executionRead { store.execution.started(it, id) })
            placement(job) else null
        val hot = Files.createDirectories(paths.jobsDir)
        val directory = hot.resolve("$id")
        paths.jobsArchive?.let { archive ->
            JobDirArchiver(hot, archive, store::ended).finishRetirement(id)
            val source = archive.resolve("$id")
            if (!Files.exists(directory, NOFOLLOW_LINKS) && Files.isDirectory(source, NOFOLLOW_LINKS)) {
                restore(source, directory)
                // Future archive passes must not merge a stale trim marker or old projections.
                deleteTree(source)
            }
        }
        val artifacts = paths.dataDir.resolve("nomad/artifacts")
        val blobs = artifacts.resolve("$id")
        paths.artifactArchive?.let { archive ->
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

    private fun checkVolume(label: String, directory: Path) {
        VolumeProbes.problem(label, directory, paths.volumesRoot, paths.volumeAccess)?.let { throw IOException(it) }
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
