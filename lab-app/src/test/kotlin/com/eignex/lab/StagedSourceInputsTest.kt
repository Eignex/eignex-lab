package com.eignex.lab

import com.eignex.lab.bench.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class StagedSourceInputsTest {
    private val root = testDir("staged-source-inputs")

    private class MemoryTransport : InputTransport {
        val objects = linkedMapOf<String, Pair<ByteArray, String>>()
        override fun matches(key: String, file: InputFile, md5: String): Boolean =
            objects[key]?.let { (bytes, sha) -> bytes.size.toLong() == file.bytes && sha == file.sha256 } == true
        override fun stored(key: String, sha: String): Long? =
            objects[key]?.takeIf { it.second == sha }?.first?.size?.toLong()
        override fun put(key: String, source: Path, sha: String) {
            val bytes = Files.readAllBytes(source)
            require(sha256Hex(bytes) == sha)
            objects.putIfAbsent(key, bytes to sha)
        }
        override fun get(key: String, destination: Path, maxBytes: Long) {
            val (bytes, _) = requireNotNull(objects[key]) { "missing $key" }
            require(bytes.size <= maxBytes)
            Files.write(destination, bytes)
        }
    }

    @Test fun `corpus filenames containing commas validate cleanly and SharedInputs preserves colons and commas`() {
        val corpus = Files.createDirectories(root.resolve("corpus"))
        val colonAndComma = "pb-comp-2024/PB24/normalized-PB06/normalized-ppp:1-12,16.opb"
        val commaOnly = "pb-comp-2024/PB24/normalized-PB06/normalized-ppp-1-12,16.opb"
        val content = "* #variable=1 #constraint=1\n+1 x1 >= 1;\n"
        val colonFile = corpus.resolve(colonAndComma).also { Files.createDirectories(it.parent); Files.writeString(it, content) }
        val commaFile = corpus.resolve(commaOnly).also { Files.createDirectories(it.parent); Files.writeString(it, content) }
        val sha = hashFile(colonFile)

        val transport = MemoryTransport()
        val sharing = SharedInputs(corpus, transport)
        val published = sharing.publish(listOf(colonAndComma, commaOnly), declared = mapOf(colonAndComma to sha, commaOnly to sha))
        assertEquals(setOf(colonAndComma, commaOnly), published.map { it.file.path }.toSet())
        assertTrue(published.all { it.key == "input-blobs/$sha" })

        val workerCorpus = Files.createDirectories(root.resolve("worker-corpus"))
        val resolved = SharedInputs(workerCorpus, transport).resolve(published)
        assertTrue(Files.isRegularFile(resolved.resolve(colonAndComma)))
        val benchCase = BenchCase("ppp", inputs = listOf(BenchInput(commaOnly, BenchInputRoot.CORPUS, "model", sha)))
        val pinned = BenchRuns.pinned(benchCase, Files.createDirectories(root.resolve("src")), resolved)
        assertNotNull(pinned.attributes["labInputDigest"])
        BenchRuns.validateInputs(pinned, root.resolve("src"), resolved, sharedCorpus = true)
    }

    @Test fun `planner-staged source inputs publish via forRoot, overlay onto cross-platform worktrees and survive reuse`() {
        val prepTree = Files.createDirectories(root.resolve("prep-tree"))
        val committed = prepTree.resolve("README.md").also { Files.writeString(it, "base\n") }
        val stagedRel = "klause-bench/build/lab-inputs/37fb42ff04b603175d57af334c66fbad3445af169f146bb0b19ca0570bc222cc/input-normalized-ppp_1-12_16.opb"
        val stagedFile = prepTree.resolve(stagedRel).also {
            Files.createDirectories(it.parent)
            Files.writeString(it, "* #variable=2 #constraint=1\n+1 x1 +1 x2 >= 1;\n")
        }
        val sha = hashFile(stagedFile)

        // Publish source-root staged input without consulting the corpus prefix.
        val transport = MemoryTransport()
        val sharedCorpusRoot = Files.createDirectories(root.resolve("shared-corpus"))
        val shared = SharedInputs(sharedCorpusRoot, transport).forRoot(prepTree)
            .publish(listOf(stagedRel), declared = mapOf(stagedRel to sha))
        assertEquals(listOf("input-blobs/$sha"), shared.map { it.key })

        // Solve worker on another platform has only the base build tree (without klause-bench/build/lab-inputs/...).
        val baseTree = Files.createDirectories(root.resolve("linux-build"))
        Files.writeString(baseTree.resolve("README.md"), "base\n")
        val resolvedDir = SharedInputs(Files.createDirectories(root.resolve("linux-cache")), transport).resolve(shared)
        val overlay = listOf(stagedRel to resolvedDir.resolve(stagedRel))

        val workspacesRoot = Files.createDirectories(root.resolve("workspaces"))
        val workspaces = WorkerWorkspaces(workspacesRoot)
        val key = sha256Hex("workspace-with-staged-source")
        val variantA = "\nsourceInputs=$stagedRel:$sha"
        val worktree = workspaces.copySealed(key, baseTree, overlay, variantA) {}
        val benchCase = BenchCase("ppp", inputs = listOf(BenchInput(stagedRel, BenchInputRoot.SOURCE, "model", sha)))
        BenchRuns.validateInputs(benchCase, worktree, Files.createDirectories(root.resolve("empty-corpus")))

        // Second iteration with the same overlay variant reuses the sealed workspace and prunes undeclared junk.
        Files.writeString(worktree.resolve("scratch.tmp"), "junk")
        val reused = assertNotNull(workspaces.reuse(key, variantA) {})
        assertEquals(worktree, reused)
        assertFalse(Files.exists(worktree.resolve("scratch.tmp")))
        assertTrue(Files.isRegularFile(worktree.resolve(stagedRel)))
        BenchRuns.validateInputs(benchCase, reused, root.resolve("empty-corpus"))

        // Switching to a different overlay variant misses reuse and replaces the slot in place without growing retained worktrees.
        val stagedRelB = "klause-bench/build/lab-inputs/other/input-second.opb"
        val stagedFileB = root.resolve("staged-b.opb").also { Files.writeString(it, "* #variable=3 #constraint=1\n+1 x3 >= 1;\n") }
        val shaB = hashFile(stagedFileB)
        val variantB = "\nsourceInputs=$stagedRelB:$shaB"
        assertNull(workspaces.reuse(key, variantB) {})
        val replaced = workspaces.copySealed(key, baseTree, listOf(stagedRelB to stagedFileB), variantB) {}
        assertEquals(worktree, replaced)
        assertTrue(workspaces.awaitCleanupIdle())
        val retainedDirs = Files.list(workspacesRoot).use { entries -> entries.filter { Files.isDirectory(it) }.toList() }
        assertEquals(listOf(replaced), retainedDirs)
        assertFalse(Files.exists(replaced.resolve(stagedRel)))
        assertTrue(Files.isRegularFile(replaced.resolve(stagedRelB)))

        // Conflicting overlay over an existing worktree file with different bytes is refused.
        val conflict = root.resolve("conflict.txt").also { Files.writeString(it, "different\n") }
        assertFailsWith<IllegalArgumentException> {
            applySourceOverlay(replaced, listOf("README.md" to conflict)) {}
        }
        // Identical content over an existing file is accepted without clobbering.
        applySourceOverlay(replaced, listOf("README.md" to committed)) {}
    }

    @Test fun `iterationSourcePaths selects only SOURCE inputs of the iteration's cases`() {
        val stagedRel = "klause-bench/build/lab-inputs/abc/input-normalized-ppp_1-12_16.opb"
        val benchCase = BenchCase("ppp", inputs = listOf(
            BenchInput("pb-comp-2024/other.opb", BenchInputRoot.CORPUS, "model"),
            BenchInput(stagedRel, BenchInputRoot.SOURCE, "model"),
        ))
        val case = WorkCase(0, 0, BenchRuns.problem(benchCase), 1, 0, 60, benchCase)
        assertEquals(listOf(stagedRel), iterationSourcePaths(listOf(case)))
    }

    @Test fun `IterationExecutor stages archived sourceInputs onto the worktree without pre-creating the destination`() {
        val stagedRel = "klause-bench/build/lab-inputs/abc/input-normalized-ppp_1-12_16.opb"
        val baseSrc = Files.createDirectories(root.resolve("iter-base"))
        val javaSrc = baseSrc.resolve("Bench.java")
        Files.writeString(javaSrc, """
            package fixture;
            import java.nio.file.*;
            public class Bench {
                public static void main(String[] args) throws Exception {
                    Path staged = Path.of(System.getenv("LAB_WORKTREE")).resolve("$stagedRel");
                    if (!Files.isRegularFile(staged)) throw new AssertionError("missing " + staged);
                    Path out = Path.of(System.getenv("OUT"));
                    Files.createDirectories(out);
                    Files.writeString(out.resolve("result.json"), "{\"caseId\":\"ppp\",\"status\":\"success\"}\n");
                }
            }
        """.trimIndent())
        val classes = Files.createDirectories(baseSrc.resolve("build/classes"))
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "17", "-d", classes.toString(), javaSrc.toString()))
        Files.writeString(baseSrc.resolve("bench.json"), """{"main":"fixture.Bench","classpath":["build/classes"],"buildTasks":[]}""")
        val baseZip = root.resolve("base.zip")
        val commit = "a".repeat(40)
        val os = if (com.eignex.lab.analysis.CliMeasurements.localMacOs) "mac" else "linux"
        val arch = workerArch()
        val dummyFile = listOf(InputFile("placeholder", "0".repeat(64), 0))
        val baseBundle = archive(baseSrc, baseZip,
            WorkerBundle("0".repeat(64), dummyFile, "Eignex/test", commit, os, arch, "jdk25")) {}

        val stagedSrc = Files.createDirectories(root.resolve("iter-staged"))
        val stagedFile = stagedSrc.resolve(stagedRel).also {
            Files.createDirectories(it.parent)
            Files.writeString(it, "* #variable=1 #constraint=1\n+1 x1 >= 1;\n")
        }
        val stagedSha = hashFile(stagedFile)
        val stagedZip = root.resolve("source-inputs.zip")
        val sourceInputsBundle = archive(stagedSrc, stagedZip,
            WorkerBundle("0".repeat(64), dummyFile, "Eignex/test", commit, os, arch, "source-inputs-v1")) {}

        val benchCase = BenchCase("ppp",
            inputs = listOf(BenchInput(stagedRel, BenchInputRoot.SOURCE, "model", stagedSha)),
            resources = BenchResources(1, 512, 60))
        val pinned = BenchRuns.pinned(benchCase, stagedSrc, Files.createDirectories(root.resolve("iter-empty-corpus")))
        val spec = ExperimentSpec("archive-fallback", bench = BenchSpec("bench.json"), repository = "Eignex/test", host = HostPlacement.AUTO)
        val manifest = WorkManifest(
            session = "s-archive", release = "test", experiment = spec,
            arms = listOf(PlannedArm(Arm("base", emptyMap()), commit)),
            cases = listOf(WorkCase(0, 0, BenchRuns.problem(pinned), 1, 0, 60, pinned)),
            bundles = listOf(baseBundle),
            budget = ResourceBudget(2000, 1024, 1),
            sourceInputs = sourceInputsBundle,
        )
        val zips = mapOf(baseBundle.sha256 to baseZip, sourceInputsBundle.sha256 to stagedZip)
        val cache = VerifiedCache(Files.createDirectories(root.resolve("iter-cache")))
        val socket = root.resolve("supervisor.sock")
        val process = SupervisorProcess.start(socket, root.resolve("service.err"))
        try {
            val executor = IterationExecutor(
                supervisor = ProcessSupervisor(socket),
                cache = cache,
                bundleInput = { bundle, _ -> Files.newInputStream(zips.getValue(bundle.sha256)) },
                launcher = "unused",
                os = os,
                arch = arch,
                privateWorkspaces = WorkerWorkspaces(Files.createDirectories(root.resolve("iter-workspaces"))),
                nativeTrees = null,
            )
            val runDir = Files.createDirectories(root.resolve("iter-run"))
            val result = executor.run(manifest, listOf(0), runDir,
                host = "test-host", generation = 1, remainingLeaseMs = { 60_000L })
            assertEquals(1, result.cases.size)
            assertEquals(0, result.cases.single().exitCode, runDir.resolve("0.err").takeIf(Files::isRegularFile)?.let(Files::readString))
        } finally {
            process.destroy()
            assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
            process.destroyForcibly()
        }
    }
}
