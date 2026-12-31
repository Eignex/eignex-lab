package com.eignex.lab.store

import com.eignex.lab.domain.SHA256
import com.eignex.lab.util.hex
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipException

/**
 * Single-file POSIX USTAR tar pack (`archive.tar`) plus an offset index (`archive.index.json`) for archived job
 * artifacts.
 *
 * Writing a job's blobs sequentially into one file replaces thousands of small random file creations and atomic
 * renames on a spinning archive disk with one streaming write, while `archive.index.json` provides O(1) random-access
 * lookup, size listing, streaming reads and tail seeks without extracting the archive. Compressible blobs larger than
 * one tar block are stored as individual gzip members (`<sha>.gz`), cutting spinning-disk write volume and storage
 * footprint several-fold while keeping O(1) per-entry seeks and standard `tar`/`gunzip` inspectability.
 */
internal object ArtifactPack {
    const val TAR_NAME = "archive.tar"
    const val INDEX_NAME = "archive.index.json"
    private const val TEMP_TAR_NAME = ".archiving-$TAR_NAME"
    private const val TEMP_INDEX_NAME = ".archiving-$INDEX_NAME"
    private const val BLOCK_SIZE = 512
    private const val WRITE_BUFFER_BYTES = 1024 * 1024
    private const val IN_MEMORY_COMPRESS_LIMIT = 4 * 1024 * 1024
    private const val VERSION_RAW = 1
    private const val VERSION_GZIP = 2
    private val JSON = Json { ignoreUnknownKeys = false }

    @Serializable
    data class Entry(
        val offset: Long,
        /** Uncompressed blob size in bytes. */
        val bytes: Long,
        /** Stored payload length in `archive.tar` when [gzip] is true; omitted for raw entries. */
        val storedBytes: Long? = null,
        val gzip: Boolean = false,
    ) {
        /** Byte length of the slice inside `archive.tar`. */
        val sliceBytes: Long get() = storedBytes ?: bytes
    }

    @Serializable
    data class Index(val version: Int = VERSION_RAW, val entries: Map<String, Entry>)

    data class Loaded(val tar: Path, val tarSize: Long, val index: Index)

