package com.eignex.lab.cloud

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentLinkedQueue

/** A new directory under the system temp directory, deleted with everything in it when the test JVM exits. */
internal fun testDir(prefix: String): Path = TestDirs.register(Files.createTempDirectory(prefix))

/** A new file under the system temp directory, as [Files.createTempFile] makes it, deleted when the test JVM exits. */
internal fun testFile(prefix: String, suffix: String?): Path = TestDirs.register(Files.createTempFile(prefix, suffix))

/**
 * Test temp paths stay under the system temp directory rather than build/, which keeps unix socket paths inside them
 * short enough for macOS. One shutdown hook deletes them all. It never follows a symbolic link out of a tree, makes
 * directories a test left read-only or unreadable accessible again to empty them, and skips what it cannot delete.
 */
private object TestDirs {
    private val paths = ConcurrentLinkedQueue<Path>()

    init {
        Runtime.getRuntime().addShutdownHook(Thread({ paths.forEach { deleteQuietly(it, mutableSetOf()) } }, "test-dir-cleanup"))
    }

    fun register(path: Path): Path = path.also { paths.add(it) }

    private fun deleteQuietly(root: Path, retried: MutableSet<Path>) {
        try {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    makeAccessible(dir); return FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    deleteEntry(file); return FileVisitResult.CONTINUE
                }
                // A directory the walk could not open, as an unreadable one, gets one more walk once accessible.
                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS) && retried.add(file)) {
                        makeAccessible(file); deleteQuietly(file, retried)
                    } else deleteEntry(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    deleteEntry(dir); return FileVisitResult.CONTINUE
                }
            })
        } catch (_: IOException) {
        } catch (_: RuntimeException) {
        }
    }

    /** Only called for a path seen as a directory without following links, so this never changes a link's target. */
    private fun makeAccessible(dir: Path) {
        val file = dir.toFile()
        runCatching { file.setReadable(true, true); file.setWritable(true, true); file.setExecutable(true, true) }
    }

    private fun deleteEntry(path: Path) {
        runCatching { Files.deleteIfExists(path) }
    }
}
