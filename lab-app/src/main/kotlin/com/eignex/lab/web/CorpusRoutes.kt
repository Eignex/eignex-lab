package com.eignex.lab.web

import com.eignex.lab.execution.*
import com.eignex.lab.util.*
import com.github.luben.zstd.ZstdIOException
import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.Flow

/** Stored-byte metadata, shared by every collection; paths and hashes retain compression suffixes. */
@Serializable
internal data class CorpusIndex(val collection: String, val files: List<Entry>, val version: Int = 1) {
    @Serializable
    data class Entry(val path: String, val sha256: String, val bytes: Long)

    fun validate(expected: String) {
        require(version == 1 && collection == expected) { "unsupported or mismatched corpus index" }
        require(files.map { it.path }.toSet().size == files.size) { "duplicate corpus index path" }
        for (file in files) {
            require(file.sha256.matches(INDEX_SHA256) && file.bytes >= 0) { "invalid corpus index checksum or size" }
            require(file.path.isNotEmpty() && file.path.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                file.path.none { it == '\\' || it.isISOControl() }) { "unsafe corpus index path" }
        }
    }
}

/** Verified readback returned after publishing a content-addressed zstd corpus blob. */
@Serializable
internal data class CorpusBlobReceipt(
    val key: String,
    val sha256: String,
    val bytes: Long,
    val decodedSha256: String,
    val decodedBytes: Long,
    val created: Boolean,
)

/** Verified stored and decoded readback for one member of a published corpus collection. */
@Serializable
internal data class CorpusPublishedFile(
    val path: String,
    val declaredPath: String,
    val key: String,
    val sha256: String,
    val bytes: Long,
    val decodedSha256: String,
    val decodedBytes: Long,
)

/** Verified catalog and per-blob readback returned after publishing an immutable collection index. */
@Serializable
internal data class CorpusPublishReceipt(
    val version: Int = 1,
    val collection: String,
    val indexKey: String,
    val indexBytes: Long,
    val indexSha256: String,
    val archiveBytes: Long? = null,
    val archiveSha256: String? = null,
    val files: List<CorpusPublishedFile>,
)

