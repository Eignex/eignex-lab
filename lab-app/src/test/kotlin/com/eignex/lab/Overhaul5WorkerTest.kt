package com.eignex.lab

import com.eignex.lab.cli.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class Overhaul5WorkerTest {
    private fun zipBundle(files: Map<String, String>): Pair<WorkerBundle, ByteArray> {
        val staging = testDir("overhaul5-bundle")
        try {
            for ((name, text) in files) {
                val target = staging.resolve(name)
                Files.createDirectories(target.parent)
                Files.writeString(target, text)
                if (name.endsWith(".sh")) target.toFile().setExecutable(true)
            }
            val init = ProcessBuilder("bash", "-c", "git init -q && git config user.email t@example.com && git config user.name t && git config gc.auto 0 && git add -A && git commit -qm fixture")
                .directory(staging.toFile()).redirectErrorStream(true).start()
            val out = init.inputStream.bufferedReader().readText()
            check(init.waitFor(10, TimeUnit.SECONDS) && init.exitValue() == 0) { "git init failed: $out" }

            val collected = mutableListOf<InputFile>()
            val bytes = ByteArrayOutputStream().also { zipOut ->
                ZipOutputStream(zipOut).use { zip ->
                    Files.walk(staging).use { stream ->
                        stream.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                            val rel = staging.relativize(file).toString().replace('\\', '/')
                            val raw = Files.readAllBytes(file)
                            collected += InputFile(rel, sha256Hex(raw), raw.size.toLong(), executable = Files.isExecutable(file))
                            zip.putNextEntry(ZipEntry(rel))
                            zip.write(raw)
                            zip.closeEntry()
                        }
                    }
                }
            }.toByteArray()
            val os = if (System.getProperty("os.name").lowercase().startsWith("mac")) "mac" else "linux"
            val arch = workerArch()
            val bundle = WorkerBundle(
                sha256Hex(bytes), collected, Repositories.DEFAULT, "a".repeat(40), os, arch, "fixture",
            )
            return bundle to bytes
        } finally {
            deleteTree(staging)
        }
    }

    private fun withSupervisor(block: (Path) -> Unit) {
        val root = testDir("overhaul5-sup")
        val socket = root.resolve("supervisor.sock")
        val proc = SupervisorProcess.start(socket, root.resolve("service.err"))
        try {
            block(socket)
        } finally {
            proc.destroy()
            if (!proc.waitFor(10, TimeUnit.SECONDS)) proc.destroyForcibly()
            deleteTree(root)
        }
    }

    @Test
    fun `paired cases receive distinct isolated cache directories outside uploaded case artifacts`() = withSupervisor { socket ->
        val root = testDir("overhaul5-caches")
        try {
            val script = """
                #!/usr/bin/env bash
                set -eu
                echo "LAB_WORKSPACE_CACHE=${'$'}LAB_WORKSPACE_CACHE"
                echo "XDG_CACHE_HOME=${'$'}XDG_CACHE_HOME"
                echo "marker" > "${'$'}LAB_WORKSPACE_CACHE/marker.txt"
                echo "xdg" > "${'$'}XDG_CACHE_HOME/xdg.txt"
            """.trimIndent() + "\n"
            val (bundle, bytes) = zipBundle(mapOf("run.sh" to script))
            val spec = ExperimentSpec("isolated-cache", profile = ProfileMain(script = "run.sh"))
            val arms = listOf("a", "b").map { PlannedArm(Arm(it, mapOf("arm" to it)), bundle.commit) }
            val problem = Experiments.profileProblem(spec)
            val cases = listOf(0, 1).map { WorkCase(it, it, problem, null, 0, 10) }
            val manifest = WorkManifest("sess", "rel", spec, arms, cases, listOf(bundle), ResourceBudget(2000, 1024, 2))
            val dir = root.resolve("attempt")
            val executor = IterationExecutor(
                ProcessSupervisor(socket), VerifiedCache(root.resolve("cache")),
                { _, _ -> ByteArrayInputStream(bytes) }, "unused", bundle.os, bundle.arch,
            )
            val result = executor.run(manifest, listOf(0, 1), dir, "host", 1) { 60_000 }
            assertEquals(listOf(0, 0), result.cases.map { it.exitCode })

            val out0 = Files.readString(dir.resolve("0.out")).lines().associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val out1 = Files.readString(dir.resolve("1.out")).lines().associate { it.substringBefore('=') to it.substringAfter('=', "") }
            assertNotEquals(out0["LAB_WORKSPACE_CACHE"], out1["LAB_WORKSPACE_CACHE"])
            assertNotEquals(out0["XDG_CACHE_HOME"], out1["XDG_CACHE_HOME"])
            assertFalse(Path.of(out0.getValue("LAB_WORKSPACE_CACHE")).startsWith(dir.resolve("cases/0")))
            assertFalse(Path.of(out0.getValue("XDG_CACHE_HOME")).startsWith(dir.resolve("cases/0")))
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `shared sessionCpu semaphore prevents oversubscription across concurrent attempts`() = withSupervisor { socket ->
        val root = testDir("overhaul5-cpu")
        try {
            val activeDir = root.resolve("active.lock")
            val script = """
                #!/usr/bin/env bash
                set -eu
                mkdir "${activeDir}"
                trap 'rmdir "${activeDir}"' EXIT
                sleep 0.25
            """.trimIndent() + "\n"
            val (bundle, bytes) = zipBundle(mapOf("run.sh" to script))
            val spec = ExperimentSpec("cpu-bound", profile = ProfileMain(script = "run.sh"))
            val arms = listOf(PlannedArm(Arm("base", emptyMap()), bundle.commit))
            val problem = Experiments.profileProblem(spec)
            val manifest = WorkManifest(
                "sess", "rel", spec, arms,
                listOf(WorkCase(0, 0, problem, null, 0, 10)),
                listOf(bundle), ResourceBudget(1000, 1024, 1),
            )
            val sessionCpu = Semaphore(1000, true)
            val executor = IterationExecutor(
                ProcessSupervisor(socket), VerifiedCache(root.resolve("cache")),
                { _, _ -> ByteArrayInputStream(bytes) }, "unused", bundle.os, bundle.arch,
            )
            val pool = Executors.newFixedThreadPool(2)
            try {
                val futures = (0..1).map { attempt ->
                    pool.submit<IterationResult> {
                        executor.run(
                            manifest, listOf(0), root.resolve("attempt-$attempt"), "host", attempt + 1,
                            sessionCpu = sessionCpu,
                        ) { 60_000 }
                    }
                }
                futures.forEach { assertEquals(0, it.get(30, TimeUnit.SECONDS).cases.single().exitCode, "concurrent attempts must not overlap under shared sessionCpu") }
                assertEquals(1000, sessionCpu.availablePermits())
            } finally {
                pool.shutdownNow()
            }
            assertFalse(Files.exists(activeDir))
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `RowStartGate synchronizes simultaneous arms and unblocks cleanly when an arm skips`() {
        val gate = IterationExecutor.RowStartGate(2)
        val releasedAt = arrayOf(AtomicLong(), AtomicLong())
        val pool = Executors.newFixedThreadPool(2)
        try {
            val f0 = pool.submit {
                gate.arriveAndAwait {}
                releasedAt[0].set(System.nanoTime())
            }
            Thread.sleep(150)
            assertFalse(f0.isDone, "first arm must wait at RowStartGate for its sibling")
            val f1 = pool.submit {
                gate.arriveAndAwait {}
                releasedAt[1].set(System.nanoTime())
            }
            f0.get(5, TimeUnit.SECONDS)
            f1.get(5, TimeUnit.SECONDS)
            val deltaMs = kotlin.math.abs(releasedAt[0].get() - releasedAt[1].get()) / 1_000_000
            assertTrue(deltaMs < 200, "simultaneous arms should pass gate together (delta=${deltaMs}ms)")

            val skipGate = IterationExecutor.RowStartGate(2)
            val waiting = pool.submit { skipGate.arriveAndAwait {} }
            Thread.sleep(50)
            assertFalse(waiting.isDone)
            skipGate.arriveAndSkip()
            waiting.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `case timeout writes a termination record alongside exit 124`() = withSupervisor { socket ->
        val root = testDir("overhaul5-timeout")
        try {
            val (bundle, bytes) = zipBundle(mapOf("run.sh" to "#!/usr/bin/env bash\nsleep 30\n"))
            val spec = ExperimentSpec("timeout-case", profile = ProfileMain(script = "run.sh"))
            val arms = listOf(PlannedArm(Arm("base", emptyMap()), bundle.commit))
            val manifest = WorkManifest(
                "sess", "rel", spec, arms,
                listOf(WorkCase(0, 0, Experiments.profileProblem(spec), null, 0, 1)),
                listOf(bundle), ResourceBudget(1000, 1024, 1),
            )
            val dir = root.resolve("attempt")
            val executor = IterationExecutor(
                ProcessSupervisor(socket), VerifiedCache(root.resolve("cache")),
                { _, _ -> ByteArrayInputStream(bytes) }, "unused", bundle.os, bundle.arch,
            )
            val result = executor.run(manifest, listOf(0), dir, "host", 1) { 60_000 }
            assertEquals(124, result.cases.single().exitCode)
            val lines = Termination.read(dir, 0)
            assertTrue(lines.any { "timeout:" in it }, "expected timeout termination record, got $lines")
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `SharedInputs marks staged corpus blobs read-only before linking into views`() {
        val root = testDir("overhaul5-readonly")
        try {
            val payload = "immutable-corpus-bytes\n".toByteArray()
            val sha = sha256Hex(payload)
            val input = SharedInput(InputFile("suite/a.txt", sha, payload.size.toLong()), "input-blobs/$sha")
            val transport = object : InputTransport {
                override fun matches(key: String, file: InputFile, md5: String) = false
                override fun stored(key: String, sha: String) = payload.size.toLong()
                override fun put(key: String, source: Path, sha: String) = error("unused")
                override fun get(key: String, destination: Path, maxBytes: Long) {
                    Files.write(destination, payload)
                }
            }
            val view = SharedInputs(root, transport).resolve(listOf(input))
            val linked = view.resolve("suite/a.txt")
            assertTrue(Files.isRegularFile(linked))
            val perms = Files.getPosixFilePermissions(linked)
            assertFalse(PosixFilePermission.OWNER_WRITE in perms, "shared corpus file should be read-only: $perms")
            assertFalse(PosixFilePermission.GROUP_WRITE in perms, "shared corpus file should be read-only: $perms")
            assertFalse(PosixFilePermission.OTHERS_WRITE in perms, "shared corpus file should be read-only: $perms")
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `supervisor cleans up env-scrubbing child processes via session and process group`() = withSupervisor { socket ->
        val root = testDir("overhaul5-envi")
        try {
            val pidFile = root.resolve("scrubbed.pid")
            val script = """
                env -i sleep 60 &
                child=${'$'}!
                echo "${'$'}child" > "${pidFile}"
                wait
            """.trimIndent()
            val supervisor = ProcessSupervisor(socket)
            val pool = Executors.newSingleThreadExecutor()
            val future = pool.submit<Int> {
                supervisor.run(listOf("bash", "-c", script), root, System.getenv(), root.resolve("out"), root.resolve("err"), 60) { 10_000 }
            }
            try {
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var childPid: Long? = null
                while (childPid == null) {
                    check(System.nanoTime() < until) { "timed out waiting for env -i child pid" }
                    childPid = runCatching { Files.readString(pidFile).trim().toLongOrNull() }.getOrNull()
                    if (childPid == null) Thread.sleep(20)
                }
                val pid = childPid
                assertTrue(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "child should be alive before cancellation")
                future.cancel(true)
                val deadBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (ProcessHandle.of(pid).map { it.isAlive }.orElse(false) && System.nanoTime() < deadBy) {
                    Thread.sleep(25)
                }
                assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "env -i child must be killed on supervisor cleanup")
            } finally {
                future.cancel(true)
                pool.shutdownNow()
            }
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `simultaneousArms synchronizes paired arms before starting their case allowance`() = withSupervisor { socket ->
        val root = testDir("overhaul5-simultaneous")
        try {
            val script = """
                #!/usr/bin/env bash
                set -eu
                sleep 0.1
                echo "done"
            """.trimIndent() + "\n"
            val (bundle, bytes) = zipBundle(mapOf("run.sh" to script))
            val spec = ExperimentSpec("sim-arms", simultaneousArms = true, profile = ProfileMain(script = "run.sh"))
            val arms = listOf("a", "b").map { PlannedArm(Arm(it, mapOf("arm" to it)), bundle.commit) }
            val problem = Experiments.profileProblem(spec)
            val cases = listOf(0, 1).map { WorkCase(it, it, problem, null, 0, 1) }
            val manifest = WorkManifest("sess", "rel", spec, arms, cases, listOf(bundle), ResourceBudget(2000, 1024, 2))
            val dir = root.resolve("attempt")
            val executor = IterationExecutor(
                ProcessSupervisor(socket), VerifiedCache(root.resolve("cache")),
                { _, _ -> ByteArrayInputStream(bytes) }, "unused", bundle.os, bundle.arch,
            )
            // Delay the second arm's pre-launch callback longer than the 1s case timeout: because the case
            // allowance starts after the RowStartGate barrier, arm 0 must still get its full 1s allowance.
            val result = executor.run(
                manifest, listOf(0, 1), dir, "host", 1,
                starting = { case -> if (case.index == 1) Thread.sleep(1_200) },
            ) { 60_000 }
            assertEquals(listOf(0, 0), result.cases.map { it.exitCode })
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `default paired rows serialize arms within a row while running distinct rows concurrently`() = withSupervisor { socket ->
        val root = testDir("overhaul5-sequential-arms")
        try {
            val script = """
                #!/usr/bin/env bash
                set -eu
                sleep 0.25
                echo "done"
            """.trimIndent() + "\n"
            val (bundle, bytes) = zipBundle(mapOf("run.sh" to script))
            val spec = ExperimentSpec("seq-arms", simultaneousArms = false, profile = ProfileMain(script = "run.sh"))
            val arms = listOf("a", "b").map { PlannedArm(Arm(it, mapOf("arm" to it)), bundle.commit) }
            val p0 = Problem("s", "p0")
            val p1 = Problem("s", "p1")
            val cases = listOf(
                WorkCase(0, 0, p0, null, 0, 5),
                WorkCase(1, 1, p0, null, 0, 5),
                WorkCase(2, 0, p1, null, 0, 5),
                WorkCase(3, 1, p1, null, 0, 5),
            )
            // Two row slots: p0 and p1 run side by side, while each row's arms (0->1 and 2->3) stay strictly sequential.
            val manifest = WorkManifest("sess", "rel", spec, arms, cases, listOf(bundle), ResourceBudget(3000, 1024, 2))
            val dir = root.resolve("attempt")
            val executor = IterationExecutor(
                ProcessSupervisor(socket), VerifiedCache(root.resolve("cache")),
                { _, _ -> ByteArrayInputStream(bytes) }, "unused", bundle.os, bundle.arch,
            )
            val result = executor.run(manifest, listOf(0, 1, 2, 3), dir, "host", 1) { 60_000 }
            val byIndex = result.cases.associateBy { it.index }
            assertEquals(listOf(0, 0, 0, 0), result.cases.map { it.exitCode })
            assertTrue(byIndex.getValue(0).finishedAt <= byIndex.getValue(1).startedAt,
                "row p0 arms must run sequentially: arm0=${byIndex[0]}, arm1=${byIndex[1]}")
            assertTrue(byIndex.getValue(2).finishedAt <= byIndex.getValue(3).startedAt,
                "row p1 arms must run sequentially: arm0=${byIndex[2]}, arm1=${byIndex[3]}")
            assertTrue(byIndex.getValue(2).startedAt < byIndex.getValue(1).finishedAt &&
                byIndex.getValue(0).startedAt < byIndex.getValue(3).finishedAt,
                "distinct rows p0 and p1 must overlap concurrently across the two slots")
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `NativeExecutionLock stays fenced while an unrecovered owner marker exists`() {
        val root = testDir("overhaul5-nativelock")
        try {
            val lockFile = root.resolve("native.lock")
            val ownerFile = root.resolve("native.lock.owner")
            Files.writeString(ownerFile, "unrecovered-job")
            assertNull(NativeExecutionLock.tryAcquire(lockFile), "owner marker must fence native execution until supervisor recovery clears it")
            Files.delete(ownerFile)
            val lock = assertNotNull(NativeExecutionLock.tryAcquire(lockFile))
            lock.close()
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `WorkerRetry immediately rethrows LeaseLost and WorkerBuildFailure without retrying`() {
        var slept = 0L
        val retry = WorkerRetry(clock = { 0L }, sleep = { slept += it })
        for (fatal in listOf(LeaseLost("expired"), WorkerBuildFailure("compile failed"))) {
            var calls = 0
            assertSame(fatal, assertFails { retry.run({ 60_000 }) { calls++; throw fatal } })
            assertEquals(1, calls, "${fatal.javaClass.simpleName} must not be retried")
            assertEquals(0L, slept)
        }
    }

    @Test
    fun `WorkerInputCache maintain tolerates corrupt size files without failing eviction`() {
        val root = testDir("overhaul5-inputcache")
        try {
            val sizes = Files.createDirectories(root.resolve("sizes"))
            val corruptKey = "a".repeat(64)
            Files.writeString(sizes.resolve(corruptKey), "not-a-number")
            val cache = WorkerInputCache(root, maxBytes = 0)
            cache.maintain()
            assertFalse(Files.exists(sizes.resolve(corruptKey)), "corrupt stale entry should be evicted without throwing")
        } finally {
            deleteTree(root)
        }
    }
}
