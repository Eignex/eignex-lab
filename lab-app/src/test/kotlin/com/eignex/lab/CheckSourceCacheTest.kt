package com.eignex.lab

import com.eignex.lab.util.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.nomad.*
import com.eignex.lab.execution.*

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class CheckSourceCacheTest {
    private val root = testDir("check-sources")

    private fun bundle(commit: Char, files: Map<String, String>): Pair<WorkerBundle, ByteArray> {
        val bytes = ByteArrayOutputStream().also { output -> ZipOutputStream(output).use { zip ->
            files.forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() }
        } }.toByteArray()
        return WorkerBundle(sha256Hex(bytes), files.map { (name, text) ->
            InputFile(name, ExecutionStore.digest(text), text.toByteArray().size.toLong())
        }, Repositories.DEFAULT, commit.toString().repeat(40), "linux", "amd64", "fixture") to bytes
    }

    @Test fun `selected staging keeps only checked files and shares a tree across commits that agree on them`() {
        val select = checkNotNull(checkedSourcePaths(listOf(
            Problem("bench", "p", model = "lab-source/models/p.mzn", data = "lab-source/data/p.dzn", includeDirs = listOf("lab-source/lib/")),
            Problem("bench", "q", model = "lab-corpus/q.mzn"),
        )))
        val shared = mapOf("models/p.mzn" to "model", "data/p.dzn" to "data", "lib/globals.mzn" to "globals")
        val (first, firstBytes) = bundle('a', shared + mapOf("build/app.jar" to "one", "src/Main.kt" to "one"))
        val (second, secondBytes) = bundle('b', shared + mapOf("build/app.jar" to "two", "src/Main.kt" to "two"))
        val cache = VerifiedCache(root)

        val a = cache.stageSelected(first, select) { ByteArrayInputStream(firstBytes) }
        val b = cache.stageSelected(second, select) { ByteArrayInputStream(secondBytes) }

        assertEquals(a, b)
        val kept = Files.walk(a).use { paths -> paths.filter(Files::isRegularFile).map { a.relativize(it).toString() }.sorted().toList() }
        assertEquals(listOf("data/p.dzn", "lib/globals.mzn", "models/p.mzn"), kept)
    }

    @Test fun `repository collections are kept whole and corpus-only problems select nothing`() {
        val select = checkNotNull(checkedSourcePaths(listOf(Problem("bench", "s", collection = "klause-bench/smoke-corpus/"))))
        assertTrue(select("klause-bench/smoke-corpus/a/s.mzn"))
        assertFalse(select("klause-bench/smoke-corpus-other/s.mzn"))
        assertFalse(select("klause/build/libs/klause.jar"))
        assertNull(checkedSourcePaths(listOf(Problem("bench", "q", model = "lab-corpus/q.mzn"))))
    }

    @Test fun `staging reclaims orphaned temporary directories left behind by an interrupted extraction`() {
        val (input, bytes) = bundle('c', mapOf("models/p.mzn" to "model"))
        val cache = VerifiedCache(root)
        val key = inputCacheKey(input)
        val orphan = Files.createDirectories(root.resolve("$key-crashed123/tree"))
        Files.writeString(orphan.resolve("partial.dzn"), "leftover")

        val staged = cache.stage(input) { ByteArrayInputStream(bytes) }
        assertEquals("model", Files.readString(staged.resolve("models/p.mzn")))
        assertFalse(Files.exists(root.resolve("$key-crashed123")), "orphaned staging dir should be reclaimed under key lock")
    }

    @Test fun `full selected staging shares one corpus tree across distinct commits and zip hashes with identical files`() {
        val corpus = mapOf("a/model.mzn" to "model-a", "b/data.dzn" to "data-b")
        val (first, firstBytes) = bundle('1', corpus)
        val (second, secondBytes) = bundle('2', corpus.entries.reversed().associate { it.key to it.value })
        val cache = VerifiedCache(root)

        val a = cache.stageSelected(first, { true }) { ByteArrayInputStream(firstBytes) }
        val b = cache.stageSelected(second, { true }) { ByteArrayInputStream(secondBytes) }

        assertEquals(a, b, "identical corpus inventories should reuse a single staged directory")
        assertEquals("model-a", Files.readString(a.resolve("a/model.mzn")))
        assertEquals("data-b", Files.readString(a.resolve("b/data.dzn")))
    }
}
