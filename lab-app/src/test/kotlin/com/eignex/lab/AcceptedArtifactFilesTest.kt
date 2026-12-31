package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.web.*
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.*

class AcceptedArtifactFilesTest {
    private class Lab(initialCommit: Boolean = true, auth: Auth = Auth.Disabled,
                      val contents: List<String> = listOf("first retained bytes", "second retained bytes", "{\"ok\":true}")) {
        val config = Config(dataDir = testDir("logical-artifacts"), auth = auth)
        val store = Store(config.database)
        val blobs = LocalArtifactStore(config.dataDir.resolve("nomad/artifacts"))
        val job = store.create("accepted", "main", emptyList(), experiment = ExperimentSpec("accepted"))
        val other = store.create("other", "main", emptyList(), experiment = ExperimentSpec("other"))
        val names = listOf("cases/0/out/DIR/Report.gz", "cases/0/out/dir/report.gz", "cases/0/record.json")
        val hashes = contents.map(ExecutionStore::digest)
        val accepted = names.zip(hashes).toMap()
        val services = ApiServices(config, store, HostReport("Test/Arm64", 4, "java"), blobs)
        val root = Files.createDirectories(config.jobDir(job))
        val physical = root.resolve("cases/0/out/dir/Report.gz")

        init {
            Files.createDirectories(physical.parent)
            Files.writeString(physical, "colliding projection contains neither original")
            // Model a folded projection on a case-sensitive CI volume using only links inside the job.
            val directory = physical.parent.resolveSibling("DIR")
            if (!Files.exists(directory)) Files.createSymbolicLink(directory, physical.parent)
            val file = physical.resolveSibling("report.gz")
            if (!Files.exists(file)) Files.createSymbolicLink(file, physical)
            Files.writeString(root.resolve("job.log"), "live log\n")
            contents.zip(hashes).forEach { (text, sha) -> blobs.put(job, sha, text.length.toLong(), 0, text.byteInputStream()) }
            if (initialCommit) commitAccepted()
        }
        fun commitAccepted(artifacts: Map<String, String> = accepted) {
            val token = ExecutionStore.token()
            store.execution.createSession("preparation", job, ExecutionClass.PREPARE, "release", ResourceBudget(1000, 1024), token, "{}", 1000)
            store.execution.bind("preparation", token, "allocation", "node", "release", 1001)
            val owner = store.execution.claim("preparation", token, "allocation", 1002)!!.owner
            store.execution.phase(owner, "uploading", 1003)
            store.execution.commit(owner, IterationResult(emptyList(), artifacts,
                preparation = com.eignex.lab.domain.PreparationResult(emptyList(), emptyList(), artifacts = artifacts)), 1004)
        }
    }

    @Test fun `one listing view freezes exact replacements while archives aliases legacy and trim keep their semantics`() {
        val lab = Lab(initialCommit = false)
        val reader = AcceptedArtifactFiles(lab.config, lab.store, lab.blobs)
        val before = reader.listing(lab.job)
        assertTrue(before.replaced.isEmpty())
        val archiveName = "preparation/accepted.zip"
        val archive = lab.root.resolve(archiveName)
        Files.createDirectories(archive.parent); Files.writeString(archive, "archive")
        val archiveSha = ExecutionStore.digest("archive")
        lab.blobs.put(lab.job, archiveSha, 7, 0, "archive".byteInputStream())
        lab.commitAccepted(lab.accepted + (archiveName to archiveSha))
        // An exact regular projection can contain unrelated bytes; the accepted CAS remains authoritative.
        val record = lab.root.resolve("cases/0/record.json")
        Files.createDirectories(record.parent); Files.writeString(record, "wrong projection")
        val legacy = lab.root.resolve("cases/0/out/dir/REPORT.GZ")
        if (!Files.exists(legacy)) Files.writeString(legacy, "independent legacy")
        val listing = reader.listing(lab.job)
        assertEquals(lab.names.toSet(), listing.replaced)
        assertTrue(archiveName !in listing.replaced, "preparation archives retain their own size/resolver path")
        val projected = jobFiles(lab.root, listing.replaced)
        val files = reader.entries(listing, projected)
        assertEquals(lab.contents[2].length.toLong(), files.single { it.path == "cases/0/record.json" }.bytes)
        assertEquals(lab.hashes[2], files.single { it.path == "cases/0/record.json" }.sha256)
        assertEquals(7, files.single { it.path == archiveName }.bytes.toInt())
        assertTrue(files.any { it.path == "job.log" })
        assertFalse(files.any { it.path == "cases/0/out/dir/Report.gz" }, "folded projection aliases stay suppressed")
        if (!Files.isSameFile(legacy, lab.physical))
            assertTrue(files.any { it.path == "cases/0/out/dir/REPORT.GZ" && it.sha256 == null }, "unrelated case-equivalent legacy remains")
        assertTrue(reader.entries(before, projected).none { it.sha256 != null }, "the earlier view cannot adopt a later commit halfway through merging")
        Files.writeString(lab.root.resolve(JobFileNames.TRIMMED), "trimmed")
        val trimmed = reader.listing(lab.job)
        assertEquals(setOf("cases/0/record.json"), trimmed.replaced)
        assertEquals(listOf("cases/0/record.json"), reader.entries(trimmed, jobFiles(lab.root, trimmed.replaced))
            .filter { it.path.startsWith("cases/") }.map { it.path })
    }

