package com.eignex.lab.nomad

import com.eignex.lab.util.ProcessFilePin
import com.eignex.lab.util.MS_PER_DAY
import com.eignex.lab.util.deleteTree
import com.eignex.lab.util.now
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** The API and coordinator share this scratch directory. A fetch owns its staging until local publication finishes. */
internal class RegionalFetchStaging(private val root: Path) {
    private val maintenance = root.resolve("maintenance.lock")

    fun <T> use(fetch: (Path) -> T): T {
        Files.createDirectories(root)
        val (directory, pin) = ProcessFilePin.withLock(maintenance) {
            val directory = Files.createTempDirectory(root, ".regional-fetch-")
            directory to checkNotNull(ProcessFilePin.tryLock(directory.resolve("owner.lock")))
        }
        try {
            return fetch(directory.resolve("payload.blob"))
        } finally {
            try {
                ProcessFilePin.withLock(maintenance) { deleteTree(directory, ignoreMissing = true) }
            } finally { pin.close() }
        }
    }

    fun reap(at: Long = now()): Int {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return 0
        val sweep = ProcessFilePin.tryLock(maintenance) ?: return 0
        return sweep.use {
            Files.list(root).use { paths ->
                paths.toList().count { path ->
                    val name = path.fileName.toString()
                    when {
                        FETCH.matches(name) && Files.isDirectory(path, NOFOLLOW_LINKS) -> {
                            val owner = ProcessFilePin.tryLock(path.resolve("owner.lock"))
                            owner?.use { deleteTree(path, ignoreMissing = true) } != null
                        }
                        LEGACY.matches(name) && Files.isRegularFile(path, NOFOLLOW_LINKS) &&
                            at - Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis() >= LEGACY_GRACE_MS ->
                            Files.deleteIfExists(path)
                        else -> false
                    }
                }
            }
        }
    }

    private companion object {
        val FETCH = Regex("\\.regional-fetch-[0-9]+")
        val LEGACY = Regex("\\.(?:fetch-[0-9]+\\.blob|build-[0-9]+\\.zip)")
        // A rolling upgrade may share staging with the previous release, which does not hold a pin.
        const val LEGACY_GRACE_MS = MS_PER_DAY
    }
}
