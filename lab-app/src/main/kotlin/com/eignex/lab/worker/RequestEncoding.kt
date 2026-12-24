package com.eignex.lab.worker

import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdIOException
import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import com.github.luben.zstd.ZstdOutputStreamNoFinalizer
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.http.HttpRequest
import java.nio.file.Files
import java.nio.file.Path

/**
 * Transport compression of the result requests a worker sends its coordinator. A coordinator that decodes them names
 * [ZSTD] in its registration reply's [ACCEPT_HEADER]; only then does a worker send those bodies zstd-encoded under
 * `Content-Encoding`, and only when that makes them smaller. Blobs, their hashes, the stored bytes and every size limit
 * are those of the decoded body: the coordinator decodes before it reads anything else.
 */
internal object RequestEncoding {
    /** The registration reply's header naming the request encodings this coordinator decodes for the session. */
    const val ACCEPT_HEADER = "X-Lab-Accept-Encoding"
    const val ZSTD = "zstd"
    private const val LEVEL = 3
    /**
     * A 16 MiB window, for workers and coordinator alike: a body is one stream, so a case's `result.json` matches the
     * solve record it embeds, and a batch's cases match the build provenance each record repeats. It is also the largest
     * window a request may make the coordinator allocate.
     */
    private const val WINDOW_LOG = 24

    /** Whether a registration reply's [ACCEPT_HEADER] lists [ZSTD]. */
    fun accepted(header: String?): Boolean = header.orEmpty().split(',').any { it.trim().equals(ZSTD, ignoreCase = true) }

    /** The most an encoded body of at most [decoded] bytes may be: zstd's worst-case growth of incompressible data, with room. */
    fun encodedLimit(decoded: Long): Long = decoded + decoded / 128 + 64 * 1024

    /** [bytes] encoded, or null when encoding does not make them smaller. */
    fun encode(bytes: ByteArray): ByteArray? {
        // Its size is known, so a small body gets a window no larger than itself.
        val context = ZstdCompressCtx().setLevel(LEVEL).setWindowLog(WINDOW_LOG)
        try { return context.compress(bytes).takeIf { it.size < bytes.size } } finally { context.close() }
    }

    /**
     * [prefix] followed by [files], encoded into a file under [directory] when [encode] is set and that is smaller, so
     * every retry sends the same encoded bytes; otherwise the raw parts, streamed from their files.
     */
    fun body(prefix: ByteArray, files: Collection<Path>, directory: Path, encode: Boolean): RequestBody {
        val raw = RequestBody({
            HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofByteArray(prefix),
                *files.map { HttpRequest.BodyPublishers.ofFile(it) }.toTypedArray())
        }, null)
        if (!encode) return raw
        // An encoded copy the worker's disk cannot hold is no reason to fail the request: it goes raw.
        val encoded = try { Files.createTempFile(directory, ".request-", ".zst") } catch (_: IOException) { return raw }
        try {
            ZstdOutputStreamNoFinalizer(Files.newOutputStream(encoded), LEVEL).setWindowLog(WINDOW_LOG).use { output ->
                output.write(prefix)
                for (file in files) Files.copy(file, output)
            }
            if (Files.size(encoded) < prefix.size + files.sumOf { Files.size(it) }) {
                return RequestBody({ HttpRequest.BodyPublishers.ofFile(encoded) }, ZSTD, encoded)
            }
        } catch (_: IOException) {
        } catch (failure: Throwable) {
            Files.deleteIfExists(encoded); throw failure
        }
        Files.deleteIfExists(encoded)
        return raw
    }

    /** [bytes], a request's encoded body, decoded; one past [limit] decoded bytes, or not valid zstd, is refused. */
    fun decode(bytes: ByteArray, limit: Int): ByteArray {
        require(bytes.size <= encodedLimit(limit.toLong())) { "encoded request exceeds its limit" }
        return decoding(bytes.inputStream(), limit.toLong()).use { input ->
            input.readNBytes(limit + 1).also { require(it.size <= limit) { "decoded request exceeds its limit" } }
        }
    }

    /** Stream zstd compression using the shared level and window bounds. */
    fun encoding(output: OutputStream): OutputStream = ZstdOutputStreamNoFinalizer(output, LEVEL).setWindowLog(WINDOW_LOG)

    /** Bound [input] to at most [limit] bytes, throwing [IllegalArgumentException] with [message] once exceeded. */
    fun bounded(input: InputStream, limit: Long, message: String = "decoded request exceeds its limit"): InputStream =
        Bounded(input, limit, message)

    /**
     * [raw], a request body (zstd-encoded when [encoded] is true), decoded as it is read and bounded to at most
     * [limit] decoded bytes. When encoded, [decoding] also bounds encoded bytes, window size, and frame validity.
     */
    fun decodeStream(raw: InputStream, limit: Long, encoded: Boolean): InputStream =
        bounded(if (encoded) decoding(raw, limit) else raw, limit, "decoded request exceeds its limit")

    /**
     * [raw], a request's encoded body, decoded as it is read. The caller bounds the decoded bytes it reads to [limit];
     * this refuses more than [encodedLimit] encoded bytes for them, a window past 16 MiB, and invalid data, each as an
     * [IllegalArgumentException].
     */
    fun decoding(raw: InputStream, limit: Long): InputStream =
        Refusing(ZstdInputStreamNoFinalizer(Bounded(raw, encodedLimit(limit))).setLongMax(WINDOW_LOG))

    private class Bounded(
        input: InputStream,
        private var remaining: Long,
        private val message: String = "encoded request exceeds its limit",
    ) : FilterInputStream(input) {
        override fun read(): Int {
            require(remaining >= 0) { message }
            val value = super.read()
            if (value >= 0) take(1)
            return value
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            require(remaining >= 0) { message }
            if (len == 0) return 0
            val allowed = minOf(len.toLong(), remaining + 1).toInt()
            val count = super.read(b, off, allowed)
            if (count > 0) take(count.toLong())
            return count
        }
        override fun skip(n: Long): Long {
            require(remaining >= 0) { message }
            if (n <= 0) return 0
            val count = super.skip(minOf(n, remaining + 1))
            if (count > 0) take(count)
            return count
        }
        private fun take(count: Long) {
            remaining -= count
            require(remaining >= 0) { message }
        }
    }

    private class Refusing(private val input: InputStream) : InputStream() {
        override fun read(): Int = try { input.read() } catch (failure: ZstdIOException) { throw refused(failure) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            try { input.read(b, off, len) } catch (failure: ZstdIOException) { throw refused(failure) }
        override fun close() = input.close()
        private fun refused(failure: ZstdIOException) = IllegalArgumentException("invalid zstd request body", failure)
    }
}

/** A request body as [publisher] makes it for each attempt, sent under [encoding] when set; [close] removes its encoded copy. */
internal class RequestBody(private val make: () -> HttpRequest.BodyPublisher, val encoding: String?, private val encoded: Path? = null) : AutoCloseable {
    fun publisher(): HttpRequest.BodyPublisher = make()
    override fun close() { encoded?.let { Files.deleteIfExists(it) } }
}
