package com.eignex.lab.reference

import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Corpus files, plain or zstd-compressed (`.zst`). A compressed file is decoded in process with a bounded window: a
 * corrupt or hostile frame fails the read instead of a child process exiting unseen, and no frame can ask for more
 * memory than its window log allows. zstd decodes deterministically, so a compressed and a plain copy read and hash
 * alike.
 */
object CorpusFiles {
    /** The `zstd` command's own default decoding limit (128 MiB), so whatever it decoded still decodes. */
    const val WINDOW_LOG = 27
    private const val SUFFIX = ".zst"
    private const val BUFFER_BYTES = 1 shl 16

    fun isCompressed(file: File): Boolean = file.name.endsWith(SUFFIX)

    /** The plain bytes of [file], decoded with frames of at most 2^[windowLog] bytes when it is compressed. */
    fun open(file: File, windowLog: Int = WINDOW_LOG): InputStream {
        val raw = file.inputStream()
        if (!isCompressed(file)) return raw
        return try {
            ZstdInputStreamNoFinalizer(raw).setLongMax(windowLog)
        } catch (failure: Throwable) {
            raw.close()
            throw failure
        }
    }

    fun readText(file: File): String = open(file).bufferedReader().use { it.readText() }

    /** Run [block] on a plain copy of [file] for a solver that needs a real path; a compressed one is staged and
     *  deleted afterwards. Staging stays under `$HOME`, which a colima Docker VM mounts, and outside the corpus,
     *  whose collections the bench walks to discover instances. */
    fun <T> withPlainFile(file: File, block: (File) -> T): T {
        if (!isCompressed(file)) return block(file)
        val staging = File(System.getProperty("user.home"), ".cache/eignex-lab/plain").apply { mkdirs() }
        val dir = Files.createTempDirectory(staging.toPath(), "plain-").toFile()
        try {
            val plain = File(dir, file.name.removeSuffix(SUFFIX))
            open(file).use { input -> plain.outputStream().use { input.copyTo(it) } }
            return block(plain)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** SHA-256 of the plain bytes of [file]. */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        open(file).use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    /** The `model` and `data` digests a lab record binds its verdict to, as the suite computes them. */
    fun sourceHashes(instance: Instance): Map<String, String> = buildMap {
        put("model", sha256(instance.model))
        instance.data?.let { put("data", sha256(it)) }
    }
}