    @Test fun `an acceptance change after the listing view is captured rejects the complete inventory generation`() {
        val lab = Lab(initialCommit = false)
        val reader = AcceptedArtifactFiles(lab.config, lab.store, lab.blobs)
        var change = true
        val completed = CountDownLatch(1)
        JobFileInventory(validate = { id -> JobFileInventory.Key(id, lab.store.execution.acceptedArtifactVersion(id), Status.RUNNING, false) },
            read = { key ->
                val listing = reader.listing(key.job)
                val projected = jobFiles(lab.root, listing.replaced)
                if (change) { change = false; lab.commitAccepted() }
                reader.entries(listing, projected)
            }, completed = { completed.countDown() }).use { inventory ->
            assertNull(inventory.get(lab.job), "a stale acceptance view must not be encoded as a fresh complete array")
            assertTrue(completed.await(5, SECONDS), "the changed generation finishes before inspecting its cached failure")
            assertEquals(JobFileInventory.ErrorCategory.CHANGED, inventory.readiness(lab.job).lastError)
        }
    }

    @Test fun `listing sizes are requested once per distinct hash without opening payloads`() {
        val lab = Lab(contents = listOf("same", "same", "{}"))
        var calls = 0
        val metadata = object : ArtifactStore by lab.blobs {
            override fun sizes(job: Long, hashes: Set<String>): Map<String, Long> {
                calls++
                assertEquals(lab.hashes.toSet(), hashes)
                return lab.blobs.sizes(job, hashes)
            }
            override fun file(job: Long, sha: String): java.nio.file.Path = error("listing opened a payload")
        }
        val reader = AcceptedArtifactFiles(lab.config, lab.store, metadata)
        repeat(2) {
            val entries = reader.entries(lab.job, jobFiles(lab.root))
            assertEquals(lab.names.toSet(), entries.filter { it.sha256 != null }.map { it.path }.toSet())
        }
        assertEquals(1, calls)
    }

