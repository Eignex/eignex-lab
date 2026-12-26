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

import com.eignex.lab.bench.*
import java.nio.file.Files
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import kotlin.test.*

class BenchRunsTest {
    @Test fun `source snapshots are explicit and invalid history contracts fail admission`() {
        assertTrue(BenchRuns.sourceHistory("{}"))
        assertTrue(BenchRuns.sourceHistory("""{"sourceHistory":"full"}"""))
        assertFalse(BenchRuns.sourceHistory("""{"sourceHistory":"snapshot"}"""))
        for (value in listOf("null", "true", "1", "{}", "\"shallow\"")) {
            assertTrue(assertFailsWith<IllegalArgumentException> { BenchRuns.sourceHistory("{\"sourceHistory\":$value}") }.rejectsAdmission)
        }
    }

    @Test fun `cross build contracts freeze host capabilities independently of execution and preserve old wire identities`() {
        val execution = NodeSelector(require = setOf("cloud", "arch:arm64", "simd:sve", "rack:one"), exclude = setOf("spot", "simd:avx2"))
        val declaration = BenchRuns.preparation("""{"preparation":{"requiredTags":["platform:linux","arch:x86_64"],"target":{"os":"linux","arch":"arm64"}}}""")!!
        val selector = declaration.selector(execution)
        assertEquals(setOf("cloud", "rack:one", "platform:linux", "arch:x86_64"), selector.require)
        assertEquals(setOf("spot"), selector.exclude)
        assertEquals(CapacityMarket.ON_DEMAND, NodeTags.market(selector))
        val spec = ExperimentSpec("cross-build", bench = BenchSpec("bench.json"), nodeTags = execution)
        val arm = PlannedArm(Experiments.arms(spec).single(), "a".repeat(40))
        val plain = WorkerBundle("b".repeat(64), listOf(InputFile("fixture", "c".repeat(64), 0)), spec.repository, arm.sha,
            "linux", "amd64", "test", build = WorkerBuild(benchManifest = "bench.json", requiredTags = setOf("arch:arm64")))
        val legacy = WorkManifest("prepare", "release", spec, listOf(arm), emptyList(), listOf(plain), ResourceBudget(1000, 1024), preparationTimeoutSec = 60)
        val previous = Json.encodeToString(legacy)
        assertEquals("""{"benchManifest":"bench.json","requiredTags":["arch:arm64"]}""", Json.encodeToString(plain.build))
        assertEquals(3, legacy.schemaVersion); assertEquals(execution, legacy.placementTags)
        val cross = legacy.copy(bundles = listOf(plain.copy(build = plain.build!!.copy(preparation = declaration))), schemaVersion = 6)
        assertEquals(selector, cross.placementTags)
        assertEquals(cross, Json.decodeFromString<WorkManifest>(Json.encodeToString(cross)))
        assertEquals(previous, Json.encodeToString(Json.decodeFromString<WorkManifest>(previous)))
        assertFailsWith<IllegalArgumentException> { cross.copy(schemaVersion = 5) }
        val pool = CapacityPool("host", "x86-host", 16, 32768, 1, setOf("arch:x86_64", "rack:one"), market = CapacityMarket.ON_DEMAND)
        val template = NomadBatchJob("host", NomadPlatform.LINUX, pool.nodeClass, NomadCpuCapacity(16000, 16), legacy.budget,
            listOf("worker"), "registry/worker@sha256:" + "d".repeat(64), statusHostVolume = "lab-status")
        val queue = NomadQueueSettings("release", "http://127.0.0.1:8091", listOf(NomadQueueTarget(template, pool.tags, pool.market)))
        val cluster = ClusterSettings(queue, CapacitySettings(listOf(pool), 16))
        Placement.admit(cluster, cross, template, 4, 4)
        assertFailsWith<IllegalArgumentException> { Placement.admit(cluster, legacy, template, 4, 4) }
        assertNull(BenchRuns.preparation("""{"runtime":{"requiredTags":["arch:arm64"]}}"""))
    }

