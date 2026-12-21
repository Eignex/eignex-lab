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

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ConcurrentHashMap

/** Mutable trees belong to one worker session; distinct private slots can stage concurrently. */
class WorkerWorkspaces(private val root: Path, cleanupExecutor: Executor? = null,
                       private val detach: (Path, Path) -> Unit = { from, to -> Files.move(from, to, ATOMIC_MOVE) }) {
    private data class Ready(val tree: Path, val files: List<InputFile>, val receipt: Path,
                             val memoryReceipt: TreeVerification.MemoryReceipt? = null,
                             val variant: String = "")
    private val ready = ConcurrentHashMap<String, Ready>()
    private val eviction = Any()
    private val cleanup = WorkerCacheCleanup(root, cleanupExecutor)

    private fun <T> guarded(key: String, use: () -> T): T = operations.withLock(root.resolve(key), use)

    private companion object { val operations = WorkspaceOperationLocks() }

    internal fun reuse(key: String, checkActive: () -> Unit): Path? = reuse(key, "", checkActive)

    internal fun reuse(key: String, variant: String, checkActive: () -> Unit): Path? = guarded(key) {
        val entry = ready[key] ?: run {
            println("worker workspace reuse: outcome=0 reason=0 elapsedMs=0 checkedFiles=0 hashedFiles=0 hashedBytes=0 removedFiles=0")
            return@guarded null
        }
        if (entry.variant != variant) {
            println("worker workspace reuse: outcome=0 reason=0 elapsedMs=0 checkedFiles=0 hashedFiles=0 hashedBytes=0 removedFiles=0")
            ready.remove(key, entry)
            return@guarded null
        }
        val verification = TreeVerification(memoryReceipt = entry.memoryReceipt); val started = System.nanoTime()
        // Prune consumer-generated caches and verify sealed inputs in the same walk, without following links.
        val valid = verification.valid(entry.tree, entry.files, entry.receipt, checkActive,
            exactExecutables = true, removeUndeclared = true)
        val stats = verification.stats
        println("worker workspace reuse: outcome=${if (valid) 1 else 2} reason=${stats.rejection.code} elapsedMs=${(System.nanoTime()-started)/1_000_000} checkedFiles=${stats.checkedFiles} hashedFiles=${stats.hashedFiles} hashedBytes=${stats.hashedBytes} removedFiles=${stats.removedFiles}")
        if (valid) entry.tree else { ready.remove(key, entry); null }
    }

    internal fun create(key: String, checkActive: () -> Unit, copy: (Path) -> Unit): Path = guarded(key) {
        require(SHA256.matches(key)); checkActive(); Files.createDirectories(root)
        val tree = root.resolve(key)
        ready.remove(key)
        val started = System.nanoTime()
        Files.deleteIfExists(root.resolve("$key.verified.json"))
        val receiptDeleted = System.nanoTime()
        var detached = false
        if (Files.exists(tree, NOFOLLOW_LINKS)) {
            // Retain at most one extra old tree in this pinned session. A failed or slow reaper cannot accumulate
            // generations; further replacements keep the ordinary synchronous deletion path until it catches up.
            detached = synchronized(eviction) {
                // Only the shallow tombstone check and atomic rename share this guard, never a tree walk,
                // recursive deletion or copy. Different-key replacements still retain at most one old tree.
                val pending = Files.list(root).use { entries -> entries.anyMatch { it.fileName.toString().startsWith(".evict-") } }
                if (pending) false else {
                    checkActive()
                    val garbage = root.resolve(".evict-${UUID.randomUUID()}")
                    try { detach(tree, garbage); true }
                    catch (_: java.io.IOException) { false } // Unsupported atomic moves retain ordinary deletion.
                }
            }
            if (detached) cleanup.request() else deleteTree(tree)
        }
        val deleted = System.nanoTime()
        checkActive()
        copy(tree)
        println("worker workspace create: detached=${if (detached) 1 else 0} deleteMs=${(deleted-receiptDeleted)/1_000_000} receiptMs=${(receiptDeleted-started)/1_000_000} copyMs=${(System.nanoTime()-deleted)/1_000_000}")
        tree
    }

    internal fun awaitCleanupIdle(timeoutMs: Long = 10_000): Boolean = cleanup.awaitIdle(timeoutMs)

    internal fun copy(key: String, source: Path, checkActive: () -> Unit, paths: List<String>? = null): Path =
        guarded(key) { copyWithProof(key, source, checkActive, paths).first }

    /** Execution has no setup between the trusted private copy and its first use. Keep its complete copy proof;
     * its receipt is RAM-only and dies with this Ready entry/session. Preparation callers still use [copy]
     * and persistent receipts, sealing again after their mutable planning/setup work. */
    internal fun copySealed(key: String, source: Path, checkActive: () -> Unit): Path =
        copySealed(key, source, emptyList(), "", checkActive)

    internal fun copySealed(key: String, source: Path, overlay: List<Pair<String, Path>>,
                            variant: String, checkActive: () -> Unit): Path = guarded(key) {
        val memory = TreeVerification.MemoryReceipt()
        val receipt = root.resolve("$key.verified.json")
        val (tree, files) = if (overlay.isEmpty()) copyWithProof(key, source, checkActive, null, memory)
        else create(key, checkActive) { destination ->
            WorkerTrees.copy(source, destination, checkActive)
            applySourceOverlay(destination, overlay, checkActive)
        } to null
        checkActive()
        val sealing = System.nanoTime()
        val sealed = files ?: TreeVerification(memoryReceipt = memory).capture(tree, receipt, checkActive)
        checkActive()
        ready[key] = Ready(tree, sealed, receipt, memory, variant)
        println("worker workspace seal: copyProof=${if (files == null) 0 else 1} elapsedMs=${(System.nanoTime()-sealing)/1_000_000}")
        tree
    }

    private fun copyWithProof(key: String, source: Path, checkActive: () -> Unit,
                              paths: List<String>?, memoryReceipt: TreeVerification.MemoryReceipt? = null): Pair<Path, List<InputFile>?> {
        var files: List<InputFile>? = null
        val tree = create(key, checkActive) { destination ->
            val sourceReceipt = if (Files.isRegularFile(source.parent.resolve("manifest.json"))) source.parent.resolve("verified.json")
                else source.resolveSibling("${source.fileName}.verified.json")
            val selected = paths?.map(::safeRelative)
            files = TreeVerification(memoryReceipt = memoryReceipt).copy(source, sourceReceipt, destination, root.resolve("$key.verified.json"), checkActive,
                { path -> selected == null || selected.any { path.startsWith(it) } }) {
                if (paths != null) WorkerTrees.copySelected(source, destination, paths, checkActive)
                else WorkerTrees.copy(source, destination, checkActive)
            }
        }
        return tree to files
    }

    /** Seal after trusted measurement installation/provenance capture, which bind this stable private path. */
    internal fun seal(key: String, tree: Path, checkActive: () -> Unit) = guarded(key) {
        check(tree == root.resolve(key))
        val receipt = root.resolve("$key.verified.json")
        val files = TreeVerification().capture(tree, receipt, checkActive)
        ready[key] = Ready(tree, files, receipt)
    }
}

/** Retain exact-path monitors only while operations own or await them. No filesystem work or caller callback
 * runs under the registry monitor. Intrinsic monitors retain same-path reentrancy and existing wait semantics. */
internal class WorkspaceOperationLocks {
    private class Entry { val monitor = Any(); var references = 0 }
    private val entries = mutableMapOf<Path, Entry>()

    internal val retainedPaths: Int get() = synchronized(entries) { entries.size }

    fun <T> withLock(path: Path, use: () -> T): T {
        val key = path.toAbsolutePath().normalize()
        val entry = synchronized(entries) {
            entries.getOrPut(key) { Entry() }.also { it.references++ }
        }
        try { return synchronized(entry.monitor) { use() } }
        finally { synchronized(entries) {
            check(entry.references > 0)
            if (--entry.references == 0) check(entries.remove(key) === entry)
        } }
    }
}
