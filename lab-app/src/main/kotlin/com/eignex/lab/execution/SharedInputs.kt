package com.eignex.lab.execution

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.atomic.AtomicInteger

internal interface InputTransport {
    fun matches(key: String, file: InputFile, md5: String): Boolean
    /** The size of the object at [key] when published with content hash [sha], else null. Called concurrently during publication. */
    fun stored(key: String, sha: String): Long?
    fun put(key: String, source: Path, sha: String)
    fun get(key: String, destination: Path, maxBytes: Long = Long.MAX_VALUE)

    /** Deadline-bounded variants that stop promptly when [remainingMs] expires or throws. */
    fun stored(key: String, sha: String, remainingMs: () -> Long): Long? =
        runBoundedTransport(remainingMs) { stored(key, sha) }
    fun put(key: String, source: Path, sha: String, remainingMs: () -> Long): Unit =
        runBoundedTransport(remainingMs) { put(key, source, sha) }
    fun get(key: String, destination: Path, maxBytes: Long, remainingMs: () -> Long): Unit =
        runBoundedTransport(remainingMs) { get(key, destination, maxBytes) }
}

/** [identity] names the remote store (its URL): a cached selection's inputs are reused only against the store that holds them. */
internal class SharedInputs(val root: Path, private val transport: InputTransport, private val existingPrefix: String = "corpus",
                           private val maxBytes: Long = 8L * 1024 * 1024 * 1024, val identity: String = "",
                           private val requests: InputRequestRetry = InputRequestRetry()) {
    /** Declared inputs whose bytes are neither in the regional store nor on this worker. */
    class MissingInputs(val paths: List<String>) :
        IllegalStateException("${paths.size} declared input(s) are neither stored nor local, first ${paths.first()}")

    /** A rejected plan/local binding is deterministic, not a transport failure or missing input. */
    class DeclaredInputMismatch(val detail: String) : IllegalArgumentException(detail)

    /**
     * Publishes [paths] under the shared root and returns their inventory. A file in [declared] (path to sha256, from
     * the bench plan) is resolved by content hash first: when `input-blobs/<sha>` already exists its local bytes are
     * neither required nor read, so a planner that selected from a corpus index never has to materialize it. Otherwise
     * the local bytes are hashed, must equal the declaration, and are uploaded. A declared input that is in neither
     * place fails with [MissingInputs], naming all of them, so the caller can have the bench materialize the bytes and
     * publish again. Iterations still verify every fetched byte against the hash.
     */
    fun publish(paths: List<String>, checkActive: () -> Unit = {}, declared: Map<String, String> = emptyMap()): List<SharedInput> {
        val canonical = root.toRealPath()
        val missing = mutableListOf<String>()
        val wanted = declared.filterKeys { it in paths }.toSortedMap()
        for ((relative, sha) in wanted) { checkActive(); safeRelative(relative); require(sha.matches(SHA256)) }
        val available = stored(wanted.values.distinct(), checkActive).toMutableMap()
        val stored = wanted.mapNotNull { (relative, sha) ->
            checkActive()
            val key = "input-blobs/$sha"
            val path = root.resolve(safeRelative(relative))
            val size = available[sha] ?: if (Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath().startsWith(canonical)) {
                val observed = hashFile(path)
                // Both bindings, so a job's diagnostics show which bytes the node held against which the plan declared.
                if (observed != sha) throw DeclaredInputMismatch(
                    "declared input checksum mismatch: $relative (declared $sha, local $observed, ${Files.size(path)} bytes)")
                requests.run("upload", checkActive) { transport.put(key, path, sha) }
                Files.size(path).also { available[sha] = it }
            } else { missing += relative; null }
            size?.let { SharedInput(InputFile(relative, sha, it), key, "identity", sha, it) }
        }
        if (missing.isNotEmpty()) throw MissingInputs(missing)
        // A declared file can also lie inside an undeclared include directory; its declared entry wins.
        val local = publishLocal(paths.filterNot { it in declared }, canonical, checkActive).filterNot { it.file.path in declared }
        return if (stored.isEmpty()) local else (stored + local).sortedBy { it.file.path }
    }

    /** Bound both in-flight requests and queued tasks; only the read-only presence checks run concurrently. */
    private fun stored(hashes: List<String>, checkActive: () -> Unit): Map<String, Long?> {
        if (hashes.size < 2) return hashes.associateWith { sha ->
            requests.run("presence", checkActive) { transport.stored("input-blobs/$sha", sha) }
        }
        val sizes = arrayOfNulls<Long>(hashes.size)
        val next = AtomicInteger()
        val pool = Executors.newFixedThreadPool(minOf(8, hashes.size)) { task ->
            Thread(task, "shared-input-presence").apply { isDaemon = true }
        }
        val completed = ExecutorCompletionService<Unit>(pool)
        val tasks = List(minOf(8, hashes.size)) { completed.submit(Callable {
            while (true) {
                val index = next.getAndIncrement()
                if (index >= hashes.size) break
                checkActive()
                val sha = hashes[index]
                sizes[index] = requests.run("presence", checkActive) { transport.stored("input-blobs/$sha", sha) }
            }
        }) }
        try {
            repeat(tasks.size) {
                while (true) {
                    checkActive()
                    val task = completed.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    try { task.get() } catch (failure: ExecutionException) { throw failure.cause ?: failure }
                    break
                }
            }
        } finally {
            tasks.forEach { it.cancel(true) }; pool.shutdownNow()
        }
        return hashes.withIndex().associate { (index, sha) -> sha to sizes[index] }
    }

    private fun publishLocal(paths: List<String>, canonical: Path, checkActive: () -> Unit): List<SharedInput> {
        val files = paths.flatMap { relative ->
            val path = root.resolve(safeRelative(relative))
            require(path.toRealPath().startsWith(canonical)) { "input escapes shared root" }
            if (Files.isDirectory(path, NOFOLLOW_LINKS)) Files.walk(path).use { it.filter { p ->
                !Files.isDirectory(p, NOFOLLOW_LINKS) && root.relativize(p).first().toString() != ".lab-inputs"
            }.toList() }
            else listOf(path)
        }.distinct().sorted()
        return files.map { path ->
            checkActive()
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath().startsWith(canonical))
            val file = InputFile(root.relativize(path).toString().replace('\\', '/'), hashFile(path), Files.size(path))
            val packed = path.resolveSibling(path.fileName.toString() + ".zst")
            val source = if (Files.isRegularFile(packed, NOFOLLOW_LINKS) && matchesPacked(packed, file)) packed else path
            val stored = if (source == path) file else file.copy(sha256 = hashFile(source), bytes = Files.size(source))
            val md5 = Files.newInputStream(source).use { stream ->
                val digest = MessageDigest.getInstance("MD5"); val buffer = ByteArray(64 * 1024)
                while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
                digest.digest().hex()
            }
            val original = "$existingPrefix/${file.path}" + if (source == path) "" else ".zst"
            fun matches(key: String) = requests.run("metadata", checkActive) { transport.matches(key, stored, md5) }
            val key = if (matches(original)) original else "input-blobs/${stored.sha256}"
            if (key != original && !matches(key)) requests.run("upload", checkActive) { transport.put(key, source, stored.sha256) }
            SharedInput(file, key, if (source == path) "identity" else "zstd", stored.sha256, stored.bytes)
        }
    }

    fun view(inputs: List<SharedInput>): Path {
        require(inputs.isNotEmpty() && inputs.map { it.file.path }.distinct().size == inputs.size)
        Files.createDirectories(root)
        val inventory = inputs.sortedBy { it.file.path }
        val key = ExecutionStore.digest(Json.encodeToString(kotlinx.serialization.builtins.ListSerializer(SharedInput.serializer()), inventory))
        return Files.createDirectories(root.resolve(".lab-inputs/views/$key"))
    }

    fun acquire(inputs: List<SharedInput>, checkActive: () -> Unit = {}, required: List<String>? = null): SharedInputLease {
        val pin = SharedInputCache(root.resolve(".lab-inputs"), maxBytes).pin(view(inputs))
        try { return SharedInputLease(resolve(inputs, checkActive, required), pin) }
        catch (failure: Throwable) { pin.close(); throw failure }
    }

    /** Restore the accepted members of one native planner collection under its consumer's POSIX lock. */
    fun restoreCollection(collection: String, inventory: List<SharedInput>, minFreeBytes: Long,
                          checkActive: () -> Unit = {}): List<RestoredCorpusFile> {
        require(collection.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) { "invalid collection name" }
        require(minFreeBytes >= 0)
        val selected = inventory.filter { it.file.path.startsWith("$collection/") }.sortedBy { it.file.path }
        require(selected.isNotEmpty()) { "no accepted input files for collection $collection" }
        require(selected.distinctBy { it.file.path }.size == selected.size) { "ambiguous accepted collection inventory" }
        val canonical = root.toRealPath()
        val locks = restoreDirectory(canonical, Path.of(".locks"))
        return ProcessFilePin.withLock(locks.resolve("$collection.lock"), checkActive, pollMs = 100) {
            check(Files.isDirectory(canonical.resolve(collection), NOFOLLOW_LINKS)) {
                "native planner collection $collection must already exist as a directory"
            }
            val stagingDir = restoreDirectory(canonical, Path.of(".lab-corpus-restore")).resolve(collection)
            // A terminated restore can strand staging bytes. No other restore of this collection holds the lock.
            if (Files.exists(stagingDir, NOFOLLOW_LINKS)) {
                check(Files.isDirectory(stagingDir, NOFOLLOW_LINKS)) { "unsafe corpus staging directory" }
                deleteTree(stagingDir)
            }
            val files = selected.map { input ->
                val file = input.file
                val relative = safeRelative(file.path)
                require(relative.joinToString("/") == file.path) { "noncanonical accepted input path ${file.path}" }
                val target = restoreDirectory(canonical, relative.parent).resolve(relative.fileName)
                check(!Files.exists(target, NOFOLLOW_LINKS) || valid(target, file)) {
                    "existing corpus file conflicts with accepted input ${file.path} (SHA-256 ${file.sha256})"
                }
                input to target
            }
            Files.createDirectory(stagingDir)
            try {
                files.map { (input, target) ->
                    checkActive()
                    val file = input.file
                    val missing = !Files.exists(target, NOFOLLOW_LINKS)
                    if (missing) restoreMember(input, target, stagingDir, minFreeBytes, checkActive)
                    check(valid(target, file)) { "restored input failed readback: ${file.path} (SHA-256 ${file.sha256})" }
                    RestoredCorpusFile(file.path, file.sha256, file.bytes, missing)
                }
            } finally {
                deleteTree(stagingDir)
            }
        }
    }

    private fun restoreMember(input: SharedInput, target: Path, stagingDir: Path, minFreeBytes: Long, checkActive: () -> Unit) {
        val file = input.file
        val volume = Files.getFileStore(stagingDir)
        check(Files.getFileStore(target.parent) == volume) { "cannot atomically restore across volumes: ${file.path}" }
        val available = volume.usableSpace - minFreeBytes
        check(available >= input.storedBytes && available - input.storedBytes >= file.bytes) {
            "insufficient space above the admission floor to restore ${file.path}"
        }
        val staging = Files.createTempFile(stagingDir, ".restore-", ".partial")
        try {
            fetch(input, staging, checkActive)
            check(valid(staging, file)) { "decoded input checksum or size mismatch" }
            checkActive()
            FileChannel.open(staging, WRITE).use { it.force(true) }
            // Link only a verified file and fail if another writer already published this name.
            Files.createLink(target, staging)
            FileChannel.open(target.parent, READ).use { it.force(true) }
        } catch (failure: Exception) {
            throw IllegalStateException(
                "cannot restore ${file.path} (SHA-256 ${file.sha256}): ${failure.message ?: failure.javaClass.simpleName}",
                failure
            )
        } finally {
            Files.deleteIfExists(staging)
        }
    }

    private fun restoreDirectory(canonical: Path, relative: Path): Path {
        var directory = canonical
        for (part in relative) {
            directory = directory.resolve(part)
            try { Files.createDirectory(directory) } catch (_: FileAlreadyExistsException) { }
            check(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "unsafe corpus directory ${canonical.relativize(directory)}" }
        }
        return directory
    }

    fun resolve(inputs: List<SharedInput>, checkActive: () -> Unit = {}, required: List<String>? = null): Path {
        val view = view(inputs)
        val canonical = root.toRealPath()
        for (input in inputs.filter { candidate -> required == null || required.any {
            it.isEmpty() || candidate.file.path == it || candidate.file.path.startsWith(it.trimEnd('/') + "/")
        } }) {
            checkActive()
            val file = input.file; val target = view.resolve(safeRelative(file.path))
            synchronized(sharedInputMutex) {
                Files.createDirectories(target.parent)
                require(target.parent.toRealPath().startsWith(canonical) && !Files.isSymbolicLink(target))
                if (valid(target, file)) continue
                val existing = root.resolve(safeRelative(file.path))
                fun link(source: Path) {
                    if (!valid(target, file)) {
                        Files.deleteIfExists(target)
                        try { Files.createLink(target, source) }
                        catch (_: java.nio.file.FileAlreadyExistsException) { check(valid(target, file)) }
                    }
                    val localPacked = existing.resolveSibling(existing.fileName.toString() + ".zst")
                    if (input.encoding == "zstd" && !Files.exists(existing, NOFOLLOW_LINKS) &&
                        localPacked.toRealPathOrNull()?.startsWith(canonical) == true &&
                        valid(localPacked, file.copy(sha256 = input.storedSha256, bytes = input.storedBytes))) {
                        try { Files.createLink(existing, source) } catch (_: java.nio.file.FileAlreadyExistsException) { }
                    }
                }
                if (existing.toRealPathOrNull()?.startsWith(canonical) == true && valid(existing, file)) link(existing) else {
                    val blob = root.resolve(".lab-inputs/blobs/${file.sha256}")
                    Files.createDirectories(blob.parent)
                    require(blob.parent.toRealPath().startsWith(canonical))
                    blobPin(blob.resolveSibling("${file.sha256}.lock"), checkActive).use {
                        if (!valid(blob, file)) {
                            val staging = Files.createTempFile(blob.parent, ".${file.sha256}-input-", ".partial")
                            try {
                                fetch(input, staging, checkActive)
                                check(valid(staging, file)) { "shared input checksum mismatch" }
                                checkActive()
                                Files.move(staging, blob, ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                            } finally { Files.deleteIfExists(staging) }
                        }
                        link(blob)
                        Files.setLastModifiedTime(blob, java.nio.file.attribute.FileTime.fromMillis(now()))
                    }
                }
            }
        }
        return view
    }

    private fun Path.toRealPathOrNull(): Path? = runCatching { toRealPath() }.getOrNull()

    private fun blobPin(path: Path, checkActive: () -> Unit): ProcessFilePin = ProcessFilePin.await(path, checkActive)

    private fun matchesPacked(path: Path, file: InputFile): Boolean = runCatching {
        ZstdInputStreamNoFinalizer(Files.newInputStream(path)).use { input ->
            val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(64 * 1024); var bytes = 0L
            while (true) {
                val count = input.read(buffer); if (count < 0) break
                bytes += count; require(bytes <= file.bytes); digest.update(buffer, 0, count)
            }
            bytes == file.bytes && digest.digest().hex() == file.sha256
        }
    }.getOrDefault(false)

    private fun fetch(input: SharedInput, destination: Path, checkActive: () -> Unit) {
        val packed = Files.createTempFile(destination.parent, ".${input.file.sha256}-transfer-", ".partial")
        try {
            val local = root.resolve(safeRelative(input.file.path + ".zst"))
            val source = if (input.encoding == "zstd" && local.toRealPathOrNull()?.startsWith(root.toRealPath()) == true &&
                valid(local, input.file.copy(sha256 = input.storedSha256, bytes = input.storedBytes))) local else {
                requests.run("download", checkActive) { transport.get(input.key, packed, input.storedBytes) }
                packed
            }
            check(Files.size(source) == input.storedBytes && hashFile(source) == input.storedSha256) { "stored input checksum mismatch" }
            if (input.encoding == "identity") Files.move(source, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            else ZstdInputStreamNoFinalizer(Files.newInputStream(source)).use { stream ->
                Files.newOutputStream(destination).use { output ->
                    val buffer = ByteArray(64 * 1024); var bytes = 0L
                    while (true) {
                        val count = stream.read(buffer); if (count < 0) break
                        bytes += count; check(bytes <= input.file.bytes); output.write(buffer, 0, count)
                    }
                }
            }
        } finally { Files.deleteIfExists(packed) }
    }

    /** Fetches a checksum-addressed blob from `input-blobs/<sha256>` into [destination], bounded by [remainingMs]. */
    fun fetchBlob(sha: String, destination: Path, maxBytes: Long, remainingMs: () -> Long): Boolean {
        require(sha.matches(SHA256))
        val key = "input-blobs/$sha"
        fun active() { if (remainingMs() <= 0L) throw LeaseLost("shared input download deadline expired") }
        active()
        val size = try {
            requests.run("metadata", ::active) { transport.stored(key, sha, remainingMs) }
        } catch (failure: Exception) {
            if (failure is java.util.concurrent.CancellationException || failure is NotRetryable || failure is InterruptedException) throw failure
            return false
        } ?: return false
        if (size !in 1..maxBytes) return false
        return try {
            requests.run("download", ::active) { transport.get(key, destination, size, remainingMs) }
            true
        } catch (failure: Exception) {
            if (failure is java.util.concurrent.CancellationException || failure is NotRetryable || failure is InterruptedException) throw failure
            false
        }
    }

    /** Best-effort conditional upload of verified [source] to `input-blobs/<sha256>`, bounded by [remainingMs]. */
    fun publishBlob(sha: String, source: Path, remainingMs: () -> Long) {
        require(sha.matches(SHA256))
        val key = "input-blobs/$sha"
        fun active() { if (remainingMs() <= 0L) throw LeaseLost("shared input upload deadline expired") }
        active()
        try {
            requests.run("upload", ::active) { transport.put(key, source, sha, remainingMs) }
        } catch (failure: Exception) {
            if (failure is java.util.concurrent.CancellationException || failure is NotRetryable || failure is InterruptedException) throw failure
        }
    }

    /** Views `input-blobs/<sha256>` as a regional cache for checksum-pinned Gradle distributions. */
    fun asDistributionStore(): com.eignex.lab.worker.GradleDistributionStore = object : com.eignex.lab.worker.GradleDistributionStore {
        override fun fetch(sha256: String, target: Path, maxBytes: Long, remainingMs: () -> Long): Boolean =
            fetchBlob(sha256, target, maxBytes, remainingMs)
        override fun publish(sha256: String, source: Path, remainingMs: () -> Long) =
            publishBlob(sha256, source, remainingMs)
    }

    private fun valid(path: Path, file: InputFile) = Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == file.bytes && hashFile(path) == file.sha256

    companion object {
        fun environment(environment: Map<String, String> = System.getenv(),
                        publishSignature: ((InputSignature) -> SignedInput)? = null,
                        requests: InputRequestRetry = InputRequestRetry()): SharedInputs? {
            val root = environment["LAB_SHARED_INPUT_ROOT"] ?: return null
            val base = requireNotNull(environment["LAB_SHARED_INPUT_URL"])
            val signedReads = environment["LAB_SHARED_INPUT_SIGNED_READS"]?.equals("true", ignoreCase = true) == true
            return SharedInputs(Path.of(root), HttpInputTransport(URI(base), environment["LAB_SHARED_INPUT_SIGNER"]?.let(URI::create), publishSignature, signedReads),
                maxBytes = environment["LAB_SHARED_INPUT_MAX_BYTES"]?.toLong() ?: 8L * 1024 * 1024 * 1024, identity = base,
                requests = requests)
        }
    }
}

@Serializable
internal data class RestoredCorpusFile(val path: String, val sha256: String, val bytes: Long, val restored: Boolean)

/** [bytes] is the size a solve declares for a result upload ([ResultBlobs]); the store's signer never sees it. */
@Serializable internal data class InputSignature(val method: String, val key: String, val sha256: String? = null, val bytes: Long? = null)
@Serializable internal data class SignedInput(val url: String, val headers: Map<String, String> = emptyMap())

private val inputSigningClient: HttpClient by lazy {
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
}
private val sharedInputMutex = Any()

internal fun signInput(signer: URI, signature: InputSignature, remainingMs: (() -> Long)? = null): SignedInput {
    require(signer.scheme == "http" && signer.host in setOf("127.0.0.1", "localhost", "::1") && signer.userInfo == null)
    val builder = HttpRequest.newBuilder(signer).timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(Json.encodeToString(InputSignature.serializer(), signature)))
    val response = if (remainingMs == null) {
        try { inputSigningClient.send(builder.build(), HttpResponse.BodyHandlers.ofString()) }
        catch (failure: IOException) { throw IOException("input signing transport failed", failure) }
    } else sendBoundedHttp(inputSigningClient, "input signing", builder, HttpResponse.BodyHandlers.ofString(), 15_000L, remainingMs)
    if (response.statusCode() in setOf(408, 429, 500, 502, 503, 504)) throw IOException("input signing HTTP ${response.statusCode()}")
    check(response.statusCode() == 200) { "input signing unavailable" }
    return Json.decodeFromString<SignedInput>(response.body())
}

