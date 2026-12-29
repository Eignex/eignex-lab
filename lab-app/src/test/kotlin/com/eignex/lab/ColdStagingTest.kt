package com.eignex.lab

import com.eignex.lab.util.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.execution.*
import com.eignex.lab.worker.*
import com.eignex.lab.nomad.*
import com.eignex.lab.web.*
import com.eignex.lab.cli.*

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class ColdStagingTest {
    private fun assertProcessPin(path: java.nio.file.Path, held: Boolean = true) {
        // A second FileChannel in this JVM would only consult its overlapping-lock table. Probe from
        // another process so a descriptor close that silently dropped the OS lock cannot pass.
        val process = ProcessBuilder(LockFixture.command("probe", path.toString())).redirectErrorStream(true).start()
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "lock probe timed out")
        assertEquals(if (held) LockFixture.HELD else 0, process.exitValue(), process.inputStream.bufferedReader().readText())
    }

    @Test fun `local probes including path aliases preserve the actual process lock`() {
        val root = testDir("process-pin")
        try {
            val file = root.resolve("owner.lock")
            val alias = Files.createSymbolicLink(root.resolve("alias"), root).resolve("owner.lock")
            ProcessFilePin.tryLock(file)!!.use {
                repeat(3) {
                    assertNull(ProcessFilePin.tryLock(file))
                    assertNull(ProcessFilePin.tryLock(alias))
                    assertProcessPin(file)
                }
            }
            assertProcessPin(file, held = false)
            ProcessFilePin.tryLock(alias)!!.use { assertProcessPin(file) }
        } finally { deleteTree(root) }
    }

    @Test fun `shared process pins allow concurrent readers across processes while blocking exclusive locks`() {
        val root = testDir("shared-process-pin")
        try {
            val file = root.resolve("entry.pin")
            val alias = Files.createSymbolicLink(root.resolve("alias"), root).resolve("entry.pin")
            val first = checkNotNull(ProcessFilePin.trySharedLock(file))
            val second = checkNotNull(ProcessFilePin.trySharedLock(alias))
            try {
                assertNull(ProcessFilePin.tryLock(file), "exclusive lock must fail while shared readers hold the pin")
                assertNull(ProcessFilePin.tryLock(alias))
                assertProcessPin(file, held = true)
                val sharedProbe = ProcessBuilder(LockFixture.command("probe-shared", file.toString())).redirectErrorStream(true).start()
                assertTrue(sharedProbe.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(0, sharedProbe.exitValue(), "another process must be able to take a shared lock concurrently")
                first.close()
                // Closing the first in-process reader must keep the OS shared lock alive until the last reader closes.
                assertNull(ProcessFilePin.tryLock(file))
                assertProcessPin(file, held = true)
            } finally {
                first.close()
                second.close()
            }
            assertProcessPin(file, held = false)
            ProcessFilePin.tryLock(file)!!.use {
                assertNull(ProcessFilePin.trySharedLock(file))
                val sharedProbe = ProcessBuilder(LockFixture.command("probe-shared", file.toString())).redirectErrorStream(true).start()
                assertTrue(sharedProbe.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(LockFixture.HELD, sharedProbe.exitValue(), "exclusive lock must block cross-process shared locks")
            }
        } finally { deleteTree(root) }
    }

    @Test fun `input maintenance preserves process pins visible to other allocations`() {
        val root = testDir("input-process-pin")
        try {
            val tree = Files.createDirectory(root.resolve("source")); Files.writeString(tree.resolve("file"), "hello")
            val zip = root.resolve("input.zip")
            val identity = WorkerBundle("a".repeat(64), listOf(InputFile("file", ExecutionStore.digest("hello"), 5)),
                Repositories.DEFAULT, "b".repeat(40), "linux", "amd64", "fixture")
            val bundle = archive(tree, zip, identity) {}
            // Cleanup inline: a background reaper still deleting entries would race the final deleteTree.
            val cacheRoot = root.resolve("cache"); val cache = WorkerInputCache(cacheRoot, maxBytes = 0, cleanupExecutor = { it.run() })
            cache.use(bundle, {}, { Files.newInputStream(zip) }) { staged ->
                repeat(3) { cache.maintain() }
                val pin = Files.list(cacheRoot.resolve("pins")).use { it.toList().single() }
                assertProcessPin(pin)
                assertEquals("hello", Files.readString(staged.resolve("file")))
            }
            cache.maintain()
            assertTrue(Files.list(cacheRoot.resolve("entries")).use { it.toList().isEmpty() })
        } finally { deleteTree(root) }
    }

    @Test fun `trusted copy seals unchanged bytes without reading them and hashes setup changes`() {
        val root = testDir("copy-proof")
        try {
            val source = Files.createDirectory(root.resolve("source"))
            Files.writeString(source.resolve("code"), "hello")
            val receipt = root.resolve("source.verified.json"); var reads = 0
            val verifier = TreeVerification { path, check -> reads++; hashFile(path, check) }
            verifier.capture(source, receipt); assertEquals(1, reads)
            val target = root.resolve("target"); val proof = root.resolve("target.verified.json")
            verifier.copy(source, receipt, target, proof) { WorkerTrees.copy(source, target) {} }
            assertEquals(1, reads)
            assertNotEquals(Files.getAttribute(source.resolve("code"), "unix:ino"), Files.getAttribute(target.resolve("code"), "unix:ino"))
            verifier.capture(target, proof); assertEquals(1, reads)
            val modified = Files.getLastModifiedTime(target.resolve("code"))
            Files.writeString(target.resolve("code"), "setup"); Files.setLastModifiedTime(target.resolve("code"), modified)
            Files.writeString(target.resolve("provenance"), target.toString())
            val files = verifier.capture(target, proof); assertEquals(3, reads)
            assertEquals(ExecutionStore.digest("setup"), files.single { it.path == "code" }.sha256)
            assertTrue(verifier.valid(target, files, proof)); assertEquals(3, reads)
            assertEquals("hello", Files.readString(source.resolve("code")))
        } finally { deleteTree(root) }
    }

    @Test fun `copy proof rejects source changes before and during copy including restored mtime`() {
        for (during in listOf(false, true)) {
            val root = testDir("copy-race")
            try {
                val source = Files.createDirectory(root.resolve("source")); val file = source.resolve("code")
                Files.writeString(file, "hello"); val receipt = root.resolve("source.json")
                TreeVerification().capture(source, receipt)
                fun corrupt() { val mtime = Files.getLastModifiedTime(file); Files.writeString(file, "wrong"); Files.setLastModifiedTime(file, mtime) }
                if (!during) corrupt()
                val destination = root.resolve("target"); val proof = root.resolve("target.json")
                assertFailsWith<IllegalArgumentException> {
                    TreeVerification().copy(source, receipt, destination, proof) {
                        WorkerTrees.copy(source, destination) {}; if (during) corrupt()
                    }
                }
                assertFalse(Files.exists(proof))
            } finally { deleteTree(root) }
        }
    }

    @Test fun `missing copy receipts fall back to hashing and written receipts detect late corruption`() {
        val root = testDir("copy-fallback")
        try {
            val source = Files.createDirectory(root.resolve("source")); Files.writeString(source.resolve("code"), "hello")
            val target = root.resolve("target"); val receipt = root.resolve("target.json"); var reads = 0
            val verifier = TreeVerification { path, check -> reads++; hashFile(path, check) }
            verifier.copy(source, root.resolve("missing"), target, receipt) { WorkerTrees.copy(source, target) {} }
            assertFalse(Files.exists(receipt)); verifier.capture(target, receipt); assertEquals(1, reads)
            val file = target.resolve("code")
            val proof = verifier.written(file, InputFile("code", ExecutionStore.digest("hello"), 5))
            val mtime = Files.getLastModifiedTime(file); Files.writeString(file, "wrong"); Files.setLastModifiedTime(file, mtime)
            assertFailsWith<IllegalArgumentException> { verifier.record(target, listOf(proof), receipt) }
        } finally { deleteTree(root) }
    }

    @Test fun `stream extraction checks trailer and per-file hashes without retaining an archive`() {
        val root = testDir("stream-extract")
        try {
            val payload = "hello"
            val bytes = ByteArrayOutputStream().also { output -> ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("code")); zip.write(payload.toByteArray()); zip.closeEntry()
            } }.toByteArray()
            val manifest = WorkerBundle("b".repeat(64), listOf(InputFile("code", ExecutionStore.digest(payload), payload.length.toLong())), "Eignex/example", "a".repeat(40), "linux", "amd64", "fixture")
                .copy(sha256 = sha256Hex(bytes))
            val cacheRoot = root.resolve("cache"); val cache = VerifiedCache(cacheRoot)
            val tree = cache.stage(manifest) { ByteArrayInputStream(bytes) }
            assertEquals(payload, Files.readString(tree.resolve("code")))
            var reads = 0
            val verifier = TreeVerification { path, check -> reads++; hashFile(path, check) }
            assertTrue(verifier.valid(tree, manifest.files, tree.resolveSibling("${tree.fileName}.verified.json"))); assertEquals(0, reads)
            assertFalse(Files.walk(cacheRoot).use { paths -> paths.anyMatch { it.fileName.toString().endsWith(".zip") } })
            val trailer = bytes.copyOf().also { it[it.lastIndex - 2] = (it[it.lastIndex - 2].toInt() xor 1).toByte() }
            val fresh = VerifiedCache(root.resolve("bad-trailer"))
            assertFailsWith<IllegalArgumentException> { fresh.stage(manifest) { ByteArrayInputStream(trailer) } }
            assertFailsWith<IllegalArgumentException> { cache.stage(manifest.copy(files = listOf(manifest.files.single().copy(sha256 = "0".repeat(64))))) { ByteArrayInputStream(bytes) } }
        } finally { deleteTree(root) }
    }

    @Test fun `cold input cache clones only identical verified local builds and falls back after corruption`() {
        val root = testDir("local-build-inputs")
        try {
            val buildRoot = Files.createDirectory(root.resolve("builds")); val key = "a".repeat(64)
            val candidate = Files.createDirectory(buildRoot.resolve(key)); val tree = Files.createDirectory(candidate.resolve("tree"))
            val files = mapOf(".git/HEAD" to "${"b".repeat(40)}\n", "module/build/install/tool/lib/code.jar" to "hello", "module/build/classes/Code.class" to "compiler")
            for ((name, bytes) in files) { val path = tree.resolve(name); Files.createDirectories(path.parent); Files.writeString(path, bytes) }
            val directories = mutableListOf<String>()
            val inventory = TreeVerification().capture(tree, candidate.resolve("verified.json"), directories = directories)
            val entry = kotlinx.serialization.json.buildJsonObject {
                put("identity", kotlinx.serialization.json.JsonPrimitive(key))
                put("files", kotlinx.serialization.json.Json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(InputFile.serializer()), inventory))
            }
            Files.writeString(candidate.resolve("manifest.json"), entry.toString())
            // A prepared snapshot names its files and directories; only such a bundle may come from a local build.
            val layout = directories.distinct().sorted()
            val bundle = WorkerBundle(preparedTreeDigest(inventory, layout), inventory, "Eignex/example", "b".repeat(40), "linux", "amd64", "fixture",
                tree = PreparedTree(1, layout))
            // The snapshot's bytes as a worker without the local build downloads them.
            val output = root.resolve("input.zip")
            archive(tree, output, bundle.copy(sha256 = "c".repeat(64), tree = null)) {}
            val builds = WorkerBuildCache(buildRoot, ProcessSupervisor(root.resolve("unused.sock")))
            val inputs = WorkerInputCache(root.resolve("inputs"), builds = builds)
            inputs.use(bundle, {}, { error("identical local build must avoid download and extraction") }) { staged ->
                assertEquals("hello", Files.readString(staged.resolve("module/build/install/tool/lib/code.jar")))
                assertEquals("compiler", Files.readString(staged.resolve("module/build/classes/Code.class")))
                Files.writeString(staged.resolve("module/build/install/tool/lib/code.jar"), "private")
                assertEquals("hello", Files.readString(tree.resolve("module/build/install/tool/lib/code.jar")))
            }
            val source = tree.resolve("module/build/install/tool/lib/code.jar"); val mtime = Files.getLastModifiedTime(source)
            Files.writeString(source, "wrong"); Files.setLastModifiedTime(source, mtime)
            var downloads = 0
            WorkerInputCache(root.resolve("other-inputs"), builds = builds).use(bundle, {}, { downloads++; Files.newInputStream(output) }) { staged ->
                assertEquals("hello", Files.readString(staged.resolve("module/build/install/tool/lib/code.jar")))
            }
            assertEquals(1, downloads)
            val changed = bundle.files.map { if (it.path.endsWith("code.jar")) it.copy(sha256 = "0".repeat(64)) else it }
            val different = bundle.copy(sha256 = preparedTreeDigest(changed, layout), files = changed)
            assertFailsWith<IllegalArgumentException> {
                WorkerInputCache(root.resolve("different-inputs"), builds = builds).use(different, {}, { Files.newInputStream(output) }) { error("changed approval accepted") }
            }
        } finally { deleteTree(root) }
    }

    @Test fun `external workspace lifetime protects active sessions reaps crashes and removes normal exits`() {
        val root = testDir("workspace-storage")
        try {
            val stale = Files.createDirectory(root.resolve("session-stale")); Files.writeString(stale.resolve("owner.lock"), "")
            Files.writeString(stale.resolve("abandoned"), "old state")
            WorkerWorkspaceStorage(root).use { first ->
                val key = "a".repeat(64)
                val active = first.workspaces.create(key, {}) { Files.createDirectories(it); Files.writeString(it.resolve("code"), "hello") }
                WorkerWorkspaceStorage(root).use { second ->
                    second.reap(); assertFalse(Files.exists(stale)); assertTrue(Files.exists(active))
                    first.reap()
                    Files.list(root).use { paths -> paths.filter { Files.isDirectory(it) }.forEach {
                        assertProcessPin(it.resolve("owner.lock"))
                    } }
                }
                assertProcessPin(active.parent.parent.resolve("owner.lock"))
                assertEquals("hello", Files.readString(active.resolve("code")))
            }
            assertTrue(Files.list(root).use { paths -> paths.noneMatch { Files.isDirectory(it) } })
        } finally { deleteTree(root) }
    }
}
