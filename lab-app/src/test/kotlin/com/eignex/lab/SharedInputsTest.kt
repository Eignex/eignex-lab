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

import com.eignex.lab.bench.BenchCase
import com.eignex.lab.bench.BenchInput
import com.eignex.lab.bench.BenchInputRoot
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import kotlin.test.*

class SharedInputsTest {
    @Test fun `staging another view during verification preserves a hash pinned corpus input`() {
        val source = testDir("concurrent-corpus-source")
        val sha = ExecutionStore.digest("model")
        Files.writeString(source.resolve("model"), "model")
        Files.writeString(source.resolve("other"), "other")
        val transport = Transport()
        val inventory = SharedInputs(source, transport).publish(listOf("model", "other"))
        val model = inventory.single { it.file.path == "model" }
        val case = BenchCase("fixture", inputs = listOf(BenchInput("model", BenchInputRoot.CORPUS, "model", sha)))
        val cold = testDir("concurrent-corpus-cold")
        for (root in listOf(source, cold)) {
            val shared = SharedInputs(root, transport)
            shared.acquire(listOf(model)).use { first ->
                val file = first.directory.resolve("model")
                val modified = FileTime.fromMillis(0)
                Files.setLastModifiedTime(file, modified)
                val changed = Files.getAttribute(file, "unix:ctime")
                var reads = 0
                val digests = BenchInputDigests(hash = { path, check ->
                    hashFile(path, check).also {
                        if (++reads == 1) shared.acquire(inventory, required = listOf("model")).use { second ->
                            assertTrue(Files.isSameFile(file, second.directory.resolve("model")))
                            assertNotEquals(changed, Files.getAttribute(file, "unix:ctime"))
                            assertEquals(root == cold, modified != Files.getLastModifiedTime(file))
                        }
                    }
                })
                BenchRuns.validateInputs(case, source, first.directory, digests, sharedCorpus = true)
                assertEquals(2, reads)
            }
        }
    }

    @Test fun `publication retries only a failed presence check and preserves the verified inventory`() {
        val root = testDir("retry-input-presence")
        try {
            val failing = ExecutionStore.digest("reset")
            val healthy = ExecutionStore.digest("healthy")
            val calls = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
            val transport = object : InputTransport {
                override fun stored(key: String, sha: String): Long {
                    val attempt = calls.computeIfAbsent(sha) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
                    if (sha == failing && attempt < 3) throw java.io.EOFException("connection reset")
                    return 7
                }
                override fun matches(key: String, file: InputFile, md5: String) = error("unexpected local lookup")
                override fun put(key: String, source: Path, sha: String) = error("stored bytes must not be uploaded")
                override fun get(key: String, destination: Path, maxBytes: Long) = error("publication must not fetch bytes")
            }
            val declared = mapOf("a" to failing, "b" to healthy)
            val result = SharedInputs(root, transport, requests = InputRequestRetry {}).publish(declared.keys.toList(), declared = declared)
            assertEquals(declared.map { (path, sha) -> SharedInput(InputFile(path, sha, 7), "input-blobs/$sha") }, result)
            assertEquals(3, calls.getValue(failing).get())
            assertEquals(1, calls.getValue(healthy).get())
        } finally { deleteTree(root) }
    }

    @Test fun `publication overlaps at most eight distinct presence checks and preserves canonical inventories`() {
        val root = testDir("parallel-input-presence")
        try {
            val active = java.util.concurrent.atomic.AtomicInteger()
            val peak = java.util.concurrent.atomic.AtomicInteger()
            val calls = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
            val together = java.util.concurrent.CountDownLatch(2)
            val transport = object : InputTransport {
                override fun stored(key: String, sha: String): Long {
                    calls.computeIfAbsent(sha) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
                    val live = active.incrementAndGet(); peak.accumulateAndGet(live) { previous, current -> maxOf(previous, current) }
                    try {
                        together.countDown(); check(together.await(2, java.util.concurrent.TimeUnit.SECONDS))
                        return 7
                    } finally { active.decrementAndGet() }
                }
                override fun matches(key: String, file: InputFile, md5: String) = error("unexpected local lookup")
                override fun put(key: String, source: Path, sha: String) = error("stored bytes must not be uploaded")
                override fun get(key: String, destination: Path, maxBytes: Long) = error("publication must not fetch bytes")
            }
            val declared = (0..19).associate { "collection/$it" to ExecutionStore.digest("input-$it") } +
                ("collection/alias" to ExecutionStore.digest("input-0"))
            val result = SharedInputs(root, transport).publish(declared.keys.toList(), declared = declared)
            assertEquals(declared.toSortedMap().map { (path, sha) -> SharedInput(InputFile(path, sha, 7), "input-blobs/$sha") }, result)
            assertTrue(peak.get() in 2..8)
            assertEquals(20, calls.size); assertTrue(calls.values.all { it.get() == 1 })
            assertEquals(0, active.get())
        } finally { deleteTree(root) }
    }

