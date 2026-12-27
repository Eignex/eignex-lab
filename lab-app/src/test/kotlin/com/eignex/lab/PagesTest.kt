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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PagesTest {
    private val host = HostReport("Test/Arm64", 4, "java")

    @Test
    fun `a time a skewed clock puts in the future reads as just now`() {
        val text = ago(now() + 60_000).markup
        assertContains(text, ">0s ago<")
        assertFalse("-" in text.substringAfter(">"), text)
    }

    @Test
    fun `requested source validation explains unavailable checkers without failing native results`() {
        val root = testDir("optional-checker-message")
        try {
            val config = Config(dataDir = root, auth = Auth.Disabled)
            val store = Store(root.resolve("lab.db"))
            val spec = ExperimentSpec("optional", bench = BenchSpec("bench.json", sourceValidation = true))
            val id = store.create("optional", "main", emptyList(), experiment = spec)
            val job = store.job(id)!!
            val arms = listOf(PlannedArm(Arm("native", emptyMap()), "revision"))
            val record = Json.parseToJsonElement("""{"solver":"klause","kind":"optimize","feasible":true,"proven":true,"objective":7}""")
            fun case(format: String, index: Int = 0) = CaseResult(index, Status.DONE,
                Problem("fixture", "p$index", format = format), "native", record = record)
            val message = "Source validation was requested, but no lab checker is available for LP."
            val cases = listOf(case("LP"), case("lp", 1), case("DIMACS", 2))

            val page = jobPage(config.status, job, false, arms, cases, files = JobDirView.NONE)

            assertContains(page, message)
            assertContains(page, "Checker availability is optional; native solver results still count.")
            assertFalse(page.contains("available for LP, LP"))
            assertTrue(Outcome.of(record)!!.proven)
            val unrequested = job.copy(experiment = spec.copy(bench = spec.work.bench!!.copy(sourceValidation = false)))
            assertFalse(jobPage(config.status, unrequested, false, arms, cases, files = JobDirView.NONE).contains(message))
            assertFalse(jobPage(config.status, job, false, arms, listOf(case("DIMACS")), files = JobDirView.NONE).contains(message))
            val reference = arms.map { it.copy(arm = it.arm.copy(values = mapOf("backend" to REFERENCE_BACKEND))) }
            assertFalse(jobPage(config.status, job, false, reference, cases, files = JobDirView.NONE).contains(message))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test
    fun `a profile stopped at its time limit says so and still lists what it left in OUT`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val store = Store(config.dataDir.resolve("lab.db"))
        val spec = ExperimentSpec("p", base = mapOf("timeout" to "36000000"),
            profile = ProfileMain("com.eignex.tools.profile.Tool", classpath = listOf("tools/lib/*")))
        val id = store.create("p", "main", listOf("true" to 60L), experiment = spec)
        val dir = config.jobDir(id)
        dir.resolve("cases/0/out").toFile().mkdirs()
        dir.resolve("cases/0/out/profile.jfr").toFile().writeText("jfr")
        dir.resolve("0.exit").toFile().writeText("timeout\n")
        Termination.record(Termination.file(dir, 0), "timeout: still running after its 7320 s limit, so the lab sent the case SIGTERM, and SIGKILL to what is left after 30 s")

        val page = jobPage(config.status, store.job(id)!!, failedOnly = false)

        assertContains(page, "Time limit: 2 h")
        assertContains(page, "Capped: a timeout of 10 h was asked, capped at 2 h.")
        assertContains(page, "stopped at its time limit")
        assertContains(page, "/jobs/$id/files/cases/0/out/profile.jfr")
        assertContains(page, "<a href=\"/jobs/$id/files\">Files &amp; logs</a>")
    }

    @Test
    fun `sizes are written in decimal units, as disks count them`() {
        assertEquals("999 B", size(999))
        assertEquals("1.5 KB", size(1_500))
        assertEquals("12.0 MB", size(12 * BYTES_PER_MB))
        assertEquals("80.0 GB", size(80 * BYTES_PER_GB))
    }

    @Test
    fun `arm pages list each arm's builds and check policies and count missing legacy identities`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val cases = listOf(
            """{"buildFingerprint":"build-a","validationPolicy":"source-v1"}""",
            """{"buildFingerprint":"build-b","validationPolicy":"reported-v1"}""",
            """{}""",
        ).mapIndexed { index, record ->
            CaseResult(index, Status.DONE, Problem("s", "p$index"), "a", null, Json.parseToJsonElement(record))
        }
        val arms = listOf(PlannedArm(Arm("a", emptyMap()), "abc"))

        val page = experimentSection(config.repoUrl, 1, arms, cases)

        assertContains(page, "2 builds · 2 policies")
        assertFalse("mixed provenance" in page.markup, "several builds or policies are ordinary, not a warning")
        assertContains(page, "build-a")
        assertContains(page, "source-v1")
        assertContains(page, "records missing provenance: 1")
    }

    @Test
    fun `frozen polynomial real benchmarks are selectable in reference coverage`() {
        for (collection in listOf(
            "klause-bench/smoke-corpus/qfnra-v1/core/algebraic",
            "klause-bench/smoke-corpus/qfnra-source-canonical-v1/degeneracy",
        )) {
            val coverage = listOf(
                ReferenceCoverage(collection, "z3", 5, 5, 5, 1, 0),
                ReferenceCoverage("klause-bench/smoke-corpus/smtlib", "z3", 1, 1, 1, 0, 0),
            )

            val page = referencesPage(coverage, ReferenceFilter(), emptyList(), 0)

            assertContains(page, "6 results from")
            assertContains(page, "<option value=\"\">All solvers</option>")
            assertContains(page, "<option value=\"\">All collections</option>")
            assertContains(page, "<option value=\"\">All verdicts</option>")
            assertContains(page, "value=\"$collection\"")
            assertTrue(page.contains("value=\"klause-bench/smoke-corpus/smtlib\""))
            assertContains(page, "data-family=\"klause-bench/smoke-corpus\"")
            assertContains(page, "data-in=\"klause-bench/smoke-corpus\"")
        }
    }

    @Test
    fun `reference search filters work with blank defaults and update immediately`() = testApplication {
        val config = Config(dataDir = testDir("ref-filters"), auth = Auth.Disabled)
        val store = Store(config.database)
        store.references.put(
            listOf(
                ProblemKey("satlib", "alpha") to Reference("kissat", false, null, true, true, 10, 1000),
                ProblemKey("miplib", "beta") to Reference("scip", false, 5.0, true, true, 20, 1000),
            ),
            "test",
        )
        application { api(config, store, host) }

        val landing = client.get("/references") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()
        assertContains(landing, "<option value=\"\">All solvers</option>")
        assertFalse(landing.contains("value=\"Every solver\""))

        // Submitting the form with only q set sends empty solver/collection/verdict params.
        val byQuery = client.get("/references?q=alpha&solver=&collection=&verdict=") {
            header(HttpHeaders.Accept, "text/html")
        }.bodyAsText()
        assertContains(byQuery, "<code>alpha</code>")
        assertFalse(byQuery.contains("<code>beta</code>"))
        assertContains(byQuery, "satlib")

        val bySolver = client.get("/references?q=&solver=scip&collection=&verdict=") {
            header(HttpHeaders.Accept, "text/html")
        }.bodyAsText()
        assertContains(bySolver, "<code>beta</code>")
        assertFalse(bySolver.contains("<code>alpha</code>"))
    }

    @Test
    fun `a commit links to github only for a github repository`() {
        assertEquals(
            "https://github.com/Eignex/klause/commit/abc",
            commitUrl("https://github.com/Eignex/klause.git", "abc"),
        )
        assertEquals("https://github.com/Eignex/klause/commit/abc", commitUrl("git@github.com:Eignex/klause.git", "abc"))
        assertEquals(null, commitUrl("/srv/git/klause.git", "abc"))
    }

    @Test
    fun `a ref the mirror lacks reads as an unknown ref`() {
        val error = "failed: git rev-parse --verify 'fix/x^{commit}': fatal: Needed a single revision"

        assertEquals("unknown ref: fix/x", shortError(error))
    }

    @Test
    fun `a browser gets pages and an api client gets json`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled, repoUrl = "https://github.com/Eignex/eignex-lab.git")
        val store = Store(config.database)
        val done = store.create("sweep", "main", listOf("true" to 10L, "false" to 10L), experiment = ExperimentSpec("sweep"))
        store.startForTest()
        store.setup(done, "0123456789abcdef")
        store.commandStarted(done, 0)
        store.commandFinished(done, 0, 0)
        store.commandStarted(done, 1)
        store.commandFinished(done, 1, 1)
        store.finish(done, Status.DONE)
        val queued = store.create("waiting", "main", listOf("true" to 10L), experiment = ExperimentSpec("waiting"))
        testApplication {
            application { api(config, store, host) }

            val index = client.queuePage()
            val overview = client.get("/jobs/$done") { header(HttpHeaders.Accept, "text/html") }
            val job = client.get("/jobs/$done?commands") { header(HttpHeaders.Accept, "text/html") }
            val failed = client.get("/jobs/$done?failed") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()
            val json = client.get("/jobs/$done")

            assertContains(index, "#1 in the queue")
            assertContains(index, "/jobs/$done?failed\">1 failed</a>")
            assertContains(index, "https://github.com/Eignex/eignex-lab/commit/0123456789abcdef")
            assertContains(job.bodyAsText(), "<code>false</code>")
            assertFalse(overview.bodyAsText().contains("<code>false</code>"))
            assertContains(overview.bodyAsText(), "1 failed")
            assertContains(overview.bodyAsText(), "every case's command")
            val timings = overview.headers["Server-Timing"]!!.split(", ").associate { metric ->
                metric.substringBefore(";dur=") to metric.substringAfter(";dur=").toDouble()
            }
            assertTrue(timings.keys.containsAll(listOf("job", "cases", "optimum", "preparation", "files", "render", "total")))
            assertTrue(timings.values.all { it.isFinite() && it >= 0 })
            assertTrue(timings.getValue("total") >= timings.filterKeys { it != "total" }.values.sum())
            assertFalse(failed.contains("<code>true</code>"))
            assertTrue(json.contentType()?.match(ContentType.Application.Json) == true)
            assertContains(index, "/jobs/$queued")
        }
    }

    @Test
    fun `a case's termination reasons show under its exit and in the job's JSON`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val store = Store(config.database)
        val id = store.create("kills", "main", listOf("sleep 1" to 60L), experiment = ExperimentSpec("kills"))
        store.commandFinished(id, 0, 137)
        val dir = Files.createDirectories(config.jobDir(id))
        Termination.record(Termination.file(dir, 0), "shutdown: the runner stopped, so the lab killed the case; it reruns when the runner is back", at = 1)
        Termination.record(Termination.file(dir, 0), Termination.external(137)!!, at = 2)
        testApplication {
            application { api(config, store, host) }

            val page = client.get("/jobs/$id?commands") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()
            val json = client.get("/jobs/$id").bodyAsText()

            assertContains(page, "exit 137</small><br><small class=\"muted\" title=\"1970-01-01T00:00:00.001Z\">shutdown:")
            assertContains(page, "external: exit 137 is a SIGKILL the lab did not send")
            val terminations = Json.parseToJsonElement(json).jsonObject.getValue("commands").jsonArray.single()
                .jsonObject.getValue("terminations").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(listOf("1 shutdown: the runner stopped, so the lab killed the case; it reruns when the runner is back", "2 ${Termination.external(137)}"), terminations)
        }
    }

    @Test
    fun `an experiment's page compares its arms problem by problem`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val store = Store(config.database)
        val spec = ExperimentSpec("ab", listOf(mapOf("suite" to "s")))
        val id = store.create("ab", "main", emptyList(), experiment = spec)
        val arms = listOf(PlannedArm(Arm("cp", emptyMap()), "abc"), PlannedArm(Arm("ls", emptyMap()), "abc"))
        store.plan(id, arms, listOf(Problem("s", "p")), Experiments.cases(1, 2, emptyList()), listOf("true" to 1L, "true" to 1L))
        store.caseRecord(id, 0, """{"kind":"optimize","feasible":true,"objective":3,"proven":true,"timeToBestMs":5,"budgetMs":1000}""")
        store.caseRecord(id, 1, """{"kind":"optimize","feasible":true,"objective":9,"timeToBestMs":5,"budgetMs":1000}""")
        testApplication {
            application { api(config, store, host) }

            val page = client.get("/jobs/$id") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()

            assertContains(page, "<td class=\"best\">3")
            assertContains(page, "<td class=\"best\">3*")
            assertContains(page, "1 with nothing to check against")
            assertContains(page, "1 worse")
        }
    }

    /** A finished compilation measurement A/B whose two cases have compilation reports from the committed HotSpot log sample. */
    private fun instrumentedJob(config: Config, store: Store): Long {
        val spec = ExperimentSpec("compile-ab", listOf(mapOf("suite" to "s")), measurement = Measurement.COMPILATION_LOG)
        val id = store.create("compile-ab", "main", emptyList(), experiment = spec)
        val arms = listOf(PlannedArm(Arm("baseline", emptyMap()), "abc"), PlannedArm(Arm("candidate", emptyMap()), "def"))
        store.plan(id, arms, listOf(Problem("s", "p")), Experiments.cases(1, 2, emptyList()), listOf("true" to 1L, "true" to 1L))
        val sample = checkNotNull(javaClass.getResource("/compilation/hotspot-compilation.log")).readText()
        for (index in 0..1) {
            store.caseRecord(id, index, """{"kind":"optimize","feasible":true,"objective":3,"proven":true,"timeToBestMs":5,"budgetMs":1000}""")
            store.commandFinished(id, index, 0)
            val dir = Files.createDirectories(config.jobDir(id).resolve("cases/$index/profile-$index"))
            Files.writeString(dir.resolve(CliMeasurements.COMPILATION_LOG), if (index == 0) sample else sample.replace("stamp='0.956'", "stamp='0.953'"))
            CliMeasurementFixtures.writeManifest(dir, index, 1, "m$index", "lab", "solve", 0, "", null, macOs = false, compilation = "jfr+log")
            CompilationReports.analyzeAndWrite(dir, SourceProvenance(id, index), WorkerProvenance())
        }
        store.finish(id, Status.DONE)
        return id
    }

    @Test
    fun `an instrumented experiment's page says so and marks its arms`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val store = Store(config.database)
        val id = instrumentedJob(config, store)
        testApplication {
            application { api(config, store, host) }

            val page = client.get("/jobs/$id") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()

            assertContains(page, "<dt>instrumented</dt>")
            assertContains(page, "compilation and HotSpot log")
            assertContains(page, "title=\"compilation measurement: times are no runtime measurement\">instrumented</span>")
            assertContains(client.get("/jobs/$id/files").bodyAsText(), "cases/1/profile-1/${CompilationReports.REPORT}")
        }
    }

    @Test
    fun `an analysis is queued on the local machine for a profiled job's captures and refused once they were trimmed`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val store = Store(config.database)
        val target = instrumentedJob(config, store)
        testApplication {
            application { api(config, store, host) }
            suspend fun analyze() = client.post("/experiments") {
                contentType(ContentType.Application.Json)
                setBody("""{"analyze": {"job": $target, "kind": "compilation"}}""")
            }

            val queued = analyze()
            Files.writeString(config.jobDir(target).resolve(JobTrim.MARKER), "1 2\n")
            val refused = analyze()

            assertEquals(HttpStatusCode.Created, queued.status, queued.bodyAsText())
            val id = Json.parseToJsonElement(queued.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.content.toLong()
            val job = store.job(id)!!
            assertEquals("analyze-$target", job.name)
            assertEquals(Experiments.LAB_HOST, job.experiment?.host)
            assertEquals(AnalyzeSpec(target), job.experiment?.work?.analysis)
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertContains(refused.bodyAsText(), "was trimmed")
            assertEquals(HttpStatusCode.OK, client.get("/") { header(HttpHeaders.Accept, "text/html") }.status)
            val page = client.get("/jobs/$id") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()
            assertContains(page, "retained captures of job <a href=\"/jobs/$target\">$target</a>")
        }
    }

    @Test
    fun `deleting an ended job removes it and its files but a running one stays`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val store = Store(config.database)
        val ended = store.create("old", "main", listOf("true" to 1L), experiment = ExperimentSpec("old"))
        store.startForTest()
        store.finish(ended, Status.CANCELLED)
        val running = store.create("now", "main", listOf("true" to 1L), experiment = ExperimentSpec("now"))
        store.startForTest()
        config.jobDir(ended).toFile().apply { mkdirs() }.resolve("0.out").writeText("x")
        testApplication {
            application { api(config, store, host) }

            val statuses = listOf(ended, running).map { client.post("/jobs/$it/delete").status }

            assertEquals(listOf(HttpStatusCode.OK, HttpStatusCode.Conflict), statuses)
            assertEquals(listOf(running), store.jobs().map { it.id })
            assertFalse(config.jobDir(ended).toFile().exists())
        }
    }

    @Test
    fun `legacy placement fields and overrides are rejected with a tags migration message`() = testApplication {
        val config = lab()
        val store = Store(config.database)
        application { api(config, store, host) }
        for (field in listOf("\"host\":\"auto\"", "\"auto\":false", "\"machines\":3", "\"nodeTags\":{}")) {
            val response = client.post("/experiments") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"e","description":"d","problems":{"suite":"s"},$field}""")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertContains(response.bodyAsText(), "use tags")
        }
        assertTrue(store.active().isEmpty())
    }

    @Test
    fun `tags updates replace selectors and choose cloud or auto without local pins`() = testApplication {
        val config = lab(cores = 8)
        val store = Store(config.database)
        val id = store.create("e", "0123456789abcdef", emptyList(), experiment =
            ExperimentSpec("e", listOf(mapOf("suite" to "s")), description = "d"))
        application { api(config, store, host) }
        suspend fun tags(json: String) = client.post("/jobs/$id/tags") {
            contentType(ContentType.Application.Json); setBody("""{"tags":$json}""")
        }
        assertEquals(HttpStatusCode.OK, tags("""["cloud"]""").status)
        assertEquals(Experiments.AWS_HOST, store.job(id)!!.experiment!!.host)
        for (labels in listOf("""["local"]""", """["!cloud"]""")) {
            val response = tags(labels)
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertContains(response.bodyAsText(), Placement.LOCAL_RESERVED)
            assertEquals(Experiments.AWS_HOST, store.job(id)!!.experiment!!.host)
        }
        assertEquals(HttpStatusCode.OK, tags("[]").status)
        assertEquals(Experiments.AUTO_HOST, store.job(id)!!.experiment!!.host)
        assertEquals(null, store.job(id)!!.experiment!!.nodeTags)
        for (invalid in listOf("null", "[1]", "[true]", "\"cloud\"", "{}", "[\"spot\",\"!spot\"]")) {
            assertEquals(HttpStatusCode.BadRequest, tags(invalid).status)
        }
        store.plan(id, Experiments.arms(store.job(id)!!.experiment!!).map { PlannedArm(it, "abc") },
            listOf(Problem("s", "p")), Experiments.cases(1, 1, emptyList()), listOf("true" to 1L))
        assertEquals(HttpStatusCode.Conflict, tags("""["cloud"]""").status)
        assertEquals(Experiments.AUTO_HOST, store.job(id)!!.experiment!!.host)
    }

    @Test
    fun `local selectors are refused and empty tags repair a paused unadmitted legacy pin`() = testApplication {
        val config = lab()
        val store = Store(config.database)
        val old = ExperimentSpec("old-profile", profile = ProfileMain("com.eignex.Main", classpath = listOf("tools/lib/*")),
            base = mapOf("ref" to "a".repeat(40)), description = "legacy local profile",
            nodeTags = NodeSelector(require = setOf("local"), exclude = setOf("cloud")))
        val id = store.create(old.name, "a".repeat(40), emptyList(), experiment = old)
        store.setPaused(id, true)
        application { api(config, store, host) }
        for (labels in listOf("""["local"]""", """["!cloud"]""")) {
            val refused = client.post("/experiments") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"profile","description":"test placement","base":{"ref":"${"a".repeat(40)}"},"profile":{"main":"com.eignex.Main","classpath":["tools/lib/*"]},"tags":$labels}""")
            }
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertContains(refused.bodyAsText(), Placement.LOCAL_RESERVED)
        }
        val moved = client.post("/jobs/$id/tags") {
            contentType(ContentType.Application.Json); setBody("""{"tags":[]}""")
        }
        assertEquals(HttpStatusCode.OK, moved.status)
        assertEquals(Experiments.AUTO_HOST, store.job(id)!!.experiment!!.host)
        assertEquals(null, store.job(id)!!.experiment!!.nodeTags)
        assertTrue(store.job(id)!!.paused)
    }

    @Test
    fun `repository selections can be queued independently without solver specific batching rules`() {
        val config = lab()
        val store = Store(config.database)
        testApplication {
            application { api(config, store, host) }
            for (selection in listOf("a", "b")) {
                val response = client.post("/experiments") {
                    header(HttpHeaders.ContentType, "application/json")
                    setBody("""{"name":"bench-$selection","description":"d","bench":{"manifest":"bench.json","request":{"parameters":{"selection":"$selection"}}}}""")
                }
                assertEquals(HttpStatusCode.Created, response.status)
            }
            assertEquals(2, store.active().size)
        }
    }

    @Test
    fun `opaque repository CPU settings are preserved without rewriting while retired sessionVcpus is rejected`() {
        val config = lab(cores = 8).copy(maxParallel = 6)
        val store = Store(config.database)
        testApplication {
            application { api(config, store, host) }

            val rejected = client.post("/experiments") {
                header(HttpHeaders.ContentType, "application/json")
                setBody("""{"name": "e", "description": "d", "bench":{"manifest":"bench.json"},
                    "base": {"ref": "0123456789abcdef", "param.cpus": "12"}, "sessionVcpus": 40}""")
            }
            assertEquals(HttpStatusCode.BadRequest, rejected.status)
            assertContains(rejected.bodyAsText(), "sessionVcpus")

            val created = client.post("/experiments") {
                header(HttpHeaders.ContentType, "application/json")
                setBody("""{"name": "e", "description": "d", "bench":{"manifest":"bench.json"},
                    "base": {"ref": "0123456789abcdef", "param.cpus": "12"}}""")
            }
            val body = Json.parseToJsonElement(created.bodyAsText()).jsonObject
            val job = store.job(body["id"]!!.jsonPrimitive.content.toLong())!!

            assertEquals(HttpStatusCode.Created, created.status)
            assertEquals(listOf(Experiments.AUTO_HOST, "12"), listOf(job.experiment.host, job.experiment.base["param.cpus"]))
        }
    }

    private fun lab(cores: Int = 4, cloud: String? = ""): Config {
        val root = testDir("lab")
        val queue = root.resolve("queue.json")
        if (cloud != null) writeWideExampleQueue(queue)
        return Config(dataDir = root, auth = Auth.Disabled, cores = cores, nomadQueueSettings = queue.takeIf { cloud != null })
    }

    private fun work(id: Long, host: HostPlacement, cases: Int, done: Int = 0, status: Status = Status.QUEUED, priority: Int = 0) = Job(
        id, "e$id", "main", status = status, cancelRequested = false, setupDone = true, createdAt = 0, priority = priority,
        experiment = ExperimentSpec("e", listOf(mapOf("suite" to "s")), base = mapOf("timeout" to "360000"), host = host),
        counts = CommandCounts(cases, done, 0, 0),
    )

    private fun summaryOf(config: Config, jobs: List<Job>) =
        workSummary(config.status, jobs, jobs.associate { it.id to Estimates.estimate(it, { null }, config.cores)!! })

    @Test
    fun `the work summary links to Nomad capacity without the retired pressure gauge`() {
        val summary = summaryOf(lab(cores = 10), emptyList())
        assertContains(summary, "Work scheduled</b> <span class=\"muted\">none</span>")
        assertContains(summary, "nodes and capacity")
        assertFalse("core-h for the first node" in summary)
        assertFalse("pool report" in summary)
    }

    @Test
    fun `each estimate names where its case times came from`() {
        val config = lab(cores = 8, cloud = null)
        val measured = work(1, Experiments.LAB_HOST, 100, done = 20, status = Status.RUNNING)
            .let { it.copy(counts = it.counts!!.copy(timed = 20, timedMs = 20 * 60_000)) }
        val unplanned = work(2, Experiments.LAB_HOST, 0)
        val history = { job: Job -> CaseHistory(6659, 977, 9_600.0).takeIf { job.id == 2L } }

        val page = indexPage(config.status, host, listOf(measured, unplanned), emptyList(), emptyList(), 50, null, null, history)

        // 80 cases of a minute, six at once (two auto-packed 4-vCPU sessions on 8 cores).
        assertContains(page, "≈1.3 core-h · ~14 min locally <span class=\"muted\">(measured)</span></div>")
        // 977 cases of 9.6 s, six at once: 2.6 core-h and 27 min (rounded up to the minute).
        assertContains(page, "≈2.6 core-h · ~27 min locally <span class=\"muted\">(from run 6659)</span></div>")
        assertContains(page, "~40 min for the local machine alone")
    }

    @Test
    fun `active jobs list by priority before running state, with paused at the bottom`() {
        val config = lab(cores = 8, cloud = null)
        val runningLow = work(1, Experiments.LAB_HOST, 10, status = Status.RUNNING, priority = -2)
        val runningMid = work(2, Experiments.LAB_HOST, 10, status = Status.RUNNING, priority = 0)
        val queuedHigh = work(3, Experiments.LAB_HOST, 10, status = Status.QUEUED, priority = 5)
        val waitingMid = work(4, Experiments.LAB_HOST, 10, status = Status.RUNNING, priority = 0)
        val queuedLow = work(5, Experiments.LAB_HOST, 10, status = Status.QUEUED, priority = -1)
        val pausedHigh = work(6, Experiments.LAB_HOST, 10, status = Status.QUEUED, priority = 10).copy(paused = true)
        val nodes = mapOf(
            1L to listOf(JobNode("n1", "local", null, true, "local-node")),
            2L to listOf(JobNode("n2", "local", null, true, "local-node")),
        )

        val page = indexPage(
            config.status,
            host,
            listOf(pausedHigh, queuedLow, runningLow, waitingMid, queuedHigh, runningMid),
            emptyList(),
            emptyList(),
            50,
            null,
            null,
            nodes = nodes,
        ).toString()

        // Priority DESC (running before queued within same priority): 3 (p5) -> 2 (p0 running) -> 4 (p0 waiting) -> 5 (p-1) -> 1 (p-2 running) -> 6 (paused)
        val rows = listOf(3, 2, 4, 5, 1, 6).map { page.indexOf(">e$it<") }
        assertTrue(rows.all { it >= 0 } && rows == rows.sorted(), "rows at $rows")
        assertContains(page, "#1 in the queue")
        assertContains(page, "#2 in the queue")
        assertContains(page, "#3 in the queue")
        assertContains(page, "2 running · 3 queued · 1 paused")
    }

    @Test
    fun `queue and job pages surface local host update drain for local-only jobs`() {
        val config = lab(cores = 8, cloud = null)
        Files.createDirectories(config.nativeYield.parent)
        Files.writeString(config.nativeYield, "update pending\n")
        val localWaiting = work(1, Experiments.LAB_HOST, 10, status = Status.RUNNING, priority = 101)
        val autoWaiting = work(2, Experiments.AUTO_HOST, 10, status = Status.QUEUED, priority = 0)

        val queueHtml = indexPage(config.status, host, listOf(localWaiting, autoWaiting), emptyList(), emptyList(), 50, null, null).toString()
        assertContains(queueHtml, "draining for lab update")
        assertContains(queueHtml, "waiting for a node")
        val localRow = queueHtml.substringAfter(">e1<").substringBefore(">e2<")
        assertContains(localRow, "draining for lab update")
        assertFalse(localRow.contains("waiting for a node"))

        val jobHtml = jobPage(config.status, localWaiting, false).toString()
        assertContains(jobHtml, "draining for lab update")
        assertFalse(jobHtml.contains("waiting for a node"))
    }

    @Test
    fun `queue page renders live state immediately without stale cached snapshots`() = testApplication {
        val config = Config(dataDir = testDir("queue-live"), auth = Auth.Disabled)
        val store = Store(config.database)
        application { api(config, store, host) }

        val empty = client.get("/") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()
        assertContains(empty, "Nothing running or queued.")
        assertFalse(empty.contains("Queue snapshot is"))

        val id = store.create("fresh-job", "main", listOf("true" to 10L), experiment = ExperimentSpec("fresh-job"))
        val afterCreate = client.get("/") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()
        assertContains(afterCreate, "fresh-job")
        assertContains(afterCreate, "#1 in the queue")

        store.finish(id, Status.DONE)
        val afterFinish = client.get("/") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()
        assertContains(afterFinish, "Nothing running or queued.")
        assertContains(afterFinish, "fresh-job")
    }

    @Test
    fun `a queued cloud job waits for a node unless its cancel was requested`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val spec = ExperimentSpec("e", listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST)
        fun job(id: Long, cancelRequested: Boolean) =
            Job(id, "e$id", "main", status = Status.QUEUED, cancelRequested = cancelRequested, setupDone = true, createdAt = 0, experiment = spec)

        val waiting = indexPage(config.status, host, listOf(job(1, false)), emptyList(), emptyList(), 50, null, null)
        val cancelling = indexPage(config.status, host, listOf(job(2, true)), emptyList(), emptyList(), 50, null, null)

        assertContains(waiting, "waiting for a node")
        assertContains(cancelling, "cancelling")
        assertFalse("waiting for a node" in cancelling)
    }

    @Test
    fun `active jobs show parallel runs per job while history omits the live column`() {
        val config = lab(cores = 8, cloud = null)
        val full = work(1, Experiments.AWS_HOST, 100, done = 20, status = Status.RUNNING)
        val partial = work(2, Experiments.AWS_HOST, 40, done = 10, status = Status.RUNNING)
        val starting = work(3, Experiments.AWS_HOST, 40, done = 0, status = Status.RUNNING)
        val pendingOnly = work(4, Experiments.AWS_HOST, 40, done = 0, status = Status.QUEUED)
        val queued = work(5, Experiments.LAB_HOST, 40, done = 0, status = Status.QUEUED)
        val done = work(6, Experiments.LAB_HOST, 40, done = 40, status = Status.DONE)
        val nodes = mapOf(
            1L to listOf(JobNode("n1", "node-1", "ARM64 / SVE2", false, null, slots = 4, executing = 4)),
            2L to listOf(JobNode("n2", "node-2", "ARM64 / SVE2", false, null, slots = 4, executing = 2)),
            3L to listOf(JobNode("n3", "node-3", "ARM64 / SVE2", false, null, slots = 4, executing = 0)),
        )
        val parallelism = mapOf(
            1L to JobParallelism(executing = 16, allocated = 16, pending = 0),
            2L to JobParallelism(executing = 12, allocated = 16, pending = 4),
            3L to JobParallelism(executing = 0, allocated = 8, pending = 0),
            4L to JobParallelism(executing = 0, allocated = 0, pending = 4),
        )

        val page = indexPage(
            config.status,
            host,
            listOf(full, partial, starting, pendingOnly, queued),
            emptyList(),
            listOf(done),
            50,
            null,
            null,
            nodes = nodes,
            parallelism = parallelism,
        ).toString()

        val activeSection = page.substringAfter("id=\"active\"").substringBefore("id=\"schedules-section\"")
        val historySection = page.substringAfter("id=\"history\"")
        assertContains(activeSection, "In parallel</th>")
        assertContains(activeSection, "href=\"/jobs/1/execution\" title=\"16 of 16 bound worker slots executing in parallel\"><strong class=\"RUNNING\">16</strong></a>")
        assertContains(activeSection, "<strong class=\"RUNNING\">12</strong><span class=\"parallel-cap\"> / 16</span></a><br><small class=\"muted\">+4 pending</small>")
        assertContains(activeSection, "<strong class=\"muted\">0</strong><span class=\"parallel-cap\"> / 8</span></a><br><small class=\"muted\">starting</small>")
        assertContains(activeSection, "<strong class=\"muted\">0</strong></a><br><small class=\"muted\">4 pending</small>")
        assertContains(activeSection, "<td class=\"job-parallel\"><span class=\"muted\">—</span></td>")
        assertFalse("In parallel" in historySection)
    }

    @Test
    fun `an unchecked optimum against infeasibility is a reference conflict on the sweep and absent from trend disagreements`() = testApplication {
        val config = Config(dataDir = testDir("job-ref-conflict"), auth = Auth.Disabled)
        val store = Store(config.database)
        val spec = ExperimentSpec("sweep", bench = BenchSpec("bench.json"))
        val id = store.create("sweep@abc", "main", emptyList(), experiment = spec)
        store.startForTest()
        val key = ProblemKey("meszaros-problematic", "iprob")
        val problem = BenchRuns.problem(com.eignex.lab.bench.BenchCase("iprob/1/0", attributes = mapOf(
            "suite" to "meszaros", "collection" to key.collection, "problem" to key.problem, "recordSchema" to "solver-v1",
        )))
        store.plan(id, listOf(PlannedArm(Arm("klause", emptyMap()), "abc")), listOf(problem),
            Experiments.cases(1, 1, emptyList()), listOf("true" to 1L))
        val record = """{"kind":"optimize","feasible":false,"proven":true,"budgetMs":10000,"sourceHashes":{"model":"abc"}}"""
        store.caseRecord(id, 0, record)
        store.finish(id, Status.DONE)
        val source = References.identity(Json.parseToJsonElement(record))
        val highs = Reference("highs", false, null, false, true, 10, 10000, "highs|v1", sourceIdentity = source)
        val scip = Reference("scip", false, 1.0, true, true, 10, 10000, "scip|v1", validation = "unchecked", sourceIdentity = source)
        store.references.put(listOf(key to highs, key to scip), "test")
        application { api(config, store, host) }

        val page = client.get("/jobs/$id") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()
        assertContains(page, "Unresolved reference conflicts")
        assertContains(page, "highs reports infeasible, scip reports an unchecked solution")
        assertContains(page, """href="/problem?collection=meszaros-problematic&amp;problem=iprob"""")
        assertFalse("""id="disagreements"""" in page)
        assertFalse("""data-disagreement="true"""" in page)
        val problemPage = client.get("/problem?collection=meszaros-problematic&problem=iprob") {
            header(HttpHeaders.Accept, "text/html")
        }.bodyAsText()
        assertContains(problemPage, "unresolved reference conflict")
        assertFalse("proof set aside" in problemPage)

        fun trend() = Trend.runs(TrendData.of(store), "sweep").single()
        val point = trend()
        assertEquals(0, point.disagreements)
        assertTrue(point.disagreementDetails.isEmpty() && point.disagreementsBySuite.isEmpty())
        store.references.put(listOf(key to scip.copy(validation = "valid")), "checked")
        assertEquals(1, trend().disagreements)
    }

    @Test
    fun `a bench solver job page shows reference disagreements, worse objectives, and working problem links`() = testApplication {
        val config = Config(dataDir = testDir("job-ref-disagreement"), auth = Auth.Disabled)
        val store = Store(config.database)
        val spec = ExperimentSpec("klause-sweep", bench = BenchSpec("bench.json"))
        val id = store.create("klause-sweep@abc", "main", emptyList(), experiment = spec)
        val disagreeCase = com.eignex.lab.bench.BenchCase(
            "miplib2017/foo/1/0",
            attributes = mapOf(
                "suite" to "miplib2017",
                "collection" to "miplib2017",
                "problem" to "foo",
                "recordSchema" to "solver-v1",
            ),
        )
        val worseCase = com.eignex.lab.bench.BenchCase(
            "miplib2017/bar/1/0",
            attributes = mapOf(
                "suite" to "miplib2017",
                "collection" to "miplib2017",
                "problem" to "bar",
                "recordSchema" to "solver-v1",
            ),
        )
        val problems = listOf(BenchRuns.problem(disagreeCase), BenchRuns.problem(worseCase))
        val arms = listOf(PlannedArm(Arm("base", emptyMap()), "abc"))
        store.plan(id, arms, problems, Experiments.cases(2, 1, emptyList()), listOf("true" to 1L, "true" to 1L))
        store.caseRecord(id, 0, """{"kind":"optimize","maximize":false,"feasible":true,"objective":15,"proven":true,"timeToBestMs":50,"budgetMs":10000}""")
        store.caseRecord(id, 1, """{"kind":"optimize","maximize":false,"feasible":true,"objective":25,"proven":false,"timeToBestMs":50,"budgetMs":10000}""")
        store.references.put(
            listOf(
                ProblemKey("miplib2017", "foo") to Reference("highs", false, 10.0, true, true, 100, 60_000, version = "HiGHS 1.15.1"),
                ProblemKey("miplib2017", "bar") to Reference("scip", false, 20.0, true, true, 100, 60_000, version = "scip|v1"),
            ),
            "test",
        )
        application { api(config, store, host) }

        val response = client.get("/jobs/$id") { header(HttpHeaders.Accept, "text/html") }
        val page = response.bodyAsText()

        assertContains(response.headers["Server-Timing"]!!, "references;dur=")
        assertContains(page, """<section class="disagreements" id="disagreements">""")
        assertContains(page, """href="/problem?collection=miplib2017&amp;problem=foo"""")
        assertContains(page, "base proves optimum 15.0, highs proves 10.0")
        assertContains(page, """href="#case-0">case #0</a>""")
        assertContains(page, """href="/jobs/$id/files/0.out">out</a>""")
        assertContains(page, """href="/jobs/$id/files/0.err">err</a>""")
        assertContains(page, """<section id="reference">""")
        assertContains(page, """href="#reference">Reference</a>""")
        assertContains(page, """<details class="result-diagnostics" id="worse-objectives" data-open-on-hash="worse-objectives">""")
        assertContains(page, """href="/problem?collection=miplib2017&amp;problem=bar"""")
        assertContains(page, """<th class="ref">reference</th>""")
        assertContains(page, """id="disagreements-only"""")
        assertContains(page, """class="disagreement" data-result-row="" data-search="miplib2017/miplib2017/foo/1/0" data-differ="false" data-disagreement="true"""")
        // Clicking the problem link resolves to the real /problem page with both reference and lab run.
        val problemHtml = client.get("/problem?collection=miplib2017&problem=foo") { header(HttpHeaders.Accept, "text/html") }.bodyAsText()
        assertContains(problemHtml, "highs")
        assertContains(problemHtml, "klause-sweep@abc")
    }
}
