package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Small results acknowledge an internal durable copy; external publication proceeds independently. */
class ResultJournal(private val root: Path, private val external: ArtifactStore,
                    private val maxBytes: Long = 128L * 1024 * 1024,
                    private val writable: () -> Boolean = { true }, start: Boolean = true,
                    private val retryClock: () -> Long = ::now,
                    private val syncDirectory: (Path) -> Unit = { FileChannel.open(it, READ).use { channel -> channel.force(true) } },
                    private val forceCompactedFile: (Path) -> Unit = { FileChannel.open(it, WRITE).use { channel -> channel.force(true) } },
                    private val deletePack: (Path) -> Boolean = Files::deleteIfExists,
                    // Nonblocking wakeup only: charge changes may hold the journal monitor.
                    private val solveAdmissionChanged: () -> Unit = {},
                    private val openPublicationPack: (Path) -> ZipFile = { ZipFile(it.toFile()) }) : ArtifactStore, AutoCloseable {
    @Serializable private data class Manifest(val job: Long, val blobs: List<ResultBlob>)
    private enum class Activity { PUBLISHING, COMPACTING }
    private data class Batch(val path: Path, val manifest: Manifest, val charge: Long,
                             var readers: Int = 0, var busy: Boolean = false, var flushed: Boolean = false, var retryAt: Long = 0,
                             var individualRetry: Boolean = false, var durable: Boolean = true, val createdAt: Long = now(), var error: String? = null,
                             var superseded: Boolean = false, var retirement: Retirement? = null, var compactAfter: Long = 0,
                             var activity: Activity? = null)
    private data class Retirement(val remaining: MutableSet<Path>, val saved: Long)
    private data class Compaction(val inputs: List<Batch>, val sources: Map<String, Pair<ResultBlob, Batch>>, val reserved: Long)
    @Serializable enum class Phase { queued, publishing, compacting, backoff, unconfirmedInternal, flushedPinned, flushedCleanup, superseded }
    @Serializable data class SolveAdmission(val held: Boolean, val holdAtBytes: Long, val resumeAtBytes: Long)
    /** Bytes are charged pack bytes; readers includes temporary publication/compaction reservations. */
    @Serializable data class PhaseStatus(val batches: Int = 0, val blobs: Int = 0, val bytes: Long = 0,
                                        val oldestAgeMs: Long = 0, val readers: Int = 0)
    /** Timing fields describe the last successful publishBatch, excluding later internal reclamation.
     * Post-callback completion includes provider bookkeeping, its durability barrier and scheduling;
     * it is not a measurement of an isolated flush syscall. Status collection performs no filesystem IO. */
    @Serializable data class Status(val batches: Int, val bytes: Long, val limit: Long, val lastError: String?,
                                   val oldestAgeMs: Long = 0, val drainErrors: Long = 0, val lastDrainAt: Long? = null,
                                   val compactions: Long = 0, val compactionReclaimedBytes: Long = 0,
                                   val compactionErrors: Long = 0, val lastCompactionError: String? = null,
                                   val lastDrainMs: Long? = null, val lastDrainBlobs: Int = 0,
                                   val phases: Map<Phase, PhaseStatus> = emptyMap(), val oldestPhase: Phase? = null,
                                   val receiving: Int = 0, val receivingReservedBytes: Long = 0,
                                   val lastPublishBatchMs: Long? = null, val lastPublishCallbackMs: Long? = null,
                                   val lastPostCallbackCompletionMs: Long? = null, val solveAdmission: SolveAdmission? = null)
    private val monitor = Any()
    private val batches = linkedMapOf<Path, Batch>()
    private val index = mutableMapOf<Pair<Long, String>, Batch>()
    private val pendingCompactions = linkedMapOf<Path, Pair<Batch, List<Batch>>>()
    private val solveHoldAt = maxBytes - maxBytes / 4
    private val solveResumeAt = maxBytes / 2
    @Volatile private var solveHeld = true // Fail closed until recovery has completed.
    private var used = 8192L // Directory and owner-lock allowance, plus rounded blocks charged for each pack.
        set(value) {
            field = value
            val held = if (solveHeld) value > solveResumeAt else value >= solveHoldAt
            if (held != solveHeld) {
                solveHeld = held
                // A disposable wakeup cannot interrupt accounting, indexing or durability barriers.
                try { solveAdmissionChanged() } catch (_: Exception) { }
            }
        }

    /** Admission hint only, read without filesystem IO or taking the journal monitor/SQLite lock together.
     * Owned captures can exceed the headroom; the journal's unchanged reservation checks remain authoritative. */
    fun allowsNewSolve(): Boolean = !closed && !solveHeld
    /** Whether any of [job]'s accepted results still await publication to the external store. */
    fun pending(job: Long): Boolean = synchronized(monitor) { index.keys.any { it.first == job } }
    private var receiving = 0
    @Volatile private var closed = false
    @Volatile private var lastError: String? = null
    @Volatile private var loggedError: String? = null
    private var drainErrors = 0L
    private var lastDrainAt: Long? = null
    private var lastDrainMs: Long? = null
    private var lastDrainBlobs = 0
    private var lastPublishBatchMs: Long? = null
    private var lastPublishCallbackMs: Long? = null
    private var lastPostCallbackCompletionMs: Long? = null
    private var compactions = 0L
    private var compactionReclaimedBytes = 0L
    private var compactionErrors = 0L
    private var lastCompactionError: String? = null
    private val channel: FileChannel
    private val ownership: java.nio.channels.FileLock
    private val workers = Executors.newScheduledThreadPool(2) { action -> Thread(action, "result-journal-drain").apply { isDaemon = true } }
    private val maintenance = Executors.newSingleThreadScheduledExecutor { action -> Thread(action, "result-journal-compaction").apply { isDaemon = true } }

    init {
        require(maxBytes >= 8192)
        require(Files.isDirectory(root.parent)) { "result journal parent must exist" }
        Files.createDirectories(root)
        syncDirectory(root.parent)
        channel = FileChannel.open(root.resolve("owner.lock"), CREATE, WRITE)
        ownership = try { checkNotNull(channel.tryLock()) { "result journal already owned" } }
            catch (failure: Exception) { channel.close(); throw failure }
        try {
            Files.list(root).use { paths -> paths.sorted().forEach { path ->
                val name = path.fileName.toString()
                when {
                    name == "owner.lock" || name == ".DS_Store" || name.startsWith("._") -> Unit
                    name.startsWith(".pending-") -> Files.delete(path) // Never acknowledged before atomic publication.
                    name.matches(Regex("[1-9][0-9]*-[a-f0-9-]+\\.zip")) -> {
                        require(Files.isRegularFile(path, NOFOLLOW_LINKS))
                        val manifest = manifest(path)
                        require(name.startsWith("${manifest.job}-"))
                        val batch = Batch(path, manifest, charge(Files.size(path), manifest.blobs.size), createdAt = Files.getLastModifiedTime(path).toMillis())
                        for (blob in manifest.blobs) read(batch, blob.sha)
                        add(batch)
                    }
                    else -> error("unexpected result journal entry")
                }
            } }
            syncDirectory(root)
            recoverSuperseded()
            if (used > maxBytes) {
                System.err.println("result journal recovered $used bytes above configured cap $maxBytes; holding solve admission until drain")
            }
            // A restart in the hysteresis band (or above a reduced cap) must not reopen a previously held journal.
            solveHeld = used > solveResumeAt || used > maxBytes
        } catch (failure: Exception) { ownership.release(); channel.close(); workers.shutdownNow(); maintenance.shutdownNow(); throw failure }
        if (start) JournalDrainLoop(::drainGroup,
            hasWork = { synchronized(monitor) { batches.values.any { eligible(it) } } },
            closed = { closed }, schedule = { action, delay -> workers.schedule(action, delay, TimeUnit.MILLISECONDS) },
            onFailure = { failure ->
                val detail = failure.javaClass.simpleName
                if (loggedError != detail) System.err.println("result journal drain: $detail; pending data retained")
                loggedError = detail; lastError = detail
            }).start()
        if (start) maintenance.scheduleWithFixedDelay({
            try {
                // While solve claims wait, publication alone reclaims space; compaction would compete for the same volume.
                if (synchronized(monitor) { !closed && !solveHeld && (batches.size >= 256 || used >= maxBytes / 2) }) compactOne()
            } catch (failure: Exception) {
                synchronized(monitor) { compactionErrors++; lastCompactionError = failure.javaClass.simpleName }
            }
        }, 200, 200, TimeUnit.MILLISECONDS)
    }

    fun status(): Status = synchronized(monitor) {
        val at = now()
        val retryAt = retryClock()
        val grouped = batches.values.groupBy { phase(it, retryAt) }
        val phases = Phase.entries.associateWith { phase ->
            val group = grouped[phase].orEmpty()
            PhaseStatus(group.size, group.sumOf { it.manifest.blobs.size }, group.sumOf { it.charge },
                group.minOfOrNull { it.createdAt }?.let { (at - it).coerceAtLeast(0) } ?: 0, group.sumOf { it.readers })
        }
        val oldest = batches.values.minByOrNull { it.createdAt }
        Status(batches.size, used, maxBytes, lastError,
            oldest?.let { (at - it.createdAt).coerceAtLeast(0) } ?: 0, drainErrors, lastDrainAt,
            compactions, compactionReclaimedBytes, compactionErrors, lastCompactionError, lastDrainMs, lastDrainBlobs,
            phases, oldest?.let { phase(it, retryAt) }, receiving, used - 8192L - phases.values.sumOf { it.bytes },
            lastPublishBatchMs, lastPublishCallbackMs, lastPostCallbackCompletionMs,
            SolveAdmission(solveHeld, solveHoldAt, solveResumeAt))
    }
    // Disjoint precedence: retired/durable state wins over reservations and soft retry hints.
    private fun phase(batch: Batch, at: Long): Phase = when {
        batch.superseded -> Phase.superseded
        batch.flushed && batch.readers > 0 -> Phase.flushedPinned
        batch.flushed -> Phase.flushedCleanup
        !batch.durable -> Phase.unconfirmedInternal
        batch.activity == Activity.PUBLISHING -> Phase.publishing
        batch.activity == Activity.COMPACTING -> Phase.compacting
        batch.retryAt > at -> Phase.backoff
        else -> Phase.queued
    }
    private fun charge(bytes: Long, blobs: Int): Long = ((bytes + 4095) / 4096 + 1) * 4096 + blobs * 512L
    private fun reservation(bytes: Long, blobs: Int): Long = charge(bytes + bytes / 16384 * 8 + blobs * 512L + 4096, blobs)
    private fun add(batch: Batch, reserved: Long = 0) {
        // Convert an in-flight reservation in one charge update, never publishing a transient low-water mark.
        batches[batch.path] = batch; used += batch.charge - reserved
        for (blob in batch.manifest.blobs) index.putIfAbsent(batch.manifest.job to blob.sha, batch)
    }
    /** A strict, deterministic preferred-copy order makes restart coverage acyclic without a new disk format. */
    private fun recoverSuperseded() {
        val ordered = batches.values.sortedWith(compareByDescending<Batch> { it.manifest.blobs.size }.thenBy { it.path.fileName.toString() })
        index.clear()
        ordered.forEach { batch -> batch.manifest.blobs.forEach { index.putIfAbsent(batch.manifest.job to it.sha, batch) } }
        val retired = linkedMapOf<Path, MutableList<Batch>>()
        for (batch in ordered) {
            val preferred = index[batch.manifest.job to batch.manifest.blobs.first().sha] ?: continue
            if (preferred === batch || !preferred.manifest.blobs.containsAll(batch.manifest.blobs)) continue
            // The first hash chose an earlier strict winner, which covers the complete old pack.
            batch.superseded = true
            retired.getOrPut(preferred.path) { mutableListOf() }.add(batch)
        }
        for ((preferred, group) in retired) {
            val retirement = Retirement(group.mapTo(hashSetOf()) { it.path },
                (group.sumOf { it.charge } - batches.getValue(preferred).charge).coerceAtLeast(0))
            group.forEach { it.retirement = retirement }
        }
    }
    private fun check(job: Long, sha: String) { require(job > 0 && SHA256.matches(sha)) }

    override fun putAll(job: Long, blobs: Map<String, ByteArray>) {
        require(job > 0 && blobs.size <= INLINE_FILES && blobs.values.sumOf { it.size.toLong() } <= INLINE_BYTES)
        for ((sha, bytes) in blobs) {
            check(job, sha); require(sha256Hex(bytes) == sha) { "artifact checksum mismatch" }
        }
        var reserved = 0L
        val pending = synchronized(monitor) {
            check(!closed); check(writable()) { "result journal storage unavailable" }
            val unsynced = blobs.keys.mapNotNull { index[job to it] }.filter { !it.durable }.distinct()
            if (unsynced.isNotEmpty()) {
                syncDirectory(root)
                unsynced.forEach { it.durable = true }
            }
            val remaining = blobs.filterKeys { (job to it) !in index }
            if (remaining.isNotEmpty()) {
                // Reserve the worst-case stored ZIP/manifest size before creating even a temporary file.
                reserved = reservation(remaining.values.sumOf { it.size.toLong() }, remaining.size)
                check(reserved <= maxBytes - used) { "result journal full; pending data retained" }
                used += reserved; receiving++
            }
            remaining
        }
        if (pending.isEmpty()) return
        var temporary: Path? = null
        var accounted = false
        try {
            temporary = Files.createTempFile(root, ".pending-", ".tmp")
            val manifest = Manifest(job, pending.map { ResultBlob(it.key, it.value.size.toLong()) })
            ZipOutputStream(java.io.BufferedOutputStream(Files.newOutputStream(temporary), 256 * 1024)).use { zip ->
                zip.setLevel(0)
                zip.putNextEntry(ZipEntry("manifest.json").apply { time = 0 })
                zip.write(Json.encodeToString(manifest).toByteArray()); zip.closeEntry()
                for ((sha, bytes) in pending) {
                    zip.putNextEntry(ZipEntry(sha).apply { time = 0 }); zip.write(bytes); zip.closeEntry()
                }
            }
            val actual = charge(Files.size(temporary), pending.size); check(actual <= reserved)
            FileChannel.open(temporary, WRITE).use { it.force(true) }
            synchronized(monitor) {
                check(!closed)
                val destination = root.resolve("$job-${UUID.randomUUID()}.zip")
                Files.move(temporary, destination, ATOMIC_MOVE)
                // Account even a failed publication barrier so retry/restart cannot lose the candidate.
                val batch = Batch(destination, manifest, actual, durable = false)
                add(batch, reserved); accounted = true
                // Until the containing directory is synced, this batch cannot acknowledge acceptance.
                syncDirectory(root)
                batches.values.forEach { it.durable = true }
            }
        } finally {
            try {
                if (temporary == null || Files.deleteIfExists(temporary) || !Files.exists(temporary)) {
                    if (!accounted) synchronized(monitor) { used -= reserved }
                }
            } finally { synchronized(monitor) { receiving-- } }
        }
    }

    /** Reserve before receiving bytes; external I/O and slow senders never own the small-commit monitor. */
    fun putPacked(job: Long, blobs: List<ResultBlob>, input: InputStream) {
        require(job > 0); validateResultBlobs(blobs)
        var reserved = 0L
        val pending = synchronized(monitor) {
            check(!closed); check(writable()) { "result journal storage unavailable" }
            // As with putAll, a mixed retry need only retain the bytes not already held by this journal.
            // Existing references must be durable before discarding their incoming copies. A concurrent drain
            // can then reclaim them only after their external publication barrier has succeeded.
            if (blobs.any { index[job to it.sha]?.durable == false }) {
                syncDirectory(root); batches.values.forEach { it.durable = true }
            }
            val remaining = blobs.filter { (job to it.sha) !in index }
            if (remaining.isNotEmpty()) {
                reserved = reservation(remaining.sumOf { it.bytes }, remaining.size)
                check(reserved <= maxBytes - used) { "result journal full; pending data retained" }
                used += reserved; receiving++
            }
            remaining
        }
        if (pending.isEmpty()) {
            for (blob in blobs) copyBlob(blob, input, java.io.OutputStream.nullOutputStream())
            require(input.read() == -1) { "trailing result data" }; return
        }
        var temporary: Path? = null
        var accounted = false
        try {
            temporary = Files.createTempFile(root, ".pending-", ".tmp")
            val manifest = Manifest(job, pending)
            val retained = pending.mapTo(hashSetOf()) { it.sha }
            ZipOutputStream(java.io.BufferedOutputStream(Files.newOutputStream(temporary), 256 * 1024)).use { zip ->
                zip.setLevel(0)
                zip.putNextEntry(ZipEntry("manifest.json").apply { time = 0 })
                zip.write(Json.encodeToString(manifest).toByteArray()); zip.closeEntry()
                for (blob in blobs) {
                    if (blob.sha in retained) {
                        zip.putNextEntry(ZipEntry(blob.sha).apply { time = 0 })
                        copyBlob(blob, input, zip); zip.closeEntry()
                    } else copyBlob(blob, input, java.io.OutputStream.nullOutputStream())
                }
                require(input.read() == -1) { "trailing result data" }
            }
            val actual = charge(Files.size(temporary), pending.size); check(actual <= reserved)
            FileChannel.open(temporary, WRITE).use { it.force(true) }
            synchronized(monitor) {
                check(!closed)
                val destination = root.resolve("$job-${UUID.randomUUID()}.zip")
                Files.move(temporary, destination, ATOMIC_MOVE)
                // Account even a failed publication barrier so retry/restart cannot lose the candidate.
                val batch = Batch(destination, manifest, actual, durable = false)
                add(batch, reserved); accounted = true
                syncDirectory(root); batches.values.forEach { it.durable = true }
            }
        } finally {
            // On cleanup failure keep the reservation charged until startup removes the unacknowledged temp.
            try {
                if (temporary == null || Files.deleteIfExists(temporary) || !Files.exists(temporary)) {
                    if (!accounted) synchronized(monitor) { used -= reserved }
                }
            } finally { synchronized(monitor) { receiving-- } }
        }
    }

    private fun copyBlob(blob: ResultBlob, input: InputStream, output: java.io.OutputStream) {
        val digest = MessageDigest.getInstance("SHA-256"); var remaining = blob.bytes
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            require(count > 0) { "truncated result blob" }
            output.write(buffer, 0, count); digest.update(buffer, 0, count); remaining -= count
        }
        require(digest.digest().hex() == blob.sha) { "artifact checksum mismatch" }
    }

    override fun open(job: Long, sha: String, verify: Boolean): InputStream {
        return withPendingBlob(job, sha) { path, blob -> ByteArrayInputStream(read(path, blob)) }
            ?: external.open(job, sha, verify)
    }
    /** The existing copy remains pinned until the verified read finishes, including across index redirection. */
    internal fun <T : Any> withPendingBlob(job: Long, sha: String, read: (Path, ResultBlob) -> T): T? {
        check(job, sha)
        val batch = synchronized(monitor) { index[job to sha]?.also { it.readers++ } }
            ?: return null
        try { return read(batch.path, batch.manifest.blobs.single { it.sha == sha }) }
        finally { synchronized(monitor) { batch.readers--; cleanup(batch) } }
    }
    override fun contains(job: Long, sha: String): Boolean {
        check(job, sha)
        return synchronized(monitor) { index.containsKey(job to sha) } || external.contains(job, sha)
    }
    override fun sizes(job: Long, hashes: Set<String>): Map<String, Long> {
        if (hashes.isEmpty()) return emptyMap()
        val found = HashMap<String, Long>(hashes.size)
        synchronized(monitor) {
            for (sha in hashes) {
                check(job, sha)
                index[job to sha]?.manifest?.blobs?.firstOrNull { it.sha == sha }?.let { found[sha] = it.bytes }
            }
        }
        val remaining = hashes - found.keys
        if (remaining.isNotEmpty()) found += external.sizes(job, remaining)
        return found
    }
    override fun size(job: Long, sha: String): Long {
        check(job, sha)
        return synchronized(monitor) { index[job to sha]?.manifest?.blobs?.single { it.sha == sha }?.bytes }
            ?: external.size(job, sha)
    }
    override fun verify(job: Long, sha: String) {
        check(job, sha)
        if (synchronized(monitor) { index.containsKey(job to sha) }) open(job, sha).use { } else external.verify(job, sha)
    }
    override fun cloneVerified(job: Long, sha: String, destination: Path): Boolean {
        check(job, sha)
        if (synchronized(monitor) { index.containsKey(job to sha) }) return false
        return external.cloneVerified(job, sha, destination)
    }
    override fun regional(job: Long, sha: String): Boolean {
        check(job, sha)
        return !synchronized(monitor) { index.containsKey(job to sha) } && external.regional(job, sha)
    }
    override fun regionalResult(sha: String): Long? { require(SHA256.matches(sha)); return external.regionalResult(sha) }
    // Only large preparation archives opt in; the bounded result journal remains unchanged.
    override fun reuse(job: Long, sha: String): Long? { check(job, sha); return external.reuse(job, sha) }
    override fun remember(job: Long, sha: String) { check(job, sha); external.remember(job, sha) }
    override fun offset(job: Long, sha: String): Long {
        check(job, sha)
        return synchronized(monitor) { index[job to sha]?.manifest?.blobs?.single { it.sha == sha }?.bytes }
            ?: external.offset(job, sha)
    }
    override fun put(job: Long, sha: String, bytes: Long, offset: Long, input: InputStream): Long {
        check(job, sha)
        val pending = synchronized(monitor) { index.containsKey(job to sha) }
        // Preparation metadata uses the same durable bounded journal as small solve results.
        // Partial/chunked transfers retain the resumable external-store path.
        if (!pending && offset == 0L && bytes in 0..65_536 && external.offset(job, sha) == 0L) {
            val payload = input.readNBytes(bytes.toInt() + 1)
            require(payload.size.toLong() <= bytes) { "artifact exceeds declared size" }
            if (payload.size.toLong() == bytes) {
                putAll(job, mapOf(sha to payload)); return bytes
            }
            return external.put(job, sha, bytes, offset, ByteArrayInputStream(payload))
        }
        if (!pending) return external.put(job, sha, bytes, offset, input)
        require(offset in 0..bytes && size(job, sha) == bytes); verify(job, sha); return bytes
    }
    // Compatibility for callers requiring stable filesystem paths: stream consumers never wait for this drain.
    override fun file(job: Long, sha: String): Path {
        check(job, sha)
        while (true) {
            val batch = synchronized(monitor) {
                check(!closed) { "result journal closed" }
                index[job to sha]?.also {
                    if (!it.durable) { syncDirectory(root); it.durable = true }
                }
            } ?: return external.file(job, sha)
            if (!drain(batch)) Thread.sleep(10)
        }
    }
    override fun readFile(job: Long, sha: String): Path = file(job, sha)
    override fun blob(job: Long, sha: String): ArtifactBlob {
        check(job, sha)
        while (true) {
            val batch = synchronized(monitor) {
                check(!closed) { "result journal closed" }
                index[job to sha]?.also {
                    if (!it.durable) { syncDirectory(root); it.durable = true }
                }
            } ?: return external.blob(job, sha)
            if (!drain(batch)) Thread.sleep(10)
        }
    }

    /** One bounded internal quantum, independent of external drain threads. No replacement borrows cap space. */
    internal fun compactOne(): Boolean {
        val selected = synchronized(monitor) {
            if (closed) return false
            cleanup(batches.values.filter { it.superseded && it.retryAt <= retryClock() }.toList())
            pendingCompactions.values.firstOrNull()?.let { (replacement, inputs) ->
                // Retry a lost publication acknowledgement without allocating another replacement.
                if (!replacement.flushed) { syncDirectory(root); batches.values.forEach { it.durable = true } }
                finishCompaction(replacement, inputs)
                cleanup(inputs)
                return true
            }
            selectCompaction()?.also { plan ->
                used += plan.reserved; receiving++
                plan.inputs.forEach { reserve(it, Activity.COMPACTING) }
            } ?: return false
        }
        var temporary: Path? = null
        var accounted = false
        try {
            fun active() { check(!closed && !Thread.currentThread().isInterrupted) { "journal compaction interrupted" } }
            active()
            temporary = Files.createTempFile(root, ".pending-", ".tmp")
            val manifest = Manifest(selected.inputs.first().manifest.job, selected.sources.values.map { it.first })
            ZipOutputStream(java.io.BufferedOutputStream(Files.newOutputStream(temporary), 256 * 1024)).use { output ->
                output.setLevel(0)
                output.putNextEntry(ZipEntry("manifest.json").apply { time = 0 })
                output.write(Json.encodeToString(manifest).toByteArray()); output.closeEntry()
                for (sources in selected.sources.values.groupBy { it.second.path }.values) {
                    active()
                    ZipFile(sources.first().second.path.toFile()).use { input ->
                        for ((blob, _) in sources) {
                            active()
                            val entry = requireNotNull(input.getEntry(blob.sha)); require(entry.size == blob.bytes)
                            output.putNextEntry(ZipEntry(blob.sha).apply { time = 0 })
                            input.getInputStream(entry).use { copyBlob(blob, it, output) }
                            output.closeEntry()
                        }
                    }
                }
            }
            val actual = charge(Files.size(temporary), manifest.blobs.size)
            check(actual <= selected.reserved)
            if (actual >= selected.inputs.sumOf { it.charge }) {
                // Older compressed packs need not benefit from today's stored ZIP framing. Leave them intact.
                synchronized(monitor) { selected.inputs.forEach { it.compactAfter = retryClock() + 60_000 } }
                return false
            }
            val oldest = selected.inputs.minOf { it.createdAt }
            Files.setLastModifiedTime(temporary, FileTime.fromMillis(oldest))
            forceCompactedFile(temporary)
            synchronized(monitor) {
                active()
                val destination = root.resolve("${manifest.job}-${UUID.randomUUID()}.zip")
                Files.move(temporary, destination, ATOMIC_MOVE)
                val replacement = Batch(destination, manifest, actual, durable = false, createdAt = oldest)
                add(replacement, selected.reserved); accounted = true
                pendingCompactions[destination] = replacement to selected.inputs
                syncDirectory(root); batches.values.forEach { it.durable = true }
                finishCompaction(replacement, selected.inputs)
            }
            return true
        } catch (failure: Exception) {
            synchronized(monitor) { selected.inputs.forEach { it.compactAfter = retryClock() + 5000 } }
            throw failure
        } finally {
            try {
                if (temporary == null || Files.deleteIfExists(temporary) || !Files.exists(temporary)) {
                    if (!accounted) synchronized(monitor) { used -= selected.reserved }
                }
            } finally {
                synchronized(monitor) {
                    receiving--; selected.inputs.forEach { it.busy = false; it.readers--; it.activity = null }
                    cleanup(selected.inputs)
                }
            }
        }
    }

    private fun selectCompaction(): Compaction? {
        val candidates = batches.values.take(1024).filter { eligible(it) && it.compactAfter <= retryClock() }.sortedBy { it.charge }
        for (sameJob in candidates.groupBy { it.manifest.job }.values) {
            val group = mutableListOf<Batch>()
            val sources = linkedMapOf<String, Pair<ResultBlob, Batch>>()
            var chosen: Compaction? = null
            for (batch in sameJob) {
                val next = LinkedHashMap(sources)
                for (blob in batch.manifest.blobs) {
                    val prior = next.putIfAbsent(blob.sha, blob to batch)
                    require(prior == null || prior.first.bytes == blob.bytes) { "journal blob length changed" }
                }
                if (next.size > 128 || next.values.sumOf { it.first.bytes } > 4L * 1024 * 1024) continue
                val reserved = reservation(next.values.sumOf { it.first.bytes }, next.size)
                if (group.isNotEmpty() && reserved > maxBytes - used) continue
                group += batch; sources.clear(); sources.putAll(next)
                if (group.size >= 2 && reserved <= maxBytes - used &&
                    charge(next.values.sumOf { it.first.bytes }, next.size) < group.sumOf { it.charge }) {
                    chosen = Compaction(group.toList(), sources.toMap(), reserved)
                }
            }
            if (chosen != null) return chosen
        }
        return null
    }

    /** Local supersession proves another durable copy, never that external publication completed. */
    private fun finishCompaction(replacement: Batch, inputs: List<Batch>) {
        check(replacement.durable || replacement.flushed)
        val retained = inputs.filter { it.path in batches && !it.flushed }
        val retirement = Retirement(retained.mapTo(hashSetOf()) { it.path },
            (retained.sumOf { it.charge } - replacement.charge).coerceAtLeast(0))
        for (old in retained) {
            old.superseded = true; old.retirement = retirement
            for (blob in old.manifest.blobs) {
                val key = old.manifest.job to blob.sha
                if (index[key] === old) {
                    if (replacement.flushed) index.remove(key) else index[key] = replacement
                }
            }
        }
        pendingCompactions.remove(replacement.path)
        lastCompactionError = null
    }

    internal fun drainOne(): Boolean = drainSelected(grouped = false)
    internal fun drainGroup(): Boolean = drainSelected(grouped = true)
    private fun drainSelected(grouped: Boolean): Boolean {
        val selected = synchronized(monitor) {
            if (closed) return false
            cleanup(batches.values.filter { (it.flushed || it.superseded) && it.retryAt <= retryClock() }.toList())
            val first = batches.values.firstOrNull { eligible(it) } ?: return false
            val group = mutableListOf(first)
            var bytes = first.manifest.blobs.sumOf { it.bytes }
            // A large existing pack is published alone; ordinary groups share one waited volume barrier.
            if (grouped && !first.individualRetry && bytes <= 4L * 1024 * 1024) {
                for (batch in batches.values) {
                    if (group.size == 128) break
                    if (batch === first || batch.manifest.job != first.manifest.job || batch.individualRetry || !eligible(batch)) continue
                    val next = batch.manifest.blobs.sumOf { it.bytes }
                    if (next > 4L * 1024 * 1024 - bytes) continue
                    group.add(batch); bytes += next
                }
            }
            group.onEach { reserve(it) }
        }
        return drainReserved(selected)
    }
    private fun eligible(batch: Batch): Boolean = batch.durable && !batch.busy && !batch.flushed && !batch.superseded && batch.retryAt <= retryClock()
    // Selection and reservation share the monitor so both lanes can immediately claim distinct packs.
    private fun reserve(batch: Batch, activity: Activity = Activity.PUBLISHING) {
        batch.busy = true; batch.readers++; batch.activity = activity
    }
    private fun drain(batch: Batch): Boolean {
        synchronized(monitor) {
            if (closed || !batch.durable || batch.busy || batch.flushed || batch.superseded || batch.path !in batches) return false
            reserve(batch)
        }
        return drainReserved(listOf(batch))
    }
    private fun drainReserved(group: List<Batch>): Boolean {
        val started = System.nanoTime()
        var callbackNanos = 0L
        var callbackFinished: Long? = null
        val publicationStarted = System.nanoTime()
        var publicationFinished = publicationStarted
        try {
            try {
                external.publishBatch(group.first().manifest.job) {
                    val callbackStarted = System.nanoTime()
                    try { group.forEach(::publish) }
                    finally {
                        val finished = System.nanoTime()
                        callbackNanos += finished - callbackStarted
                        callbackFinished = finished
                    }
                }
                publicationFinished = System.nanoTime()
            } catch (failure: Exception) {
                synchronized(monitor) {
                    for (batch in group) {
                        batch.retryAt = retryClock() + 5000; batch.error = failure.javaClass.simpleName
                        // A bad pack cannot repeatedly trap healthy co-members in the same failing group.
                        batch.individualRetry = true
                    }
                    lastError = failure.javaClass.simpleName; drainErrors++
                }
                throw failure
            }
            synchronized(monitor) {
                // No pack may lose its journal copy/index until the entire shared barrier succeeded.
                for (batch in group) {
                    batch.flushed = true; batch.error = null
                    for (blob in batch.manifest.blobs) index.remove(batch.manifest.job to blob.sha, batch)
                }
                lastPublishBatchMs = (publicationFinished - publicationStarted) / 1_000_000
                lastPublishCallbackMs = callbackNanos / 1_000_000
                lastPostCallbackCompletionMs = callbackFinished?.let { (publicationFinished - it) / 1_000_000 }
                lastDrainAt = now()
                lastDrainMs = (System.nanoTime() - started) / 1_000_000
                lastDrainBlobs = group.sumOf { it.manifest.blobs.size }
                if (batches.values.none { it.error != null }) { lastError = null; loggedError = null }
            }
            return true
        } finally {
            synchronized(monitor) {
                // Release every reservation even if one reclamation fails after successful publication.
                group.forEach { it.busy = false; it.readers--; it.activity = null }
                cleanup(group)
            }
        }
    }
    private fun publish(batch: Batch) {
        // Pack size does not make its small members resumable uploads. Keep complete-source batches bounded,
        // and retain the ordinary confirmed-prefix path only for individual payloads larger than that bound.
        val archive = lazy { openPublicationPack(batch.path) }
        val pending = mutableListOf<ResultBlob>()
        var pendingBytes = 0L
        fun complete() {
            if (pending.isEmpty()) return
            external.putComplete(batch.manifest.job, pending.toList()) { blob -> ByteArrayInputStream(read(archive.value, blob)) }
            pending.clear(); pendingBytes = 0
        }
        // A complete destination needs no journal payload. Close a demanded ZIP on success or failure,
        // with ordinary use() suppression so a close error cannot conceal the original publication failure.
        java.io.Closeable { if (archive.isInitialized()) archive.value.close() }.use {
            for (blob in batch.manifest.blobs) {
                if (blob.bytes <= INLINE_BYTES) {
                    if (pending.size == INLINE_FILES || blob.bytes > INLINE_BYTES - pendingBytes) complete()
                    pending += blob; pendingBytes += blob.bytes
                    continue
                }
                complete()
                val offset = external.offset(batch.manifest.job, blob.sha)
                require(offset in 0..blob.bytes) { "external artifact size changed" }
                val written = if (offset == blob.bytes) {
                    // A complete destination still verifies/finalizes its copy and shares the outer barrier.
                    external.put(batch.manifest.job, blob.sha, blob.bytes, offset, InputStream.nullInputStream())
                } else {
                    val zip = archive.value
                    val entry = requireNotNull(zip.getEntry(blob.sha)); require(entry.size == blob.bytes)
                    zip.getInputStream(entry).use { input ->
                        input.skipNBytes(offset)
                        external.put(batch.manifest.job, blob.sha, blob.bytes, offset, input)
                    }
                }
                check(written == blob.bytes) { "incomplete artifact source" }
            }
            complete()
        }
    }
    private fun cleanup(batch: Batch) = cleanup(listOf(batch))
    private fun cleanup(candidates: List<Batch>) {
        val removable = candidates.filter { (it.flushed || it.superseded) && it.readers == 0 && it.path in batches }
        if (removable.isEmpty()) return
        val deleted = mutableListOf<Batch>()
        val failures = mutableListOf<Exception>()
        fun failed(batch: Batch, failure: Exception) {
            batch.retryAt = retryClock() + 5000; batch.error = failure.javaClass.simpleName
            if (batch.superseded) { lastCompactionError = batch.error; compactionErrors++ }
            else { lastError = batch.error; drainErrors++ }
        }
        for (batch in removable) try {
            deletePack(batch.path)
            deleted.add(batch)
        } catch (failure: Exception) {
            failed(batch, failure); failures.add(failure)
        }
        if (deleted.isNotEmpty()) {
            try {
                // One barrier makes every successful deletion durable before any capacity is reclaimed.
                syncDirectory(root)
                for (batch in deleted) {
                    batches.remove(batch.path); used -= batch.charge
                    batch.retirement?.let { retirement ->
                        if (retirement.remaining.remove(batch.path) && retirement.remaining.isEmpty()) {
                            compactions++; compactionReclaimedBytes += retirement.saved
                        }
                    }
                }
            } catch (failure: Exception) {
                deleted.forEach { failed(it, failure) }; failures.add(failure)
            }
        }
        if (batches.values.none { it.error != null }) { lastError = null; loggedError = null }
        if (batches.values.none { it.superseded && it.error != null }) lastCompactionError = null
        failures.firstOrNull()?.let { first -> failures.drop(1).filter { it !== first }.forEach(first::addSuppressed); throw first }
    }
    private fun read(batch: Batch, sha: String): ByteArray = read(batch.path, batch.manifest.blobs.single { it.sha == sha })
    private fun read(path: Path, blob: ResultBlob): ByteArray = ZipFile(path.toFile()).use { read(it, blob) }
    private fun read(zip: ZipFile, blob: ResultBlob): ByteArray {
        val entry = requireNotNull(zip.getEntry(blob.sha)); require(entry.size == blob.bytes)
        val bytes = zip.getInputStream(entry).use { it.readNBytes(PACKED_BYTES + 1) }
        check(bytes.size.toLong() == blob.bytes && sha256Hex(bytes) == blob.sha) { "result journal checksum mismatch" }
        return bytes
    }
    private fun manifest(path: Path): Manifest = ZipFile(path.toFile()).use { zip ->
        val entry = requireNotNull(zip.getEntry("manifest.json")); require(entry.size in 1..65536)
        val body = zip.getInputStream(entry).use { it.readNBytes(65537) }; require(body.size <= 65536)
        Json.decodeFromString<Manifest>(String(body)).also { manifest ->
            require(manifest.job > 0 && manifest.blobs.isNotEmpty() && manifest.blobs.size <= INLINE_FILES)
            require(manifest.blobs.map { it.sha }.distinct().size == manifest.blobs.size)
            validateResultBlobs(manifest.blobs)
            require(zip.entries().toList().map { it.name }.sorted() == (manifest.blobs.map { it.sha } + "manifest.json").sorted())
        }
    }
    override fun close() {
        closed = true; workers.shutdownNow(); maintenance.shutdownNow()
        // Retain ownership if an uninterruptible external write is still active; pending data stays on disk.
        if (workers.awaitTermination(5, TimeUnit.SECONDS) && maintenance.awaitTermination(5, TimeUnit.SECONDS) &&
            synchronized(monitor) { receiving == 0 && batches.values.none { it.busy || it.readers != 0 } }) {
            ownership.release(); channel.close()
        }
    }
}
