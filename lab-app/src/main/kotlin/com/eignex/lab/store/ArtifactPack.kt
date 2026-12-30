package com.eignex.lab.store

import com.eignex.lab.domain.SHA256
import com.eignex.lab.util.hex
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.EOFException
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
import java.security.MessageDigest
import java.nio.file.attribute.BasicFileAttributes

/**
 * Single-file POSIX USTAR tar pack (`archive.tar`) plus an offset index (`archive.index.json`) for archived job
 * artifacts.
 *
 * Writing a job's blobs sequentially into one file replaces thousands of small random file creations and atomic
 * renames on a spinning archive disk with one streaming write, while `archive.index.json` provides O(1) random-access
 * lookup, size listing, streaming reads and tail seeks without extracting the archive. `archive.tar` is standard USTAR
 * so ordinary `tar` tools can inspect or extract it independently of the lab.
 */
internal object ArtifactPack {
    const val TAR_NAME = "archive.tar"
    const val INDEX_NAME = "archive.index.json"
    private const val TEMP_TAR_NAME = ".archiving-$TAR_NAME"
    private const val TEMP_INDEX_NAME = ".archiving-$INDEX_NAME"
    private const val BLOCK_SIZE = 512
    private const val WRITE_BUFFER_BYTES = 1024 * 1024
    private const val VERSION = 1
    private val JSON = Json { ignoreUnknownKeys = false }

    @Serializable
    data class Entry(val offset: Long, val bytes: Long)

    @Serializable
    data class Index(val version: Int = VERSION, val entries: Map<String, Entry>)

    data class Loaded(val tar: Path, val tarSize: Long, val index: Index)

    /**
     * Packs [blobs] (each a regular file named by its SHA-256) sequentially into [target]/[TAR_NAME] and publishes
     * [target]/[INDEX_NAME] atomically. Returns the number of blobs packed.
     */
    fun write(target: Path, blobs: List<Path>): Int {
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
                    val pad = ((BLOCK_SIZE - (size % BLOCK_SIZE)) % BLOCK_SIZE).toInt()
                    if (pad > 0) {
                        out.write(zeroPad, 0, pad)
                        offset += pad
                    }
                    entries[name] = Entry(dataOffset, size)
                }
                // Standard tar end-of-archive marker: two 512-byte zero blocks.
                out.write(zeroPad)
                out.write(zeroPad)
            }
            val indexBytes = JSON.encodeToString(Index(VERSION, entries)).toByteArray(Charsets.UTF_8)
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
        require(parsed.version == VERSION) { "unsupported artifact pack version ${parsed.version}" }
        for ((sha, entry) in parsed.entries) {
            require(SHA256.matches(sha)) { "invalid hash in artifact pack index" }
            require(entry.offset >= 0 && entry.bytes >= 0 && entry.offset <= tarSize - entry.bytes) {
                "invalid bounds for $sha in artifact pack index"
            }
        }
        return Loaded(tarPath, tarSize, parsed)
    }

    /** Streams exact slice `[entry.offset, entry.offset + entry.bytes)` from [tar]. Caller must close the stream. */
    fun open(tar: Path, entry: Entry): InputStream {
        val channel = FileChannel.open(tar, READ)
        return SliceInputStream(channel, entry.offset, entry.bytes)
    }

    /** Verifies the SHA-256 of [entry] in [tar] matches [sha], throwing on mismatch or truncation. */
    fun verify(tar: Path, entry: Entry, sha: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        open(tar, entry).use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = entry.bytes
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n < 0) throw EOFException("artifact pack truncated while verifying $sha")
                digest.update(buffer, 0, n)
                remaining -= n
            }
        }
        check(digest.digest().hex() == sha) { "artifact checksum mismatch" }
    }

    /** Reads at most the last [maxBytes] of [entry] in [tar] via direct positional seek. */
    fun readTail(tar: Path, entry: Entry, maxBytes: Long): String {
        val count = minOf(entry.bytes, maxBytes.coerceAtLeast(0L)).toInt()
        if (count == 0) return ""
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

    /** Copies the exact slice `[entry.offset, entry.offset + entry.bytes)` to [output]. */
    fun copyTo(tar: Path, entry: Entry, output: OutputStream) {
        open(tar, entry).use { input -> input.copyTo(output, 64 * 1024) }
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
