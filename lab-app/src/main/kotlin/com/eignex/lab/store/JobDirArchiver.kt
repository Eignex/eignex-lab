package com.eignex.lab.store

import com.eignex.lab.domain.JobFileNames
import com.eignex.lab.util.*

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * Moves ended jobs' directories from [hot] (the internal SSD, `LAB_JOBS`) to [archive] (the spinning volume,
 * `LAB_JOBS_ARCHIVE`), so active jobs write only to the fast volume and the archive only receives finished jobs, in bulk.
 *
 * A job's directory is resolved hot first, archived otherwise ([com.eignex.lab.domain.DataPaths.jobDir]), so there is no
 * link and no gap: the tree is copied to `archive/<job>` while readers keep using the hot copy, then the hot directory is
 * renamed out of the way in one step, after which every reader resolves the archive copy. Files a late writer added to
 * the renamed directory are carried over before it is removed. A failure leaves the hot copy in place; the next pass
 * resumes, skipping archive files whose size and modification time already match without re-reading the archive volume.
 */
class JobDirArchiver(
    private val hot: Path,
    private val archive: Path,
    private val ended: () -> List<Pair<Long, Long>>,
    private val graceMs: Long = 60 * 60_000L,
    /** Whether the hot volume is short of space: ended jobs then leave it at once instead of after [graceMs]. */
    private val urgent: () -> Boolean = { false },
    private val flush: (Path) -> Unit = { if (MacVolumeSync.supported) MacVolumeSync.flush(it) {} },
    private val clock: () -> Long = ::now,
    private val storage: JobStorage? = null,
    private val log: (String) -> Unit = { System.err.println("job archive: $it") },
) {
    private data class FileStamp(val size: Long, val mtime: FileTime, val ctime: Any?, val fileKey: Any?, val sha256: String?)

    /** Archives eligible jobs, oldest first, at most [limit] per pass. Returns the jobs archived. */
    fun pass(limit: Int = 8): List<Long> {
        require(Files.isDirectory(archive)) { "job archive volume unavailable: $archive" }
        val at = clock()
        val grace = if (urgent()) 0L else graceMs
        val candidates = ended().filter { (_, finished) -> at - finished >= grace }.sortedBy { it.second }
            .filter { (job, _) -> (Files.isDirectory(hot.resolve(job.toString()), NOFOLLOW_LINKS) ||
                Files.isDirectory(hot.resolve(".archived-$job"), NOFOLLOW_LINKS)) }
        val archived = mutableListOf<Long>()
        for ((job, finished) in candidates) {
            if (archived.size >= limit || Thread.currentThread().isInterrupted) break
            try {
                fun move() { archiveJob(job); archived += job }
                if (storage == null) move() else storage.ifEnded(job, finished, ::move)
            } catch (failure: Exception) { log("job $job kept on the hot volume: ${failure.javaClass.simpleName}: ${failure.message}") }
        }
        return archived
    }

    internal fun archiveJob(job: Long) {
        val source = hot.resolve(job.toString())
        val retired = hot.resolve(".archived-$job")
        if (Files.isDirectory(retired, NOFOLLOW_LINKS)) {
            finishRetirement(job)
            if (!Files.isDirectory(source, NOFOLLOW_LINKS)) return
        }
        check(Files.isDirectory(source, NOFOLLOW_LINKS)) { "not a hot directory" }
        val target = archive.resolve(job.toString())
        Files.createDirectories(target)
        val verified = HashMap<Path, FileStamp>()
        val passStartedAt = System.currentTimeMillis()
        copyMissing(source, target, verified = verified)
        if (!Files.exists(source.resolve(JobFileNames.TRIMMED))) Files.deleteIfExists(target.resolve(JobFileNames.TRIMMED))
        flush(target)
        // One rename takes the hot directory away: from here on every reader and writer resolves the archive copy.
        Files.move(source, retired, ATOMIC_MOVE)
        finishRetirement(job, recovering = false, verified = verified, copyStartedAt = passStartedAt)
    }

    /** A crash or copy failure after cutover leaves the original tree here. Always flush on recovery,
     * even if a prior attempt finished copying and failed only at the volume barrier. */
    internal fun finishRetirement(job: Long, recovering: Boolean = true) =
        finishRetirement(job, recovering, verified = null, copyStartedAt = System.currentTimeMillis())

    private fun finishRetirement(job: Long, recovering: Boolean, verified: Map<Path, FileStamp>?, copyStartedAt: Long) {
        val retired = hot.resolve(".archived-$job")
        if (!Files.isDirectory(retired, NOFOLLOW_LINKS)) return
        val target = archive.resolve(job.toString())
        check(Files.isDirectory(target, NOFOLLOW_LINKS)) { "archive copy missing for $job" }
        val changed = copyMissing(retired, target, verified = null, alreadyCopied = verified, copyStartedAt = copyStartedAt)
        val removedTrimmed = !Files.exists(retired.resolve(JobFileNames.TRIMMED)) && Files.deleteIfExists(target.resolve(JobFileNames.TRIMMED))
        if (changed > 0 || removedTrimmed || recovering) flush(target)
        deleteTree(retired, ignoreMissing = true)
        log("job $job archived to $target")
    }

    private fun stampOf(path: Path, attrs: BasicFileAttributes, sha256: String? = null): FileStamp {
        val ctime = runCatching { Files.getAttribute(path, "unix:ctime", NOFOLLOW_LINKS) }.getOrNull()
        return FileStamp(attrs.size(), attrs.lastModifiedTime(), ctime, attrs.fileKey(), sha256)
    }

    /**
     * Copies regular files absent from [target] or with changed size/mtime, retaining empty directories. Symbolic links
     * are recreated with the same target, so a job keeps the links to its prepared sources and corpus outside its
     * directory (`nomad/prepared-source/<sha>`, `nomad/prepared-corpus`) that later source checks read. An absolute
     * link into the hot volume, which the move retires, is omitted, and one the archive cannot hold is logged. Lab
     * locks are omitted; sealed snapshot files, including consumer lock files, are retained.
     *
     * When [alreadyCopied] is supplied (the second pass after cutover), unchanged files are skipped purely from hot
     * attributes (or hot-side SHA-256 when written near [copyStartedAt]), avoiding byte-by-byte re-reads from the
     * spinning archive volume. Returns changed entries.
     */
    private fun copyMissing(
        source: Path,
        target: Path,
        verified: MutableMap<Path, FileStamp>?,
        alreadyCopied: Map<Path, FileStamp>? = null,
        copyStartedAt: Long = System.currentTimeMillis(),
    ): Int {
        var copied = 0
        val files = Files.walk(source).use { paths -> paths.sorted().toList() }
        for (entry in files) {
            val relative = source.relativize(entry)
            val destination = target.resolve(relative.toString())
            if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                if (alreadyCopied != null && relative in alreadyCopied) continue
                if (!Files.isDirectory(destination, NOFOLLOW_LINKS)) { Files.createDirectories(destination); copied++ }
                verified?.set(relative, FileStamp(0, FileTime.fromMillis(0), null, null, null))
                continue
            }
            if (Files.isSymbolicLink(entry)) {
                val link = Files.readSymbolicLink(entry)
                if (link.isAbsolute && link.normalize().startsWith(hot.toAbsolutePath().normalize())) continue
                if (alreadyCopied != null && relative in alreadyCopied) continue
                if (Files.isSymbolicLink(destination) && Files.readSymbolicLink(destination) == link) {
                    verified?.set(relative, FileStamp(0, FileTime.fromMillis(0), null, null, null))
                    continue
                }
                try {
                    Files.createDirectories(destination.parent)
                    Files.deleteIfExists(destination)
                    Files.createSymbolicLink(destination, link)
                    verified?.set(relative, FileStamp(0, FileTime.fromMillis(0), null, null, null))
                    copied++
                } catch (failure: Exception) {
                    log("$relative not linked in the archive: ${failure.javaClass.simpleName}: ${failure.message}")
                }
                continue
            }
            val attrs = runCatching { Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull() ?: continue
            if (!attrs.isRegularFile) continue
            val name = entry.fileName.toString()
            val snapshot = relative.startsWith(JobFileNames.PREPARED_TREES) && relative.nameCount > 4 && relative.getName(3).toString() == "tree"
            if (!snapshot && (name.endsWith(".lock") || name.endsWith(".partial") || name.startsWith(".archiving-"))) continue
            if (alreadyCopied != null) {
                val prev = alreadyCopied[relative]
                if (prev != null) {
                    val current = stampOf(entry, attrs)
                    val sameMeta = current.size == prev.size && current.mtime == prev.mtime &&
                        current.ctime == prev.ctime && current.fileKey == prev.fileKey
                    val recent = kotlin.math.abs(copyStartedAt - current.mtime.toMillis()) <= SAME_TICK_WINDOW_MS
                    if (sameMeta && (!recent || (prev.sha256 != null && hashFile(entry) == prev.sha256))) continue
                }
            } else {
                val destAttrs = runCatching { Files.readAttributes(destination, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull()
                if (destAttrs != null && destAttrs.isRegularFile &&
                    destAttrs.size() == attrs.size() &&
                    destAttrs.lastModifiedTime() == attrs.lastModifiedTime()) {
                    val recent = kotlin.math.abs(copyStartedAt - attrs.lastModifiedTime().toMillis()) <= SAME_TICK_WINDOW_MS
                    if (!recent) {
                        val stamp = stampOf(entry, attrs)
                        val after = runCatching { Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
                            .getOrNull()?.let { stampOf(entry, it) }
                        if (after == stamp) verified?.set(relative, stamp)
                    }
                    continue
                }
            }
            Files.createDirectories(destination.parent)
            val beforeCopy = stampOf(entry, attrs)
            val temporary = destination.resolveSibling(".archiving-$name")
            val recent = kotlin.math.abs(copyStartedAt - beforeCopy.mtime.toMillis()) <= SAME_TICK_WINDOW_MS
            val digest = if (recent) {
                val md = java.security.MessageDigest.getInstance("SHA-256")
                Files.newInputStream(entry).use { input ->
                    Files.newOutputStream(temporary).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            md.update(buffer, 0, n)
                            output.write(buffer, 0, n)
                        }
                    }
                }
                try { Files.setLastModifiedTime(temporary, beforeCopy.mtime) } catch (_: Exception) {}
                try { Files.setPosixFilePermissions(temporary, Files.getPosixFilePermissions(entry, NOFOLLOW_LINKS)) } catch (_: Exception) {}
                md.digest().hex()
            } else {
                Files.copy(entry, temporary, REPLACE_EXISTING, COPY_ATTRIBUTES)
                null
            }
            Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING)
            val afterCopy = runCatching { Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
                .getOrNull()?.let { stampOf(entry, it) }
            // Only cache the stamp if the source stayed completely unchanged across the copy; otherwise force pass 2 to recopy.
            if (afterCopy == beforeCopy) {
                verified?.set(relative, beforeCopy.copy(sha256 = digest))
            }
            copied++
        }
        return copied
    }

    private companion object {
        const val SAME_TICK_WINDOW_MS = 2000L
    }
}
