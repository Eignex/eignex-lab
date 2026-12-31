package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.*

/** Either a loose regular file on disk or a verified slice inside an archived tar pack. */
sealed interface ArtifactBlob {
    val size: Long
    fun open(): InputStream
    fun readTail(maxBytes: Long): String

    data class Loose(val file: Path, override val size: Long) : ArtifactBlob {
        override fun open(): InputStream = Files.newInputStream(file)
        override fun readTail(maxBytes: Long): String = readFileTail(file, maxBytes)
    }

    class Packed internal constructor(private val tar: Path, private val entry: ArtifactPack.Entry) : ArtifactBlob {
        override val size: Long get() = entry.bytes
        override fun open(): InputStream = ArtifactPack.open(tar, entry)
        override fun readTail(maxBytes: Long): String = ArtifactPack.readTail(tar, entry, maxBytes)
    }
}

private fun readFileTail(file: Path, maxBytes: Long): String = RandomAccessFile(file.toFile(), "r").use { raf ->
    val end = raf.length()
    val start = maxOf(0L, end - maxBytes.coerceAtLeast(0L))
    raf.seek(start)
    val buffer = ByteArray((end - start).toInt())
    var read = 0
    while (read < buffer.size) {
        val count = raf.read(buffer, read, buffer.size - read)
        if (count < 0) break
        read += count
    }
    String(buffer, 0, read)
}

interface ArtifactStore {
    fun put(job: Long, sha: String, bytes: Long, offset: Long, input: InputStream): Long
    fun offset(job: Long, sha: String): Long
    fun file(job: Long, sha: String): Path
    fun readFile(job: Long, sha: String): Path = file(job, sha)
    fun blob(job: Long, sha: String): ArtifactBlob = file(job, sha).let { ArtifactBlob.Loose(it, Files.size(it)) }
    fun contains(job: Long, sha: String): Boolean = runCatching { size(job, sha) }.isSuccess
    fun open(job: Long, sha: String, verify: Boolean = true): InputStream = Files.newInputStream(if (verify) file(job, sha) else readFile(job, sha))
    fun size(job: Long, sha: String): Long = Files.size(readFile(job, sha))
    /** Best-effort listing metadata, never a payload verification or admission authority. */
    fun sizes(job: Long, hashes: Set<String>): Map<String, Long> = hashes.mapNotNull { sha ->
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        try { sha to size(job, sha) }
        catch (failure: InterruptedException) { throw failure }
        catch (_: Exception) { null }
    }.toMap()
    fun verify(job: Long, sha: String) { open(job, sha).use { } }
    /**
     * Best-effort copy-on-write clone of an already-verified local loose blob to [destination] (which must not exist).
     * Returns true only when the bytes were cloned directly on the same filesystem without blocking on journal drain or
     * network fetches; callers fall back to streaming from [open].
     */
    fun cloneVerified(job: Long, sha: String, destination: Path): Boolean = false
    /** Optional reuse of immutable, checksum-verified preparation archives across jobs. */
    fun reuse(job: Long, sha: String): Long? = null
    fun remember(job: Long, sha: String) { }
    /** Whether [sha] is held only by the regional build store, which readers here would have to fetch it from. */
    fun regional(job: Long, sha: String): Boolean = false
    /**
     * The size of result blob [sha] in the regional result store ([com.eignex.lab.execution.ResultBlobs]), null when it is
     * not there. Throws [RegionalResultRefused] when there is no such store, and an IOException when it cannot be reached.
     */
    fun regionalResult(sha: String): Long? = throw RegionalResultRefused("no regional result store")
    /** Return only after all writes in [publish] are durable; providers may share one waited barrier. */
    fun publishBatch(job: Long, publish: () -> Unit) { publish() }
    /** Complete bounded sources; the default retains ordinary confirmed-offset resumable semantics.
     * A provider may replace only unpublished partial state, under its normal per-SHA writer lock.
     * Existing complete content still needs verification and the enclosing publication barrier.
     * Stores wrapping writes must apply the same write checks to this method. */
    fun putComplete(job: Long, blobs: List<ResultBlob>, source: (ResultBlob) -> InputStream) {
        validateResultBlobs(blobs)
        require(blobs.sumOf { it.bytes } <= INLINE_BYTES)
        for (blob in blobs) {
            val confirmed = offset(job, blob.sha)
            require(confirmed in 0..blob.bytes) { "external artifact size changed" }
            val written = if (confirmed == blob.bytes) put(job, blob.sha, blob.bytes, confirmed, InputStream.nullInputStream())
            else source(blob).use { input ->
                input.skipNBytes(confirmed)
                put(job, blob.sha, blob.bytes, confirmed, input)
            }
            check(written == blob.bytes) { "incomplete artifact source" }
        }
    }
    fun putAll(job: Long, blobs: Map<String, ByteArray>) {
        for ((sha, bytes) in blobs) put(job, sha, bytes.size.toLong(), 0, bytes.inputStream())
    }
}

