package com.eignex.lab.worker

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.FileTime
import java.util.UUID

/** Node-local verified distributions. Process-owned pins protect readers; eviction accounts declared expanded bytes. */
class WorkerInputCache(private val root: Path, private val maxBytes: Long = 8L * 1024 * 1024 * 1024,
    private val builds: WorkerBuildCache? = null, cleanupExecutor: java.util.concurrent.Executor? = null) {
    init { require(maxBytes >= 0) }
    private val cleanup = WorkerCacheCleanup(root, cleanupExecutor)
    private val entries = root.resolve("entries")
    private val sizes = root.resolve("sizes")
    private val pins = root.resolve("pins")
    private val verified = VerifiedCache(entries, materialize = { bundle, files, tree, receipt, check ->
        bundle.build == null && builds?.materialize(bundle.commit, files, tree, receipt, check) == true
    })

    fun <T> use(bundle: WorkerBundle, checkActive: () -> Unit, download: () -> InputStream, action: (Path) -> T): T =
        pinned(bundle, checkActive, download, action, PreparationTrace())

    internal fun <T> use(bundle: WorkerBundle, checkActive: () -> Unit, download: () -> InputStream, trace: PreparationTrace, action: (Path) -> T): T =
        pinned(bundle, checkActive, download, action, trace)

    /** Publish a private verified tree directly: filesystem clones avoid ZIP rereads/decompression and rewrites. */
    internal fun seed(bundle: WorkerBundle, source: Path, sourceReceipt: Path, checkActive: () -> Unit,
                      trace: PreparationTrace = PreparationTrace()) {
        pinned(bundle, checkActive, { error("seed cannot download") }, {}, trace, source to sourceReceipt)
    }

    private fun <T> pinned(bundle: WorkerBundle, checkActive: () -> Unit, download: () -> InputStream, action: (Path) -> T, trace: PreparationTrace, seed: Pair<Path, Path>? = null): T {
        val key = inputCacheKey(bundle)
        val pin = guarded(checkActive) {
            Files.createDirectories(pins)
            val path = pins.resolve("$key.${UUID.randomUUID()}")
            try { path to checkNotNull(ProcessFilePin.tryLock(path)) }
            catch (failure: Exception) { Files.deleteIfExists(path); throw failure }
        }
        try {
            val missing = !Files.isDirectory(entries.resolve(key), NOFOLLOW_LINKS)
            val directory = if (seed != null) verified.seed(bundle, seed.first, seed.second, checkActive, trace)
                else verified.stage(bundle, checkActive, download, trace)
            Files.createDirectories(sizes)
            val size = sizes.resolve(key)
            if (!Files.exists(size)) {
                size.writeAtomically(bundle.files.sumOf { it.bytes }.toString(), durable = false)
            }
            Files.setLastModifiedTime(size, FileTime.fromMillis(now()))
            // Account cold entries synchronously; deletion of unrelated trees must not delay publication.
            if (missing) maintain(checkActive)
            return action(directory)
        } finally {
            // Keep pin removal serialized with maintenance's directory snapshot.
            guarded({}) { pin.second.close(); Files.deleteIfExists(pin.first) }
        }
    }

    internal fun maintain(checkActive: () -> Unit = {}) {
        val garbage = guarded(checkActive) {
            val active = mutableSetOf<String>()
            if (Files.isDirectory(pins)) Files.list(pins).use { paths -> paths.forEach { pin ->
                val lock = ProcessFilePin.tryLock(pin)
                if (lock == null) active += pin.fileName.toString().substringBefore('.')
                else lock.use { Files.deleteIfExists(pin) }
            } }
            data class Entry(val key: String, val bytes: Long, val used: Long)
            val inventory = if (!Files.isDirectory(sizes)) emptyList() else Files.list(sizes).use { paths ->
                paths.filter { SHA256.matches(it.fileName.toString()) }.toList().mapNotNull { file ->
                    try {
                        val parsed = Files.readString(file).trim().toLongOrNull()?.takeIf { it >= 0L }
                        // Treat corrupt size metadata as expired so maintain() reclaims it safely instead of throwing.
                        val used = if (parsed != null) Files.getLastModifiedTime(file).toMillis() else 0L
                        Entry(file.fileName.toString(), parsed ?: 0L, used)
                    } catch (_: java.io.IOException) {
                        null
                    }
                }.sortedBy { it.used }
            }
            var bytes = inventory.sumOf { it.bytes }
            val removed = Files.list(root).use { paths -> paths.filter { it.fileName.toString().startsWith(".evict-") }.toList().toMutableList() }
            for (entry in inventory) {
                checkActive()
                if (entry.key in active || bytes <= maxBytes && now() - entry.used <= 7L * 24 * 60 * 60 * 1000) continue
                val directory = entries.resolve(entry.key)
                if (Files.exists(directory, NOFOLLOW_LINKS)) {
                    val trash = root.resolve(".evict-${UUID.randomUUID()}")
                    Files.move(directory, trash, ATOMIC_MOVE); removed.add(trash)
                }
                for (suffix in listOf(".verified.json", ".lock")) Files.deleteIfExists(entries.resolve(entry.key + suffix))
                Files.deleteIfExists(sizes.resolve(entry.key)); bytes -= entry.bytes
            }
            removed
        }
        if (garbage.isNotEmpty()) cleanup.request()
    }

    internal fun awaitCleanupIdle(timeoutMs: Long = 10_000) = cleanup.awaitIdle(timeoutMs)

    private fun <T> guarded(checkActive: () -> Unit, action: () -> T): T {
        Files.createDirectories(root)
        return ProcessFilePin.withLock(root.resolve("maintenance.lock"), checkActive, action = action)
    }
}