    /**
     * Packs [blobs] (each a regular file named by its SHA-256) sequentially into [target]/[TAR_NAME] and publishes
     * [target]/[INDEX_NAME] atomically. Returns the number of blobs packed.
     */
    fun write(target: Path, blobs: List<Path>, inMemoryCompressLimit: Int = IN_MEMORY_COMPRESS_LIMIT): Int {
        if (blobs.isEmpty()) return 0
        Files.createDirectories(target)
        val tempTar = target.resolve(TEMP_TAR_NAME)
        val tempIndex = target.resolve(TEMP_INDEX_NAME)
        val finalTar = target.resolve(TAR_NAME)
        val finalIndex = target.resolve(INDEX_NAME)
        val entries = LinkedHashMap<String, Entry>(blobs.size)
        var offset = 0L
        try {
            BufferedOutputStream(Files.newOutputStream(tempTar, CREATE, TRUNCATE_EXISTING, WRITE), WRITE_BUFFER_BYTES).use { out ->
                val buffer = ByteArray(64 * 1024)
                val zeroPad = ByteArray(BLOCK_SIZE)
                for (blob in blobs) {
                    val name = blob.fileName.toString()
                    require(SHA256.matches(name)) { "non-hash blob name in artifact pack: $name" }
                    val attrs = Files.readAttributes(blob, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    require(attrs.isRegularFile) { "non-regular blob in artifact pack: $name" }
                    val size = attrs.size()
                    val mtimeSec = (attrs.lastModifiedTime().toMillis() / 1000L).coerceAtLeast(0L)
                    val compressed = compressIfSmaller(blob, name, size, buffer, inMemoryCompressLimit)
                    if (compressed != null) {
                        try {
                            val stored = compressed.size
                            out.write(ustarHeader("$name.gz", stored, mtimeSec))
                            offset += BLOCK_SIZE
                            val dataOffset = offset
                            val copied = compressed.copyTo(out, buffer)
                            require(copied == stored) { "compressed artifact length mismatch: $name" }
                            offset += stored
                            val pad = padBytes(stored)
                            if (pad > 0) {
                                out.write(zeroPad, 0, pad)
                                offset += pad
                            }
                            entries[name] = Entry(dataOffset, size, storedBytes = stored, gzip = true)
                        } finally {
                            compressed.discard()
                        }
                    } else {
                        out.write(ustarHeader(name, size, mtimeSec))
                        offset += BLOCK_SIZE
                        val dataOffset = offset
                        var copied = 0L
                        Files.newInputStream(blob).use { input ->
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                copied += n
                                require(copied <= size) { "artifact blob grew during archiving: $name" }
                                out.write(buffer, 0, n)
                            }
                        }
                        require(copied == size) { "artifact blob shrank during archiving: $name" }
                        offset += size
                        val pad = padBytes(size)
                        if (pad > 0) {
                            out.write(zeroPad, 0, pad)
                            offset += pad
                        }
                        entries[name] = Entry(dataOffset, size)
                    }
                }
                // Standard tar end-of-archive marker: two 512-byte zero blocks.
                out.write(zeroPad)
                out.write(zeroPad)
            }
            val version = if (entries.values.any { it.gzip }) VERSION_GZIP else VERSION_RAW
            val indexBytes = JSON.encodeToString(Index(version, entries)).toByteArray(Charsets.UTF_8)
            Files.write(tempIndex, indexBytes, CREATE, TRUNCATE_EXISTING, WRITE)
            Files.move(tempTar, finalTar, ATOMIC_MOVE, REPLACE_EXISTING)
            Files.move(tempIndex, finalIndex, ATOMIC_MOVE, REPLACE_EXISTING)
            return entries.size
        } finally {
            Files.deleteIfExists(tempTar)
            Files.deleteIfExists(tempIndex)
        }
    }

    /** Loads and validates [dir]'s pack index if both [INDEX_NAME] and [TAR_NAME] are present, or null otherwise. */
    fun load(dir: Path): Loaded? {
        val indexPath = dir.resolve(INDEX_NAME)
        val tarPath = dir.resolve(TAR_NAME)
        if (!Files.isRegularFile(indexPath, NOFOLLOW_LINKS) || !Files.isRegularFile(tarPath, NOFOLLOW_LINKS)) return null
        val tarSize = Files.size(tarPath)
        val parsed = JSON.decodeFromString<Index>(Files.readString(indexPath))
        require(parsed.version in VERSION_RAW..VERSION_GZIP) { "unsupported artifact pack version ${parsed.version}" }
        for ((sha, entry) in parsed.entries) {
            require(SHA256.matches(sha)) { "invalid hash in artifact pack index" }
            if (parsed.version == VERSION_RAW) {
                require(!entry.gzip && entry.storedBytes == null) { "unexpected gzip metadata in v1 artifact pack index for $sha" }
            }
            if (entry.gzip) {
                require(entry.storedBytes != null && entry.storedBytes > 0L) { "missing storedBytes for gzipped entry $sha" }
            } else {
                require(entry.storedBytes == null || entry.storedBytes == entry.bytes) { "mismatched storedBytes for raw entry $sha" }
            }
            require(entry.offset >= 0 && entry.bytes >= 0 && entry.sliceBytes >= 0 && entry.offset <= tarSize - entry.sliceBytes) {
                "invalid bounds for $sha in artifact pack index"
            }
        }
        return Loaded(tarPath, tarSize, parsed)
    }

    /** Streams the uncompressed bytes of [entry] from [tar]. Caller must close the stream. */
    fun open(tar: Path, entry: Entry): InputStream {
        val channel = FileChannel.open(tar, READ)
        val slice = SliceInputStream(channel, entry.offset, entry.sliceBytes)
        if (!entry.gzip) return slice
        return try {
            ExactLengthInputStream(GZIPInputStream(slice, 64 * 1024), entry.bytes)
        } catch (failure: Throwable) {
            try { slice.close() } catch (_: Throwable) {}
            throw failure
        }
    }

