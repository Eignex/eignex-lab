package com.eignex.lab.checker

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * A pinned external checker binary: one release asset per supported platform, Linux x86-64 ([linux]) and the Mac's
 * arm64 ([mac]), each a file name under [release] and its SHA-256. The one for this platform is downloaded once into
 * `<dir>/<file>-<version>/<file>`, where `<file>` is [tool] in lower case, and checked against its SHA-256 every time
 * it is used. A download that fails is not tried again for [RETRY_MS].
 */
abstract class PinnedBinary(
    private val dir: File,
    private val tool: String,
    private val version: String,
    private val release: String,
    private val linux: Pair<String, String>,
    private val mac: Pair<String, String>,
    /** What the error for an unsupported platform says is missing: the upstream `release` or the lab's own `build`. */
    private val missing: String,
    private val os: String,
    private val arch: String,
    private val clock: () -> Long,
) {
    private val file = tool.lowercase()
    private var failure: Pair<Long, String>? = null

    /** The pinned release asset and its SHA-256 for this platform, or null when there is none. */
    val artifact: Pair<String, String>? get() = when {
        os == "Linux" && arch in setOf("amd64", "x86_64") -> linux
        os == "Mac OS X" && arch in setOf("aarch64", "arm64") -> mac
        else -> null
    }

    fun binary(): File {
        val (name, pin) = artifact ?: error("no pinned $tool $version $missing for $os $arch")
        return get("$release/$name", pin)
    }

    @Synchronized
    private fun get(url: String, pin: String): File {
        val binary = File(dir, "$file-$version/$file")
        if (binary.canExecute() && sha256(binary) == pin) return binary
        failure?.let { (at, why) -> if (clock() - at < RETRY_MS) error(why) }
        try {
            binary.parentFile.mkdirs()
            val partial = File.createTempFile("$file-", ".part", binary.parentFile)
            try {
                URI(url).toURL().openConnection().apply { connectTimeout = 30_000; readTimeout = 30_000 }
                    .getInputStream().use { input -> partial.outputStream().use { input.copyTo(it) } }
                val sha = sha256(partial)
                check(sha == pin) { "SHA-256 $sha of ${url.substringAfterLast('/')} differs from the pin $pin" }
                check(partial.setExecutable(true, true)) { "the downloaded $tool cannot be made executable" }
                Files.move(partial.toPath(), binary.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                partial.delete()
            }
            failure = null
            return binary
        } catch (e: Exception) {
            val why = "$tool $version could not be downloaded: ${e.message}"
            failure = clock() to why
            error(why)
        }
    }

    companion object {
        const val RETRY_MS = 10 * 60_000L
    }
}

/**
 * Dolmen 0.10 (BSD-2-Clause, github.com/Gbury/dolmen), the pinned release binary for this platform, downloaded once
 * into `<dir>/dolmen-0.10/dolmen` and checked against its SHA-256. The release's macOS file is named `amd64` but is an
 * arm64 Mach-O, which is what the Mac runs.
 */
class Dolmen(
    dir: File,
    os: String = System.getProperty("os.name"),
    arch: String = System.getProperty("os.arch"),
    clock: () -> Long = System::currentTimeMillis,
) : PinnedBinary(dir, "Dolmen", VERSION, RELEASE, "dolmen-linux-amd64" to LINUX_SHA256, "dolmen-macos-amd64" to MAC_SHA256,
    "release", os, arch, clock) {
    companion object {
        const val VERSION = "0.10"
        const val RELEASE = "https://github.com/Gbury/dolmen/releases/download/v0.10"
        const val LINUX_SHA256 = "bab3e9a1007d5bf6fe5323195e98f95c812fbb108b95a9e02a693ebc4014b675"
        const val MAC_SHA256 = "2141ed2e479f4a0fd97723f34f42cae66156a8c5a20d29da919b12b373da47a1"
    }
}

/**
 * VeriPB 3.0.2 (MIT OR Apache-2.0, gitlab.com/MIAOresearch/software/VeriPB). Upstream publishes no binaries, so this
 * repository's `veripb` workflow builds them from the crates.io crate (SHA-256 [CRATE_SHA256]) with `cargo build
 * --locked` and publishes them as the `veripb-v3.0.2` release; the lab downloads the one for this platform into
 * `<dir>/veripb-3.0.2/veripb` and checks it against its pinned SHA-256.
 */
class VeriPb(
    dir: File,
    os: String = System.getProperty("os.name"),
    arch: String = System.getProperty("os.arch"),
    clock: () -> Long = System::currentTimeMillis,
) : PinnedBinary(dir, "VeriPB", VERSION, RELEASE, "veripb-linux-amd64" to LINUX_SHA256, "veripb-macos-arm64" to MAC_SHA256,
    "build", os, arch, clock) {
    companion object {
        const val VERSION = "3.0.2"
        const val CRATE_SHA256 = "c1b9da430bdf5fd6e7dee94bd920a60c5a5cdb7532ecb18e0918141e2c4e28b9"
        const val RELEASE = "https://github.com/Eignex/eignex-lab/releases/download/veripb-v3.0.2"
        const val LINUX_SHA256 = "c9aa07d224452e2ac99511c1dbb8791d4597e31c74d603b95f2a2af629b684da"
        const val MAC_SHA256 = "dc336efe5bcadd348fd4dc6f0592d828581666f25aa45c8337f54ad15472e9c7"
    }
}