    @Test fun `preparation contracts reject purchasing overrides unsupported platforms and incompatible targets`() {
        val target = WorkerBuildTarget("linux", "arm64")
        for (tags in listOf(setOf("platform:linux", "spot"), setOf("platform:linux", "cloud"), setOf("platform:mac"), emptySet())) {
            assertFailsWith<IllegalArgumentException> { WorkerPreparation(tags, target) }
        }
        assertFailsWith<IllegalArgumentException> { WorkerBuildTarget("windows", "arm64") }
        assertFailsWith<IllegalArgumentException> { WorkerBuildTarget("linux", "x86_64") }
        val contract = WorkerPreparation(setOf("platform:linux", "arch:x86_64"), target)
        target.validateRequirements(setOf("arch:arm64", "platform:linux", "simd:sve"))
        for (tags in listOf(setOf("arch:x86_64"), setOf("platform:mac"))) {
            assertFailsWith<IllegalArgumentException> { WorkerBuild(benchManifest = "bench.json", requiredTags = tags, preparation = contract) }
        }
        assertFailsWith<IllegalArgumentException> { WorkerBuild(preparation = contract) }
        for (text in listOf("""{"preparation":{}}""", """{"preparation":{"requiredTags":false,"target":{"os":"linux","arch":"arm64"}}}""")) {
            val failure = assertFailsWith<IllegalArgumentException> { BenchRuns.preparation(text) }
            assertTrue(failure.rejectsAdmission, "bad committed declarations cannot become infrastructure retries")
        }
    }

    @Test fun `adapter resource mode encloses runtime preflight and the frozen SDK invocation`() {
        val root = testDir("bench-adapter-resources")
        try {
            val entry = BenchEntryPoint("com.eignex.tools.AdapterKt", listOf("build/lib/*"), listOf(":tools:prepare"), listOf("-Xmx256m"))
            Files.writeString(root.resolve("bench.json"), BenchProtocol.json.encodeToString(entry))
            val spec = BenchSpec("bench.json", BenchRequest(mapOf("literal" to "fixed")), adapterResources = true)

            val command = BenchRuns.command(root, spec, 7, root.resolve("corpus"), "Eignex/tools")

            assertContains(command, "exec /usr/bin/time --quiet")
            assertContains(command, "cases/7/adapter-resources.txt")
            assertContains(command, "bash -c")
            assertContains(command, "com.eignex.tools.AdapterKt")
            assertContains(command, "bench-case.json")
            assertTrue(BenchRuns.runtime(root, spec).requiredTags.isEmpty(), "recording resources pins no platform")
            assertContains(BenchRuns.command(root, spec, 7, root.resolve("corpus"), "Eignex/tools", "/opt/homebrew/bin/gtime"),
                "exec /opt/homebrew/bin/gtime --quiet")
            assertEquals(spec.request, BenchRuns.request(spec, Arm("base", emptyMap())))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `adapter resources need no placement selector and record with the platform's GNU time`() {
        val spec = ExperimentSpec("bench", bench = BenchSpec("bench.json", adapterResources = true))

        Experiments.validate(spec, 4)
        Experiments.validate(spec.copy(nodeTags = NodeSelector(require = setOf("platform:linux"))), 4)
        assertEquals("/usr/bin/time", AdapterResources.timer("linux") { false })
        assertEquals("/usr/local/bin/gtime", AdapterResources.timer("mac") { it == "/usr/local/bin/gtime" })
        assertEquals("/opt/homebrew/bin/gtime", AdapterResources.timer("mac") { true })
        assertNull(AdapterResources.timer("mac") { false }, "macOS's own time has no --format")
    }

    @Test fun `adapter resources do not relabel a reference invocation as an SDK measurement`() {
        val spec = ExperimentSpec("bench", bench = BenchSpec("bench.json", adapterResources = true),
            nodeTags = NodeSelector(require = setOf("platform:linux")),
            base = mapOf("backend" to "reference", "solver" to "fixture"))

        assertFailsWith<IllegalArgumentException> { Experiments.validate(spec, 4) }
    }

    @Test fun `adapter instrumentation changes comparison identity without changing the suite request`() {
        val ordinary = ExperimentSpec("bench", bench = BenchSpec("bench.json", BenchRequest(mapOf("seed" to "1"))))
        val measured = ordinary.copy(bench = ordinary.work.bench!!.copy(adapterResources = true))

        assertNotEquals(Experiments.fingerprint(ordinary), Experiments.fingerprint(measured))
        assertEquals(ordinary.work.bench!!.request, measured.work.bench!!.request)
    }

    @Test fun `adapter resource manifests fence workers that cannot execute the measurement contract`() {
        val spec = ExperimentSpec("bench", bench = BenchSpec("bench.json", adapterResources = true),
            nodeTags = NodeSelector(require = setOf("platform:linux")))
        val arm = PlannedArm(Experiments.arms(spec).single(), "a".repeat(40))
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("fixture", "c".repeat(64), 0)), spec.repository, arm.sha, "linux", "amd64", "test")

        val manifest = WorkManifest("prepare", "release", spec, listOf(arm), emptyList(), listOf(bundle),
            ResourceBudget(1000, 1024), preparationTimeoutSec = 60)

        assertEquals(4, manifest.schemaVersion)
        assertFailsWith<IllegalArgumentException> { manifest.copy(schemaVersion = 3) }
    }