/** Reads existing indexes and publishes content-addressed zstd blobs and immutable collection indexes. */
internal class CorpusIndexes(
    private val root: Path,
    private val environment: Map<String, String> = System.getenv(),
    private val sign: (URI, InputSignature) -> SignedInput = ::signInput,
    private val download: (SignedInput) -> ByteArray? = ::downloadIndex,
    private val exists: (SignedInput) -> Boolean = ::headRemote,
    private val upload: (SignedInput, Path) -> Boolean = ::uploadRemote,
    private val downloadFile: (SignedInput, Path, Long) -> Boolean = { address, dest, limit -> downloadRemoteFile(address, dest, limit) },
) {
    fun get(collection: String): CorpusIndex? {
        requireCollection(collection)
        try {
            val shared = environment["LAB_SHARED_INPUT_URL"]?.takeIf { it.isNotBlank() }
            val mirror = environment["LAB_CORPUS_MIRROR"]?.takeIf { it.isNotBlank() }
                ?: shared?.let { it.trimEnd('/') + "/corpus-packs" }
            val bytes = if (mirror != null) {
                validateRemoteBase(mirror)
                val key = "corpus-packs/$collection.index.tar"
                val address = environment["LAB_SHARED_INPUT_SIGNER"]?.takeIf { it.isNotBlank() }?.let {
                    sign(URI(it), InputSignature("GET", key))
                } ?: SignedInput(mirror.trimEnd('/') + "/$collection.index.tar")
                val archive = download(address) ?: return null
                extractIndexTar(archive)
            } else {
                val local = readableLocalRoot()
                val path = local.resolve(".index/$collection.json")
                try {
                    check(path.toRealPath().startsWith(local.toRealPath())) { "corpus index escapes storage root" }
                    Files.newInputStream(path).use { it.readNBytes(MAX_INDEX_BYTES + 1) }
                } catch (_: NoSuchFileException) { return null }
            }
            check(bytes.size <= MAX_INDEX_BYTES) { "corpus index exceeds metadata limit" }
            return indexJson.decodeFromString<CorpusIndex>(bytes.decodeToString(throwOnInvalidSequence = true)).also { it.validate(collection) }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ApiError.Unavailable("corpus index backend unavailable; retry later")
        } catch (_: Exception) {
            // Signed URLs, signer addresses and local paths must not leak through backend diagnostics.
            throw ApiError.Unavailable("corpus index backend unavailable or invalid; check storage and signing configuration")
        }
    }

    /**
     * Store one zstd-compressed blob under `input-blobs/{sha256}` after verifying that the uploaded bytes hash to
     * [sha256] and decode as a valid zstd stream, then read the stored blob back and return its verified receipt.
     */
    fun publishBlob(sha256: String, body: InputStream): CorpusBlobReceipt {
        require(sha256.matches(INDEX_SHA256)) { "invalid corpus blob sha256" }
        val incoming = Files.createTempFile("corpus-blob-in-", ".partial")
        try {
            val received = streamToFile(body, incoming, MAX_BLOB_BYTES)
            if (received.sha256 != sha256) {
                throw ApiError.Invalid("corpus blob checksum mismatch: declared $sha256, received ${received.sha256}")
            }
            val decoded = verifyZstd(incoming, received.bytes)
            val key = "input-blobs/$sha256"
            val signer = remoteSignerForPublish()
            return if (signer != null) {
                val created = if (exists(sign(signer, InputSignature("HEAD", key)))) false
                else upload(sign(signer, InputSignature("PUT", key, sha256)), incoming)
                val readback = Files.createTempFile("corpus-blob-out-", ".partial")
                try {
                    check(downloadFile(sign(signer, InputSignature("GET", key)), readback, MAX_BLOB_BYTES)) {
                        "published corpus blob missing on readback"
                    }
                    val verified = verifyStoredZstdFile(readback, sha256, received.bytes)
                    check(verified.decoded == decoded) { "published corpus blob decoded readback mismatch" }
                    CorpusBlobReceipt(key, verified.stored.sha256, verified.stored.bytes,
                        verified.decoded.sha256, verified.decoded.bytes, created)
                } finally { Files.deleteIfExists(readback) }
            } else {
                val local = readableLocalRoot()
                val blobs = ensureLocalDirectory(local, Path.of(".lab-inputs/blobs"))
                val target = blobs.resolve(sha256)
                check(!Files.isSymbolicLink(target)) { "unsafe local corpus blob target" }
                val stage = Files.createTempFile(blobs, ".blob-$sha256-", ".partial")
                val created = try {
                    Files.copy(incoming, stage, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    try { Files.createLink(target, stage); true } catch (_: FileAlreadyExistsException) { false }
                } finally { Files.deleteIfExists(stage) }
                check(target.toRealPath().startsWith(local.toRealPath()) && Files.isRegularFile(target, NOFOLLOW_LINKS)) {
                    "local corpus blob escapes storage root"
                }
                val verified = verifyStoredZstdFile(target, sha256, received.bytes)
                check(verified.decoded == decoded) { "published corpus blob decoded readback mismatch" }
                CorpusBlobReceipt(key, verified.stored.sha256, verified.stored.bytes,
                    verified.decoded.sha256, verified.decoded.bytes, created)
            }
        } catch (failure: ApiError) {
            throw failure
        } catch (failure: IllegalArgumentException) {
            throw failure
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ApiError.Unavailable("corpus publish backend unavailable; retry later")
        } catch (_: Exception) {
            throw ApiError.Unavailable("corpus publish backend unavailable or invalid; check storage and signing configuration")
        } finally {
            Files.deleteIfExists(incoming)
        }
    }

    /**
     * Publish an immutable collection index after reading back and verifying every referenced blob, then read the
     * published catalog back and return both catalog and per-blob readback metadata.
     */
    fun publishIndex(collection: String, index: CorpusIndex): CorpusPublishReceipt {
        requireCollection(collection)
        index.validate(collection)
        require(index.files.isNotEmpty()) { "corpus index must list at least one file" }
        require(index.files.size <= MAX_INDEX_FILES) { "corpus index exceeds file count limit" }
        for (file in index.files) {
            require(file.path.endsWith(".zst")) { "published corpus files must be zstd-compressed (.zst): ${file.path}" }
            require(file.bytes in 4L..MAX_BLOB_BYTES) { "invalid corpus blob size for ${file.path}" }
        }
        val canonical = CorpusIndex(collection, index.files.sortedBy { it.path }, version = 1)
        val indexBytes = indexJson.encodeToString(CorpusIndex.serializer(), canonical).toByteArray(Charsets.UTF_8)
        require(indexBytes.size <= MAX_INDEX_BYTES) { "corpus index exceeds metadata limit" }
        val indexSha256 = sha256Hex(indexBytes)
        try {
            val signer = remoteSignerForPublish()
            val indexKey = if (signer != null) "corpus-packs/$collection.index.tar" else ".index/$collection.json"
            val local = if (signer == null) readableLocalRoot() else null
            if (signer != null) {
                if (exists(sign(signer, InputSignature("HEAD", indexKey)))) {
                    throw ApiError.Conflict("corpus index $collection already exists")
                }
            } else {
                val existing = checkNotNull(local).resolve(".index/$collection.json")
                if (Files.exists(existing, NOFOLLOW_LINKS)) {
                    throw ApiError.Conflict("corpus index $collection already exists")
                }
            }
            val verifiedBlobs = linkedMapOf<String, VerifiedZstd>()
            for (sha in canonical.files.map { it.sha256 }.distinct()) {
                val blobKey = "input-blobs/$sha"
                verifiedBlobs[sha] = if (signer != null) {
                    val readback = Files.createTempFile("corpus-verify-", ".partial")
                    try {
                        if (!downloadFile(sign(signer, InputSignature("GET", blobKey)), readback, MAX_BLOB_BYTES)) {
                            throw ApiError.Invalid("corpus blob $sha is not published")
                        }
                        verifyStoredZstdFile(readback, sha)
                    } finally { Files.deleteIfExists(readback) }
                } else {
                    val path = checkNotNull(local).resolve(".lab-inputs/blobs/$sha")
                    if (!Files.exists(path, NOFOLLOW_LINKS)) {
                        throw ApiError.Invalid("corpus blob $sha is not published")
                    }
                    check(path.toRealPath().startsWith(local.toRealPath()) && Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                        "local corpus blob escapes storage root"
                    }
                    verifyStoredZstdFile(path, sha)
                }
            }
            val files = canonical.files.map { entry ->
                val blob = verifiedBlobs.getValue(entry.sha256)
                if (blob.stored.bytes != entry.bytes) {
                    throw ApiError.Invalid("corpus index byte count mismatch for ${entry.path}: declared ${entry.bytes}, stored ${blob.stored.bytes}")
                }
                CorpusPublishedFile(
                    path = entry.path,
                    declaredPath = "$collection/${entry.path}",
                    key = "input-blobs/${entry.sha256}",
                    sha256 = blob.stored.sha256,
                    bytes = blob.stored.bytes,
                    decodedSha256 = blob.decoded.sha256,
                    decodedBytes = blob.decoded.bytes,
                )
            }
            if (signer != null) {
                val archiveBytes = buildIndexTar(indexBytes)
                val archiveSha256 = sha256Hex(archiveBytes)
                val tarTemp = Files.createTempFile("corpus-index-", ".tar")
                try {
                    Files.write(tarTemp, archiveBytes)
                    if (!upload(sign(signer, InputSignature("PUT", indexKey, archiveSha256)), tarTemp)) {
                        throw ApiError.Conflict("corpus index $collection already exists")
                    }
                } finally { Files.deleteIfExists(tarTemp) }
                val readbackArchive = download(sign(signer, InputSignature("GET", indexKey)))
                    ?: error("published corpus index missing on readback")
                check(readbackArchive.size == archiveBytes.size && sha256Hex(readbackArchive) == archiveSha256) {
                    "published corpus index archive readback mismatch"
                }
                val readbackIndexBytes = extractIndexTar(readbackArchive)
                check(readbackIndexBytes.contentEquals(indexBytes)) { "published corpus index json readback mismatch" }
                val parsed = indexJson.decodeFromString<CorpusIndex>(readbackIndexBytes.decodeToString(throwOnInvalidSequence = true))
                parsed.validate(collection)
                check(parsed == canonical) { "published corpus index parsed readback mismatch" }
                return CorpusPublishReceipt(
                    version = 1,
                    collection = collection,
                    indexKey = indexKey,
                    indexBytes = readbackIndexBytes.size.toLong(),
                    indexSha256 = sha256Hex(readbackIndexBytes),
                    archiveBytes = readbackArchive.size.toLong(),
                    archiveSha256 = sha256Hex(readbackArchive),
                    files = files,
                )
            } else {
                val base = checkNotNull(local)
                val dir = ensureLocalDirectory(base, Path.of(".index"))
                val target = dir.resolve("$collection.json")
                check(!Files.isSymbolicLink(target)) { "unsafe local corpus index target" }
                val stage = Files.createTempFile(dir, ".index-$collection-", ".partial")
                try {
                    Files.write(stage, indexBytes)
                    try { Files.createLink(target, stage) }
                    catch (_: FileAlreadyExistsException) { throw ApiError.Conflict("corpus index $collection already exists") }
                } finally { Files.deleteIfExists(stage) }
                check(target.toRealPath().startsWith(base.toRealPath()) && Files.isRegularFile(target, NOFOLLOW_LINKS)) {
                    "local corpus index escapes storage root"
                }
                val readbackIndexBytes = Files.readAllBytes(target)
                check(readbackIndexBytes.contentEquals(indexBytes) && sha256Hex(readbackIndexBytes) == indexSha256) {
                    "published corpus index readback mismatch"
                }
                val parsed = indexJson.decodeFromString<CorpusIndex>(readbackIndexBytes.decodeToString(throwOnInvalidSequence = true))
                parsed.validate(collection)
                check(parsed == canonical) { "published corpus index parsed readback mismatch" }
                return CorpusPublishReceipt(
                    version = 1,
                    collection = collection,
                    indexKey = indexKey,
                    indexBytes = readbackIndexBytes.size.toLong(),
                    indexSha256 = sha256Hex(readbackIndexBytes),
                    files = files,
                )
            }
        } catch (failure: ApiError) {
            throw failure
        } catch (failure: IllegalArgumentException) {
            throw failure
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ApiError.Unavailable("corpus publish backend unavailable; retry later")
        } catch (_: Exception) {
            throw ApiError.Unavailable("corpus publish backend unavailable or invalid; check storage and signing configuration")
        }
    }

    private fun remoteSignerForPublish(): URI? {
        val shared = environment["LAB_SHARED_INPUT_URL"]?.takeIf { it.isNotBlank() }
        val mirror = environment["LAB_CORPUS_MIRROR"]?.takeIf { it.isNotBlank() }
            ?: shared?.let { it.trimEnd('/') + "/corpus-packs" }
        if (mirror == null) return null
        validateRemoteBase(mirror)
        val signer = environment["LAB_SHARED_INPUT_SIGNER"]?.takeIf { it.isNotBlank() }
            ?: throw ApiError.Unavailable("corpus publishing requires LAB_SHARED_INPUT_SIGNER")
        return URI(signer)
    }

    private fun readableLocalRoot(): Path {
        val local = environment["LAB_SHARED_INPUT_ROOT"]?.let(Path::of) ?: root
        Files.newDirectoryStream(local).use { }
        return local
    }
}

internal fun Route.corpusRoutes(indexes: CorpusIndexes) {
    get("/corpus/indexes/{collection}") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val collection = checkNotNull(call.parameters["collection"])
        val text = io {
            val index = indexes.get(collection) ?: throw ApiError.NotFound("no published corpus index for $collection")
            indexJson.encodeToString(CorpusIndex.serializer(), index)
        }
        call.respondText(text, ContentType.Application.Json)
    }
    put("/corpus/blobs/{sha256}") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val sha256 = checkNotNull(call.parameters["sha256"])
        val text = io {
            call.receiveChannel().toInputStream().use { input ->
                val receipt = indexes.publishBlob(sha256, input)
                indexJson.encodeToString(CorpusBlobReceipt.serializer(), receipt)
            }
        }
        call.respondText(text, ContentType.Application.Json)
    }
    @OptIn(ExperimentalSerializationApi::class)
    put("/corpus/indexes/{collection}") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val collection = checkNotNull(call.parameters["collection"])
        val text = io {
            val request = try {
                call.receiveChannel().toInputStream().use { raw ->
                    publishIndexJson.decodeFromStream<CorpusIndex>(BoundedUtf8InputStream(raw, MAX_INDEX_BYTES))
                }
            } catch (failure: ApiError) {
                throw failure
            } catch (_: SerializationException) {
                throw ApiError.Invalid("invalid corpus index JSON")
            } catch (_: CharacterCodingException) {
                throw ApiError.Invalid("invalid UTF-8 in corpus index")
            } catch (failure: IllegalArgumentException) {
                throw ApiError.Invalid(failure.message ?: "invalid corpus index JSON")
            }
            val receipt = indexes.publishIndex(collection, request)
            indexJson.encodeToString(CorpusPublishReceipt.serializer(), receipt)
        }
        call.respondText(text, ContentType.Application.Json)
    }
}