    @Test fun `cold blocked listing returns retryable unavailable then a complete ordinary and logical inventory`() = testApplication {
        val lab = Lab()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val metadata = object : ArtifactStore by lab.blobs {
            override fun sizes(job: Long, hashes: Set<String>): Map<String, Long> {
                entered.countDown(); release.await()
                return lab.blobs.sizes(job, hashes)
            }
        }
        val services = ApiServices(lab.config, lab.store, HostReport("Test/Arm64", 4, "java"), metadata)
        application { api(services) }
        try {
            val pending = client.get("/jobs/${lab.job}/files")
            assertTrue(entered.await(2, SECONDS))
            assertEquals(HttpStatusCode.ServiceUnavailable, pending.status)
            assertEquals("2", pending.headers[HttpHeaders.RetryAfter])
            assertTrue(pending.bodyAsText().startsWith("{"), "a pending inventory must not look like a complete array")
            val unavailable = Json.decodeFromString<ErrorBody>(pending.bodyAsText())
            val detail = assertNotNull(unavailable.detail)
            assertTrue("state=busy" in detail && "phase=accepted_metadata" in detail, detail)
            assertTrue("currentValidated=false" in detail, detail)
            assertFalse(lab.root.toString() in detail || lab.names.any { it in detail }, "diagnostics must not reveal paths or artifact names")
            release.countDown()
            var ready = client.get("/jobs/${lab.job}/files")
            withTimeout(5_000) { while (ready.status == HttpStatusCode.ServiceUnavailable) { delay(10); ready = client.get("/jobs/${lab.job}/files") } }
            assertEquals(HttpStatusCode.OK, ready.status)
            val files = Json.decodeFromString<List<FileEntry>>(ready.bodyAsText())
            assertTrue(files.any { it.path == "job.log" })
            assertEquals(lab.names.toSet(), files.filter { it.path.startsWith("cases/") }.map { it.path }.toSet())
        } finally { release.countDown() }
    }

    @Test fun `accepted case variants are listed and fetched independently of a folded projection`() = testApplication {
        val lab = Lab(); val before = lab.store.execution.accepted(lab.job)
        application { api(lab.services) }
        val files = Json.decodeFromString<List<FileEntry>>(client.get("/jobs/${lab.job}/files").bodyAsText())
        assertEquals(lab.names.toSet(), files.filter { it.path.startsWith("cases/") }.map { it.path }.toSet())
        for (index in lab.names.indices) {
            val entry = files.single { it.path == lab.names[index] }
            assertEquals(lab.hashes[index], entry.sha256)
            assertEquals(lab.contents[index].length.toLong(), entry.bytes)
            val response = client.get("/jobs/${lab.job}/files/${lab.names[index]}")
            assertEquals(lab.contents[index], response.bodyAsText())
            assertEquals("\"${lab.hashes[index]}\"", response.headers[HttpHeaders.ETag])
        }
        val tail = client.get("/jobs/${lab.job}/files/${lab.names[0]}?tail=5")
        assertEquals("bytes", tail.bodyAsText()); assertNull(tail.headers[HttpHeaders.ETag])
        assertEquals("live log\n", client.get("/jobs/${lab.job}/files/job.log").bodyAsText())
        assertEquals(before, lab.store.execution.accepted(lab.job), "reads cannot rewrite accepted results")
    }

