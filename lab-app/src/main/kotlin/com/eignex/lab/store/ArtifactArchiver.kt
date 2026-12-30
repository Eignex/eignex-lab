package com.eignex.lab.store

import com.eignex.lab.domain.SHA256
import com.eignex.lab.util.*

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Moves ended jobs' artifact directories from the hot store [hot] to the archive volume [archive].
 *
 * Active jobs write to [hot] (the internal SSD); an ended job's directory is copied to `archive/<job>`, then exchanged
 * atomically with a symlink to that copy, so readers resolve through the link without a gap. Files that appear in the
 * old directory after the copy (a late retry) are carried over before it is removed. A failure leaves the hot copy in
 * place; the next pass resumes, skipping archive files already complete. */
class ArtifactArchiver(
    private val hot: Path,
    private val archive: Path,
    private val ended: () -> List<Pair<Long, Long>>,
    private val pending: (Long) -> Boolean,
    private val graceMs: Long = 60 * 60_000L,
    /** Whether the hot volume is short of space: ended jobs then leave it at once instead of after [graceMs]. */
    private val urgent: () -> Boolean = { false },
    private val swap: (Path, Path) -> Unit = MacRenameSwap::swap,
    private val flush: (Path) -> Unit = { if (MacVolumeSync.supported) MacVolumeSync.flush(it) {} },
    private val clock: () -> Long = ::now,
    private val storage: JobStorage? = null,
    private val log: (String) -> Unit = { System.err.println("artifact archive: $it") },
) {
    /** Archives eligible jobs, oldest first, at most [limit] per pass. Returns the jobs archived. */
    fun pass(limit: Int = 8): List<Long> {
        require(Files.isDirectory(archive)) { "artifact archive volume unavailable: $archive" }
        val at = clock()
        val grace = if (urgent()) 0L else graceMs
        val candidates = ended().filter { (_, finished) -> at - finished >= grace }.sortedBy { it.second }
            .filter { (job, _) -> (Files.isDirectory(hot.resolve(job.toString()), NOFOLLOW_LINKS) ||
                Files.isDirectory(hot.resolve(".archive-link-$job"), NOFOLLOW_LINKS)) && !pending(job) }
        val archived = mutableListOf<Long>()
        for ((job, finished) in candidates) {
            if (archived.size >= limit || Thread.currentThread().isInterrupted) break
            try {
                fun move() { archiveJob(job); archived += job }
                if (storage == null) move() else storage.ifEnded(job, finished, ::move)
            } catch (failure: Exception) { log("job $job kept on the hot store: ${failure.javaClass.simpleName}: ${failure.message}") }
        }
        return archived
    }

    internal fun archiveJob(job: Long) {
        val source = hot.resolve(job.toString())
        val retired = hot.resolve(".archive-link-$job")
        if (Files.isDirectory(retired, NOFOLLOW_LINKS)) {
            finishRetirement(job)
            if (!Files.isDirectory(source, NOFOLLOW_LINKS)) return
        }
        check(Files.isDirectory(source, NOFOLLOW_LINKS)) { "not a hot directory" }
        // The job-scoped store is flat; anything nested is not ours to move, so leave the job alone.
        Files.list(source).use { entries -> check(entries.noneMatch { Files.isDirectory(it, NOFOLLOW_LINKS) }) { "nested directory in job store" } }
        val target = archive.resolve(job.toString())
        Files.createDirectories(target)
        archiveMissing(source, target, allowPack = true)
        flush(target)
        // Exchange the directory with a link to the archive copy in one step, then retire the old directory.
        Files.deleteIfExists(retired)
        Files.createSymbolicLink(retired, target)
        swap(source, retired)
        check(Files.isSymbolicLink(source) && Files.isDirectory(retired, NOFOLLOW_LINKS)) { "rename swap did not exchange paths" }
        finishRetirement(job, recovering = false)
    }

    /** A crash or copy failure after cutover leaves the original tree here. Always flush on recovery,
     * even if a prior attempt finished copying and failed only at the volume barrier. */
    internal fun finishRetirement(job: Long, recovering: Boolean = true) {
        val retired = hot.resolve(".archive-link-$job")
        if (!Files.isDirectory(retired, NOFOLLOW_LINKS)) return
        val target = archive.resolve(job.toString())
        check(Files.isDirectory(target, NOFOLLOW_LINKS)) { "archive copy missing for $job" }
        if (archiveMissing(retired, target, allowPack = false) > 0 || recovering) flush(target)
        deleteTree(retired, ignoreMissing = true)
        log("job $job archived to $target")
    }

    /**
     * Copies complete blobs absent from [target] (or of a different size); lock and partial files are recreated on
     * demand. When [allowPack] is true and [target] has no pack yet, all missing SHA-256 blobs are streamed
     * sequentially into one POSIX tar (`archive.tar` + `archive.index.json`) to avoid thousands of small random writes
     * on a spinning archive disk. Late post-cutover carry-overs copy as individual loose files beside the pack.
     */
    private fun archiveMissing(source: Path, target: Path, allowPack: Boolean): Int {
        val existingPack = runCatching { ArtifactPack.load(target) }.getOrNull()
        val missing = mutableListOf<Path>()
        Files.list(source).use { entries ->
            for (entry in entries.sorted().toList()) {
                val name = entry.fileName.toString()
                if (name.endsWith(".lock") || name.endsWith(".partial") || name.startsWith(".") || !Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue
                val size = Files.size(entry)
                if (existingPack?.index?.entries?.get(name)?.bytes == size) continue
                val destination = target.resolve(name)
                if (Files.isRegularFile(destination, NOFOLLOW_LINKS) && Files.size(destination) == size) continue
                missing.add(entry)
            }
        }
        if (missing.isEmpty()) return 0
        if (allowPack && existingPack == null && missing.all { SHA256.matches(it.fileName.toString()) }) {
            return ArtifactPack.write(target, missing)
        }
        var copied = 0
        for (entry in missing) {
            val name = entry.fileName.toString()
            val destination = target.resolve(name)
            val temporary = target.resolve(".archiving-$name")
            Files.copy(entry, temporary, REPLACE_EXISTING, COPY_ATTRIBUTES)
            Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING)
            copied++
        }
        return copied
    }
}