private data class ByteDigest(val sha256: String, val bytes: Long)
private data class VerifiedZstd(val stored: ByteDigest, val decoded: ByteDigest)

private val indexJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private val publishIndexJson = Json { ignoreUnknownKeys = false; encodeDefaults = true }
private val COLLECTION_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
private val INDEX_SHA256 = Regex("[a-f0-9]{64}")
private val ZSTD_MAGIC = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte())
private const val MAX_INDEX_BYTES = 256 * 1024 * 1024
private const val MAX_BLOB_BYTES = 256L * 1024 * 1024
private const val MAX_DECODED_BLOB_BYTES = 1024L * 1024 * 1024
private const val MAX_INDEX_FILES = 100_000
private val indexClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build() }

private fun requireCollection(collection: String) {
    require(collection.length <= 200 && collection.matches(COLLECTION_ID)) { "invalid collection id" }
}

private fun validateRemoteBase(url: String) {
    val base = URI(url)
    check(base.scheme == "https" && base.userInfo == null && base.rawQuery == null && base.rawFragment == null)
}

private fun ensureLocalDirectory(root: Path, relative: Path): Path {
    val canonical = root.toRealPath()
    var current = canonical
    for (part in relative) {
        current = current.resolve(part)
        try { Files.createDirectory(current) } catch (_: FileAlreadyExistsException) { }
        check(Files.isDirectory(current, NOFOLLOW_LINKS)) { "unsafe corpus storage directory" }
    }
    return current
}

