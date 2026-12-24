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

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.*

class WorkerTransferTest {
    /** A worker of session `session` that reaches [server] and signs as [identity], kept under [root]. */
    private fun worker(server: HttpServer, root: Path, token: String = "token", identity: String = "fixture") = WorkerSession(
        URI.create("http://127.0.0.1:${server.address.port}"), "session", token, "allocation",
        root.resolve("identity").also { Files.writeString(it, identity) }, "release", root, root.resolve("unused.sock"), "unused")

    @Test fun `a held preparation commit cannot retry after its own allowance ends`() {
        val root = testDir("worker-held-preparation")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val remaining = java.util.concurrent.atomic.AtomicLong(30_000)
        val calls = AtomicInteger()
        server.createContext("/worker/v1/sessions/session/commit") { exchange ->
            try {
                exchange.requestBody.readAllBytes()
                calls.incrementAndGet()
                remaining.set(0)
                exchange.responseHeaders.set(STORAGE_HELD_HEADER, "true")
                exchange.sendResponseHeaders(503, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            val result = IterationResult(emptyList(), preparation = PreparationResult(emptyList(), emptyList()))
            assertFailsWith<WorkerStorageHeld> { worker(server, root).commitResult(owner, result, emptyMap(), remaining::get) }
            assertEquals(1, calls.get())
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `packed data batches also split at the byte limit without buffering their payloads`() {
        val root = testDir("worker-byte-batches")
        val files = (0 until 17).associate { index -> "cases/$index/capture" to root.resolve("capture-$index").also {
            Files.write(it, ByteArray(4 * 1024 * 1024).apply { this[0] = index.toByte() })
        } }
        val counts = mutableListOf<Int>(); val sizes = mutableListOf<Long>(); var committed = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/uploads-packed") { exchange ->
            try {
                val body = WorkerPackedArtifacts.read(exchange.requestBody)
                counts += body.blobs.size; sizes += body.blobs.sumOf { it.bytes }
                for (blob in body.blobs) {
                    val digest = java.security.MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(64 * 1024); var left = blob.bytes
                    while (left > 0) {
                        val n = exchange.requestBody.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        check(n > 0); digest.update(buffer, 0, n); left -= n
                    }
                    assertEquals(blob.sha, digest.digest().hex())
                }
                assertEquals(-1, exchange.requestBody.read()); exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.createContext("/worker/v1/sessions/session/commit") { exchange ->
            val body = Json.decodeFromString<WorkerCommit>(String(exchange.requestBody.readAllBytes()))
            assertEquals(files.keys, body.result.artifacts.keys); assertEquals(2, counts.size)
            committed = true; exchange.sendResponseHeaders(204, -1); exchange.close()
        }
        server.start()
        try {
            val worker = worker(server, root)
            assertEquals("packed-batches", worker.commitResult(AttemptOwner("session", "allocation", "iteration", 1, "attempt-token"),
                IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), files))
            assertEquals(listOf(16, 1), counts); assertEquals(listOf(PACKED_BYTES.toLong(), 4L * 1024 * 1024), sizes); assertTrue(committed)
        } finally { server.stop(0); deleteTree(root) }
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `many artifact aliases still use one bounded acceptance request`(large: Boolean) {
        val root = testDir("worker-aliases")
        val file = root.resolve("capture").also { Files.write(it, ByteArray(if (large) 2 * 1024 * 1024 else 32) { 7 }) }
        val files = (0 until 200).associate { "cases/$it/capture" to file }
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/" + if (large) "commit-packed" else "commit-inline") { exchange ->
            try {
                val result = if (large) {
                    val body = WorkerPackedCommit.read(exchange.requestBody)
                    assertEquals(1, body.blobs.size)
                    assertContentEquals(Files.readAllBytes(file), exchange.requestBody.readAllBytes())
                    body.result
                } else {
                    val body = Json.decodeFromString<WorkerInlineCommit>(String(exchange.requestBody.readAllBytes()))
                    assertEquals(1, body.decoded().size); body.result
                }
                assertEquals(files.keys, result.artifacts.keys)
                assertEquals(setOf(hashFile(file)), result.artifacts.values.toSet())
                calls.incrementAndGet(); exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            assertEquals(if (large) "packed" else "inline", worker.commitResult(AttemptOwner("session", "allocation", "iteration", 1, "attempt-token"),
                IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), files))
            assertEquals(1, calls.get())
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `many distinct outputs stream bounded retryable batches before one complete acceptance`() {
        val root = testDir("worker-batches")
        val distinct = (0 until 257).associate { index -> "cases/$index/capture" to root.resolve("capture-$index").also { Files.writeString(it, "capture-$index") } }
        val files = distinct + (0 until 100).associate { "aliases/$it" to distinct.values.first() }
        val uploaded = mutableMapOf<String, ByteArray>(); val counts = mutableListOf<Int>(); var commits = 0
        val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/uploads-packed") { exchange ->
            try {
                val body = WorkerPackedArtifacts.read(exchange.requestBody); assertEquals(owner, body.owner)
                counts += body.blobs.size
                for (blob in body.blobs) {
                    val bytes = exchange.requestBody.readNBytes(blob.bytes.toInt())
                    assertEquals(blob.sha, sha256Hex(bytes))
                    uploaded[blob.sha] = bytes
                }
                assertEquals(-1, exchange.requestBody.read())
                exchange.sendResponseHeaders(if (counts.size == 1) 503 else 204, -1)
            } finally { exchange.close() }
        }
        server.createContext("/worker/v1/sessions/session/commit") { exchange ->
            try {
                val body = Json.decodeFromString<WorkerCommit>(String(exchange.requestBody.readAllBytes()))
                assertEquals(owner, body.owner); assertEquals(files.keys, body.result.artifacts.keys)
                assertEquals(257, uploaded.size)
                for ((name, sha) in body.result.artifacts) assertContentEquals(Files.readAllBytes(files.getValue(name)), uploaded.getValue(sha))
                assertEquals(listOf(ExecutionCaseResult(0, 0, 1, 2)), body.result.cases)
                commits++; exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            assertEquals("packed-batches", worker.commitResult(owner, IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), files))
            assertEquals(listOf(128, 128, 128, 1), counts); assertEquals(1, commits)
        } finally { server.stop(0); deleteTree(root) }
    }

    @ParameterizedTest @ValueSource(ints = [404, 405])
    fun `older coordinators fall back once per distinct blob and retain all aliases`(unsupported: Int) {
        val root = testDir("worker-batch-fallback")
        val distinct = (0 until 129).associate { index -> "cases/$index/capture" to root.resolve("capture-$index").also { Files.writeString(it, "capture-$index") } }
        val files = distinct + (0 until 100).associate { "aliases/$it" to distinct.values.first() }
        val batchCalls = AtomicInteger(); val offsets = AtomicInteger(); val commits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/uploads-packed") { exchange ->
            exchange.requestBody.readAllBytes(); batchCalls.incrementAndGet(); exchange.sendResponseHeaders(unsupported, -1); exchange.close()
        }
        val sizes = distinct.values.associate { hashFile(it) to Files.size(it) }
        server.createContext("/worker/v1/sessions/session/uploads/") { exchange ->
            try {
                assertEquals("GET", exchange.requestMethod); offsets.incrementAndGet()
                val sha = exchange.requestURI.path.substringAfterLast('/')
                val reply = """{"offset":${sizes.getValue(sha)}}""".toByteArray()
                exchange.sendResponseHeaders(200, reply.size.toLong()); exchange.responseBody.write(reply)
            } finally { exchange.close() }
        }
        server.createContext("/worker/v1/sessions/session/commit") { exchange ->
            val body = Json.decodeFromString<WorkerCommit>(String(exchange.requestBody.readAllBytes()))
            assertEquals(files.keys, body.result.artifacts.keys)
            commits.incrementAndGet(); exchange.sendResponseHeaders(204, -1); exchange.close()
        }
        server.start()
        try {
            val worker = worker(server, root)
            assertEquals("resumable", worker.commitResult(AttemptOwner("session", "allocation", "iteration", 1, "attempt-token"),
                IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), files))
            assertEquals(1, batchCalls.get()); assertEquals(129, offsets.get()); assertEquals(1, commits.get())
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `request timeouts preserve the same completed row for idempotent publication`() {
        val root = testDir("worker-publication-timeout")
        val calls = AtomicInteger()
        val owners = mutableListOf<AttemptOwner>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit-inline") { exchange ->
            try {
                owners += Json.decodeFromString<WorkerInlineCommit>(String(exchange.requestBody.readAllBytes())).owner
                exchange.sendResponseHeaders(when (calls.incrementAndGet()) { 1 -> 408; 2 -> 503; else -> 204 }, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            assertEquals("inline", worker.commitResult(owner, IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), emptyMap()))
            assertEquals(listOf(owner, owner, owner), owners)
        } finally { server.stop(0); deleteTree(root) }
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `large records skip small inline requests with or without captures`(captures: Boolean) {
        val root = testDir("worker-large-record")
        val file = root.resolve("capture").also { Files.writeString(it, "small capture") }
        val record = "{\"assignment\":\"" + "λ".repeat(PACKED_HEADER_BYTES / 2 + 100) + "\"}"
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit-inline") { exchange ->
            exchange.sendResponseHeaders(400, -1); exchange.close()
        }
        server.createContext("/worker/v1/sessions/session/" + if (captures) "commit-packed-large" else "commit-large") { exchange ->
            try {
                val result = if (captures) {
                    val body = WorkerPackedCommit.read(exchange.requestBody, LARGE_RESULT_BYTES)
                    assertContentEquals(Files.readAllBytes(file), exchange.requestBody.readAllBytes())
                    body.result
                } else Json.decodeFromString<WorkerCommit>(String(exchange.requestBody.readAllBytes())).result
                assertEquals(record, result.cases.single().record)
                calls.incrementAndGet(); exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            assertEquals(if (captures) "packed" else "resumable", worker.commitResult(owner,
                IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2, record))), if (captures) mapOf("0.out" to file) else emptyMap()))
            assertEquals(1, calls.get())
            for (limit in listOf(PACKED_HEADER_BYTES, LARGE_RESULT_BYTES)) {
                val prefix = java.nio.ByteBuffer.allocate(4).putInt(limit + 1).array()
                assertFailsWith<IllegalArgumentException> { WorkerPackedCommit.read(prefix.inputStream(), limit) }
            }
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `cold input streams retry only the failed range and retain no download file`() {
        val root = testDir("worker-input-stream")
        val bytes = ByteArray(128 * 1024) { (it % 251).toByte() }
        val hash = sha256Hex(bytes)
        val offsets = mutableListOf<Int>(); var failed = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/inputs/$hash") { exchange ->
            try {
                val offset = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                offsets += offset
                if (offset > 0 && !failed) { failed = true; exchange.sendResponseHeaders(503, -1) }
                else {
                    val end = (offset + 32768).coerceAtMost(bytes.size)
                    exchange.responseHeaders.add("Content-Range", "bytes $offset-${end-1}/${bytes.size}")
                    exchange.sendResponseHeaders(206, (end-offset).toLong()); exchange.responseBody.write(bytes, offset, end-offset)
                }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            val bundle = WorkerBundle(hash, listOf(InputFile("code", hash, bytes.size.toLong())), "Eignex/example", "a".repeat(40), "linux", "amd64", "fixture")
            worker.download(bundle).use { input -> assertContentEquals(bytes, input.readAllBytes()); assertEquals(-1, input.read()) }
            assertEquals(listOf(0, 32768, 32768, 65536, 98304), offsets)
            assertFalse(Files.exists(root.resolve("downloads")))
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `large results use one raw streaming request and survive a brief coordinator outage`() {
        val root = testDir("worker-packed")
        val bytes = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
        val file = root.resolve("capture").also { Files.write(it, bytes) }
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit-packed") { exchange ->
            try {
                val packed = WorkerPackedCommit.read(exchange.requestBody)
                assertEquals(listOf(ResultBlob(hashFile(file), bytes.size.toLong())), packed.blobs)
                assertContentEquals(bytes, exchange.requestBody.readAllBytes())
                exchange.sendResponseHeaders(if (calls.incrementAndGet() <= 4) 503 else 204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            assertEquals("packed", worker.commitResult(owner, IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), mapOf("0.out" to file, "0.err" to file)))
            assertEquals(5, calls.get())
        } finally { server.stop(0) }
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `packed results are encoded only when that makes them smaller and retries resend the same bytes`(compressible: Boolean) {
        val root = testDir("worker-encoded-packed")
        val bytes = if (compressible) "c 1 2 3 4 5 6 7 8 9\n".repeat(100_000).toByteArray()
            else ByteArray(2 * 1024 * 1024).also { java.util.Random(7).nextBytes(it) }
        val file = root.resolve("capture").also { Files.write(it, bytes) }
        val encodings = mutableListOf<String?>(); val sizes = mutableListOf<Int>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit-packed") { exchange ->
            try {
                val encoding = exchange.requestHeaders.getFirst("Content-Encoding")
                val body = exchange.requestBody.readAllBytes()
                encodings += encoding; sizes += body.size
                val input = if (encoding == null) body.inputStream() else RequestEncoding.decoding(body.inputStream(), 2L * PACKED_BYTES)
                val packed = WorkerPackedCommit.read(input)
                assertEquals(listOf(ResultBlob(hashFile(file), bytes.size.toLong())), packed.blobs)
                assertContentEquals(bytes, input.readAllBytes())
                exchange.sendResponseHeaders(if (encodings.size == 1) 503 else 204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root).apply { encodeResults = true }
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            assertEquals("packed", worker.commitResult(owner, IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), mapOf("0.out" to file)))
            assertEquals(List(2) { if (compressible) RequestEncoding.ZSTD else null }, encodings)
            assertEquals(1, sizes.distinct().size)
            if (compressible) assertTrue(sizes.first() < bytes.size / 10) else assertTrue(sizes.first() > bytes.size)
            Files.list(root).use { files -> assertTrue(files.noneMatch { it.fileName.toString().startsWith(".request-") }) }
        } finally { server.stop(0); deleteTree(root) }
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `inline results are encoded only for a coordinator that decodes them`(encode: Boolean) {
        // This coordinator has no packed acceptance (404), which an encoding worker tries first.
        val root = testDir("worker-encoded-inline")
        val bytes = "c 1 2 3 4 5 6 7 8 9\n".repeat(20_000).toByteArray()
        val file = root.resolve("capture").also { Files.write(it, bytes) }
        val encodings = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit-inline") { exchange ->
            try {
                val encoding = exchange.requestHeaders.getFirst("Content-Encoding"); encodings += encoding
                val raw = exchange.requestBody.readAllBytes()
                val body = Json.decodeFromString<WorkerInlineCommit>(String(if (encoding == null) raw else RequestEncoding.decode(raw, PACKED_HEADER_BYTES)))
                assertContentEquals(bytes, body.decoded().getValue(hashFile(file)))
                exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root).apply { encodeResults = encode }
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            assertEquals("inline", worker.commitResult(owner, IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), mapOf("0.out" to file)))
            assertEquals(listOf(if (encode) RequestEncoding.ZSTD else null), encodings)
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `an encoding worker packs small results by name in one stream that matches a result against its embedded record`() {
        val root = testDir("worker-encoded-order")
        val random = java.util.Random(11)
        val record = "{\"buildProvenance\":\"" + (0 until 150_000).joinToString("") { "%02x".format(random.nextInt(256)) } + "\"}"
        val files = linkedMapOf(
            "cases/1/out/result.json" to "{\"details\":$record,\"case\":1}",
            "cases/0/out/report/p.json" to record,
            "cases/0/out/result.json" to "{\"details\":$record,\"case\":0}",
        ).mapValues { (name, text) -> root.resolve(name.replace('/', '-')).also { Files.writeString(it, text) } }
        val blobs = mutableListOf<List<ResultBlob>>(); val sizes = mutableListOf<Int>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit-packed") { exchange ->
            try {
                assertEquals(RequestEncoding.ZSTD, exchange.requestHeaders.getFirst("Content-Encoding"))
                val body = exchange.requestBody.readAllBytes(); sizes += body.size
                val input = RequestEncoding.decoding(body.inputStream(), 2L * PACKED_BYTES)
                val packed = WorkerPackedCommit.read(input); blobs += packed.blobs
                for (blob in packed.blobs) assertEquals(blob.sha, sha256Hex(input.readNBytes(blob.bytes.toInt())))
                assertEquals(-1, input.read()); exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root).apply { encodeResults = true }
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            assertEquals("packed", worker.commitResult(owner, IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), files))
            assertEquals(files.keys.sorted().map { hashFile(files.getValue(it)) }, blobs.single().map { it.sha })
            // The random record costs its own entropy once; its two embedded copies add almost nothing.
            assertTrue(sizes.single() < record.length * 3 / 4, "encoded ${sizes.single()} bytes")
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `a compacting worker sends each provenance once a session and leaves out result files its records hold`() {
        val root = testDir("worker-compact-records")
        val gets = AtomicInteger(); val kept = linkedMapOf<String, String>()
        val commits = mutableListOf<WorkerInlineCommit>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/provenances/") { exchange ->
            try {
                val sha = exchange.requestURI.path.substringAfterLast('/')
                if (exchange.requestMethod == "GET") {
                    gets.incrementAndGet(); exchange.sendResponseHeaders(if (sha in kept) 204 else 404, -1)
                } else {
                    assertNotNull(exchange.requestHeaders.getFirst("X-Lab-Attempt"))
                    kept[sha] = String(exchange.requestBody.readAllBytes()); exchange.sendResponseHeaders(204, -1)
                }
            } finally { exchange.close() }
        }
        server.createContext("/worker/v1/sessions/session/commit-inline") { exchange ->
            try {
                commits += Json.decodeFromString<WorkerInlineCommit>(String(exchange.requestBody.readAllBytes()))
                exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root).apply { compactRecords = true }
            val originals = mutableMapOf<String, String>()
            for (iteration in 0 until 2) {
                val directory = root.resolve("iteration-$iteration")
                val files = linkedMapOf<String, Path>(); val cases = mutableListOf<ExecutionCaseResult>()
                for (index in 0 until 2) {
                    val (record, file) = solverResult("case-$iteration-$index", iteration * 2 + index)
                    // The second case's adapter wrote a field its record does not keep: that file still goes.
                    val written = if (index == 1) file.replaceFirst("{", "{\"extra\":1,") else file
                    files["cases/$index/out/result.json"] = directory.resolve("cases/$index/out/result.json").also {
                        Files.createDirectories(it.parent); Files.writeString(it, written)
                    }
                    files["$index.out"] = directory.resolve("$index.out").also { Files.writeString(it, "stdout $iteration $index") }
                    cases += ExecutionCaseResult(index, 0, 1, 2, record); originals["$iteration:$index"] = record
                }
                val owner = AttemptOwner("session", "allocation", "iteration-$iteration", 1, "attempt-token")
                assertEquals("inline", worker.commitResult(owner, IterationResult(cases), files))
            }
            val sha = sha256Hex(Json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), buildProvenance()))
            assertEquals(listOf(sha), kept.keys.toList(), "one provenance, sent once")
            assertEquals(1, gets.get(), "the session remembers what its coordinator keeps")
            assertEquals(2, commits.size)
            for ((iteration, commit) in commits.withIndex()) {
                assertEquals(setOf("0.out", "1.out", "cases/1/out/result.json"), commit.result.artifacts.keys)
                for (case in commit.result.cases) {
                    val record = assertNotNull(case.record)
                    assertTrue(case.compactRecord); assertEquals(case.index == 0, case.derivedResult)
                    assertFalse("\"buildProvenance\"" in record); assertTrue(record.length < originals.getValue("$iteration:${case.index}").length / 3)
                    val inflated = RecordTransfer.inflate(record) { if (it == sha) Json.parseToJsonElement(kept.getValue(it)) else null }
                    assertEquals(Json.parseToJsonElement(originals.getValue("$iteration:${case.index}")), Json.parseToJsonElement(inflated))
                    if (case.derivedResult) assertContentEquals(Files.readAllBytes(root.resolve("iteration-$iteration/cases/0/out/result.json")),
                        RecordTransfer.resultFile(inflated))
                }
            }
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `a worker whose coordinator takes no compact records sends them whole`() {
        val root = testDir("worker-whole-records")
        val commits = mutableListOf<WorkerInlineCommit>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit-inline") { exchange ->
            try {
                val text = String(exchange.requestBody.readAllBytes())
                assertFalse("compactRecord" in text || "derivedResult" in text)
                commits += Json.decodeFromString<WorkerInlineCommit>(text); exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val (record, file) = solverResult("case", 1)
            val files = mapOf("cases/0/out/result.json" to root.resolve("result.json").also { Files.writeString(it, file) })
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            assertEquals("inline", worker(server, root).commitResult(owner, IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2, record))), files))
            assertEquals(record, commits.single().result.cases.single().record)
            assertEquals(setOf("cases/0/out/result.json"), commits.single().result.artifacts.keys)
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `a case's peak memory goes only to a coordinator that takes it`() {
        assertTrue(RecordTransfer.accepted("compact, peak-memory", RecordTransfer.PEAK_MEMORY))
        assertTrue(RecordTransfer.accepted("compact, peak-memory"))
        assertFalse(RecordTransfer.accepted("compact", RecordTransfer.PEAK_MEMORY))
        assertFalse(RecordTransfer.accepted("peak-memory"))
        val root = testDir("worker-peak-memory")
        val bodies = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit-inline") { exchange ->
            try { bodies += String(exchange.requestBody.readAllBytes()); exchange.sendResponseHeaders(204, -1) } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            val result = IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2, "{}", maxRssKiB = 2_621_440)))
            for (takes in listOf(false, true)) {
                worker.peakMemory = takes
                assertEquals("inline", worker.commitResult(owner, result, emptyMap()))
            }
            assertFalse("maxRssKiB" in bodies[0], "an older coordinator would refuse the field")
            assertEquals(2_621_440L, Json.decodeFromString<WorkerInlineCommit>(bodies[1]).result.cases.single().maxRssKiB)
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `request decoding refuses bodies past either limit and data that is not zstd`() {
        assertTrue(RequestEncoding.accepted("zstd")); assertTrue(RequestEncoding.accepted("gzip, ZSTD"))
        assertFalse(RequestEncoding.accepted(null)); assertFalse(RequestEncoding.accepted("gzip"))
        val bytes = ByteArray(1024) { (it % 7).toByte() }
        val encoded = assertNotNull(RequestEncoding.encode(bytes))
        assertContentEquals(bytes, RequestEncoding.decode(encoded, 1024))
        assertFailsWith<IllegalArgumentException> { RequestEncoding.decode(encoded, 1023) }
        assertFailsWith<IllegalArgumentException> { RequestEncoding.decode(bytes, 1024) }
        assertFailsWith<IllegalArgumentException> { RequestEncoding.decode(encoded.copyOf(encoded.size - 1), 1024) }
        assertFailsWith<IllegalArgumentException> { RequestEncoding.decode(ByteArray(RequestEncoding.encodedLimit(16).toInt() + 1), 16) }
        assertNull(RequestEncoding.encode(byteArrayOf(1, 2, 3)), "a body encoding would grow stays raw")
    }

    @Test fun `small result files use one acceptance request including empty and duplicate blobs`() {
        val root = testDir("worker-inline")
        val one = root.resolve("one").also { Files.writeString(it, "capture") }
        val empty = root.resolve("empty").also { Files.write(it, byteArrayOf()) }
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit-inline") { exchange ->
            try {
                requests.incrementAndGet()
                val body = Json.decodeFromString<WorkerInlineCommit>(String(exchange.requestBody.readAllBytes()))
                assertEquals(2, body.blobs.size)
                assertEquals(setOf("0.out", "0.err", "0.exit"), body.result.artifacts.keys)
                for ((hash, bytes) in body.decoded()) assertEquals(hash, sha256Hex(bytes))
                exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            assertEquals("inline", worker.commitResult(owner, IterationResult(listOf(ExecutionCaseResult(0, 0, 1, 2))), mapOf("0.out" to one, "0.err" to one, "0.exit" to empty)))
            assertEquals(1, requests.get())
        } finally { server.stop(0) }
    }

    @Test fun `successful chunk acknowledgements eliminate redundant progress requests`() {
        val root = testDir("worker-ack")
        val file = root.resolve("capture").also { Files.write(it, ByteArray(9 * 1024 * 1024) { (it % 251).toByte() }) }
        val hash = hashFile(file); val artifacts = LocalArtifactStore(root.resolve("artifacts"))
        val gets = AtomicInteger(); val puts = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/uploads/$hash") { exchange ->
            try {
                val offset = if (exchange.requestMethod == "GET") { gets.incrementAndGet(); artifacts.offset(1, hash) } else {
                    puts.incrementAndGet()
                    val query = exchange.requestURI.rawQuery.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                    artifacts.put(1, hash, query.getValue("bytes").toLong(), query.getValue("offset").toLong(), exchange.requestBody)
                }
                val bytes = """{"offset":$offset}""".toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.write(bytes)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            val trace = PreparationTrace()
            assertEquals(hash, worker.upload(file, AttemptOwner("session", "allocation", "iteration", 1, "attempt-token"), reusable = true, trace = trace))
            assertEquals(1, gets.get()); assertEquals(2, puts.get())
            assertEquals("miss", trace.snapshot().caches["upload"]?.outcome)
            assertEquals("absent", trace.snapshot().caches["upload"]?.reason)
            val warm = PreparationTrace()
            assertEquals(hash, worker.upload(file, AttemptOwner("session", "allocation", "iteration", 1, "attempt-token"), reusable = true, trace = warm))
            assertEquals(2, gets.get()); assertEquals(2, puts.get())
            assertEquals("coordinator-present", warm.snapshot().caches["upload"]?.reason)
            assertEquals(1, warm.snapshot().caches["upload"]?.hashedFiles)
            assertEquals(Files.size(file), warm.snapshot().caches["upload"]?.hashedBytes)
        } finally { server.stop(0) }
    }

    @Test fun `preparation upload evidence retains rejected offsets and retry responses without credentials`() {
        val root = testDir("upload-evidence")
        val file = root.resolve("capture").also { Files.writeString(it, "prepared artifact") }
        val hash = hashFile(file)
        val puts = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/uploads/$hash") { exchange ->
            try {
                val isPut = exchange.requestMethod == "PUT"
                exchange.requestBody.readAllBytes()
                if (isPut && puts.incrementAndGet() == 1) exchange.sendResponseHeaders(503, -1)
                else {
                    val bytes = "{\"offset\":${if (isPut) Files.size(file) else 0}}".toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.write(bytes)
                }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root, token = "fixture-bearer-secret", identity = "fixture-identity-secret")
            val budget = ResourceBudget(1000, 512)
            val recorder = PreparationRecorder(ResourceObservation("advisory-native", budget, null, null, "test", "test", "test", emptyMap()), PreparationTrace())
            worker.preparationRecorder = recorder
            assertEquals(hash, worker.upload(file, AttemptOwner("session", "allocation", "preparation", 1, "fixture-attempt-secret")))
            val diagnostic = recorder.snapshot(1000, 2000)
            assertEquals(listOf(200, 503, 200, 200), diagnostic.uploads.map { it.status })
            assertEquals(listOf(null, 0L, null, 0L), diagnostic.uploads.map { it.offset })
            assertEquals(Files.size(file), diagnostic.uploads.last().acceptedOffset)
            val json = Json.encodeToString(PreparationDiagnostics.serializer(), diagnostic)
            assertFalse(json.contains("secret")); assertFalse(json.contains("Authorization")); assertFalse(json.contains("http://"))
            repeat(20) { recorder.upload(diagnostic.uploads.last().copy(offset = it.toLong())) }
            assertEquals((4L..19L).toList(), recorder.snapshot(1000, 2000).uploads.map { it.offset })
            assertFailsWith<IllegalArgumentException> { diagnostic.uploads.last().copy(method = "DELETE") }
            assertFailsWith<IllegalArgumentException> { diagnostic.uploads.last().copy(sha256 = "not-a-hash") }
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `upload resumes stored bytes after a nonfinal chunk acknowledgement is lost`() {
        val root = testDir("worker-transfer")
        val file = root.resolve("capture")
        Files.write(file, ByteArray(9 * 1024 * 1024) { (it % 251).toByte() })
        val hash = hashFile(file)
        val artifacts = LocalArtifactStore(root.resolve("artifacts"))
        val dropped = AtomicBoolean()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/uploads/$hash") { exchange ->
            try {
                val offset = if (exchange.requestMethod == "GET") artifacts.offset(1, hash) else {
                    val query = exchange.requestURI.rawQuery.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                    val stored = artifacts.put(1, hash, query.getValue("bytes").toLong(), query.getValue("offset").toLong(), exchange.requestBody)
                    if (stored < Files.size(file) && dropped.compareAndSet(false, true)) return@createContext
                    stored
                }
                val bytes = """{"offset":$offset}""".toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.write(bytes)
            } catch (_: IllegalArgumentException) { exchange.sendResponseHeaders(400, -1) }
            finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root, identity = "fixture-identity")
            assertEquals(hash, worker.upload(file, AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")))
            assertTrue(dropped.get())
            assertEquals(hash, hashFile(artifacts.file(1, hash)))
        } finally { server.stop(0) }
    }
    @Test fun `repeated preparation bundles skip all upload bytes across jobs and coordinator restarts`() {
        val root = testDir("worker-reuse")
        val file = root.resolve("prepared.zip").also { Files.writeString(it, "prepared distribution") }
        val hash = hashFile(file); var job = 1L
        val puts = AtomicInteger(); val gets = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/uploads/$hash") { exchange ->
            try {
                val store = LocalArtifactStore(root.resolve("artifacts")) // Fresh process state for every request.
                val query = exchange.requestURI.rawQuery.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                assertEquals("true", query["reuse"])
                val offset = if (exchange.requestMethod == "GET") {
                    gets.incrementAndGet(); store.reuse(job, hash) ?: store.offset(job, hash)
                } else {
                    puts.incrementAndGet()
                    store.put(job, hash, query.getValue("bytes").toLong(), query.getValue("offset").toLong(), exchange.requestBody)
                        .also { store.remember(job, hash) }
                }
                val reply = """{"offset":$offset}""".toByteArray()
                exchange.sendResponseHeaders(200, reply.size.toLong()); exchange.responseBody.write(reply)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            val owner = AttemptOwner("session", "allocation", "iteration", 1, "attempt-token")
            assertEquals(hash, worker.upload(file, owner, reusable = true))
            job = 2
            assertEquals(hash, worker.upload(file, owner, reusable = true))
            assertEquals(2, gets.get()); assertEquals(1, puts.get())
            assertEquals(hash, hashFile(LocalArtifactStore(root.resolve("artifacts")).file(2, hash)))
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `large preparation commits upload a zstd manifest artifact and commit via commit-preparation`() {
        val root = testDir("worker-large-prep-commit")
        val artifacts = LocalArtifactStore(root.resolve("artifacts"))
        val directCalls = AtomicInteger()
        val artifactCommits = AtomicInteger()
        var decoded: WorkerCommit? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/commit") { exchange ->
            directCalls.incrementAndGet(); exchange.sendResponseHeaders(500, -1); exchange.close()
        }
        server.createContext("/worker/v1/sessions/session/uploads/") { exchange ->
            try {
                val sha = exchange.requestURI.path.substringAfterLast('/')
                val offset = if (exchange.requestMethod == "GET") artifacts.offset(1, sha) else {
                    val query = exchange.requestURI.rawQuery.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                    artifacts.put(1, sha, query.getValue("bytes").toLong(), query.getValue("offset").toLong(), exchange.requestBody)
                }
                val reply = """{"offset":$offset}""".toByteArray()
                exchange.sendResponseHeaders(200, reply.size.toLong()); exchange.responseBody.write(reply)
            } finally { exchange.close() }
        }
        server.createContext("/worker/v1/sessions/session/commit-preparation") { exchange ->
            try {
                val ref = Json.decodeFromString<WorkerArtifactCommit>(String(exchange.requestBody.readAllBytes()))
                assertEquals(RequestEncoding.ZSTD, ref.encoding)
                assertEquals(artifacts.size(1, ref.sha256), ref.bytes)
                val commit = artifacts.open(1, ref.sha256).use { raw ->
                    RequestEncoding.decodeStream(raw, PREPARATION_COMMIT_BYTES, encoded = true).use { stream ->
                        Json.decodeFromString<WorkerCommit>(String(stream.readAllBytes()))
                    }
                }
                decoded = commit
                assertEquals(ref.owner, commit.owner)
                artifactCommits.incrementAndGet()
                exchange.sendResponseHeaders(204, -1)
            } finally { exchange.close() }
        }
        server.start()
        try {
            val worker = worker(server, root)
            worker.preparationDirectLimit = 1024
            val owner = AttemptOwner("session", "allocation", "preparation", 1, "attempt-token")
            val problems = (0 until 40).map { Problem("smtlib", "case-$it", "smtlib-qfnia", "fam-$it") }
            val result = IterationResult(emptyList(), preparation = PreparationResult(listOf(problems), emptyList()))
            assertEquals("artifact", worker.commitResult(owner, result, emptyMap()))
            assertEquals(0, directCalls.get())
            assertEquals(1, artifactCommits.get())
            assertEquals(result, decoded!!.result)
            assertTrue(Files.list(root).use { paths -> paths.noneMatch { it.fileName.toString().startsWith(".preparation-commit-") } })
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `oversized preparation commits and unsupported coordinators fail terminally as WorkerBuildFailure`() {
        val root = testDir("worker-oversized-prep-commit")
        val artifacts = LocalArtifactStore(root.resolve("artifacts"))
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/worker/v1/sessions/session/uploads/") { exchange ->
            try {
                val sha = exchange.requestURI.path.substringAfterLast('/')
                val offset = if (exchange.requestMethod == "GET") artifacts.offset(1, sha) else {
                    val query = exchange.requestURI.rawQuery.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                    artifacts.put(1, sha, query.getValue("bytes").toLong(), query.getValue("offset").toLong(), exchange.requestBody)
                }
                val reply = """{"offset":$offset}""".toByteArray()
                exchange.sendResponseHeaders(200, reply.size.toLong()); exchange.responseBody.write(reply)
            } finally { exchange.close() }
        }
        server.createContext("/worker/v1/sessions/session/commit-preparation") { exchange ->
            calls.incrementAndGet(); exchange.sendResponseHeaders(404, -1); exchange.close()
        }
        server.start()
        try {
            val owner = AttemptOwner("session", "allocation", "preparation", 1, "attempt-token")
            val problems = (0 until 40).map { Problem("smtlib", "case-$it", "smtlib-qfnia", "fam-$it") }
            val result = IterationResult(emptyList(), preparation = PreparationResult(listOf(problems), emptyList()))

            val capped = worker(server, root)
            capped.preparationDirectLimit = 512
            capped.preparationCommitLimit = 1024
            val tooLarge = assertFailsWith<WorkerBuildFailure> { capped.commitResult(owner, result, emptyMap()) }
            assertContains(tooLarge.detail, "exceeds the 1024 B transport limit")
            assertEquals(0, calls.get())

            val unsupported = worker(server, root)
            unsupported.preparationDirectLimit = 512
            val missingRoute = assertFailsWith<WorkerBuildFailure> { unsupported.commitResult(owner, result, emptyMap()) }
            assertContains(missingRoute.detail, "lacks /commit-preparation")
            assertEquals(1, calls.get())
            assertTrue(Files.list(root).use { paths -> paths.noneMatch { it.fileName.toString().startsWith(".preparation-commit-") } })
        } finally { server.stop(0); deleteTree(root) }
    }

    @Test fun `bounded decodeStream rejects payloads past the decoded ceiling even when zstd shrinks them`() {
        val raw = "a".repeat(200_000).toByteArray()
        val compressed = requireNotNull(RequestEncoding.encode(raw))
        assertTrue(compressed.size < 1024)
        assertFailsWith<IllegalArgumentException> {
            RequestEncoding.decodeStream(compressed.inputStream(), limit = 64 * 1024, encoded = true).use { it.readAllBytes() }
        }
        assertFailsWith<IllegalArgumentException> {
            RequestEncoding.decodeStream(raw.inputStream(), limit = 64 * 1024, encoded = false).use { it.readAllBytes() }
        }
        assertContentEquals(raw, RequestEncoding.decodeStream(compressed.inputStream(), limit = raw.size.toLong(), encoded = true).use { it.readAllBytes() })
    }

}