private fun <T> sendBoundedHttp(client: HttpClient, stage: String, builder: HttpRequest.Builder,
                                handler: HttpResponse.BodyHandler<T>, maxTimeoutMs: Long,
                                remainingMs: () -> Long): HttpResponse<T> {
    val available = remainingMs()
    if (available <= 0L) throw LeaseLost("$stage deadline expired")
    val request = builder.timeout(Duration.ofMillis(minOf(available, maxTimeoutMs))).build()
    val future = client.sendAsync(request, handler)
    try {
        while (true) {
            val remaining = remainingMs()
            if (remaining <= 0L) throw LeaseLost("$stage deadline expired")
            try {
                return future.get(minOf(100L, remaining), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
            } catch (failure: ExecutionException) {
                val cause = failure.cause ?: failure
                if (cause is IOException) throw IOException("$stage transport failed", cause)
                throw cause
            }
        }
    } finally {
        future.cancel(true)
    }
}

private fun <T> runBoundedTransport(remainingMs: () -> Long, action: () -> T): T {
    if (remainingMs() <= 0L) throw LeaseLost("shared input transfer deadline expired")
    val result = CompletableFuture<T>()
    val worker = Thread({
        try { result.complete(action()) } catch (failure: Throwable) { result.completeExceptionally(failure) }
    }, "shared-input-bounded").apply { isDaemon = true; start() }
    try {
        while (true) {
            val remaining = remainingMs()
            if (remaining <= 0L) throw LeaseLost("shared input transfer deadline expired")
            try {
                return result.get(minOf(100L, remaining), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
            } catch (failure: ExecutionException) {
                throw failure.cause ?: failure
            }
        }
    } finally {
        if (!result.isDone) worker.interrupt()
    }
}

internal class HttpInputTransport(private val base: URI, private val signer: URI? = null,
                                 private val publishSignature: ((InputSignature) -> SignedInput)? = null,
                                 private val signedReads: Boolean = false) : InputTransport {
    private val client: HttpClient get() = inputSigningClient
    init {
        require(base.scheme == "https" && base.userInfo == null && base.rawQuery == null)
        require(signer == null || signer.scheme == "http" && signer.host in setOf("127.0.0.1", "localhost", "::1"))
    }
    private fun <T> send(stage: String, request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> {
        val response = try { client.send(request, handler) }
        catch (failure: IOException) { throw IOException("shared input $stage transport failed", failure) }
        if (response.statusCode() in setOf(408, 429, 500, 502, 503, 504)) throw IOException("shared input $stage HTTP ${response.statusCode()}")
        return response
    }
    private fun <T> sendBounded(stage: String, builder: HttpRequest.Builder, handler: HttpResponse.BodyHandler<T>,
                                maxTimeoutMs: Long, remainingMs: () -> Long): HttpResponse<T> {
        val response = sendBoundedHttp(client, "shared input $stage", builder, handler, maxTimeoutMs, remainingMs)
        if (response.statusCode() in setOf(408, 429, 500, 502, 503, 504)) throw IOException("shared input $stage HTTP ${response.statusCode()}")
        return response
    }
    private fun request(method: String, key: String, sha: String? = null, remainingMs: (() -> Long)? = null): Pair<HttpRequest.Builder, Map<String, String>> {
        safeRelative(key)
        val signature = InputSignature(method, key, if (method == "PUT") sha else null)
        val signed = if ((method == "PUT" || signedReads) && publishSignature != null) publishSignature.invoke(signature) else if (signer != null) {
            signInput(signer, signature, remainingMs)
        } else SignedInput(base.toString().trimEnd('/') + "/" + key.split('/').joinToString("/") { java.net.URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20") })
        val uri = URI(signed.url); require(uri.scheme == "https" && uri.userInfo == null)
        val builder = HttpRequest.newBuilder(uri).timeout(if (method == "HEAD") Duration.ofSeconds(15) else Duration.ofMinutes(10))
            .also { request -> signed.headers.forEach { (name, value) -> request.header(name, value) } }
        return builder to signed.headers
    }
    private fun metadataSha256(response: HttpResponse<*>): String =
        response.headers().firstValue("x-amz-meta-sha256").or { response.headers().firstValue("x-goog-meta-sha256") }.orElse("")
    override fun matches(key: String, file: InputFile, md5: String): Boolean {
        val response = send("metadata", request("HEAD", key).first.method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding())
        if (response.statusCode() == 404) return false
        check(response.statusCode() == 200) { "shared input metadata unavailable (${response.statusCode()})" }
        val length = response.headers().firstValue("Content-Length").orElse("").toLongOrNull()
        val checksum = metadataSha256(response)
        val etag = response.headers().firstValue("ETag").orElse("").trim('"')
        return length == file.bytes && (checksum == file.sha256 || etag == md5)
    }
    override fun stored(key: String, sha: String): Long? =
        storedResponse(send("metadata", request("HEAD", key).first.method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()), sha)
    override fun stored(key: String, sha: String, remainingMs: () -> Long): Long? =
        storedResponse(sendBounded("metadata", request("HEAD", key, remainingMs = remainingMs).first.method("HEAD", HttpRequest.BodyPublishers.noBody()), HttpResponse.BodyHandlers.discarding(), 15_000L, remainingMs), sha)
    private fun storedResponse(response: HttpResponse<*>, sha: String): Long? {
        if (response.statusCode() == 404) return null
        check(response.statusCode() == 200) { "shared input metadata unavailable (${response.statusCode()})" }
        if (metadataSha256(response) != sha) return null
        return response.headers().firstValue("Content-Length").orElse("").toLongOrNull()
    }
    private fun putBuilder(key: String, source: Path, sha: String, remainingMs: (() -> Long)? = null): HttpRequest.Builder {
        val (builder, signedHeaders) = request("PUT", key, sha, remainingMs)
        if (signedHeaders.isEmpty()) {
            val digest = sha.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            builder.setHeader("If-None-Match", "*").setHeader("x-amz-meta-sha256", sha)
                .setHeader("x-amz-checksum-sha256", Base64.getEncoder().encodeToString(digest))
        }
        return builder.PUT(HttpRequest.BodyPublishers.ofFile(source))
    }
    override fun put(key: String, source: Path, sha: String) {
        val response = send("upload", putBuilder(key, source, sha).build(), HttpResponse.BodyHandlers.discarding())
        check(response.statusCode() in setOf(200, 201, 204, 412)) { "shared input publication unavailable (${response.statusCode()})" }
    }
    override fun put(key: String, source: Path, sha: String, remainingMs: () -> Long) {
        val response = sendBounded("upload", putBuilder(key, source, sha, remainingMs), HttpResponse.BodyHandlers.discarding(), 600_000L, remainingMs)
        check(response.statusCode() in setOf(200, 201, 204, 412)) { "shared input publication unavailable (${response.statusCode()})" }
    }
    override fun get(key: String, destination: Path, maxBytes: Long) {
        // Transient statuses surface as IOException for the caller's retry; each try writes [destination] afresh, so a
        // retry never leaves an earlier try's partial or error body ahead of or behind the bytes.
        val response = send("download", request("GET", key).first.GET().build(), storedInputBody(destination, maxBytes))
        check(response.statusCode() == 200) { "shared input download unavailable (${response.statusCode()})" }
    }
    override fun get(key: String, destination: Path, maxBytes: Long, remainingMs: () -> Long) {
        val response = sendBounded("download", request("GET", key, remainingMs = remainingMs).first.GET(), storedInputBody(destination, maxBytes), 600_000L, remainingMs)
        check(response.statusCode() == 200) { "shared input download unavailable (${response.statusCode()})" }
    }
}

internal fun storedInputBody(destination: Path, maxBytes: Long): HttpResponse.BodyHandler<Path> {
    val file = HttpResponse.BodyHandlers.ofFile(destination, java.nio.file.StandardOpenOption.CREATE, WRITE,
        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)
    val bounded = HttpResponse.BodyHandlers.limiting(file, maxBytes)
    return HttpResponse.BodyHandler { response ->
        if (response.statusCode() == 200) bounded.apply(response) else HttpResponse.BodySubscribers.replacing(destination)
    }
}

/**
 * Build archives of cloud preparations, kept by content hash in the regional store beside the shared inputs. Cloud
 * workers write and read them over the free regional route, so the archives never cross the internet; the store's
 * lifecycle expires them.
 */
internal interface BuildArchives {
    /** The size of archive [sha] when the store holds it, else null. */
    fun size(sha: String): Long?
    fun put(source: Path, sha: String)
    fun get(sha: String, destination: Path)

    companion object {
        const val PREFIX = "build-blobs"

        /** A cloud worker's view: unsigned regional reads (or signed via [publishSignature] when `LAB_SHARED_INPUT_SIGNED_READS=true`), writes signed through its session. Null on the local machine. */
        fun worker(environment: Map<String, String> = System.getenv(), publishSignature: ((InputSignature) -> SignedInput)? = null): BuildArchives? {
            if (environment["LAB_SHARED_INPUT_SIGNER"] != null) return null
            val base = environment["LAB_SHARED_INPUT_URL"] ?: return null
            val signedReads = environment["LAB_SHARED_INPUT_SIGNED_READS"]?.equals("true", ignoreCase = true) == true
            return RegionalBuildArchives(HttpInputTransport(URI(base), publishSignature = publishSignature, signedReads = signedReads))
        }

        /** The coordinator's view: reads signed by its loopback signer. Null when no regional store is configured. */
        fun coordinator(environment: Map<String, String> = System.getenv()): BuildArchives? {
            val base = environment["LAB_SHARED_INPUT_URL"] ?: return null
            val signer = environment["LAB_SHARED_INPUT_SIGNER"] ?: return null
            return RegionalBuildArchives(HttpInputTransport(URI(base), URI(signer)))
        }
    }
}

/** Content-addressed blobs under [prefix] of the regional store: build archives, or solve results ([ResultBlobs]). */
internal class RegionalBuildArchives(private val transport: HttpInputTransport, private val prefix: String = BuildArchives.PREFIX) : BuildArchives {
    private fun key(sha: String): String { require(sha.matches(SHA256)); return "$prefix/$sha" }
    override fun size(sha: String): Long? = transport.stored(key(sha), sha)
    override fun put(source: Path, sha: String) = transport.put(key(sha), source, sha)
    override fun get(sha: String, destination: Path) = transport.get(key(sha), destination)
}

internal class SharedInputLease(val directory: Path, private val pin: AutoCloseable) : AutoCloseable {
    override fun close() = pin.close()
}

internal class SharedCheckInputUnavailable(cause: Throwable) :
    IllegalStateException("shared checking input temporarily unavailable: ${cause.message ?: cause.javaClass.simpleName}", cause)