    /** Verifies the SHA-256 (and exact decompressed length for gzipped entries) of [entry] in [tar] matches [sha]. */
    fun verify(tar: Path, entry: Entry, sha: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            open(tar, entry).use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    check(total <= entry.bytes) { "artifact pack entry exceeded declared size for $sha" }
                    digest.update(buffer, 0, n)
                }
                if (total != entry.bytes) throw EOFException("artifact pack truncated while verifying $sha")
            }
        } catch (failure: ZipException) {
            throw IllegalStateException("corrupt gzip artifact pack entry $sha: ${failure.message}", failure)
        } catch (failure: EOFException) {
            if (entry.gzip) throw IllegalStateException("truncated gzip artifact pack entry $sha: ${failure.message}", failure)
            throw failure
        } catch (failure: IOException) {
            if (entry.gzip) throw IllegalStateException("corrupt gzip artifact pack entry $sha: ${failure.message}", failure)
            throw failure
        }
        check(digest.digest().hex() == sha) { "artifact checksum mismatch" }
    }

    /** Reads at most the last [maxBytes] of [entry] in [tar], via direct seek for raw entries or bounded ring buffer for gzip. */
    fun readTail(tar: Path, entry: Entry, maxBytes: Long): String {
        val count = minOf(entry.bytes, maxBytes.coerceAtLeast(0L), Int.MAX_VALUE.toLong()).toInt()
        if (count == 0) return ""
        if (!entry.gzip) {
            val start = entry.offset + (entry.bytes - count)
            val buffer = ByteArray(count)
            FileChannel.open(tar, READ).use { channel ->
                val bb = ByteBuffer.wrap(buffer)
                var pos = start
                while (bb.hasRemaining()) {
                    val n = channel.read(bb, pos)
                    if (n < 0) break
                    pos += n
                }
                return String(buffer, 0, bb.position())
            }
        }
        val ring = ByteArray(count)
        var pos = 0
        var filled = 0
        open(tar, entry).use { input ->
            val chunk = ByteArray(minOf(64 * 1024, count))
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                if (n >= count) {
                    System.arraycopy(chunk, n - count, ring, 0, count)
                    pos = 0
                    filled = count
                } else {
                    val first = minOf(n, count - pos)
                    System.arraycopy(chunk, 0, ring, pos, first)
                    if (first < n) System.arraycopy(chunk, first, ring, 0, n - first)
                    pos = (pos + n) % count
                    filled = minOf(count, filled + n)
                }
            }
        }
        if (filled < count) return String(ring, 0, filled)
        if (pos == 0) return String(ring, 0, count)
        val ordered = ByteArray(count)
        val tailLen = count - pos
        System.arraycopy(ring, pos, ordered, 0, tailLen)
        System.arraycopy(ring, 0, ordered, tailLen, pos)
        return String(ordered, 0, count)
    }

    /** Copies the uncompressed bytes of [entry] to [output]. */
    fun copyTo(tar: Path, entry: Entry, output: OutputStream) {
        open(tar, entry).use { input -> input.copyTo(output, 64 * 1024) }
    }

    private fun padBytes(size: Long): Int = ((BLOCK_SIZE - (size % BLOCK_SIZE)) % BLOCK_SIZE).toInt()

    private fun paddedSize(size: Long): Long {
        val pad = padBytes(size)
        return size + pad
    }

    /** Compresses [blob] with fast gzip if it is larger than one tar block, not already compressed, and saves at least one block. */
    private fun compressIfSmaller(blob: Path, name: String, size: Long, buffer: ByteArray, memoryLimit: Int): SpillableBuffer? {
        if (size <= BLOCK_SIZE) return null
        val magic = ByteArray(4)
        val magicLen = Files.newInputStream(blob).use { input ->
            var read = 0
            while (read < magic.size) {
                val n = input.read(magic, read, magic.size - read)
                if (n < 0) break
                read += n
            }
            read
        }
        if (looksCompressed(magic, magicLen)) return null
        val maxUsefulStored = paddedSize(size) - BLOCK_SIZE
        val spill = SpillableBuffer(memoryLimit)
        try {
            var copied = 0L
            var aborted = false
            FastGzipOutputStream(spill).use { gz ->
                Files.newInputStream(blob).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        copied += n
                        require(copied <= size) { "artifact blob grew during archiving: $name" }
                        gz.write(buffer, 0, n)
                        if (spill.size > maxUsefulStored) {
                            aborted = true
                            break
                        }
                    }
                }
            }
            if (aborted) {
                spill.discard()
                return null
            }
            require(copied == size) { "artifact blob shrank during archiving: $name" }
            if (spill.size > maxUsefulStored) {
                spill.discard()
                return null
            }
            return spill
        } catch (failure: Throwable) {
            try { spill.discard() } catch (_: Throwable) {}
            throw failure
        }
    }

    private fun looksCompressed(magic: ByteArray, len: Int): Boolean {
        if (len >= 2) {
            val b0 = magic[0].toInt() and 0xFF
            val b1 = magic[1].toInt() and 0xFF
            if (b0 == 0x1F && b1 == 0x8B) return true // gzip
            if (b0 == 0x50 && b1 == 0x4B) return true // zip / jar
        }
        if (len >= 3) {
            val b0 = magic[0].toInt() and 0xFF
            val b1 = magic[1].toInt() and 0xFF
            val b2 = magic[2].toInt() and 0xFF
            if (b0 == 0x42 && b1 == 0x5A && b2 == 0x68) return true // bzip2
        }
        if (len >= 4) {
            val b0 = magic[0].toInt() and 0xFF
            val b1 = magic[1].toInt() and 0xFF
            val b2 = magic[2].toInt() and 0xFF
            val b3 = magic[3].toInt() and 0xFF
            if (b0 == 0x46 && b1 == 0x4C && b2 == 0x52 && b3 == 0x00) return true // JFR
            if (b0 == 0x28 && b1 == 0xB5 && b2 == 0x2F && b3 == 0xFD) return true // zstd
            if (b0 == 0xFD && b1 == 0x37 && b2 == 0x7A && b3 == 0x58) return true // xz
            if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true // png
        }
        return false
    }

    private class FastGzipOutputStream(out: OutputStream) : GZIPOutputStream(out, 64 * 1024) {
        init { def.setLevel(Deflater.BEST_SPEED) }
    }

    /** Buffers compressed output in memory up to [memoryLimit], spilling to a temporary file if larger. */
    private class SpillableBuffer(private val memoryLimit: Int) : OutputStream() {
        private var memory: ByteArrayOutputStream? = ByteArrayOutputStream()
        private var file: Path? = null
        private var fileOut: OutputStream? = null
        var size: Long = 0L
            private set

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            val mem = memory
            if (mem != null && mem.size().toLong() + len <= memoryLimit) {
                mem.write(b, off, len)
                size += len
                return
            }
            val out = fileOut ?: spillToFile()
            out.write(b, off, len)
            size += len
        }

        private fun spillToFile(): OutputStream {
            val temp = Files.createTempFile("artifact-pack-", ".gz")
            file = temp
            val out = BufferedOutputStream(Files.newOutputStream(temp, WRITE, TRUNCATE_EXISTING), 64 * 1024)
            fileOut = out
            memory?.writeTo(out)
            memory = null
            return out
        }

        override fun flush() {
            fileOut?.flush()
        }

        /** Closes the write stream (invoked by [GZIPOutputStream.close]) while retaining buffered data for [copyTo]. */
        override fun close() {
            fileOut?.close()
            fileOut = null
        }

        /** Streams all buffered compressed bytes to [target] and returns the number of bytes copied. */
        fun copyTo(target: OutputStream, buffer: ByteArray): Long {
            val mem = memory
            if (mem != null) {
                mem.writeTo(target)
                return mem.size().toLong()
            }
            val path = requireNotNull(file) { "spillable buffer already discarded" }
            var copied = 0L
            Files.newInputStream(path).use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    target.write(buffer, 0, n)
                    copied += n
                }
            }
            return copied
        }

        /** Releases memory and deletes any temporary spill file. */
        fun discard() {
            try { fileOut?.close() } finally {
                fileOut = null
                memory = null
                file?.let { Files.deleteIfExists(it) }
                file = null
            }
        }
    }

    /** Guards decompressed streams so both truncation and extra trailing bytes/decompression bombs fail closed. */
    private class ExactLengthInputStream(private val inner: InputStream, private val expected: Long) : InputStream() {
        private var total = 0L
        private var eofVerified = false
        private val single = ByteArray(1)

        override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xFF

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            java.util.Objects.checkFromIndexSize(off, len, b.size)
            if (len == 0) return 0
            if (eofVerified) return -1
            val remaining = expected - total
            if (remaining == 0L) {
                verifyEof()
                return -1
            }
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = inner.read(b, off, toRead)
            if (n < 0) throw EOFException("artifact pack entry truncated at $total of $expected bytes")
            total += n
            if (total == expected) verifyEof()
            return n
        }

        private fun verifyEof() {
            if (inner.read() != -1) throw IOException("artifact pack entry exceeded declared size $expected")
            eofVerified = true
        }

        override fun close() = inner.close()
    }

    private fun ustarHeader(name: String, size: Long, mtimeSec: Long): ByteArray {
        val header = ByteArray(BLOCK_SIZE)
        val nameBytes = name.toByteArray(Charsets.US_ASCII)
        require(nameBytes.size <= 100) { "tar entry name exceeds 100 bytes" }
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
        writeAscii(header, 100, "0000644\u0000")
        writeAscii(header, 108, "0000000\u0000")
        writeAscii(header, 116, "0000000\u0000")
        writeSize(header, 124, size)
        writeOctal(header, 136, 12, mtimeSec)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = '0'.code.toByte()
        writeAscii(header, 257, "ustar\u0000")
        writeAscii(header, 263, "00")
        var sum = 0
        for (b in header) sum += b.toInt() and 0xFF
        val checksum = "%06o\u0000 ".format(sum)
        writeAscii(header, 148, checksum)
        return header
    }

    private fun writeSize(header: ByteArray, offset: Int, size: Long) {
        if (size < (1L shl 33)) {
            writeOctal(header, offset, 12, size)
        } else {
            // GNU / POSIX base-256 extension for blobs >= 8 GiB.
            header[offset] = 0x80.toByte()
            var value = size
            for (i in 11 downTo 1) {
                header[offset + i] = (value and 0xFFL).toByte()
                value = value ushr 8
            }
        }
    }

    private fun writeOctal(header: ByteArray, offset: Int, fieldLen: Int, value: Long) {
        val formatted = value.toString(8).padStart(fieldLen - 1, '0')
        require(formatted.length < fieldLen) { "octal field overflow: $value" }
        writeAscii(header, offset, formatted)
        header[offset + fieldLen - 1] = 0
    }

    private fun writeAscii(header: ByteArray, offset: Int, text: String) {
        for (i in text.indices) header[offset + i] = text[i].code.toByte()
    }

    private class SliceInputStream(private val channel: FileChannel, start: Long, length: Long) : InputStream() {
        private var position = start
        private val end = start + length
        private val single = ByteArray(1)

        override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xFF

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            java.util.Objects.checkFromIndexSize(off, len, b.size)
            if (len == 0) return 0
            val remaining = end - position
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = channel.read(ByteBuffer.wrap(b, off, toRead), position)
            if (n < 0) throw EOFException("unexpected EOF in artifact pack at $position")
            position += n
            return n
        }

        override fun skip(n: Long): Long {
            if (n <= 0) return 0
            val skipped = minOf(n, end - position)
            position += skipped
            return skipped
        }

        override fun close() {
            channel.close()
        }
    }
}
