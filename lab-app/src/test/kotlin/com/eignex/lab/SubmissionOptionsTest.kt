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

import io.ktor.client.request.post
import io.ktor.client.request.get
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubmissionOptionsTest {
    private fun input(text: String) = experimentInput(Json.parseToJsonElement(text).jsonObject)
    private fun spec(text: String) = Json.decodeFromJsonElement(ExperimentSpec.serializer(), input(text))

    @Test
    fun `only a flat tags array is accepted while historical recipes retain their original shape`() {
        val parsed = spec("""{"name":"p","tags":["arch:x86_64","!spot","arch:x86_64"]}""")
        assertEquals(NodeSelector(setOf("arch:x86_64"), setOf("spot")), parsed.nodeTags)
        assertEquals(null, spec("""{"name":"p","tags":[]}""").nodeTags)
        for (tags in listOf("null", "{}", "[1]", "[true]", "[null]", "\\\"spot\\\"", "[\\\"!\\\"]", "[\\\"spot\\\",\\\"!spot\\\"]", "[\\\"arch:arm64\\\",\\\"arch:x86_64\\\"]")) {
            assertFailsWith<IllegalArgumentException>(tags) { spec("""{"name":"p","tags":$tags}""") }
        }
        val legacy = """{"name":"old","host":"lab","auto":true,"machines":3,"nodeTags":{"require":["local"],"exclude":["spot"]}}"""
        assertFailsWith<IllegalArgumentException> { spec(legacy) }
        val restored = storedExperiment(legacy)
        assertEquals(Experiments.LAB_HOST, restored.host)
        assertEquals(NodeSelector(setOf("local"), setOf("spot")), restored.nodeTags)
        assertEquals(restored, storedExperiment(Json.encodeToString(ExperimentSpec.serializer(), restored)))
    }

    @Test
    fun `saved replay jobs remain readable while new replay requests are refused`() {
        val replay = """{"name":"replay","bench":{"manifest":"bench.json","replayJobs":{"baseline":15}}}"""
        assertEquals(mapOf("baseline" to 15L), storedExperiment(replay).work.bench?.replayJobs)
        assertContains(assertFailsWith<IllegalArgumentException> { input(replay) }.message.orEmpty(), "bench.replayJobs is retired")
        assertTrue(spec("""{"name":"fresh","bench":{"manifest":"bench.json","replayJobs":{}}}""").work.bench!!.replayJobs.isEmpty())
    }

    @Test
    fun `schedule responses round trip through tags without changing pinned policy or measured identity`() = testApplication {
        val root = testDir("schedule tags")
        val queue = writeExampleQueue(root.resolve("queue.json"))
        val config = Config(dataDir = root, auth = Auth.Disabled, nomadQueueSettings = queue)
        val store = Store(config.database)
        val original = ExperimentSpec("status-sweep", bench = BenchSpec("bench.json"), description = "regression sweep", priority = 100)
        val id = store.schedules.create(original.name, "main", original, 120)
        store.schedules.ran(id, "abc", 1)
        application { api(config, store, HostReport("test", 4, "java")) }
        val response = client.get("/schedules")
        val experiment = Json.parseToJsonElement(response.bodyAsText()).jsonArray.single().jsonObject.getValue("experiment").jsonObject
        assertEquals(listOf("local"), experiment.getValue("tags").jsonArray.map { it.jsonPrimitive.content })
        assertTrue(setOf("nodeTags", "host", "auto", "machines").none { it in experiment })
        val updated = client.post("/schedules/$id") {
            contentType(ContentType.Application.Json); setBody("""{"experiment":$experiment}""")
        }
        assertEquals(HttpStatusCode.OK, updated.status)
        val saved = store.schedules.all().single()
        assertEquals(original, saved.experiment)
        assertEquals("abc", saved.lastSha)
        val auto = scheduleInput(Json.parseToJsonElement("""{"experiment":{"name":"nightly"}}""").jsonObject)
        assertEquals(Experiments.AUTO_HOST, Json.decodeFromJsonElement(ExperimentSpec.serializer(), auto.getValue("experiment")).host)
    }

    @Test
    fun `measurement modes are canonical stored settings with the requested recording behavior`() {
        val modes = mapOf(
            "none" to Measurement.NONE,
            "resources" to Measurement.RESOURCES,
            "jfr" to Measurement.JFR,
            "compilation" to Measurement.COMPILATION,
            "compilation+log" to Measurement.COMPILATION_LOG,
        )
        val fingerprints = mutableSetOf<String>()
        for ((name, mode) in modes) {
            val experiment = spec("""{"measurement":"$name","name":"e","problems":{"suite":"s"}}""")
            assertEquals(mode, experiment.measurement)
            assertEquals(mode != Measurement.NONE, experiment.measuresCli)
            assertEquals(name in setOf("jfr", "compilation", "compilation+log"), experiment.recordsCliJfr)
            assertEquals(when (name) { "compilation" -> "jfr"; "compilation+log" -> "jfr+log"; else -> null }, experiment.compilationRecording)
            val stored = Json.encodeToString(ExperimentSpec.serializer(), experiment)
            assertEquals(experiment, Json.decodeFromString<ExperimentSpec>(stored))
            assertEquals(name != "none", "measurement" in Json.parseToJsonElement(stored).jsonObject)
            assertTrue(fingerprints.add(Experiments.fingerprint(experiment)))
        }
        assertEquals(Json.parseToJsonElement("""{"name":"ordinary"}"""), input("""{"name":"ordinary"}"""))
    }

    @Test
    fun `removed recording keys and unknown modes are rejected instead of interpreted as aliases`() {
        for (fields in listOf(
            "\"profileCli\":true",
            "\"profileCli\":false,\"measurement\":\"jfr\"",
            "\"measureCliResources\":true",
            "\"profileCompilation\":\"jfr\"",
            "\"measurement\":\"unknown\"",
            "\"measurement\":true",
        )) assertFailsWith<IllegalArgumentException>(fields) {
            spec("""{"name":"e","problems":{"suite":"s"},$fields}""")
        }
        val profile = spec("""{"name":"e","measurement":"jfr","profile":{"main":"com.eignex.Main","classpath":["tools/lib/*"]}}""")
        assertFailsWith<IllegalArgumentException> { Experiments.validate(profile, 4) }
    }

    @Test
    fun `CLI instrumentation belongs to the repository request while native capture is worker owned`() {
        val bench = BenchSpec("bench.json", com.eignex.lab.bench.BenchRequest(mapOf("measurement" to "jfr")))
        for (mode in Measurement.entries) {
            val experiment = ExperimentSpec("e", bench = bench, measurement = mode, sessionVcpus = 4)
            if (mode == Measurement.NONE || mode == Measurement.NATIVE_STARTUP) Experiments.validate(experiment, 4)
            else assertFailsWith<IllegalArgumentException> { Experiments.validate(experiment, 4) }
        }
    }

    @Test
    fun `a refused bench says what it refused`() {
        val bench = BenchSpec("bench.json")
        for ((spec, message) in listOf(
            ExperimentSpec("e", bench = bench, repeats = 0) to "repeats must be between 1 and 100",
            ExperimentSpec("e", bench = bench.copy(replayJobs = mapOf("a" to 1))) to "bench.replayJobs replays frozen cases",
        )) assertContains(assertFailsWith<IllegalArgumentException> { Experiments.validate(spec, 4) }.message.orEmpty(), message)
    }

    @Test
    fun `opaque recording requests survive immediate submissions and schedule edits`() = testApplication {
        val root = testDir("measurement api")
        val queue = writeExampleQueue(root.resolve("queue.json"))
        // vcpus are capped at the local cores; fix them so the assertion does not depend on the runner's size.
        val config = Config(dataDir = root, auth = Auth.Disabled, nomadQueueSettings = queue, cores = 8)
        val store = Store(config.database)
        val schedule = store.schedules.create("nightly", "main", ExperimentSpec("e", description = "d", bench = BenchSpec("bench.json")), 3600)
        application { api(config, store, HostReport("test", 4, "java")) }
        val created = client.post("/experiments") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"e","description":"record resources","bench":{"manifest":"bench.json","request":{"parameters":{"measurement":"resources"}}},"base":{"ref":"0123456789abcdef"}}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        assertEquals("resources", store.active().single().experiment!!.work.bench!!.request.parameters["measurement"])
        val updated = client.post("/schedules/$schedule") {
            contentType(ContentType.Application.Json)
            setBody("""{"experiment":{"name":"e","description":"record compilations","bench":{"manifest":"bench.json","request":{"parameters":{"measurement":"compilation+log"}}},"sessionVcpus":4}}""")
        }
        assertEquals(HttpStatusCode.OK, updated.status)
        assertEquals("compilation+log", store.schedules.all().single().experiment.work.bench!!.request.parameters["measurement"])
        assertEquals(4, store.schedules.all().single().experiment.sessionVcpus)
        val rejected = client.post("/experiments") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"bad","description":"d","bench":{"manifest":"bench.json"},"measurement":"jfr"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, rejected.status)
        assertContains(rejected.bodyAsText(), "bench jobs refuse measurement jfr")
    }

    @Test
    fun `frozen rows check provable width and defer planner resources while retaining automatic placement`() = testApplication {
        val root = testDir("frozen placement")
        val queue = writeExampleQueue(root.resolve("queue.json"))
        val config = Config(dataDir = root, auth = Auth.Disabled, nomadQueueSettings = queue, cores = 2)
        val store = Store(config.database)
        application { api(config, store, HostReport("test", 4, "java")) }

        suspend fun submit(sessionVcpus: Int?, frozen: Boolean = true, simultaneous: Boolean = true) = client.post("/experiments") {
            val cases = if (frozen) """[{"id":"one","resources":{"cpus":8,"memoryMiB":65536,"timeoutSeconds":360000,
                "requiredTags":["simd:sve"]}}]""" else "[]"
            contentType(ContentType.Application.Json)
            setBody("""{"name":"frozen","description":"check resource admission","simultaneousArms":$simultaneous,
                "sessionVcpus":$sessionVcpus,"base":{"ref":"0123456789abcdef"},"grid":{"param.mode":["before","after"]},
                "bench":{"manifest":"bench.json","frozenCases":$cases}}""")
        }
        val narrow = submit(2)
        assertEquals(HttpStatusCode.BadRequest, narrow.status)
        assertContains(narrow.bodyAsText(), "raise sessionVcpus to at least 3")
        assertTrue(store.active().isEmpty())

        val exact = submit(null)
        assertEquals(HttpStatusCode.Created, exact.status, exact.bodyAsText())
        val job = store.active().single()
        assertEquals(HostPlacement.AUTO, job.experiment.host)
        assertEquals(3, job.sessionVcpus)
        assertTrue(store.execution.sessions(job.id).isEmpty())

        val sequential = submit(null, simultaneous = false)
        assertEquals(HttpStatusCode.Created, sequential.status, sequential.bodyAsText())
        assertEquals(1, store.active().last().sessionVcpus)

        for (deferred in listOf(submit(2, frozen = false), submit(2, simultaneous = false)))
            assertEquals(HttpStatusCode.Created, deferred.status, deferred.bodyAsText())
    }

    @Test
    fun `frozen reference hours count every arm and repeat and only require confirmation above the limit`() = testApplication {
        val root = testDir("frozen hours")
        val queue = writeExampleQueue(root.resolve("queue.json"))
        val config = Config(dataDir = root, auth = Auth.Disabled, nomadQueueSettings = queue, cores = 4, maxExperimentHours = 1)
        val store = Store(config.database)
        application { api(config, store, HostReport("test", 4, "java")) }

        suspend fun submit(timeoutMs: Int, confirm: Boolean = false, frozen: Boolean = true, mixed: Boolean = false) =
            client.post("/experiments") {
                val cases = if (frozen) """[{"id":"one","attributes":{"seed":"5"}},{"id":"two","attributes":{"seed":"9"}}]""" else "[]"
                val after = if (mixed) """{"label":"after"}""" else
                    """{"label":"after","backend":"reference","solver":"kissat","timeout":"$timeoutMs"}"""
                contentType(ContentType.Application.Json)
                setBody("""{"name":"hours","description":"check hours admission","repeats":2,"repeatOrder":"pass",
                    "sessionVcpus":3,"confirm":$confirm,"base":{"ref":"0123456789abcdef"},
                    "configs":[{"label":"before","backend":"reference","solver":"kissat","timeout":"$timeoutMs"},$after],
                    "bench":{"manifest":"bench.json","frozenCases":$cases}}""")
            }
        // The reference wrapper uses twice the solver time budget and adds 120 seconds.
        val above = submit(390_500)
        assertEquals(HttpStatusCode.BadRequest, above.status)
        assertContains(above.bodyAsText(), "8 cases could take ${(8.0 * 901 / 2) / 3600} h")
        assertContains(above.bodyAsText(), "resubmit with confirm=true")
        val mixed = submit(840_000, mixed = true)
        assertEquals(HttpStatusCode.BadRequest, mixed.status)
        assertContains(mixed.bodyAsText(), "the estimate for 8 cases is at least")
        assertTrue(store.active().isEmpty())

        for (accepted in listOf(submit(390_000), submit(390_500, confirm = true), submit(390_500, frozen = false)))
            assertEquals(HttpStatusCode.Created, accepted.status, accepted.bodyAsText())
    }

    @Test
    fun `client accepts only consolidated options and passes main arguments literally`() {
        val root = testDir("submission client")
        try {
            root.resolve("curl").apply { writeText("#!/bin/sh\ncat\n"); toFile().setExecutable(true) }
            fun command(vararg args: String): Pair<Int, String> = labClient("http://example.invalid", "fixture-password", (if (args.firstOrNull() == "profile") listOf("profile", "--repo", "Eignex/example", "--classpath", "tools/lib/*") + args.drop(1) else args.toList()))
                .redirectErrorStream(true).apply { environment()["PATH"] = "$root:${System.getenv("PATH")}" }.start().let { process ->
                    val output = process.inputStream.bufferedReader().readText()
                    process.waitFor() to output
                }
            fun payload(vararg args: String): JsonObject {
                val (exit, output) = command(*args)
                assertEquals(0, exit, output)
                return Json.parseToJsonElement(output).jsonObject
            }
            val capture = payload("profile", "--tags", "arch:arm64, simd:sme,!spot", "--tags", "dedicated", "--timeout", "900",
                "com.eignex.Main", "main", "SME run", "--", "--mode=small", "literal value")
            assertEquals(listOf("!spot", "arch:arm64", "dedicated", "simd:sme"), capture["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("900000", capture["base"]!!.jsonObject["timeout"]!!.jsonPrimitive.content)
            assertEquals(listOf("--mode=small", "literal value"), capture["profile"]!!.jsonObject["args"]!!.jsonArray.map { it.jsonPrimitive.content })

            val modern = payload("profile", "--timeout", "600", "com.eignex.Main", "main", "JFR run", "--", "--mode=small", "literal value")
            assertEquals("600000", modern["base"]!!.jsonObject["timeout"]!!.jsonPrimitive.content)
            assertEquals(listOf("--mode=small", "literal value"), modern["profile"]!!.jsonObject["args"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(2, command("profile", "com.eignex.Main", "main", "JFR run", "local", "600", "--mode=small").first)
            for (flag in listOf("--require-tag", "--exclude-tag")) {
                assertEquals(2, command("profile", flag, "spot", "com.eignex.Main", "main", "bad").first)
            }
            val defaults = payload("profile", "com.eignex.Main", "main", "JFR run", "--", "--mode=small")
            assertFalse("timeout" in defaults["base"]!!.jsonObject)
            assertEquals("--mode=small", defaults["profile"]!!.jsonObject["args"]!!.jsonArray.single().jsonPrimitive.content)

            val file = root.resolve("experiment.json")
            file.writeText("""{"name":"e","tags":["fast-ssd"]}""")
            val run = payload("run", "--tags", "simd:avx2,!spot", "--measurement", "compilation", file.toString())
            assertEquals("compilation", run["measurement"]!!.jsonPrimitive.content)
            assertEquals(listOf("!spot", "fast-ssd", "simd:avx2"), run["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(listOf("!spot", "arch:x86_64"), payload("tags", "7", "arch:x86_64,!spot")["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(0, payload("tags", "7")["tags"]!!.jsonArray.size)
            assertEquals(2, command("koblas", "main", "retired capture").first)
            assertEquals(2, command("host", "7", "auto").first)
            assertEquals(2, command("machines", "7", "2").first)
            assertEquals(2, command("profile", "--tags", "simd:avx2,,!spot", "com.eignex.Main", "main", "bad").first)
        } finally { root.toFile().deleteRecursively() }
    }
}