    @Test fun `bench command preserves frozen parameters and uses only repository runtime flags`() {
        val root = testDir("bench-runs")
        try {
            val entry = BenchEntryPoint("com.eignex.tools.AdapterKt", listOf("build/lib/*"), listOf(":tools:prepare"), listOf("-Xmx256m"))
            Files.writeString(root.resolve("bench.json"), BenchProtocol.json.encodeToString(entry))
            val case = BenchCase("case with spaces", mapOf("argv" to "['literal $ value']"))
            val file = BenchRuns.writeCase(root.resolve("attempt"), 7, case)
            val command = BenchRuns.command(root, BenchSpec("bench.json"), 7, root.resolve("corpus"), "Eignex/tools")
            assertContains(command, "LAB_CORPUS=")
            assertContains(command, "bench-case.json")
            assertFalse("literal $ value" in command)
            assertEquals(case, BenchProtocol.json.decodeFromString<BenchCase>(Files.readString(file)))
            assertContains(command, "-Xmx256m")
            assertFalse("StartFlightRecording" in command || "jdk.incubator.vector" in command)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `solver domain records preserve exact objectives witnesses and provenance`() {
        val case = BenchCase("solver", attributes = mapOf("recordSchema" to "solver-v1"))
        val domain = buildJsonObject { put("solver", "klause"); put("exactObjective", "9007199254740993"); put("finalWitness", "x = 9007199254740993"); putJsonObject("buildProvenance") { put("fingerprint", "build") } }
        val result = BenchResult(case.id, details = domain)
        val record = Json.parseToJsonElement(BenchRuns.record(BenchProtocol.json.encodeToString(result), case, 0)).jsonObject
        assertEquals(domain, JsonObject(record - "labBench"))
        assertEquals(result, BenchRuns.result(record.toString()))
        assertEquals(result, BenchRuns.result(record))
        assertFailsWith<IllegalArgumentException> { BenchRuns.record(BenchProtocol.json.encodeToString(result.copy(caseId = "wrong")), case, 0) }
    }

    @Test fun `solver adapter exceptions can retain a generic failure without a domain record`() {
        val case = BenchCase("solver", attributes = mapOf("recordSchema" to "solver-v1"))
        val failure = BenchResult(case.id, BenchStatus.FAILED, message = "CLI missing")
        val encoded = BenchProtocol.json.encodeToString(failure)
        assertEquals(failure, BenchRuns.result(BenchRuns.record(encoded, case, 1)))
        assertEquals(failure, BenchRuns.result(Json.parseToJsonElement(encoded)))
        assertFailsWith<IllegalArgumentException> { BenchRuns.record(encoded, case, 0) }
        assertNull(Outcome.of(BenchProtocol.json.parseToJsonElement(encoded)))
    }

    @Test fun `missing malformed and contradictory results fail without preventing artifact transfer`() {
        val case = BenchCase("p")
        listOf(null, "broken json", BenchProtocol.json.encodeToString(BenchResult("wrong"))).forEach { text ->
            val result = BenchRuns.executionRecord(text, case, 0)
            assertEquals(70, result.exit)
            assertEquals(BenchStatus.FAILED, BenchRuns.result(result.json)!!.status)
        }
        assertEquals(124, BenchRuns.executionRecord(null, case, 124).exit)
        val contradiction = BenchRuns.executionRecord(BenchProtocol.json.encodeToString(BenchResult(case.id)), case, 7)
        assertEquals(7, contradiction.exit)
        assertEquals(BenchStatus.FAILED, BenchRuns.result(contradiction.json)!!.status)
    }

    @Test fun `bench schedules retain their explicit check policy without legacy runtime options`() {
        val unchecked = ExperimentSpec("bench", bench = BenchSpec("bench.json"))
        val checked = unchecked.copy(bench = unchecked.work.bench!!.copy(sourceValidation = true))
        for (spec in listOf(unchecked, checked)) {
            val scheduled = ValidationRequest.scheduled(spec)
            assertEquals(spec, scheduled)
            Experiments.validate(scheduled, 4)
            assertEquals(spec.work.bench!!.sourceValidation, ValidationRequest.requested(scheduled))
            assertEquals(spec.work.bench!!.sourceValidation, ValidationRequest.requested(scheduled, emptyMap()))
        }
        assertNotEquals(Experiments.fingerprint(unchecked), Experiments.fingerprint(checked))
    }

    @Test fun `bench run deadline is explicit bounded and persists without changing the adapter request`() {
        val bench = BenchSpec("bench.json", BenchRequest(mapOf("timeout-ms" to "500")), runTimeoutSec = 30, sourceValidation = true)
        val spec = ExperimentSpec("bench", bench = bench)
        Experiments.validate(spec, 4)
        assertEquals(30L, Experiments.runTimeoutSec(spec))
        assertEquals(spec, storedExperiment(Json.encodeToString(spec)))
        val unlimited = spec.copy(bench = bench.copy(runTimeoutSec = null))
        assertNull(Experiments.runTimeoutSec(unlimited))
        assertEquals(Experiments.fingerprint(unlimited), Experiments.fingerprint(spec))
        for (limit in listOf(0L, -1L, 7201L)) assertFailsWith<IllegalArgumentException> { bench.copy(runTimeoutSec = limit) }
    }

    @Test fun `resolved corpus inputs stay pinned after relocation`() {
        val root = testDir("bench-inputs")
        try {
            val source = Files.createDirectories(root.resolve("source"))
            val corpus = Files.createDirectories(root.resolve("corpus"))
            val file = corpus.resolve("model.cnf"); Files.writeString(file, "p cnf 1 0")
            val case = BenchCase("p", inputs = listOf(BenchInput("model.cnf", BenchInputRoot.CORPUS, "model", hashFile(file))))
            BenchRuns.validateInputs(case, source, corpus)
            assertEquals("lab-corpus/model.cnf", BenchRuns.problem(case).model)
            Files.writeString(file, "changed")
            assertFailsWith<IllegalArgumentException> { BenchRuns.validateInputs(case, source, corpus) }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `a missing bench input fails its case instead of looking like a transient filesystem error`() {
        val root = testDir("bench-missing-input")
        try {
            val source = Files.createDirectories(root.resolve("source"))
            val corpus = Files.createDirectories(root.resolve("corpus"))
            val case = BenchCase("p", inputs = listOf(BenchInput("build/lab-inputs/x/model.opb", BenchInputRoot.SOURCE, "model", "a".repeat(64))))
            val failure = assertFailsWith<IllegalArgumentException> { BenchRuns.validateInputs(case, source, corpus) }
            assertEquals("bench input missing: source/build/lab-inputs/x/model.opb", failure.message)
            val record = BenchRuns.inputFailure(case, failure)
            assertEquals(BenchRuns.INPUT_UNUSABLE_EXIT, record.exit)
            val result = BenchProtocol.json.decodeFromString(BenchResult.serializer(), record.json)
            assertEquals(BenchStatus.FAILED, result.status)
            assertEquals("p", result.caseId)
            assertEquals("Unusable bench input: bench input missing: source/build/lab-inputs/x/model.opb", result.message)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `bench manifests explicitly fence workers that only understand solver manifests`() {
        val spec = ExperimentSpec("bench", bench = BenchSpec("bench.json"))
        val arm = PlannedArm(Experiments.arms(spec).single(), "a".repeat(40))
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("fixture", "c".repeat(64), 0)), spec.repository, arm.sha, "linux", "amd64", "test")
        val manifest = WorkManifest("prepare", "release", spec, listOf(arm), emptyList(), listOf(bundle), ResourceBudget(1000, 1024), preparationTimeoutSec = 60)
        val encoded = Json.encodeToString(manifest)
        assertEquals(3, Json.parseToJsonElement(encoded).jsonObject.getValue("schemaVersion").jsonPrimitive.int)
        assertFailsWith<IllegalArgumentException> { manifest.copy(schemaVersion = 1) }
    }

    @Test fun `generic metrics and artifact links appear without solver verdicts`() {
        val root = testDir("bench-page")
        try {
            val config = Config(dataDir = root, auth = Auth.Disabled)
            val store = Store(config.database)
            val spec = ExperimentSpec("bench", bench = BenchSpec("bench.json"))
            val job = store.job(store.create("bench", "main", emptyList(), experiment = spec))!!
            val result = BenchResult("p", metrics = listOf(BenchMetric("rate", 12.0, "ops/s", MetricDirection.HIGHER)),
                artifacts = listOf(BenchArtifact("report/raw data.csv")))
            val cases = listOf(CaseResult(0, Status.DONE, BenchRuns.problem(BenchCase("p")), "base",
                record = BenchProtocol.json.encodeToJsonElement(BenchResult.serializer(), result)))
            val page = jobPage(config.status, job, false, cases = cases)
            assertContains(page, "Bench results")
            assertContains(page, "ops/s")
            assertContains(page, "report/raw%20data.csv")
            assertContains(BenchRuns.metricsCsv(cases), "\"rate\",\"12.0\",\"ops/s\",\"higher\"")
            assertNull(Outcome.of(cases.single().record))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `placement reserves declared CPUs and memory and rejects incompatible targets`() {
        val root = testDir("bench-budget")
        try {
            val store = Store(root.resolve("lab.db"))
            val spec = ExperimentSpec("bench", bench = BenchSpec("bench.json"))
            val job = store.job(store.create("bench", "main", emptyList(), experiment = spec))!!
            val target = NomadQueueTarget(NomadBatchJob("template", NomadPlatform.LINUX, "fixture", NomadCpuCapacity(8000, 8), ResourceBudget(8000, 8192), listOf("worker"), "registry/worker@sha256:" + "d".repeat(64)), setOf("arch:x86_64"))
            val settings = NomadQueueSettings("release", "http://localhost:8091", listOf(target))
            val case = BenchCase("parallel", resources = BenchResources(4, 2048, 10, setOf("platform:linux", "arch:x86_64")))
            assertEquals(ResourceBudget(4000, 2560), settings.solveBudget(target, job, BenchPlan(listOf(case))))
            assertNull(settings.solveBudget(target, job, BenchPlan(listOf(case.copy(resources = case.resources.copy(requiredTags = setOf("platform:mac")))))))
            assertNull(settings.solveBudget(target, job, BenchPlan(listOf(case.copy(resources = case.resources.copy(memoryMiB = 8192))))))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `solver-v1 record rejects spoofed labCheck and labOptimumClaim and runtime blocks preload env vars`() {
        val case = BenchCase("p", attributes = mapOf("recordSchema" to "solver-v1"))
        for (reserved in listOf("labBench", "labCheck", "labOptimumClaim")) {
            val payload = BenchProtocol.json.encodeToString(BenchResult(
                caseId = "p", status = BenchStatus.SUCCESS,
                details = buildJsonObject {
                    put("solver", "klause")
                    put(reserved, buildJsonObject { put("state", "valid") })
                },
            ))
            assertFailsWith<IllegalArgumentException> { BenchRuns.record(payload, case, 0) }
        }
        for (envVar in listOf("_JAVA_OPTIONS", "LD_PRELOAD", "DYLD_INSERT_LIBRARIES", "CLASSPATH")) {
            assertFailsWith<IllegalArgumentException> {
                BenchRuns.Runtime(environment = mapOf(envVar to "x")).validate()
            }
        }
    }
}