    @Test fun `a post DONE coordinator log append refreshes a warm inventory without losing accepted names or hashes`() = testApplication {
        val lab = Lab()
        lab.store.finish(lab.job, Status.DONE)
        application { api(lab.services) }
        suspend fun listing(): List<FileEntry> = withTimeout(5_000) {
            var response = client.get("/jobs/${lab.job}/files")
            while (response.status == HttpStatusCode.ServiceUnavailable) {
                delay(10); response = client.get("/jobs/${lab.job}/files")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            Json.decodeFromString<List<FileEntry>>(response.bodyAsText())
        }
        val version = lab.store.execution.acceptedArtifactVersion(lab.job)
        val before = listing()
        val log = lab.root.resolve("job.log")
        Files.writeString(log, "published after DONE\n", java.nio.file.StandardOpenOption.APPEND)
        val after = listing()
        assertEquals(Status.DONE, lab.store.jobStatus(lab.job))
        assertEquals(version, lab.store.execution.acceptedArtifactVersion(lab.job))
        assertTrue(after.single { it.path == "job.log" }.bytes > before.single { it.path == "job.log" }.bytes)
        assertEquals(Files.size(log), after.single { it.path == "job.log" }.bytes)
        assertEquals(before.map { it.path }.toSet(), after.map { it.path }.toSet())
        assertEquals(before.filter { it.sha256 != null }, after.filter { it.sha256 != null })
        assertEquals(Files.readString(log), client.get("/jobs/${lab.job}/files/job.log").bodyAsText())
    }

    @Test fun `accepted names refresh after a commit and oversized maps retain correct window boundaries`() = testApplication {
        val lab = Lab(initialCommit = false)
        application { api(lab.services) }
        val reader = AcceptedArtifactFiles(lab.config, lab.store, lab.blobs, maxNames = 1)
        assertNull(reader.resolve(lab.job, lab.names[0].split('/')))
        lab.commitAccepted()
        assertEquals(lab.accepted, lab.store.execution.acceptedArtifacts(lab.job))
        for (name in lab.names + lab.names.reversed()) {
            val artifact = assertNotNull(reader.resolve(lab.job, name.split('/')))
            assertEquals(lab.accepted[name], artifact.sha256)
            assertEquals(artifact.sha256, hashFile(assertNotNull(artifact.file)))
        }
        assertNull(reader.resolve(lab.job, listOf("zzzz")))
        assertEquals(lab.names.toSet(), reader.entries(lab.job, jobFiles(lab.root)).filter { it.sha256 != null }.map { it.path }.toSet())
    }

    @Test fun `outputs accepted after a trimmed retry are listable and downloadable`() {
        val lab = Lab(initialCommit = false)
        assertEquals(CancelOutcome.CANCELLED, lab.store.requestCancel(lab.job))
        JobTrim(lab.config.jobsDir, lab.store::ended, { Long.MAX_VALUE }, { _, _ -> }, maxAgeMs = 0).run()
        assertTrue(JobStorage(lab.config.paths, lab.store).retry(lab.job))
        lab.commitAccepted()
        val reader = AcceptedArtifactFiles(lab.config, lab.store, lab.blobs)
        assertEquals(lab.names.toSet(), reader.listing(lab.job).replaced)
        assertEquals(lab.hashes.first(), reader.resolve(lab.job, lab.names.first().split('/'))?.sha256)
    }

    @Test fun `retry invalidates cached names without bringing back trimmed raw results`() {
        val lab = Lab()
        val reader = AcceptedArtifactFiles(lab.config, lab.store, lab.blobs)
        assertEquals(lab.names.toSet(), reader.listing(lab.job).replaced)
        assertEquals(CancelOutcome.CANCELLED, lab.store.requestCancel(lab.job))
        JobTrim(lab.config.jobsDir, lab.store::ended, { Long.MAX_VALUE }, { _, _ -> }, maxAgeMs = 0).run()
        assertTrue(JobStorage(lab.config.paths, lab.store).retry(lab.job))
        assertFalse(Files.exists(lab.root.resolve(JobFileNames.TRIMMED)))
        assertEquals(setOf("cases/0/record.json"), reader.listing(lab.job).replaced)
        assertFailsWith<ApiError.NotFound> { reader.resolve(lab.job, lab.names.first().split('/')) }
        assertNotNull(reader.resolve(lab.job, lab.names.last().split('/')))
    }

    @Test fun `trimmed jobs retain records without resurrecting accepted raw artifacts or their aliases`() = testApplication {
        val lab = Lab()
        application { api(lab.services) }
        Files.writeString(lab.root.resolve(JobFileNames.TRIMMED), "trimmed")
        val files = Json.decodeFromString<List<FileEntry>>(client.get("/jobs/${lab.job}/files").bodyAsText())
        assertEquals(listOf("cases/0/record.json"), files.filter { it.path.startsWith("cases/") }.map { it.path })
        for (name in lab.names.take(2) + "cases/0/out/dir/Report.gz")
            assertEquals(HttpStatusCode.NotFound, client.get("/jobs/${lab.job}/files/$name").status)
        assertEquals(lab.contents[2], client.get("/jobs/${lab.job}/files/${lab.names[2]}").bodyAsText())
    }

    @Test fun `missing corrupt blobs cannot silently serve a folded sibling and remain diagnosable in listings`() = testApplication {
        val lab = Lab()
        application { api(lab.services) }
        Files.delete(lab.blobs.readFile(lab.job, lab.hashes[0]))
        Files.writeString(lab.blobs.readFile(lab.job, lab.hashes[1]), "corrupt")
        val files = Json.decodeFromString<List<FileEntry>>(client.get("/jobs/${lab.job}/files").bodyAsText())
        assertEquals(FileEntry.UNKNOWN_BYTES, files.single { it.path == lab.names[0] }.bytes)
        for (name in lab.names.take(2)) {
            val response = client.get("/jobs/${lab.job}/files/$name")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            val error = Json.decodeFromString<ErrorBody>(response.bodyAsText())
            assertEquals("accepted artifact unavailable", error.error); assertNull(error.detail)
        }
        // A journal-pending blob can still use a byte-identical safe projection.
        Files.writeString(lab.physical, lab.contents[0])
        assertEquals(lab.contents[0], client.get("/jobs/${lab.job}/files/${lab.names[0]}").bodyAsText())
    }

    @Test fun `logical artifacts obey authentication job ownership and existing path guards`() = testApplication {
        val lab = Lab(auth = Auth.Required(Password.hash("fixture-password")))
        application { api(lab.services) }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/jobs/${lab.job}/files").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/jobs/${lab.job}/files/${lab.names[0]}").status)
        val reader = AcceptedArtifactFiles(lab.config, lab.store, lab.blobs)
        assertNull(reader.resolve(lab.other, lab.names[0].split('/')))
        assertFailsWith<IllegalArgumentException> { reader.resolve(lab.job, listOf("..", "secret")) }
        assertFailsWith<IllegalArgumentException> { reader.resolve(lab.job, listOf("cases\\secret")) }
        assertNull(reader.resolve(lab.job, listOf("nomad", "prepared-trees", "private.json")))
    }

    @Test fun `packed archived job artifacts remain listable, fetchable, tail-readable and archive-downloadable`() = testApplication {
        val lab = Lab(initialCommit = false)
        val archiveName = "preparation/accepted.zip"
        val archiveBody = "packed zip bytes"
        val archiveSha = ExecutionStore.digest(archiveBody)
        lab.blobs.put(lab.job, archiveSha, archiveBody.length.toLong(), 0, archiveBody.byteInputStream())
        lab.commitAccepted(lab.accepted + (archiveName to archiveSha))
        lab.store.finish(lab.job, Status.DONE)
        val archiveRoot = Files.createDirectories(testDir("packed-archive-http"))
        val hotArtifacts = lab.config.dataDir.resolve("nomad/artifacts")
        val archiver = ArtifactArchiver(hotArtifacts, archiveRoot, lab.store::ended, { false }, graceMs = 0,
            swap = { first, second ->
                val parked = first.resolveSibling(".swap-${first.fileName}")
                Files.move(first, parked); Files.move(second, first); Files.move(parked, second)
            }, flush = {})
        assertEquals(listOf(lab.job), archiver.pass())
        assertTrue(Files.isRegularFile(archiveRoot.resolve("${lab.job}/${ArtifactPack.TAR_NAME}")))
        assertTrue(Files.isRegularFile(archiveRoot.resolve("${lab.job}/${ArtifactPack.INDEX_NAME}")))
        assertFalse(Files.exists(archiveRoot.resolve("${lab.job}/${lab.hashes[0]}")))
        application { api(lab.services) }
        val files = Json.decodeFromString<List<FileEntry>>(client.get("/jobs/${lab.job}/files").bodyAsText())
        for (index in lab.names.indices) {
            val entry = files.single { it.path == lab.names[index] }
            assertEquals(lab.hashes[index], entry.sha256)
            assertEquals(lab.contents[index].length.toLong(), entry.bytes)
            val response = client.get("/jobs/${lab.job}/files/${lab.names[index]}")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(lab.contents[index], response.bodyAsText())
            assertEquals("\"${lab.hashes[index]}\"", response.headers[HttpHeaders.ETag])
        }
        val tail = client.get("/jobs/${lab.job}/files/${lab.names[0]}?tail=5")
        assertEquals(HttpStatusCode.OK, tail.status)
        assertEquals("bytes", tail.bodyAsText())
        val zipResp = client.get("/jobs/${lab.job}/files/$archiveName")
        assertEquals(HttpStatusCode.OK, zipResp.status)
        assertEquals(archiveBody, zipResp.bodyAsText())
        assertEquals("\"$archiveSha\"", zipResp.headers[HttpHeaders.ETag])
    }

    @Test fun `command output sizes read from packed artifacts without loose files and hide trimmed outputs`() {
        val lab = Lab(initialCommit = false)
        val outBody = "solver stdout"
        val errBody = "warn"
        val outSha = ExecutionStore.digest(outBody)
        val errSha = ExecutionStore.digest(errBody)
        lab.blobs.put(lab.job, outSha, outBody.length.toLong(), 0, outBody.byteInputStream())
        lab.blobs.put(lab.job, errSha, errBody.length.toLong(), 0, errBody.byteInputStream())
        lab.commitAccepted(mapOf("0.out" to outSha, "0.err" to errSha, "1.out" to outSha))
        lab.store.finish(lab.job, Status.DONE)
        val archiveRoot = Files.createDirectories(testDir("packed-cmd-sizes"))
        val hotArtifacts = lab.config.dataDir.resolve("nomad/artifacts")
        val archiver = ArtifactArchiver(hotArtifacts, archiveRoot, lab.store::ended, { false }, graceMs = 0,
            swap = { first, second ->
                val parked = first.resolveSibling(".swap-${first.fileName}")
                Files.move(first, parked); Files.move(second, first); Files.move(parked, second)
            }, flush = {})
        assertEquals(listOf(lab.job), archiver.pass())
        assertFalse(Files.exists(lab.root.resolve("0.out")))
        val reader = AcceptedArtifactFiles(lab.config, lab.store, lab.blobs)
        assertEquals(
            mapOf("0.out" to outBody.length.toLong(), "0.err" to errBody.length.toLong()),
            reader.commandOutputSizes(lab.job, listOf(0)),
        )
        assertEquals(
            mapOf("0.out" to outBody.length.toLong(), "0.err" to errBody.length.toLong(), "1.out" to outBody.length.toLong()),
            reader.commandOutputSizes(lab.job, listOf(0, 1)),
        )
        Files.writeString(lab.root.resolve(JobFileNames.TRIMMED), "trimmed")
        assertTrue(reader.commandOutputSizes(lab.job, listOf(0, 1)).isEmpty())
    }

    @Test fun `gzip-packed archived artifacts serve exact uncompressed bytes, sizes, ETag and tail over HTTP`() = testApplication {
        val logBody = buildString { repeat(400) { append("line $it: status=OPTIMAL obj=100\n") } }
        val lab = Lab(initialCommit = false)
        val logSha = ExecutionStore.digest(logBody)
        lab.blobs.put(lab.job, logSha, logBody.length.toLong(), 0, logBody.byteInputStream())
        lab.commitAccepted(mapOf("0.out" to logSha, "cases/0/out/solver.log" to logSha))
        lab.store.finish(lab.job, Status.DONE)
        val archiveRoot = Files.createDirectories(testDir("gzip-pack-http"))
        val hotArtifacts = lab.config.dataDir.resolve("nomad/artifacts")
        val archiver = ArtifactArchiver(hotArtifacts, archiveRoot, lab.store::ended, { false }, graceMs = 0,
            swap = { first, second ->
                val parked = first.resolveSibling(".swap-${first.fileName}")
                Files.move(first, parked); Files.move(second, first); Files.move(parked, second)
            }, flush = {})
        assertEquals(listOf(lab.job), archiver.pass())
        val entry = assertNotNull(ArtifactPack.load(archiveRoot.resolve("${lab.job}"))?.index?.entries?.get(logSha))
        assertTrue(entry.gzip)
        assertTrue(assertNotNull(entry.storedBytes) < logBody.length / 4)

        application { api(lab.services) }
        val files = Json.decodeFromString<List<FileEntry>>(client.get("/jobs/${lab.job}/files").bodyAsText())
        val listed = files.single { it.path == "cases/0/out/solver.log" }
        assertEquals(logBody.length.toLong(), listed.bytes)
        assertEquals(logSha, listed.sha256)

        val full = client.get("/jobs/${lab.job}/files/cases/0/out/solver.log")
        assertEquals(HttpStatusCode.OK, full.status)
        assertEquals(logBody, full.bodyAsText())
        assertEquals("\"$logSha\"", full.headers[HttpHeaders.ETag])

        val tail = client.get("/jobs/${lab.job}/files/0.out?tail=25")
        assertEquals(HttpStatusCode.OK, tail.status)
        assertEquals(logBody.takeLast(25), tail.bodyAsText())
    }

    @Test fun `trimmed job with deleted artifact archive still lists and serves preserved records before and after retry`() = testApplication {
        val lab = Lab(initialCommit = false)
        // Remove pre-populated loose files under cases/ so artifacts live only in archive.tar prior to trim.
        deleteTree(lab.root.resolve("cases"), ignoreMissing = true)
        val rawBody = "raw solver stdout\n".repeat(200)
        val recordBody = """{"caseId":"p0","status":"SUCCESS"}"""
        val rawSha = ExecutionStore.digest(rawBody)
        val recordSha = ExecutionStore.digest(recordBody)
        lab.blobs.put(lab.job, rawSha, rawBody.length.toLong(), 0, rawBody.byteInputStream())
        lab.blobs.put(lab.job, recordSha, recordBody.length.toLong(), 0, recordBody.byteInputStream())
        lab.commitAccepted(mapOf("cases/0/out/solver.out" to rawSha, "cases/0/record.json" to recordSha))
        assertEquals(CancelOutcome.CANCELLED, lab.store.requestCancel(lab.job))

        val archiveRoot = Files.createDirectories(testDir("trimmed-pack-http"))
        val hotArtifacts = lab.config.dataDir.resolve("nomad/artifacts")
        val archiver = ArtifactArchiver(hotArtifacts, archiveRoot, lab.store::ended, { false }, graceMs = 0,
            swap = { first, second ->
                val parked = first.resolveSibling(".swap-${first.fileName}")
                Files.move(first, parked); Files.move(second, first); Files.move(parked, second)
            }, flush = {})
        assertEquals(listOf(lab.job), archiver.pass())

        val configWithArchive = lab.config.copy(artifactArchive = archiveRoot)
        val trimmer = JobArtifactTrimmer(configWithArchive.paths, lab.store, lab.blobs, includeArchiveBytes = true)
        JobTrim(configWithArchive.jobsDir, lab.store::ended, { Long.MAX_VALUE }, { _, _ -> }, maxAgeMs = 0,
            storage = JobStorage(configWithArchive.paths, lab.store), artifacts = trimmer).run()
        assertFalse(Files.exists(hotArtifacts.resolve("${lab.job}"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(archiveRoot.resolve("${lab.job}")))

        val services = ApiServices(configWithArchive, lab.store, HostReport("Test/Arm64", 4, "java"), lab.blobs)
        application { api(services) }

        val files = Json.decodeFromString<List<FileEntry>>(client.get("/jobs/${lab.job}/files").bodyAsText())
        val recordEntry = files.single { it.path == "cases/0/record.json" }
        assertEquals(recordBody.length.toLong(), recordEntry.bytes)
        assertEquals(recordSha, recordEntry.sha256)
        assertFalse(files.any { it.path == "cases/0/out/solver.out" })

        val recordResp = client.get("/jobs/${lab.job}/files/cases/0/record.json")
        assertEquals(HttpStatusCode.OK, recordResp.status)
        assertEquals(recordBody, recordResp.bodyAsText())
        assertEquals("\"$recordSha\"", recordResp.headers[HttpHeaders.ETag])
        assertEquals(HttpStatusCode.NotFound, client.get("/jobs/${lab.job}/files/cases/0/out/solver.out").status)

        // After retry, the preserved record remains listable with exact bytes and downloadable while raw output stays hidden.
        assertTrue(JobStorage(configWithArchive.paths, lab.store).retry(lab.job))
        val afterRetry = Json.decodeFromString<List<FileEntry>>(client.get("/jobs/${lab.job}/files").bodyAsText())
        val retriedRecord = afterRetry.single { it.path == "cases/0/record.json" }
        assertEquals(recordBody.length.toLong(), retriedRecord.bytes)
        assertEquals(HttpStatusCode.OK, client.get("/jobs/${lab.job}/files/cases/0/record.json").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/jobs/${lab.job}/files/cases/0/out/solver.out").status)
    }
}
