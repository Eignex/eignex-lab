package com.eignex.lab.worker

import com.eignex.lab.util.LeaseLost
import com.eignex.lab.util.NotRetryable
import com.eignex.lab.util.hashFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Stages checksum-pinned `com.eignex:lab-bench` release assets into a build's Gradle user home before Gradle starts,
 * so consumer builds such as Klause's `LabSdkRepository` reuse verified bytes without spending anonymous
 * `api.github.com` quota. Prefers the regional content-addressed blob store ([GradleDistributionStore]) and falls back
 * to public GitHub Release download URLs (not the rate-limited REST API), publishing verified bytes back to the store.
 */
internal class LabSdkSeed(
    private val store: GradleDistributionStore? = null,
    private val download: (URI, Path, Long, () -> Long) -> Boolean = ::downloadLabSdkAsset,
) {
    data class Asset(val extension: String, val sha256: String)
    data class Spec(val version: String, val assets: List<Asset>)
    data class Receipt(val version: String, val files: Int, val bytes: Long, val downloaded: Int)

    companion object {
        internal const val MAX_BYTES = 16L * 1024 * 1024
        private const val MAX_SPEC_BYTES = 256L * 1024
        private const val REPOSITORY_SOURCE = "buildSrc/src/main/kotlin/com/eignex/gradle/LabSdkRepository.kt"
        private val VERSION_PATTERN = Regex("""lab-bench-v([0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?)""")
        private val ASSET_PATTERN = Regex("""Asset\(\s*"([A-Za-z0-9][A-Za-z0-9._-]*)"\s*,\s*\d+L?\s*,\s*"([0-9a-f]{64})"\s*\)""")

        internal fun parse(tree: Path): Spec? {
            val file = tree.resolve(REPOSITORY_SOURCE)
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > MAX_SPEC_BYTES) return null
            val content = Files.readString(file)
            val versions = VERSION_PATTERN.findAll(content).map { it.groupValues[1] }.distinct().toList()
            val version = versions.singleOrNull() ?: return null
            val assets = ASSET_PATTERN.findAll(content).map { match ->
                Asset(match.groupValues[1], match.groupValues[2])
            }.toList()
            if (assets.isEmpty() || assets.any { ".." in it.extension } || assets.distinctBy { it.extension }.size != assets.size) return null
            return Spec(version, assets)
        }
    }

    fun stage(tree: Path, home: Path, remainingMs: () -> Long): Receipt? {
        val spec = parse(tree) ?: return null
        val repository = home.resolve("caches/eignex/lab-bench-sdk")
        val directory = repository.resolve("lab-bench-v${spec.version}")
        fun active() { if (remainingMs() <= 0L) throw LeaseLost("Lab SDK staging deadline expired") }
        active()
        Files.createDirectories(directory)
        var totalBytes = 0L
        var downloaded = 0
        FileChannel.open(repository.resolve("lab-bench-v${spec.version}.lock"), CREATE, WRITE).use { channel ->
            lock(channel, ::active).use {
                for (asset in spec.assets) {
                    active()
                    val name = "lab-bench-${spec.version}.${asset.extension}"
                    val target = directory.resolve(name)
                    if (Files.isRegularFile(target, NOFOLLOW_LINKS)) {
                        val existingBytes = Files.size(target)
                        if (existingBytes in 1..MAX_BYTES && hashFile(target, ::active) == asset.sha256) {
                            totalBytes += existingBytes
                            continue
                        }
                    }
                    val pending = Files.createTempFile(directory, ".$name-", ".part")
                    try {
                        var stagedBytes: Long? = null
                        var fromStore = false
                        if (store != null && fetchFromStore(store, asset.sha256, pending, remainingMs)) {
                            active()
                            val size = if (Files.isRegularFile(pending, NOFOLLOW_LINKS)) Files.size(pending) else 0L
                            if (size in 1..MAX_BYTES && hashFile(pending, ::active) == asset.sha256) {
                                stagedBytes = size
                                fromStore = true
                            } else {
                                Files.write(pending, ByteArray(0))
                            }
                        }
                        if (stagedBytes == null) {
                            val uri = URI("https://github.com/Eignex/eignex-lab/releases/download/lab-bench-v${spec.version}/$name")
                            if (!download(uri, pending, MAX_BYTES, remainingMs)) return null
                            active()
                            val size = if (Files.isRegularFile(pending, NOFOLLOW_LINKS)) Files.size(pending) else 0L
                            require(size in 1..MAX_BYTES && hashFile(pending, ::active) == asset.sha256) {
                                "Lab SDK $name bytes failed checksum verification"
                            }
                            stagedBytes = size
                        }
                        Files.move(pending, target, ATOMIC_MOVE, REPLACE_EXISTING)
                        if (store != null && !fromStore) { active(); publishToStore(store, asset.sha256, target, remainingMs) }
                        totalBytes += stagedBytes
                        downloaded++
                    } finally {
                        Files.deleteIfExists(pending)
                    }
                }
            }
        }
        return Receipt(spec.version, spec.assets.size, totalBytes, downloaded)
    }

    private fun lock(channel: FileChannel, active: () -> Unit): java.nio.channels.FileLock {
        while (true) {
            active()
            try {
                channel.tryLock()?.let { return it }
            } catch (_: OverlappingFileLockException) {
                // Another build in this JVM owns the same repository.
            }
            Thread.sleep(25)
        }
    }

    private fun fetchFromStore(store: GradleDistributionStore, sha: String, target: Path, remainingMs: () -> Long): Boolean =
        try {
            store.fetch(sha, target, MAX_BYTES, remainingMs)
        } catch (failure: Exception) {
            if (failure is java.util.concurrent.CancellationException || failure is NotRetryable || failure is InterruptedException) throw failure
            false
        }

    private fun publishToStore(store: GradleDistributionStore, sha: String, source: Path, remainingMs: () -> Long) {
        try {
            store.publish(sha, source, remainingMs)
        } catch (failure: Exception) {
            if (failure is java.util.concurrent.CancellationException || failure is NotRetryable || failure is InterruptedException) throw failure
        }
    }
}

private val labSdkClient by lazy {
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build()
}

private fun downloadLabSdkAsset(uri: URI, target: Path, maximum: Long, remainingMs: () -> Long): Boolean {
    val available = remainingMs()
    if (available <= 0L) throw LeaseLost("Lab SDK staging deadline expired")
    val request = HttpRequest.newBuilder(uri).header("Accept", "application/octet-stream").header("User-Agent", "eignex-lab")
        .timeout(Duration.ofMillis(minOf(available, 60_000L))).GET().build()
    val future = labSdkClient.sendAsync(request, HttpResponse.BodyHandlers.ofFile(target))
    try {
        while (true) {
            val remaining = remainingMs()
            if (remaining <= 0L) throw LeaseLost("Lab SDK staging deadline expired")
            if (Files.exists(target, NOFOLLOW_LINKS) && Files.size(target) > maximum) return false
            try {
                val response = future.get(minOf(100L, remaining), TimeUnit.MILLISECONDS)
                return response.statusCode() == 200 && Files.size(target) <= maximum
            } catch (_: TimeoutException) {
            } catch (failure: ExecutionException) {
                if (failure.cause is java.io.IOException) return false
                throw failure
            }
        }
    } finally {
        future.cancel(true)
    }
}