/** Job-scoped CAS. Interrupted uploads resume at a confirmed offset; corrupt content is never published. */
class LocalArtifactStore(private val root: Path, private val maxBytes: Long = 32L * 1024 * 1024 * 1024,
                         private val writable: () -> Boolean = { true }) : ArtifactStore {
    private val reuseIndex = ArtifactReuseIndex(root)
    private val publishingJob = ThreadLocal<Long>()
    private val publishingProofs = ThreadLocal<LinkedHashMap<Pair<Path, String>, TreeVerification.FileMetadata>>()
    private var verification = ArtifactFileVerification()
    private val packIndexes = object : LinkedHashMap<Long, CachedPack>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, CachedPack>): Boolean = size > 64
    }
    private val verifiedPacked = object : LinkedHashMap<PackedKey, TreeVerification.FileMetadata>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PackedKey, TreeVerification.FileMetadata>): Boolean = size > 4096
    }

    private data class CachedPack(val indexMeta: TreeVerification.FileMetadata, val tarMeta: TreeVerification.FileMetadata, val loaded: ArtifactPack.Loaded)
    private data class PackedKey(val tar: Path, val offset: Long, val bytes: Long, val sliceBytes: Long, val gzip: Boolean, val sha: String)

    internal constructor(root: Path, verification: ArtifactFileVerification) : this(root) { this.verification = verification }
    private fun directory(job: Long): Path { require(job > 0); return root.resolve(job.toString()) }
    private fun path(job: Long, sha: String): Path { require(SHA256.matches(sha)); return directory(job).resolve(sha) }

    private fun loadPack(job: Long): ArtifactPack.Loaded? {
        val dir = directory(job)
        val indexPath = dir.resolve(ArtifactPack.INDEX_NAME)
        val tarPath = dir.resolve(ArtifactPack.TAR_NAME)
        if (!Files.isRegularFile(indexPath, NOFOLLOW_LINKS) || !Files.isRegularFile(tarPath, NOFOLLOW_LINKS)) return null
        val indexMeta = verification.capture(indexPath)
        val tarMeta = verification.capture(tarPath)
        if (indexMeta != null && tarMeta != null) {
            synchronized(packIndexes) {
                packIndexes[job]?.takeIf { it.indexMeta == indexMeta && it.tarMeta == tarMeta }?.let { return it.loaded }
            }
        }
        val loaded = ArtifactPack.load(dir) ?: return null
        val afterIndex = verification.capture(indexPath)
        val afterTar = verification.capture(tarPath)
        if (indexMeta != null && tarMeta != null && afterIndex == indexMeta && afterTar == tarMeta) {
            synchronized(packIndexes) { packIndexes[job] = CachedPack(indexMeta, tarMeta, loaded) }
        }
        return loaded
    }

    private fun packedEntry(job: Long, sha: String): Pair<Path, ArtifactPack.Entry>? {
        require(SHA256.matches(sha))
        val loaded = loadPack(job) ?: return null
        val entry = loaded.index.entries[sha] ?: return null
        return loaded.tar to entry
    }

    private fun verifyPacked(tar: Path, entry: ArtifactPack.Entry, sha: String) {
        val before = verification.capture(tar)
        if (before == null) {
            ArtifactPack.verify(tar, entry, sha)
            return
        }
        val key = PackedKey(tar.toAbsolutePath().normalize(), entry.offset, entry.bytes, entry.sliceBytes, entry.gzip, sha)
        if (synchronized(verifiedPacked) { verifiedPacked[key] == before }) return
        synchronized(verifiedPacked) { verifiedPacked.remove(key) }
        ArtifactPack.verify(tar, entry, sha)
        val after = verification.capture(tar)
        require(after == null || before == after) { "artifact changed during verification" }
        if (after == before) synchronized(verifiedPacked) { verifiedPacked[key] = before }
    }

    override fun readFile(job: Long, sha: String): Path = path(job, sha).also { require(Files.isRegularFile(it, NOFOLLOW_LINKS)) }
    override fun file(job: Long, sha: String): Path = readFile(job, sha).also {
        verification.verify(it, sha)
    }
    override fun contains(job: Long, sha: String): Boolean {
        val loose = path(job, sha)
        if (Files.isRegularFile(loose, NOFOLLOW_LINKS)) return true
        return packedEntry(job, sha) != null
    }
    override fun size(job: Long, sha: String): Long {
        val loose = path(job, sha)
        if (Files.isRegularFile(loose, NOFOLLOW_LINKS)) return Files.size(loose)
        return requireNotNull(packedEntry(job, sha)) { "artifact missing: $job/$sha" }.second.bytes
    }
    override fun open(job: Long, sha: String, verify: Boolean): InputStream {
        val loose = path(job, sha)
        if (Files.isRegularFile(loose, NOFOLLOW_LINKS)) return Files.newInputStream(if (verify) file(job, sha) else loose)
        val (tar, entry) = requireNotNull(packedEntry(job, sha)) { "artifact missing: $job/$sha" }
        if (verify) verifyPacked(tar, entry, sha)
        return ArtifactPack.open(tar, entry)
    }
    override fun verify(job: Long, sha: String) {
        val loose = path(job, sha)
        if (Files.isRegularFile(loose, NOFOLLOW_LINKS)) { file(job, sha); return }
        val (tar, entry) = requireNotNull(packedEntry(job, sha)) { "artifact missing: $job/$sha" }
        verifyPacked(tar, entry, sha)
    }
    override fun cloneVerified(job: Long, sha: String, destination: Path): Boolean {
        val loose = path(job, sha)
        if (!Files.isRegularFile(loose, NOFOLLOW_LINKS)) return false
        val verified = file(job, sha)
        return runCatching { MacClones.copy(verified, destination) {} }.getOrDefault(false)
    }
    override fun blob(job: Long, sha: String): ArtifactBlob {
        val loose = path(job, sha)
        if (Files.isRegularFile(loose, NOFOLLOW_LINKS)) {
            val verified = file(job, sha)
            return ArtifactBlob.Loose(verified, Files.size(verified))
        }
        val (tar, entry) = requireNotNull(packedEntry(job, sha)) { "artifact missing: $job/$sha" }
        verifyPacked(tar, entry, sha)
        return ArtifactBlob.Packed(tar, entry)
    }
    override fun sizes(job: Long, hashes: Set<String>): Map<String, Long> = sizes(job, hashes, MacDirectoryEntries::read)

    internal fun sizes(job: Long, hashes: Set<String>, entries: (Path, () -> Unit) -> List<MacDirectoryEntries.Entry>?): Map<String, Long> {
        if (hashes.isEmpty()) return emptyMap()
        val found = HashMap<String, Long>(hashes.size)
        val bulk = entries(directory(job)) { if (Thread.currentThread().isInterrupted) throw InterruptedException() }
        if (bulk != null) {
            for (entry in bulk) if (entry.regular && entry.name in hashes) found[entry.name] = entry.bytes
        } else {
            for (sha in hashes) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val loose = path(job, sha)
                if (Files.isRegularFile(loose, NOFOLLOW_LINKS)) runCatching { Files.size(loose) }.getOrNull()?.let { found[sha] = it }
            }
        }
        if (found.size < hashes.size) {
            val pack = runCatching { loadPack(job) }.getOrNull()?.index?.entries
            if (pack != null) {
                for (sha in hashes) if (sha !in found) pack[sha]?.let { found[sha] = it.bytes }
            }
        }
        return found
    }
    override fun offset(job: Long, sha: String): Long = path(job, sha).let { full ->
        when {
            Files.isRegularFile(full) -> Files.size(full)
            else -> packedEntry(job, sha)?.second?.bytes
                ?: full.resolveSibling("$sha.partial").let { if (Files.exists(it)) Files.size(it) else 0 }
        }
    }
    override fun publishBatch(job: Long, publish: () -> Unit) {
        if (!MacVolumeSync.supported) { publish(); return }
        publishBatch(job, { MacVolumeSync.flush(it) {} }, publish)
    }

    /** Injection keeps failure/recovery tests independent of the host filesystem's barrier implementation. */
    internal fun publishBatch(job: Long, flush: (Path) -> Unit, publish: () -> Unit) {
        val target = directory(job)
        check(writable()) { "artifact storage temporarily unavailable" }
        val prior = publishingJob.get()
        val priorProofs = publishingProofs.get()
        val proofs = LinkedHashMap<Pair<Path, String>, TreeVerification.FileMetadata>()
        publishingJob.set(job)
        publishingProofs.set(proofs)
        try {
            publish()
            // Both data and renamed directory entries must reach the volume before journal reclamation.
            if (Files.isDirectory(target)) flush(target)
            proofs.forEach { (key, stamp) -> verification.published(key.first, key.second, stamp) }
        } finally {
            if (prior == null) publishingJob.remove() else publishingJob.set(prior)
            if (priorProofs == null) publishingProofs.remove() else publishingProofs.set(priorProofs)
        }
    }

    private fun flushPublished(full: Path) {
        FileChannel.open(full, READ).use { it.force(true) }
        FileChannel.open(full.parent, READ).use { it.force(true) }
    }
    override fun reuse(job: Long, sha: String): Long? {
        val full = path(job, sha)
        if (Files.isRegularFile(full)) { flushPublished(full); return Files.size(full) }
        check(writable()) { "artifact storage temporarily unavailable" }
        Files.createDirectories(full.parent)
        withPathLock(full) { monitor ->
            withFileLock(full.resolveSibling("$sha.lock"), monitor) {
                if (Files.isRegularFile(full)) { flushPublished(full); return Files.size(full) }
                val source = try { reuseIndex.find(sha) } catch (_: java.io.IOException) { null } ?: return null
                try {
                    // Check filesystem compatibility before reading/hashing: archived sources on another volume cannot
                    // be hard-linked (EXDEV), so reading hundreds of MiB from a spinning archive disk would be wasted.
                    if (!Files.isRegularFile(source) || Files.getFileStore(source) != Files.getFileStore(full.parent)) {
                        try { reuseIndex.forget(sha) } catch (_: java.io.IOException) {}
                        return null
                    }
                    // Index entries are hints, never proof. Check the immutable bytes before sharing their inode.
                    if (Files.size(source) > maxBytes) return null
                    if (hashFile(source) != sha) { reuseIndex.forget(sha); return null }
                    Files.createLink(full, source)
                } catch (_: java.io.IOException) { return null } // Deleted source or unsupported hard links: ordinary upload.
                Files.deleteIfExists(full.resolveSibling("$sha.partial"))
                // Another publisher may still be within its volume batch; a shared inode must be durable now.
                flushPublished(full)
                remember(job, sha)
                return Files.size(full)
            }
        }
    }
    override fun remember(job: Long, sha: String) {
        if (Files.isRegularFile(path(job, sha))) {
            try { reuseIndex.remember(job, sha) } catch (_: java.io.IOException) { /* A disposable hint must not reject accepted bytes. */ }
        }
    }
    override fun put(job: Long, sha: String, bytes: Long, offset: Long, input: InputStream): Long {
        check(writable()) { "artifact storage temporarily unavailable" }
        return write(job, sha, bytes, offset, input)
    }
    override fun putAll(job: Long, blobs: Map<String, ByteArray>) {
        // One fresh mount/space check covers this bounded small-output operation, as with a single upload chunk.
        require(blobs.size <= INLINE_FILES && blobs.values.sumOf { it.size.toLong() } <= INLINE_BYTES)
        check(writable()) { "artifact storage temporarily unavailable" }
        if (blobs.isEmpty()) return
        for ((sha, bytes) in blobs) {
            require(SHA256.matches(sha))
            require(bytes.size.toLong() in 0..maxBytes) { "artifact size or offset limit exceeded" }
        }
        // A batch shares one job directory. Do not repeatedly walk its ancestors, or recreate it if a
        // removal/unmount occurs after this check: a failed batch retains its journal-owned inputs.
        Files.createDirectories(directory(job))
        for ((sha, bytes) in blobs) write(job, sha, bytes.size.toLong(), 0, bytes.inputStream(), createParent = false)
    }
    override fun putComplete(job: Long, blobs: List<ResultBlob>, source: (ResultBlob) -> InputStream) {
        validateResultBlobs(blobs)
        require(blobs.sumOf { it.bytes } <= INLINE_BYTES)
        for (blob in blobs) require(blob.bytes <= maxBytes) { "artifact size or offset limit exceeded" }
        check(writable()) { "artifact storage temporarily unavailable" }
        // This is the same bounded parent/volume guard as putAll. Never recreate a removed batch parent.
        Files.createDirectories(directory(job))
        for (blob in blobs) {
            val written = write(job, blob.sha, blob.bytes, 0, InputStream.nullInputStream(), createParent = false) { source(blob) }
            check(written == blob.bytes) { "incomplete artifact source" }
        }
    }
    private fun write(job: Long, sha: String, bytes: Long, offset: Long, input: InputStream,
                      createParent: Boolean = true, completeSource: (() -> InputStream)? = null): Long {
        require(bytes in 0..maxBytes && offset in 0..bytes) { "artifact size or offset limit exceeded" }
        val full = path(job, sha)
        if (createParent) Files.createDirectories(full.parent)
        withPathLock(full) { monitor ->
            withFileLock(full.resolveSibling("$sha.lock"), monitor) {
                val force = publishingJob.get() != job
                if (Files.exists(full)) {
                    require(Files.size(file(job, sha)) == bytes)
                    // A concurrent batch can expose complete bytes before its final barrier.
                    if (force) flushPublished(full)
                    return bytes
                }
                packedEntry(job, sha)?.let { (tar, entry) ->
                    require(entry.bytes == bytes) { "packed artifact size mismatch" }
                    verifyPacked(tar, entry, sha)
                    return bytes
                }
                val partial = full.resolveSibling("$sha.partial")
                val current = if (completeSource != null) 0 else if (Files.exists(partial)) Files.size(partial) else 0
                require(offset == current) { "upload offset changed" }
                // Open only after the locked complete-file check. A failed source leaves prior partial state intact.
                val contents = completeSource?.invoke() ?: input
                try {
                // A complete upload already passes every byte through this process. Verify that stream before
                // publication instead of reading the newly written external file a second time. Resumed uploads
                // still hash the complete on-disk prefix and suffix, including state from an earlier process.
                val streamed = if (current == 0L) java.security.MessageDigest.getInstance("SHA-256") else null
                try {
                    val output = if (completeSource == null) Files.newOutputStream(partial, CREATE, APPEND)
                        else Files.newOutputStream(partial, CREATE, TRUNCATE_EXISTING, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    output.use { output ->
                        val buffer = ByteArray(64 * 1024); var total = current
                        while (true) { val n = contents.read(buffer); if (n < 0) break; total += n; require(total <= bytes) { "artifact exceeds declared size" }; output.write(buffer, 0, n); streamed?.update(buffer, 0, n) }
                    }
                } catch (e: IllegalArgumentException) { Files.deleteIfExists(partial); throw e }
                if (Files.size(partial) == bytes) {
                    // This private partial has one trusted writer under the existing per-SHA OS lock. A fresh
                    // checksum covers bytes passed through that writer; a resumed checksum also rereads its prefix.
                    // Metadata is a hint only: it cannot replace either checksum or the publication barriers.
                    val before = if (bytes >= ArtifactFileVerification.MIN_PUBLICATION_BYTES) verification.capture(partial) else null
                    if ((streamed?.digest()?.hex() ?: hashFile(partial)) != sha) { Files.delete(partial); error("artifact checksum mismatch") }
                    val verified = before?.takeIf { verification.capture(partial) == it }
                    if (force) FileChannel.open(partial, WRITE).use { it.force(true) }
                    Files.move(partial, full, ATOMIC_MOVE)
                    if (force) FileChannel.open(full.parent, READ).use { it.force(true) }
                    val published = verification.renamed(full, verified)
                    if (force) verification.published(full, sha, published)
                    else if (published != null) publishingProofs.get()?.let { proofs ->
                        proofs[full to sha] = published
                        // Hints remain bounded even for a publisher containing many tiny blobs.
                        while (proofs.size > 1024) proofs.remove(proofs.keys.first())
                    }
                    // The verified complete write is already published; do not stat it again to rediscover its size.
                    return bytes
                }
                return offset(job, sha)
                } finally { if (completeSource != null) contents.close() }
            }
        }
    }
}