/**
 * Streaming input wrapper that caps total bytes at [limit] and validates strict UTF-8 on the fly without
 * buffering the entire payload on heap.
 */
private class BoundedUtf8InputStream(private val delegate: InputStream, private val limit: Int) : InputStream() {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
    private val carry = ByteArray(4)
    private var carryLen = 0
    private val scratchChars = java.nio.CharBuffer.allocate(8 * 1024)
    private var total = 0L
    private var eofValidated = false

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n < 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = delegate.read(b, off, len)
        if (count < 0) {
            if (!eofValidated) {
                eofValidated = true
                validateChunk(ByteArray(0), 0, 0, endOfInput = true)
            }
            return -1
        }
        total += count
        if (total > limit) throw ApiError.Invalid("request body exceeds size limit")
        if (count > 0) validateChunk(b, off, count, endOfInput = false)
        return count
    }

    private fun validateChunk(bytes: ByteArray, off: Int, len: Int, endOfInput: Boolean) {
        val input = if (carryLen == 0) {
            ByteBuffer.wrap(bytes, off, len)
        } else {
            val combined = ByteArray(carryLen + len)
            System.arraycopy(carry, 0, combined, 0, carryLen)
            if (len > 0) System.arraycopy(bytes, off, combined, carryLen, len)
            carryLen = 0
            ByteBuffer.wrap(combined)
        }
        while (true) {
            scratchChars.clear()
            val result = decoder.decode(input, scratchChars, endOfInput)
            if (result.isError) result.throwException()
            if (result.isUnderflow) break
        }
        if (endOfInput) {
            scratchChars.clear()
            val flush = decoder.flush(scratchChars)
            if (flush.isError) flush.throwException()
        } else if (input.hasRemaining()) {
            carryLen = input.remaining()
            input.get(carry, 0, carryLen)
        }
    }
}