    @Test fun `cancelled publication interrupts pending presence checks without uploading bytes`() {
        val root = testDir("cancel-input-presence")
        try {
            val cancelled = java.util.concurrent.atomic.AtomicBoolean()
            val entered = java.util.concurrent.CountDownLatch(2)
            val stopped = java.util.concurrent.CountDownLatch(2)
            val transport = object : InputTransport {
                override fun stored(key: String, sha: String): Long? {
                    try {
                        entered.countDown(); check(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)); cancelled.set(true)
                        java.util.concurrent.CountDownLatch(1).await(); error("request unexpectedly returned")
                    } finally { stopped.countDown() }
                }
                override fun matches(key: String, file: InputFile, md5: String) = error("unexpected local lookup")
                override fun put(key: String, source: Path, sha: String) = error("cancelled publication uploaded bytes")
                override fun get(key: String, destination: Path, maxBytes: Long) = error("unexpected download")
            }
            val declared = mapOf("a" to ExecutionStore.digest("a"), "b" to ExecutionStore.digest("b"))
            assertFailsWith<java.util.concurrent.CancellationException> {
                SharedInputs(root, transport).publish(declared.keys.toList(), {
                    if (cancelled.get()) throw java.util.concurrent.CancellationException("lease lost")
                }, declared)
            }
            assertTrue(stopped.await(2, java.util.concurrent.TimeUnit.SECONDS))
        } finally { deleteTree(root) }
    }

    @Test fun `evicted local inputs can be restored from the immutable remote inventory`() {
        val root = testDir("evicted-inputs")
        val transport = Transport()
        val sha = ExecutionStore.digest("model"); val key = "input-blobs/$sha"
        transport.objects[key] = "model".toByteArray()
        val inputs = listOf(SharedInput(InputFile("model", sha, 5), key))
        val cache = SharedInputs(root, transport, maxBytes = 0)
        cache.acquire(inputs).use { lease ->
            SharedInputCache(root.resolve(".lab-inputs"), maxBytes = 0).maintain(force = true)
            assertEquals("model", Files.readString(lease.directory.resolve("model")))
        }
        SharedInputCache(root.resolve(".lab-inputs"), maxBytes = 0).maintain(force = true)
        cache.acquire(inputs).use { lease -> assertEquals("model", Files.readString(lease.directory.resolve("model"))) }
        assertEquals(listOf(key, key), transport.gets)
        assertEquals(emptyList(), transport.puts)
    }

    @Test fun `a transient download failure is retried before the input is given up`() {
        val root = testDir("retried-input")
        val sha = ExecutionStore.digest("model"); val key = "input-blobs/$sha"
        var gets = 0
        val diagnostics = mutableListOf<String>()
        val transport = object : InputTransport by Transport() {
            override fun get(key: String, destination: Path, maxBytes: Long) {
                gets++
                if (gets == 1) { Files.writeString(destination, "par"); throw java.io.IOException("shared input download HTTP 503") }
                Files.writeString(destination, "model")
            }
        }
        SharedInputs(root, transport, requests = InputRequestRetry(log = { diagnostics.add(it) }, sleep = {}))
            .acquire(listOf(SharedInput(InputFile("model", sha, 5), key))).use { lease ->
            assertEquals("model", Files.readString(lease.directory.resolve("model")))
        }
        assertEquals(2, gets)
        assertEquals(listOf("shared input retry: stage=download attempt=1 failure=IOException"), diagnostics)
    }

    private class Transport : InputTransport {
        val objects = mutableMapOf<String, ByteArray>()
        val gets = mutableListOf<String>()
        val puts = mutableListOf<String>()
        override fun matches(key: String, file: InputFile, md5: String) = objects[key]?.let {
            it.size.toLong() == file.bytes && sha256Hex(it) == file.sha256
        } ?: false
        override fun stored(key: String, sha: String) = objects[key]?.takeIf {
            sha256Hex(it) == sha
        }?.size?.toLong()
        override fun put(key: String, source: Path, sha: String) { puts += key; objects[key] = Files.readAllBytes(source) }
        override fun get(key: String, destination: Path, maxBytes: Long) {
            gets += key
            val bytes = objects.getValue(key)
            check(bytes.size <= maxBytes)
            Files.write(destination, bytes)
        }
    }

    @Test fun `declared inputs already stored by content hash publish without local bytes`() {
        val root = testDir("declared-inputs")
        val transport = Transport()
        val sha = ExecutionStore.digest("model"); val key = "input-blobs/$sha"
        transport.objects[key] = "model".toByteArray()
        val path = "collection/model.cnf.zst"
        val published = SharedInputs(root, transport).publish(listOf(path), declared = mapOf(path to sha))
        assertEquals(listOf(SharedInput(InputFile(path, sha, 5), key, "identity", sha, 5)), published)
        assertFalse(Files.exists(root.resolve(path)), "publication must not materialize a stored input")
        assertEquals(emptyList(), transport.puts)
        assertEquals(emptyList(), transport.gets)
        SharedInputs(testDir("declared-fetch"), transport).acquire(published).use { lease ->
            assertEquals("model", Files.readString(lease.directory.resolve(path)))
        }
    }

    @Test fun `a local file supplies earlier and later declared aliases in one publication`() {
        val root = testDir("declared-aliases")
        val transport = Transport()
        Files.writeString(root.resolve("local"), "model")
        val sha = ExecutionStore.digest("model")
        val paths = listOf("first", "local", "second")
        val published = SharedInputs(root, transport).publish(paths, declared = paths.associateWith { sha })
        assertEquals(paths.map { SharedInput(InputFile(it, sha, 5), "input-blobs/$sha") }, published)
        assertEquals(listOf("input-blobs/$sha"), transport.puts)
        assertTrue(transport.gets.isEmpty())
    }

    @Test fun `unstored declared inputs upload verified local bytes or name every missing path`() {
        val root = testDir("declared-local")
        val transport = Transport()
        Files.createDirectories(root.resolve("collection"))
        Files.writeString(root.resolve("collection/local"), "local")
        val sha = ExecutionStore.digest("local")
        val inputs = SharedInputs(root, transport)
        val missing = assertFailsWith<SharedInputs.MissingInputs> {
            inputs.publish(listOf("collection/local", "collection/absent"),
                declared = mapOf("collection/local" to sha, "collection/absent" to ExecutionStore.digest("absent")))
        }
        assertEquals(listOf("collection/absent"), missing.paths)
        assertEquals(listOf("input-blobs/$sha"), transport.puts)
        assertEquals(listOf(SharedInput(InputFile("collection/local", sha, 5), "input-blobs/$sha", "identity", sha, 5)),
            inputs.publish(listOf("collection/local"), declared = mapOf("collection/local" to sha)))
        assertEquals(1, transport.puts.size, "a stored declared input is not uploaded again")
        Files.writeString(root.resolve("collection/changed"), "changed")
        val mismatch = assertFailsWith<SharedInputs.DeclaredInputMismatch> {
            inputs.publish(listOf("collection/changed"), declared = mapOf("collection/changed" to ExecutionStore.digest("other")))
        }
        // Job diagnostics name both bindings: what the plan declared and what this node held.
        assertEquals("declared input checksum mismatch: collection/changed (declared ${ExecutionStore.digest("other")}, " +
            "local ${ExecutionStore.digest("changed")}, 7 bytes)", mismatch.message)
        assertEquals(listOf("input-blobs/$sha"), transport.puts, "mismatched bytes must never be uploaded")
    }

    @Test fun `planning transfers no bytes and checking fetches only the case inputs`() {
        val transport = Transport()
        val inputs = listOf("first", "second").map { name ->
            val sha = ExecutionStore.digest(name); val key = "input-blobs/$sha"
            transport.objects[key] = name.toByteArray()
            SharedInput(InputFile("collection/$name", sha, name.length.toLong()), key)
        }
        val cache = SharedInputs(testDir("planned-inputs"), transport)
        val planned = cache.view(inputs)
        assertEquals(emptyList(), transport.gets)
        assertEquals(planned, cache.resolve(inputs, required = listOf("collection/first")))
        assertEquals(listOf(inputs.first().key), transport.gets)
        assertFalse(Files.exists(planned.resolve("collection/second")))
    }

    @Test fun `iterations acquire only their model data and include directories`() {
        val inputs = listOf("suite/model", "suite/data", "suite/includes/library", "unrelated/model").map { path ->
            SharedInput(InputFile(path, ExecutionStore.digest(path), path.length.toLong()), "input-blobs/${ExecutionStore.digest(path)}")
        }
        val transport = Transport()
        // An unrelated input is deliberately unavailable: preparing this iteration must never fetch it.
        for (input in inputs.dropLast(1)) transport.objects[input.key] = input.file.path.toByteArray()
        val problem = Problem("fixture", "case", model = "lab-corpus/suite/model", data = "lab-corpus/suite/data",
            includeDirs = listOf("lab-corpus/suite/includes", "lab-source/other/includes"))
        val paths = iterationInputPaths(listOf(WorkCase(0, 0, problem, 1, 0, 5), WorkCase(1, 1, problem, 1, 0, 5)))
        assertEquals(listOf("suite/model", "suite/data", "suite/includes"), paths)
        SharedInputs(testDir("iteration-inputs"), transport).acquire(inputs, required = paths).use { lease ->
            for (input in inputs.dropLast(1)) assertEquals(input.file.path, Files.readString(lease.directory.resolve(input.file.path)))
            assertFalse(Files.exists(lease.directory.resolve(inputs.last().file.path)))
        }
        assertEquals(inputs.dropLast(1).map { it.key }, transport.gets)
        assertEquals(listOf(""), iterationInputPaths(listOf(WorkCase(0, 0, problem.copy(includeDirs = listOf("lab-corpus/")), 1, 0, 5))).takeLast(1))
    }

    @Test fun `iteration inputs include arbitrary corpus roles from a bench plan`() {
        val bench = BenchCase("fixture", inputs = listOf(
            BenchInput("weights.bin", BenchInputRoot.CORPUS, role = "weights"),
            BenchInput("source.conf", BenchInputRoot.SOURCE, role = "settings")))
        val problem = BenchRuns.problem(bench)
        assertEquals(listOf("weights.bin"), iterationInputPaths(listOf(WorkCase(0, 0, problem, 1, 0, 5))))
    }

    @Test fun `existing regional objects and native files are reused without uploading or copying data`() {
        val root = testDir("shared-inputs")
        val model = root.resolve("collection/model.opb"); Files.createDirectories(model.parent); Files.writeString(model, "model")
        val transport = Transport().also { it.objects["corpus/collection/model.opb"] = "model".toByteArray() }
        val cache = SharedInputs(root, transport)
        val inputs = cache.publish(listOf("collection/model.opb"))
        val first = cache.resolve(inputs)
        val second = cache.resolve(inputs)
        assertEquals("corpus/collection/model.opb", inputs.single().key)
        assertEquals(first, second)
        assertTrue(Files.isSameFile(model, first.resolve("collection/model.opb")))
        assertEquals(emptyList(), transport.gets)
        assertEquals(emptyList(), transport.puts)
    }

    @Test fun `a cold replacement node downloads each needed file once and reuses it across views`() {
        val transport = Transport()
        val sha = ExecutionStore.digest("model"); val key = "input-blobs/$sha"
        transport.objects[key] = "model".toByteArray()
        val input = SharedInput(InputFile("collection/model.opb", sha, 5), key)
        val cache = SharedInputs(testDir("cold-inputs"), transport)
        val first = cache.resolve(listOf(input))
        assertEquals(first, cache.resolve(listOf(input)))
        assertEquals("model", Files.readString(first.resolve(input.file.path)))
        assertEquals(listOf(key), transport.gets)
        assertEquals(emptyList(), transport.puts)
    }

    @Test fun `a newly fetched input is published once under its content hash`() {
        val root = testDir("new-inputs")
        Files.writeString(root.resolve("model"), "new")
        val transport = Transport(); val cache = SharedInputs(root, transport)
        val first = cache.publish(listOf("model"))
        assertEquals(first, cache.publish(listOf("model")))
        assertEquals("input-blobs/${ExecutionStore.digest("new")}", first.single().key)
        assertEquals(listOf(first.single().key), transport.puts)
    }

    @Test fun `an existing compressed object is reused and decoded once by a replacement node`() {
        val root = testDir("packed-inputs"); val plain = root.resolve("model.opb")
        Files.writeString(plain, "model")
        val packed = root.resolve("model.opb.zst")
        com.github.luben.zstd.ZstdOutputStreamNoFinalizer(Files.newOutputStream(packed)).use { it.write("model".toByteArray()) }
        val transport = Transport().also { it.objects["corpus/model.opb.zst"] = Files.readAllBytes(packed) }
        val input = SharedInputs(root, transport).publish(listOf("model.opb")).single()
        assertEquals("zstd", input.encoding)
        assertEquals("corpus/model.opb.zst", input.key)
        assertEquals(emptyList(), transport.puts)
        val nativeRoot = testDir("native-packed-inputs")
        Files.write(nativeRoot.resolve("model.opb.zst"), Files.readAllBytes(packed))
        val nativeView = SharedInputs(nativeRoot, transport).resolve(listOf(input))
        assertEquals("model", Files.readString(nativeView.resolve("model.opb")))
        assertTrue(Files.isSameFile(nativeRoot.resolve("model.opb"), nativeView.resolve("model.opb")))
        assertEquals(emptyList(), transport.gets)
        val replacement = SharedInputs(testDir("replacement-inputs"), transport)
        val view = replacement.resolve(listOf(input))
        assertEquals("model", Files.readString(view.resolve("model.opb")))
        assertEquals(view, replacement.resolve(listOf(input)))
        assertEquals(listOf(input.key), transport.gets)
    }

    @Test fun `corrupt remote bytes are never exposed to a job`() {
        val root = testDir("corrupt-inputs"); val transport = Transport()
        val sha = ExecutionStore.digest("model"); val key = "input-blobs/$sha"
        transport.objects[key] = "wrong".toByteArray()
        assertFailsWith<IllegalStateException> { SharedInputs(root, transport).resolve(listOf(SharedInput(InputFile("model", sha, 5), key))) }
        assertFalse(Files.exists(root.resolve(".lab-inputs/blobs/$sha")))
    }

    @Test fun `different input versions keep independent immutable views`() {
        val root = testDir("versioned-inputs"); val transport = Transport()
        fun input(text: String): SharedInput {
            val sha = ExecutionStore.digest(text); val key = "input-blobs/$sha"
            transport.objects[key] = text.toByteArray()
            return SharedInput(InputFile("collection/model", sha, text.length.toLong()), key)
        }
        val cache = SharedInputs(root, transport)
        val old = cache.resolve(listOf(input("old"))); val newer = cache.resolve(listOf(input("new")))
        assertEquals("old", Files.readString(old.resolve("collection/model")))
        assertEquals("new", Files.readString(newer.resolve("collection/model")))
        assertNotEquals(old, newer)
    }

    @Test fun `input aliases cannot publish files outside the configured cache`() {
        val root = testDir("confined-inputs")
        val outside = testFile("outside-input", ".txt"); Files.writeString(outside, "private")
        Files.createSymbolicLink(root.resolve("link"), outside)
        assertFailsWith<IllegalArgumentException> { SharedInputs(root, Transport()).publish(listOf("link")) }
    }

    @Test fun `an incomplete native collection recovers only missing accepted source bytes`() {
        val root = testDir("restore-native-corpus")
        val collection = Files.createDirectory(root.resolve("mini"))
        val modelPath = Files.writeString(collection.resolve("model.mzn"), "accepted model")
        val model = InputFile("mini/model.mzn", hashFile(modelPath), Files.size(modelPath))
        val data = InputFile("mini/sets/data.dzn", ExecutionStore.digest("accepted data"), 13)
        val packed = com.github.luben.zstd.Zstd.compress("accepted data".toByteArray())
        val dataObject = SharedInput(data, "corpus/mini/sets/data.dzn.zst", "zstd", sha256Hex(packed), packed.size.toLong())
        val other = SharedInput(data.copy(path = "other/data.dzn"), "input-blobs/${data.sha256}")
        val accepted = listOf(SharedInput(model, "input-blobs/${model.sha256}"), dataObject, other)
        val transport = Transport().apply { objects[dataObject.key] = packed }
        val sharing = SharedInputs(root, transport)
        val abandoned = Files.createDirectories(root.resolve(".lab-corpus-restore/mini"))
        Files.writeString(abandoned.resolve(".restore-abandoned.partial"), "interrupted download")
        val otherStage = Files.createDirectory(abandoned.resolveSibling("other"))
        val otherPartial = Files.writeString(otherStage.resolve(".restore-live.partial"), "other collection")

        assertEquals(
            listOf(RestoredCorpusFile(model.path, model.sha256, model.bytes, false),
                RestoredCorpusFile(data.path, data.sha256, data.bytes, true)),
            sharing.restoreCollection("mini", accepted, 0)
        )
        assertEquals("accepted model", Files.readString(modelPath))
        assertEquals("accepted data", Files.readString(root.resolve(data.path)))
        assertTrue(sharing.restoreCollection("mini", accepted, 0).none { it.restored })
        assertEquals(listOf(dataObject.key), transport.gets)
        assertEquals(emptyList(), transport.puts)
        assertFalse(Files.exists(abandoned))
        assertTrue(Files.exists(otherPartial))
        assertFalse(Files.exists(root.resolve("other")))
    }

    @Test fun `a chunked response cannot write more than its accepted stored size`() {
        val destination = testFile("oversized-input", ".partial")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/input") { exchange ->
            exchange.use {
                it.sendResponseHeaders(200, 0)
                it.responseBody.write(ByteArray(16))
            }
        }
        server.start()
        try {
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.address.port}/input"))
                .timeout(Duration.ofSeconds(5)).GET().build()
            HttpClient.newHttpClient().use { client ->
                val failure = assertFailsWith<IOException> { client.send(request, storedInputBody(destination, 4)) }
                assertContains(failure.message.orEmpty(), "body exceeds capacity")
            }
            assertTrue(Files.size(destination) <= 4L)
        } finally {
            server.stop(0)
        }
    }

    @Test fun `native collection repair diagnoses corrupted stored and decoded data before publication`() {
        val root = testDir("restore-corrupt-native-data")
        val collection = Files.createDirectory(root.resolve("mini"))
        val data = InputFile("mini/data.dzn", ExecutionStore.digest("expected"), 8)
        val key = "corpus/mini/data.dzn.zst"
        val packed = com.github.luben.zstd.Zstd.compress("wrong".toByteArray())
        val transport = Transport().apply { objects[key] = packed }
        val sharing = SharedInputs(root, transport)
        val input = SharedInput(data, key, "zstd", sha256Hex(packed), packed.size.toLong())
        val storedMismatch = assertFailsWith<IllegalStateException> {
            sharing.restoreCollection("mini", listOf(input.copy(storedSha256 = data.sha256)), 0)
        }
        assertContains(storedMismatch.message.orEmpty(), "stored input checksum mismatch")
        val decodedMismatch = assertFailsWith<IllegalStateException> { sharing.restoreCollection("mini", listOf(input), 0) }
        assertContains(decodedMismatch.message.orEmpty(), "decoded input checksum or size mismatch")
        assertContains(decodedMismatch.message.orEmpty(), data.path)
        assertContains(decodedMismatch.message.orEmpty(), data.sha256)
        assertEquals(0L, Files.list(collection).use { it.count() })
    }

    @Test fun `native collection repair respects existing contents and the admission floor`() {
        val root = testDir("restore-conflicting-native-data")
        val collection = Files.createDirectory(root.resolve("mini"))
        val model = Files.writeString(collection.resolve("model.mzn"), "local conflict")
        val expected = InputFile("mini/model.mzn", ExecutionStore.digest("expected"), 8)
        val missing = expected.copy(path = "mini/data.dzn")
        val transport = Transport()
        val sharing = SharedInputs(root, transport)
        val modelInput = SharedInput(expected, "input-blobs/${expected.sha256}")
        val dataInput = modelInput.copy(file = missing)

        val conflict = assertFailsWith<IllegalStateException> {
            sharing.restoreCollection("mini", listOf(dataInput, modelInput), 0)
        }
        assertContains(conflict.message.orEmpty(), expected.path)
        assertEquals("local conflict", Files.readString(model))
        val floor = assertFailsWith<IllegalStateException> { sharing.restoreCollection("mini", listOf(dataInput), Long.MAX_VALUE) }
        assertContains(floor.message.orEmpty(), "insufficient space above the admission floor")
        assertFalse(Files.exists(root.resolve(missing.path)))
        assertEquals(emptyList(), transport.gets)
    }

    @Test fun `signed reads request session signatures for HEAD and GET only when enabled`() {
        val sha = "a".repeat(64)
        val seen = mutableListOf<InputSignature>()
        val probe = IllegalStateException("stop before network")
        val signedTransport = HttpInputTransport(URI("https://bucket.example"), publishSignature = {
            seen += it
            throw probe
        }, signedReads = true)
        assertSame(probe, assertFailsWith<IllegalStateException> { signedTransport.stored("input-blobs/$sha", sha) })
        assertSame(probe, assertFailsWith<IllegalStateException> { signedTransport.get("corpus/a.mzn", testFile("signed-get", ".tmp")) })
        assertEquals(listOf(InputSignature("HEAD", "input-blobs/$sha"), InputSignature("GET", "corpus/a.mzn")), seen)

        seen.clear()
        val envSigned = SharedInputs.environment(
            mapOf("LAB_SHARED_INPUT_ROOT" to testDir("env-signed-reads").toString(),
                "LAB_SHARED_INPUT_URL" to "https://bucket.example",
                "LAB_SHARED_INPUT_SIGNED_READS" to "true"),
            publishSignature = { seen += it; throw probe },
        )!!
        assertSame(probe, assertFailsWith<IllegalStateException> {
            envSigned.publish(listOf("m.mzn"), declared = mapOf("m.mzn" to sha))
        })
        assertEquals(listOf(InputSignature("HEAD", "input-blobs/$sha")), seen)

        seen.clear()
        val buildSigned = BuildArchives.worker(
            mapOf("LAB_SHARED_INPUT_URL" to "https://bucket.example", "LAB_SHARED_INPUT_SIGNED_READS" to "true"),
            publishSignature = { seen += it; throw probe },
        )!!
        assertSame(probe, assertFailsWith<IllegalStateException> { buildSigned.size(sha) })
        assertEquals(listOf(InputSignature("HEAD", "build-blobs/$sha")), seen)
    }

    @Test fun `local directory publication overlaps metadata checks skips declared files and deduplicates uploads`() {
        val root = testDir("parallel-local-publish")
        try {
            val dir = Files.createDirectories(root.resolve("mzn-dir"))
            val declaredContent = "already-declared"
            val declaredSha = ExecutionStore.digest(declaredContent)
            Files.writeString(dir.resolve("model.mzn"), declaredContent)
            for (i in 0 until 12) Files.writeString(dir.resolve("inc-$i.mzn"), "inc-$i")
            Files.writeString(dir.resolve("dup-a.mzn"), "shared-bytes")
            Files.writeString(dir.resolve("dup-b.mzn"), "shared-bytes")

            val active = java.util.concurrent.atomic.AtomicInteger()
            val peak = java.util.concurrent.atomic.AtomicInteger()
            val together = java.util.concurrent.CountDownLatch(2)
            val checkedKeys = java.util.concurrent.CopyOnWriteArrayList<String>()
            val uploadedKeys = java.util.concurrent.CopyOnWriteArrayList<String>()
            val transport = object : InputTransport {
                override fun stored(key: String, sha: String): Long? =
                    if (sha == declaredSha) declaredContent.length.toLong() else null
                override fun matches(key: String, file: InputFile, md5: String): Boolean {
                    checkedKeys += key
                    val live = active.incrementAndGet()
                    peak.accumulateAndGet(live) { prev, cur -> maxOf(prev, cur) }
                    try {
                        together.countDown()
                        together.await(2, java.util.concurrent.TimeUnit.SECONDS)
                        return file.path.endsWith("inc-0.mzn")
                    } finally { active.decrementAndGet() }
                }
                override fun put(key: String, source: Path, sha: String) { uploadedKeys += key }
                override fun get(key: String, destination: Path, maxBytes: Long) = error("unexpected get")
            }

            val result = SharedInputs(root, transport).publish(
                listOf("mzn-dir/model.mzn", "mzn-dir"),
                declared = mapOf("mzn-dir/model.mzn" to declaredSha),
            )
            assertEquals(15, result.size)
            assertEquals(result.map { it.file.path }.sorted(), result.map { it.file.path })
            assertTrue(peak.get() in 2..8, "expected 2..8 concurrent metadata checks, saw ${peak.get()}")
            assertFalse("input-blobs/$declaredSha" in checkedKeys, "declared file inside directory must skip local metadata checks")
            val dupSha = ExecutionStore.digest("shared-bytes")
            assertEquals(1, uploadedKeys.count { it == "input-blobs/$dupSha" }, "identical local blobs must upload only once")
            assertEquals(0, active.get())
        } finally { deleteTree(root) }
    }
}