private fun streamToFile(input: InputStream, destination: Path, limit: Long): ByteDigest {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    Files.newOutputStream(destination).use { output ->
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw ApiError.Invalid("corpus blob exceeds ${limit / (1024 * 1024)} MiB limit")
            digest.update(buffer, 0, count)
            output.write(buffer, 0, count)
        }
    }
    return ByteDigest(digest.digest().hex(), total)
}

private fun verifyZstd(file: Path, storedBytes: Long): ByteDigest {
    if (storedBytes < ZSTD_MAGIC.size) throw ApiError.Invalid("corpus blob is not valid zstd")
    val magic = ByteArray(ZSTD_MAGIC.size)
    Files.newInputStream(file).use { input ->
        if (input.readNBytes(magic, 0, magic.size) != magic.size || !magic.contentEquals(ZSTD_MAGIC)) {
            throw ApiError.Invalid("corpus blob is not valid zstd")
        }
    }
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var decodedBytes = 0L
    try {
        ZstdInputStreamNoFinalizer(Files.newInputStream(file)).use { stream ->
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                decodedBytes += count
                if (decodedBytes > MAX_DECODED_BLOB_BYTES) {
                    throw ApiError.Invalid("decoded corpus blob exceeds size limit")
                }
                digest.update(buffer, 0, count)
            }
        }
    } catch (failure: ApiError) {
        throw failure
    } catch (_: ZstdIOException) {
        throw ApiError.Invalid("corpus blob is not valid zstd")
    }
    return ByteDigest(digest.digest().hex(), decodedBytes)
}

private fun verifyStoredZstdFile(file: Path, expectedSha256: String, expectedBytes: Long? = null): VerifiedZstd {
    val stored = ByteDigest(hashFile(file), Files.size(file))
    check(stored.sha256 == expectedSha256) { "stored corpus blob checksum mismatch" }
    if (expectedBytes != null) check(stored.bytes == expectedBytes) { "stored corpus blob size mismatch" }
    val decoded = verifyZstd(file, stored.bytes)
    return VerifiedZstd(stored, decoded)
}

private fun buildIndexTar(indexBytes: ByteArray): ByteArray {
    val output = ByteArrayOutputStream()
    TarArchiveOutputStream(output).use { tar ->
        val entry = TarArchiveEntry("index.json").apply {
            size = indexBytes.size.toLong()
            setModTime(0L)
            mode = 0b110_100_100
            userId = 0
            groupId = 0
            userName = ""
            groupName = ""
        }
        tar.putArchiveEntry(entry)
        tar.write(indexBytes)
        tar.closeArchiveEntry()
    }
    return output.toByteArray()
}

private fun extractIndexTar(archive: ByteArray): ByteArray =
    TarArchiveInputStream(ByteArrayInputStream(archive)).use { tar ->
        val entry = checkNotNull(tar.nextEntry) { "empty corpus index archive" }
        check(entry.isFile && entry.name == "index.json" && entry.size in 0..MAX_INDEX_BYTES.toLong())
        val content = tar.readNBytes(entry.size.toInt())
        check(content.size.toLong() == entry.size && tar.nextEntry == null) { "invalid corpus index archive" }
        content
    }

private fun signedUri(address: SignedInput): URI = URI(address.url).also { uri ->
    check(uri.scheme == "https" && uri.userInfo == null)
}

/** A complete, bounded metadata response: the request deadline covers the body as well as headers. */
private fun downloadIndex(address: SignedInput): ByteArray? {
    val request = HttpRequest.newBuilder(signedUri(address)).timeout(Duration.ofSeconds(30)).GET().also { builder ->
        address.headers.forEach { (name, value) -> builder.header(name, value) }
    }.build()
    val response = indexClient.send(request, HttpResponse.BodyHandler { info ->
        val body = HttpResponse.BodySubscribers.ofByteArray()
        object : HttpResponse.BodySubscriber<ByteArray> {
            private lateinit var subscription: Flow.Subscription
            private var received = 0L
            override fun getBody() = body.body
            override fun onSubscribe(value: Flow.Subscription) { subscription = value; body.onSubscribe(value) }
            override fun onNext(items: List<ByteBuffer>) {
                received += items.sumOf { it.remaining().toLong() }
                if (received > MAX_INDEX_BYTES + 4096L || info.statusCode() !in setOf(200, 404)) {
                    subscription.cancel()
                    body.onError(IOException("corpus index download refused"))
                } else body.onNext(items)
            }
            override fun onError(error: Throwable) = body.onError(error)
            override fun onComplete() = body.onComplete()
        }
    })
    if (response.statusCode() == 404) return null
    check(response.statusCode() == 200) { "corpus index download unavailable" }
    return response.body()
}

private fun headRemote(address: SignedInput): Boolean {
    val request = HttpRequest.newBuilder(signedUri(address)).timeout(Duration.ofSeconds(30))
        .method("HEAD", HttpRequest.BodyPublishers.noBody()).also { builder ->
            address.headers.forEach { (name, value) -> builder.header(name, value) }
        }.build()
    val response = indexClient.send(request, HttpResponse.BodyHandlers.discarding())
    return when (response.statusCode()) {
        200 -> true
        404 -> false
        else -> error("corpus store HEAD unavailable")
    }
}

private fun uploadRemote(address: SignedInput, file: Path): Boolean {
    val request = HttpRequest.newBuilder(signedUri(address)).timeout(Duration.ofMinutes(5))
        .PUT(HttpRequest.BodyPublishers.ofFile(file)).also { builder ->
            address.headers.forEach { (name, value) -> builder.header(name, value) }
        }.build()
    val response = indexClient.send(request, HttpResponse.BodyHandlers.discarding())
    return when (response.statusCode()) {
        200, 201, 204 -> true
        412 -> false
        else -> error("corpus store PUT unavailable")
    }
}

/** A complete, bounded blob response: the deadline covers the entire body transfer as well as headers. */
internal fun downloadRemoteFile(address: SignedInput, destination: Path, limit: Long,
                                timeout: Duration = Duration.ofMinutes(5),
                                allowHttp: Boolean = false): Boolean {
    val uri = if (allowHttp) URI(address.url) else signedUri(address)
    val request = HttpRequest.newBuilder(uri).timeout(timeout).GET().also { builder ->
        address.headers.forEach { (name, value) -> builder.header(name, value) }
    }.build()
    val active = java.util.concurrent.atomic.AtomicReference<Flow.Subscription?>()
    val future = indexClient.sendAsync(request, HttpResponse.BodyHandler { info ->
        if (info.statusCode() != 200) {
            return@BodyHandler HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.discarding()) { null }
        }
        val delegate = HttpResponse.BodySubscribers.ofFile(destination)
        object : HttpResponse.BodySubscriber<Path?> {
            private lateinit var subscription: Flow.Subscription
            private var received = 0L
            override fun getBody() = delegate.body.thenApply<Path?> { it }
            override fun onSubscribe(value: Flow.Subscription) {
                subscription = value
                active.set(value)
                delegate.onSubscribe(value)
            }
            override fun onNext(items: List<ByteBuffer>) {
                received += items.sumOf { it.remaining().toLong() }
                if (received > limit) {
                    subscription.cancel()
                    delegate.onError(IOException("corpus store object exceeds limit"))
                } else delegate.onNext(items)
            }
            override fun onError(error: Throwable) = delegate.onError(error)
            override fun onComplete() = delegate.onComplete()
        }
    })
    val response = try {
        future.get(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (_: java.util.concurrent.TimeoutException) {
        active.getAndSet(null)?.cancel()
        future.cancel(true)
        throw java.net.http.HttpTimeoutException("corpus store GET timed out")
    } catch (failure: java.util.concurrent.ExecutionException) {
        throw failure.cause ?: failure
    } catch (failure: InterruptedException) {
        active.getAndSet(null)?.cancel()
        future.cancel(true)
        throw failure
    }
    return when (response.statusCode()) {
        404 -> false
        200 -> true
        else -> error("corpus store GET unavailable")
    }
}
