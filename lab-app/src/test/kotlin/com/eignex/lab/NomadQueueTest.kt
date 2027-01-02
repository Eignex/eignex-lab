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

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.*

class NomadQueueTest {
    @Test fun `packed source readiness is explicit and old frozen queue settings preserve their transport`() {
        val original = Json.encodeToString(settings)
        assertFalse(original.contains("packedSourceSnapshots"))
        assertFalse(Json.decodeFromString<NomadQueueSettings>(original).packedSourceSnapshots)
        val enabled = settings.copy(packedSourceSnapshots = true)
        assertTrue(Json.decodeFromString<NomadQueueSettings>(Json.encodeToString(enabled)).packedSourceSnapshots)
    }

    @Test fun `committed selection sources reach the prepare manifest only once enabled`() {
        val source = "committed:" + "c".repeat(64)
        var reads = 0
        fun admit(policy: NomadQueueSettings): WorkManifest {
            val id = job()
            NomadQueue(config, store, backend, artifacts, policy, { true }, nativeAllowed = { true }, source = { job, targets, _ ->
                Experiments.arms(job.experiment!!).map { PlannedArm(it, "a".repeat(40)) } to targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            }, selectionSources = { _, arms -> reads++; arms.associate { it.sha to source } }).reconcile()
            return store.execution.manifest(store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE }.id)
        }
        val older = admit(settings)
        assertEquals(0, reads); assertTrue(older.selectionSources.isEmpty()); assertTrue(older.schemaVersion < 10)
        assertFalse(Json.encodeToString(settings).contains("committedSelectionKeys"))
        val enabled = admit(settings.copy(committedSelectionKeys = true))
        assertEquals(1, reads)
        assertEquals(mapOf("a".repeat(40) to source), enabled.selectionSources)
        assertEquals(10, Json.decodeFromString<WorkManifest>(Json.encodeToString(enabled)).schemaVersion)
        assertFailsWith<IllegalArgumentException> { enabled.copy(selectionSources = mapOf("b".repeat(40) to source)) }
        assertFailsWith<IllegalArgumentException> { enabled.copy(selectionSources = mapOf("a".repeat(40) to "commit:x")) }
    }

    @Test fun `journal pressure permits preparation and planning then holds only new solves without source churn`() {
        solveAdmissionAllowed = false
        val id = job(wide); val admission = queue()
        admission.reconcile()
        assertEquals(listOf(ExecutionClass.PREPARE), store.execution.sessions(id).map { it.executionClass })
        prepare(id, 6)
        repeat(5) { admission.reconcile() }
        assertTrue(store.job(id)!!.setupDone); assertEquals(6, store.job(id)!!.commands.size)
        assertEquals(1, publications); assertEquals(1, store.execution.accepted(id).size)
        assertTrue(store.execution.sessions(id).none { it.executionClass == ExecutionClass.SOLVE })
        assertFalse(store.job(id)!!.paused)
        val accepted = store.execution.acceptedPreparation(id)
        solveAdmissionAllowed = true; admission.reconcile()
        assertTrue(store.execution.sessions(id).any { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN })
        assertEquals(accepted, store.execution.acceptedPreparation(id)); assertEquals(1, publications)
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `a target that conflicts with execution placement is refused before allocating or retrying`() {
        val host = settings.targets.single { !it.native }
        val runtime = host.copy(template = host.template.copy(nodeClass = "arm-runtime"), tags = setOf("arch:arm64", "simd:sve"))
        val policy = settings.copy(targets = listOf(host, runtime))
        val id = job(ExperimentSpec("bad-cross-target", bench = BenchSpec("bench.json"), host = Experiments.AWS_HOST,
            nodeTags = NodeSelector(require = setOf("simd:sve"))))
        var calls = 0
        val queue = NomadQueue(config, store, backend, artifacts, policy, { true }, source = { job, targets, _ ->
            calls++
            Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to targets.distinctBy { it.os to it.arch }.map { target ->
                input(job.id, target.os, target.arch).copy(build = WorkerBuild(benchManifest = "bench.json", requiredTags = setOf("simd:sve"),
                    preparation = WorkerPreparation(setOf("platform:linux", "arch:x86_64"), WorkerBuildTarget("linux", "amd64"))))
            }
        })
        repeat(2) { queue.reconcile() }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertContains(store.job(id)!!.error!!, "declared preparation target")
        assertTrue(store.execution.sessions(id).isEmpty()); assertEquals(1, calls)
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `explicit preparation host contracts permit cross builds while legacy tags and complete paired rows stay binding`(crossBuild: Boolean) {
        val host = settings.targets.single { !it.native }
        val runtime = host.copy(template = host.template.copy(nodeClass = "arm-runtime"), tags = setOf("arch:arm64", "simd:sve"))
        val policy = settings.copy(targets = listOf(host, runtime))
        val spec = ExperimentSpec("cross-platform-pair", bench = BenchSpec("bench.json"), host = Experiments.AWS_HOST,
            nodeTags = NodeSelector(require = setOf("simd:sve")), configs = listOf(mapOf("ref" to "before"), mapOf("ref" to "after")))
        val id = job(spec)
        val declaration = WorkerPreparation(setOf("platform:linux", "arch:x86_64"), WorkerBuildTarget("linux", "arm64"))
        val queue = NomadQueue(config, store, backend, artifacts, policy, { true }, nativeAllowed = { true },
            source = { job, targets, _ -> Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                targets.distinctBy { it.os to it.arch }.map { target -> input(job.id, target.os, target.arch).copy(build =
                    WorkerBuild(benchManifest = "bench.json", requiredTags = setOf("arch:arm64", "simd:sve"),
                        preparation = declaration.takeIf { crossBuild })) }
            })
        queue.reconcile()
        val preparation = store.execution.sessions(id).single()
        assertEquals(if (crossBuild) host.template.nodeClass else runtime.template.nodeClass, store.execution.placement(preparation.id).nodeClass)
        val (claim, recipe) = preparing(id)
        assertEquals(if (crossBuild) 6 else 3, recipe.schemaVersion)
        assertEquals(spec, recipe.experiment)
        val output = recipe.bundles.single { it.arch == "arm64" }.copy(build = null)
        val outputs = mapOf("preparation/${output.commit}.zip" to output.sha256)
        val plan = com.eignex.lab.bench.BenchPlan(listOf(com.eignex.lab.bench.BenchCase("paired",
            resources = com.eignex.lab.bench.BenchResources(1, 512, 1, setOf("arch:arm64", "simd:sve")))))
        store.execution.phase(claim.owner, "preparing")
        val selected = backend.selectPreparation(claim.owner, listOf(plan.cases.map(BenchRuns::problem)))
        val result = PreparationResult(selected, listOf(output), artifacts = outputs, benchPlan = plan,
            benchDescriptor = com.eignex.lab.bench.BenchDescriptor("fixture", "cross-build fixture"),
            armPlans = recipe.arms.associate { it.arm.label to plan })
        store.execution.phase(claim.owner, "uploading")
        if (crossBuild) {
            val wrong = result.copy(bundles = listOf(recipe.bundles.single { it.arch == "amd64" }.copy(build = null)))
            assertFailsWith<IllegalArgumentException> { backend.commit(claim.owner, IterationResult(emptyList(), outputs, preparation = wrong)) }
            assertNull(store.execution.acceptedPreparation(id))
        }
        backend.commit(claim.owner, IterationResult(emptyList(), outputs, preparation = result))
        backend.reconcile(); queue.reconcile()
        val solving = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertEquals(runtime.template.nodeClass, store.execution.placement(solving.id).nodeClass)
        val manifest = store.execution.manifest(solving.id)
        assertEquals(spec.nodeTags, manifest.placementTags)
        assertTrue(manifest.bundles.filter { it.arch == "arm64" }.all { it.build == null })
        if (crossBuild) assertEquals(setOf("arm64"), manifest.bundles.map { it.arch }.toSet())
        val token = solveToken(solving)
        store.execution.bind(solving.id, token, "cross-solve", "runtime-node", "release")
        val pair = store.execution.claim(solving.id, token, "cross-solve")!!
        assertEquals(setOf(0, 1), manifest.cases.filter { it.index in pair.indices }.map { it.arm }.toSet())
        assertEquals(spec, store.job(id)!!.experiment)
    }

    @ParameterizedTest @ValueSource(ints = [2, 8])
    fun `a shrunken native session retains its paired row while spare capacity admits another session`(rows: Int) {
        val fixture = shrunkenNative(rows)
        val original = store.job(fixture.id)!!.experiment
        val manifest = store.execution.manifest(fixture.session.id)
        queue(policy = fixture.policy).reconcile()
        val solves = store.execution.sessions(fixture.id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        val expectedCpu = if (rows == 2) listOf(1000, 1000) else listOf(1000, 1000, 4000)
        assertEquals(expectedCpu.size, solves.size)
        assertEquals(expectedCpu, solves.map { it.budget.cpuMillis }.sorted())
        assertTrue(solves.sumOf { it.budget.memoryMiB } <= 8192)
        assertEquals(Desired.RUN, store.execution.credential(fixture.session.id, fixture.token).desired)
        assertEquals(fixture.claim, store.execution.claim(fixture.session.id, fixture.token, "shrunken-allocation"))
        assertEquals(manifest, store.execution.manifest(fixture.session.id))
        assertEquals(original, store.job(fixture.id)!!.experiment)
        val added = solves.filter { it.id != fixture.session.id }.maxBy { it.budget.cpuMillis }
        val token = solveToken(added)
        store.execution.bind(added.id, token, "added-allocation", "native", "release")
        val claim = store.execution.claim(added.id, token, "added-allocation")!!
        assertTrue(claim.indices.toSet().intersect(fixture.claim.indices.toSet()).isEmpty())
        val owned = store.execution.manifest(added.id).cases.filter { it.index in claim.indices }
        assertTrue(owned.isNotEmpty())
        assertTrue(owned.groupBy { Triple(it.problem, it.seed, it.repeat) }.values.all { row -> row.map { it.arm }.toSet() == setOf(0, 1) })
        repeat(2) { queue(policy = fixture.policy).reconcile() }
        assertEquals(expectedCpu.size, store.execution.sessions(fixture.id).count { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP })
        assertEquals(fixture.id, store.execution.authorize(fixture.claim.owner))
    }

    @ParameterizedTest @ValueSource(strings = ["sessions", "host-parallel", "job-cpu"])
    fun `spare native admission still respects the configured session parallel and CPU caps`(cap: String) {
        val policy = nativeSolveSettings().let { when (cap) {
            "sessions" -> it.copy(maxSessionsPerJob = 1)
            "host-parallel" -> it.copy(perHostParallel = 1)
            else -> it.copy(maxVcpusPerJob = 1)
        } }
        val fixture = shrunkenNative(policy = policy)
        repeat(2) { queue(policy = policy).reconcile() }
        val solves = store.execution.sessions(fixture.id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        assertEquals(listOf(fixture.session.id), solves.map { it.id })
        assertEquals(1000, solves.sumOf { it.budget.cpuMillis })
        assertEquals(Desired.RUN, solves.single().desired)
        assertEquals(fixture.id, store.execution.authorize(fixture.claim.owner))
    }

    @Test fun `the CPU floor still admits one frozen case that needs more CPUs than the requested limit`() {
        val policy = nativeSolveSettings().copy(maxVcpusPerJob = 1)
        val id = job(ExperimentSpec("two-cpu-case", host = Experiments.LAB_HOST, base = mapOf("processors" to "2")))
        queue(policy = policy).reconcile(); prepare(id, 4); backend.reconcile()
        queue(policy = policy).reconcile()
        val solve = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        assertEquals(ResourceBudget(2000, 768, 1), solve.budget)
        assertTrue(store.execution.manifest(solve.id).cases.all { it.executionCase!!.resources.cpus == 2 })
    }

    @ParameterizedTest @ValueSource(ints = [1, 2])
    fun `cloud budgets fit the live CPU cap while preserving a larger single case minimum`(caseCpus: Int) {
        val policy = settings.copy(maxVcpusPerJob = 1, targets = settings.targets.filter { !it.native }.map {
            it.copy(template = it.template.copy(budget = ResourceBudget(8000, 8192, 6)))
        })
        val id = job(ExperimentSpec("capped-cloud", host = Experiments.AWS_HOST,
            base = mapOf("processors" to caseCpus.toString())))
        queue(policy = policy).reconcile(); prepare(id, 4); backend.reconcile()
        repeat(2) { queue(policy = policy).reconcile() }
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        assertEquals(1, solves.size)
        assertEquals(ResourceBudget(caseCpus * 1000, 768, 1), solves.single().budget)
        assertFalse(store.execution.placement(solves.single().id).native)
        assertTrue(store.execution.manifest(solves.single().id).cases.all { it.executionCase!!.resources.cpus == caseCpus })
    }

    @ParameterizedTest @ValueSource(strings = ["cpu", "memory"])
    fun `spare native admission waits for actual host CPU or memory and then grows without replacing its owner`(resource: String) {
        val fixture = shrunkenNative()
        val background = job(ExperimentSpec("background-reservation", host = Experiments.LAB_HOST, priority = -2))
        store.setPriority(background, -2)
        val budget = if (resource == "cpu") ResourceBudget(7000, 512) else ResourceBudget(1000, 7000)
        val template = fixture.policy.targets.single().template.copy(id = "background-reservation", budget = budget,
            nativeCapacity = ResourceBudget(8000, 8192))
        store.execution.createSession("background-reservation", background, ExecutionClass.PREPARE, "release", budget,
            ExecutionStore.token(), template.render().toString())
        queue(policy = fixture.policy).reconcile()
        assertEquals(1, store.execution.sessions(fixture.id).count { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP })
        assertEquals(fixture.id, store.execution.authorize(fixture.claim.owner))
        store.execution.loseSession("background-reservation", "fixture releases capacity")
        queue(policy = fixture.policy).reconcile()
        val solves = store.execution.sessions(fixture.id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        assertEquals(3, solves.size); assertEquals(6000, solves.sumOf { it.budget.cpuMillis })
        assertEquals(Desired.RUN, store.execution.credential(fixture.session.id, fixture.token).desired)
        assertEquals(fixture.id, store.execution.authorize(fixture.claim.owner))
    }

    @Test fun `higher priority work prevents spare native admission without replacing the current row`() {
        val fixture = shrunkenNative()
        val urgent = job(ExperimentSpec("urgent-native", host = Experiments.LAB_HOST, priority = 201))
        store.setPriority(urgent, 201)
        queue(policy = fixture.policy).reconcile()
        assertEquals(1, store.execution.sessions(fixture.id).count { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP })
        assertEquals(Desired.RUN, store.execution.credential(fixture.session.id, fixture.token).desired)
        assertEquals(fixture.id, store.execution.authorize(fixture.claim.owner))
        store.finish(urgent, Status.DONE)
        queue(policy = fixture.policy).reconcile()
        assertEquals(3, store.execution.sessions(fixture.id).count { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP })
        assertEquals(fixture.id, store.execution.authorize(fixture.claim.owner))
    }

    @ParameterizedTest @ValueSource(strings = ["cpu", "memory"])
    fun `known unavailable preparation capacity defers source publication until the reservation is released`(resource: String) {
        val policy = nativeSolveSettings()
        val id = job(ExperimentSpec("waiting-preparation", host = Experiments.LAB_HOST, priority = 100))
        store.setPriority(id, 100)
        val original = store.job(id)!!.experiment
        val background = job(ExperimentSpec("background-preparation", host = Experiments.LAB_HOST, priority = -2))
        store.setPriority(background, -2)
        val budget = if (resource == "cpu") ResourceBudget(7000, 512) else ResourceBudget(1000, 7000)
        val template = policy.targets.single().template.copy(id = "held-preparation", budget = budget,
            nativeCapacity = ResourceBudget(8000, 8192))
        store.execution.createSession("held-preparation", background, ExecutionClass.PREPARE, "release", budget,
            ExecutionStore.token(), template.render().toString())
        repeat(2) { queue(policy = policy).reconcile() }
        assertEquals(0, publications)
        assertTrue(store.execution.sessions(id).isEmpty())
        store.execution.loseSession("held-preparation", "fixture releases preparation capacity")
        queue(policy = policy).reconcile()
        assertEquals(1, publications)
        val session = store.execution.sessions(id).single()
        assertEquals(ExecutionClass.PREPARE, session.executionClass)
        assertEquals(ResourceBudget(3000, 1536), session.budget)
        assertEquals(original, store.job(id)!!.experiment)
    }

    private data class ShrunkenNative(val id: Long, val policy: NomadQueueSettings, val session: ExecutionSession,
                                     val token: String, val claim: IterationClaim)
    private fun nativeSolveSettings() = settings.copy(targets = settings.targets.filter { it.native }.map {
        it.copy(template = it.template.copy(budget = ResourceBudget(8000, 8192, 6)))
    })
    private fun solveToken(session: ExecutionSession): String = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
        .getValue("TaskGroups").jsonArray.single().jsonObject.getValue("Tasks").jsonArray.single().jsonObject
        .getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
    private fun shrunkenNative(rows: Int = 8, policy: NomadQueueSettings = nativeSolveSettings()): ShrunkenNative {
        val id = job(ExperimentSpec("shrunken-native", host = Experiments.LAB_HOST, priority = 100,
            configs = listOf(emptyMap(), mapOf("variant" to "other"))))
        store.setPriority(id, 100)
        queue(policy = policy).reconcile(); prepare(id, rows); backend.reconcile()
        queue(cores = 1, policy = policy).reconcile()
        val session = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        assertEquals(ResourceBudget(1000, 768, 1), session.budget)
        val token = solveToken(session)
        store.execution.bind(session.id, token, "shrunken-allocation", "native", "release")
        val claim = store.execution.claim(session.id, token, "shrunken-allocation")!!
        return ShrunkenNative(id, policy, session, token, claim)
    }

    @Test fun `prepared native pairs start within spare memory while a background preparation keeps its reservation`() {
        val spec = ExperimentSpec("sweep", host = Experiments.LAB_HOST, priority = 100,
            configs = listOf(emptyMap(), mapOf("variant" to "other")))
        val id = job(spec); store.setPriority(id, 100); queue().reconcile(); prepare(id); backend.reconcile()
        val original = store.job(id)!!.experiment
        val background = job(ExperimentSpec("reference", host = Experiments.LAB_HOST, priority = -2))
        store.setPriority(background, -2)
        fun hold(name: String, memory: Int) {
            val token = ExecutionStore.token(); val budget = ResourceBudget(1000, memory)
            val native = settings.targets.first { it.native }.template.copy(id = name, budget = budget,
                nativeCapacity = ResourceBudget(config.cores * 1000, 4096))
            store.execution.createSession(name, background, ExecutionClass.PREPARE, "release", budget, token, native.render().toString())
            store.execution.bind(name, token, "allocation-$name", "native", "release")
        }
        hold("full-background", 3840)
        queue().reconcile()
        assertTrue(store.execution.sessions(id).none { it.executionClass == ExecutionClass.SOLVE }, "one complete case must fit")
        store.execution.loseSession("full-background", "fixture released memory")
        hold("background", 3072)
        queue().reconcile()
        val session = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE }
        assertEquals(ResourceBudget(1000, 768, 1), session.budget)
        assertEquals(2000L to 3840L, store.execution.nativeReservation())
        assertEquals(original, store.job(id)!!.experiment)
        val manifest = store.execution.manifest(session.id)
        assertEquals(6, manifest.cases.size)
        assertTrue(manifest.cases.all {
            val resources = requireNotNull(it.executionCase).resources
            resources.memoryMiB == 512L && resources.cpus == 1
        })
        val payload = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
        val token = payload.getValue("TaskGroups").jsonArray.single().jsonObject.getValue("Tasks").jsonArray.single().jsonObject
            .getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
        store.execution.bind(session.id, token, "fit-allocation", "native", "release")
        val claim = store.execution.claim(session.id, token, "fit-allocation")!!
        val claimed = manifest.cases.filter { it.index in claim.indices }
        assertEquals(setOf(0, 1), claimed.map { it.arm }.toSet())
        assertEquals(1, claimed.map { Triple(it.problem, it.seed, it.repeat) }.distinct().size)
        queue().reconcile()
        assertEquals(1, store.execution.sessions(id).count { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP })
    }
    @Test fun `cloud preparations beyond a node's compiler slots wait before publication and charging until placements bind`() {
        val first = job(ExperimentSpec("first-build", host = Experiments.AWS_HOST))
        val second = job(ExperimentSpec("second-build", host = Experiments.AWS_HOST))
        val third = job(ExperimentSpec("third-build", host = Experiments.AWS_HOST))
        val cloud = settings.copy(targets = settings.targets.filter { !it.native })
        val admission = queue(policy = cloud)
        fun bind(job: Long, allocation: String) {
            val session = store.execution.sessions(job).single()
            val payload = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
            val env = payload.getValue("TaskGroups").jsonArray.single().jsonObject.getValue("Tasks").jsonArray.single().jsonObject.getValue("Env").jsonObject
            store.execution.bind(session.id, env.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content, allocation, "busy", "release")
        }
        admission.reconcile()
        assertEquals(2, publications, "a booting node no longer holds the next job's preparation")
        assertTrue(store.execution.sessions(third).isEmpty())
        assertEquals(0L, store.job(third)!!.runMs)
        assertNull(store.job(third)!!.runningSince)
        bind(first, "first-allocation")
        bind(second, "second-allocation")
        admission.reconcile()
        val payload = store.execution.submission(store.execution.sessions(third).single().id)
        assertEquals(setOf("busy"), (SessionPlacement.of(payload).pool as WorkerPool.Cloud).excludedNodes)
        assertEquals(0L, store.job(third)!!.runMs)
        assertNull(store.job(third)!!.runningSince)
    }

    @Test fun `retired persisted recipes fail before source publication or allocation`() {
        val spec = ExperimentSpec("status-sweep@old", problems = listOf(mapOf("set" to "sweep")), host = Experiments.LAB_HOST)
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        repeat(3) { queue().reconcile() }
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertContains(store.job(id)!!.error!!, "legacy solver recipes must be migrated")
        assertEquals(0, publications)
        assertTrue(store.execution.sessions(id).isEmpty())
    }

    @Test fun `tags cannot change while source publication is pending before the first session`() = testApplication {
        val id = job()
        val frozen = store.job(id)!!.experiment
        NomadQueue(config, store, backend, artifacts, settings, { true }, source = { _, _, _ -> null }).reconcile()
        assertTrue(store.execution.sessions(id).isEmpty())
        val apiStore = Store(config.database)
        application { api(config.copy(auth = Auth.Disabled), apiStore, HostReport("fixture", 4, "java")) }
        val response = client.post("/jobs/$id/tags") {
            contentType(ContentType.Application.Json); setBody("""{"tags":["cloud"]}""")
        }
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals(frozen, store.job(id)!!.experiment)
    }

    @Test fun `an admitted preparation rejects tags edits and retains its frozen recipe`() = testApplication {
        val id = job()
        queue().reconcile()
        val session = store.execution.sessions(id).single()
        val frozen = store.execution.manifest(session.id)
        assertTrue(store.job(id)!!.commands.isEmpty())
        application { api(config.copy(auth = Auth.Disabled), store, HostReport("fixture", 4, "java")) }
        val response = client.post("/jobs/$id/tags") {
            contentType(ContentType.Application.Json); setBody("""{"tags":["cloud"]}""")
        }
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals(frozen.experiment, store.job(id)!!.experiment)
        assertEquals(frozen, store.execution.manifest(session.id))
    }

    @Test fun `trusted native target uses loopback worker API without changing the cloud endpoint`() {
        val policy = settings.copy(targets = settings.targets.map { target ->
            if (target.os != "mac") target else target.copy(template = target.template.copy(environment = target.template.environment +
                ("LAB_WORKER_API" to "http://127.0.0.1:8091")))
        })
        val id = job(ExperimentSpec("loopback", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        queue(policy = policy).reconcile()
        val payload = Json.parseToJsonElement(store.execution.submission(store.execution.sessions(id).single().id)).jsonObject
        val env = payload.getValue("TaskGroups").jsonArray[0].jsonObject.getValue("Tasks").jsonArray[0].jsonObject.getValue("Env").jsonObject
        assertEquals("http://127.0.0.1:8091", env.getValue("LAB_WORKER_API").jsonPrimitive.content)
        assertEquals(settings.workerApi, policy.workerApi)
    }

    @Test fun `slow source publication does not block admission of a prepared experiment`() {
        val ready = job()
        queue().reconcile(); prepare(ready); backend.reconcile()
        val slow = job(); store.setPriority(slow, 100)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        CoordinatorWork<Long, Pair<List<PlannedArm>, List<WorkerBundle>>>("source-test", 1).use { work ->
            try {
                val asynchronous = NomadQueue(config, store, backend, artifacts, settings, { true }, nativeAllowed = { true },
                    source = { job, _, _ -> work.poll(job.id) { entered.countDown(); release.await(); error("unfinished source") } })
                asynchronous.reconcile()
                assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(store.execution.sessions(slow).isEmpty())
                assertTrue(store.execution.sessions(ready).any { it.executionClass == ExecutionClass.SOLVE })
                assertTrue(store.job(ready)!!.setupDone)
            } finally { release.countDown() }
        }
    }

    @Test fun `deferred committed runtime does not repeatedly take the source lane from later jobs`() {
        val first = job(); val second = job()
        listOf(first, second).forEach { store.setPriority(it, 100) }
        val cloud = job(ExperimentSpec("later-cloud", host = Experiments.AWS_HOST))
        val calls = java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicInteger>()
        val discovered = mutableSetOf<Long>()
        var nativeAvailable = false
        CoordinatorWork<QueueSourceKey, Pair<List<PlannedArm>, List<WorkerBundle>>>("source-test", 1).use { work ->
            val admission = NomadQueue(config, store, backend, artifacts, settings, { true }, nativeAllowed = { nativeAvailable },
                source = { job, targets, frozen ->
                    // Establish both deferred publications before cloud admission owns the compiler slot.
                    // Otherwise valid async timing can admit cloud before the second source even starts.
                    if (job.id == cloud && !discovered.containsAll(listOf(first, second))) null else {
                        val key = QueueSourceKey(job.id, job.experiment, targets, frozen)
                        work.poll(key) {
                            calls.computeIfAbsent(job.id) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
                            val arms = Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) }
                            val bundles = targets.distinctBy { it.os to it.arch }.map { target ->
                                input(job.id, target.os, target.arch).let { bundle ->
                                    if (job.id == cloud) bundle else bundle.copy(build = WorkerBuild(requiredTags = setOf("platform:mac", "arch:arm64")))
                                }
                            }
                            arms to bundles
                        }.also { if (it != null) discovered += job.id }
                    }
                })
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (store.execution.sessions(cloud).isEmpty() && System.nanoTime() < deadline) { admission.reconcile(); Thread.yield() }
            assertEquals(ExecutionClass.PREPARE, store.execution.sessions(cloud).single().executionClass)
            repeat(3) { admission.reconcile() }
            assertTrue(store.execution.sessions(first).isEmpty())
            assertTrue(store.execution.sessions(second).isEmpty())
            assertEquals(mapOf(first to 1, second to 1, cloud to 1), calls.mapValues { it.value.get() })
            // Mutable priority decisions do not rerun trusted publication or resolve its ref again.
            store.setPriority(first, 101)
            nativeAvailable = true
            admission.reconcile()
            val session = store.execution.sessions(first).single()
            assertEquals("a".repeat(40), store.execution.manifest(session.id).arms.single().sha)
            assertEquals(ResourceBudget(3000, 1536), session.budget)
            assertEquals(1, calls.getValue(first).get())
        }
    }

    @Test fun `retained publication invalidates recipe changes and inactive jobs within bounded metadata`() {
        val first = job(); val second = job()
        fun key(id: Long) = QueueSourceKey(id, store.job(id)!!.experiment, settings.targets, settings)
        val publication = Experiments.arms(store.job(first)!!.experiment).map { PlannedArm(it, "a".repeat(40)) } to
            listOf(input(first, "mac", "arm64"))
        val cache = QueueSourcePublications(maxEntries = 2)
        val original = key(first)
        cache.put(original, publication)
        assertEquals(publication, cache.get(original))
        assertNull(cache.get(original.copy(experiment = original.experiment.copy(base = mapOf("ref" to "changed")))))
        assertNull(cache.get(original))
        cache.put(original, publication)
        assertNull(cache.get(original.copy(settings = settings.copy(preparationTimeoutSec = 60))))
        cache.put(original, publication)
        assertNull(cache.get(original.copy(targets = settings.targets.filter { it.native })))
        cache.put(original, publication)
        store.setPaused(first, true)
        cache.retain(store.active())
        assertNull(cache.get(original))
        store.setPaused(first, false)
        cache.put(original, publication)
        store.requestCancel(first)
        cache.retain(store.active())
        assertNull(cache.get(original))

        val limited = QueueSourcePublications(maxEntries = 1)
        limited.put(original, publication); limited.put(key(second), publication)
        assertNull(limited.get(original))
        assertEquals(publication, limited.get(key(second)))
        limited.forget(second)
        assertNull(limited.get(key(second)))
        val tiny = QueueSourcePublications(maxBytes = 1)
        tiny.put(key(second), publication)
        assertNull(tiny.get(key(second)))
    }

    @Test fun `source publication failures remain retryable while successful deferrals are reused`() {
        val id = job()
        var calls = 0
        val admission = NomadQueue(config, store, backend, artifacts, settings, { true }, nativeAllowed = { false },
            source = { job, targets, _ ->
                calls++
                if (calls == 1) throw java.io.IOException("transient source failure")
                Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.map { input(job.id, it.os, it.arch).copy(build = WorkerBuild(requiredTags = setOf("platform:mac", "arch:arm64"))) }
            })
        repeat(4) { admission.reconcile() }
        assertEquals(2, calls)
        assertTrue(store.execution.sessions(id).isEmpty())
        assertEquals(Status.QUEUED, store.job(id)!!.status)
    }

    @Test fun `higher priority sweep takes native capacity before an older auto job`() {
        val ordinary = job()
        val sweep = job(ExperimentSpec("status-sweep@abc", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST, priority = 100))
        store.setPriority(sweep, 100)
        queue().reconcile()
        assertContains(store.execution.submission(store.execution.sessions(ordinary).single().id), "hard-quota")
        assertContains(store.execution.submission(store.execution.sessions(sweep).single().id), "advisory-native")
    }

    @Test fun `higher priority auto work can use local ahead of a lower priority sweep`() {
        val sweep = job(ExperimentSpec("status-sweep@abc", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        val ordinary = job()
        store.setPriority(ordinary, 101)
        queue(cores = 3).reconcile()
        assertTrue(store.execution.sessions(sweep).isEmpty())
        assertContains(store.execution.submission(store.execution.sessions(ordinary).single().id), "advisory-native")
    }

    @Test fun `lower priority pinned work cannot reserve spare native capacity ahead of automatic work`() {
        val sweep = job(ExperimentSpec("status-sweep@abc", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        val ordinary = job()
        store.setPriority(ordinary, 101)
        queue().reconcile()
        assertTrue(store.execution.sessions(sweep).isEmpty())
        assertContains(store.execution.submission(store.execution.sessions(ordinary).single().id), "advisory-native")
    }

    @Test fun `a priority edit transfers pending native capacity without replacing the lower priority session`() {
        val ordinary = job()
        queue().reconcile()
        val pending = store.execution.sessions(ordinary).single()
        assertContains(store.execution.submission(pending.id), "advisory-native")
        val urgent = job()
        store.setPriority(urgent, 10)
        backend.reconcile()
        queue().reconcile()
        assertEquals(Desired.STOP, store.execution.session(pending.id)!!.desired)
        assertContains(store.execution.submission(store.execution.sessions(urgent).single().id), "advisory-native")
        assertTrue(store.execution.sessions(ordinary).all { it.desired == Desired.STOP })
        assertEquals(0, store.execution.failureCount(ordinary))
    }

    @Test fun `higher priority work running on cloud workers does not hold lower priority work off the native worker`() {
        val reference = job(ExperimentSpec("reference@abc", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST, priority = -2))
        store.setPriority(reference, -2)
        val ordinary = job()
        fun native() = NativePriority(store).allows(reference)
        // Not admitted yet, the higher priority job may still prepare natively: it comes first.
        assertFalse(native())
        // The native worker is not open to it, so it prepares and then solves on cloud workers.
        val cloudOnly = NomadQueue(config, store, backend, artifacts, settings, { true },
            nativeAllowed = { it != ordinary }, source = { job, targets, _ ->
                Experiments.arms(job.experiment!!).map { PlannedArm(it, "a".repeat(40)) } to targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            })
        cloudOnly.reconcile()
        val cloudPrepare = store.execution.sessions(ordinary).single()
        assertContains(store.execution.submission(cloudPrepare.id), "hard-quota")
        // Unallocated, it still waits for a worker and may hand off to native: it still comes first.
        assertFalse(native())
        // Once bound on a cloud node, the reference keeps the otherwise idle native worker while it compiles there.
        store.execution.bind(cloudPrepare.id, solveToken(cloudPrepare), "prep-${cloudPrepare.id}", "preparation-node", "release")
        assertTrue(native())
        prepare(ordinary, 3); backend.reconcile(); cloudOnly.reconcile()
        val solves = store.execution.sessions(ordinary).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertTrue(solves.isNotEmpty() && solves.all { "hard-quota" in store.execution.submission(it.id) })
        val solve = solves.first()
        // Prepared, its rows wait for any worker: it comes first again, and the reference yields between rows.
        assertFalse(native())
        // Once a cloud worker runs its rows, the reference may use the native worker again.
        store.execution.bind(solve.id, solveToken(solve), "cloud-allocation", "cloud-node", "release")
        assertTrue(native())
        // A pinned higher-priority job, which only the native worker can run, still holds it whatever else runs.
        val sweep = job(ExperimentSpec("status-sweep@abc", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        assertFalse(native())
        store.setPaused(sweep, true)
        assertTrue(native())
    }

    /** A sweep on its last remaining row (one 1-vCPU session covering that row), so lower-priority work can backfill beside it. */
    private fun runningSweep(policy: NomadQueueSettings, name: String = "status-sweep@abc"): Long {
        val sweep = job(ExperimentSpec(name, problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        store.setPriority(sweep, 100)
        queue(policy = policy).reconcile(); prepare(sweep, 1); backend.reconcile(); queue(policy = policy).reconcile()
        val solves = liveSolves(sweep)
        assertEquals(listOf(1000), solves.map { it.budget.cpuMillis })
        assertTrue(solves.all { store.execution.placement(it.id).native })
        return sweep
    }
    private fun liveSolves(id: Long) = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }

    @Test fun `a sweep running on its last row lets lower priority work backfill the native worker within the headroom`() {
        val policy = nativeSolveSettings().copy(nativeHeadroomCores = 2)
        val sweep = runningSweep(policy)
        val ordinary = job(wide)
        assertEquals(2000L, NativePriority(store, policy.nativeHeadroomCores).headroom(ordinary))
        queue(policy = policy).reconcile()
        // The sweep and headroom leave 5 cores for the next job.
        val preparation = store.execution.sessions(ordinary).single()
        assertTrue(store.execution.placement(preparation.id).native)
        assertEquals(3000, preparation.budget.cpuMillis)
        prepare(ordinary, 6); backend.reconcile(); queue(policy = policy).reconcile()
        val solves = liveSolves(ordinary)
        assertTrue(solves.isNotEmpty() && solves.all { store.execution.placement(it.id).native })
        assertEquals(5000, solves.sumOf { it.budget.cpuMillis }, "fewer slots than its six pending rows ask for")
        assertEquals(6000L, store.execution.nativeReservation().first)
        assertEquals(listOf(1000), liveSolves(sweep).map { it.budget.cpuMillis })
        // Once the sweep is gone, the backfilled job grows to cover all six rows.
        store.requestCancel(sweep); backend.reconcile(); queue(policy = policy).reconcile()
        assertEquals(0L, NativePriority(store, policy.nativeHeadroomCores).headroom(ordinary))
        assertEquals(6000, liveSolves(ordinary).sumOf { it.budget.cpuMillis })
    }

    @Test fun `a running confirmation lets lower priority work backfill within its larger headroom`() {
        val policy = nativeSolveSettings().copy(confirmationHeadroomCores = 5)
        val confirmation = runningSweep(policy, "status-sweep~confirm@abc")
        val ordinary = job(wide)
        assertEquals(5000L, NativePriority(store, policy.nativeHeadroomCores, policy.confirmationHeadroomCores).headroom(ordinary))
        queue(policy = policy).reconcile()
        // Only 2 cores are free, so a new preparation waits for sufficient capacity.
        assertTrue(store.execution.sessions(ordinary).isEmpty())
        val relaxed = policy.copy(confirmationHeadroomCores = 4)
        queue(policy = relaxed).reconcile()
        val preparation = store.execution.sessions(ordinary).single()
        assertTrue(store.execution.placement(preparation.id).native)
        assertEquals(3000, preparation.budget.cpuMillis)
        prepare(ordinary, 6); backend.reconcile(); queue(policy = relaxed).reconcile()
        val solves = liveSolves(ordinary)
        assertTrue(solves.isNotEmpty() && solves.all { store.execution.placement(it.id).native })
        assertEquals(3000, solves.sumOf { it.budget.cpuMillis })
        assertEquals(4000L, store.execution.nativeReservation().first)
        assertEquals(listOf(1000), liveSolves(confirmation).map { it.budget.cpuMillis })
    }

    @Test fun `a higher priority job waiting for native capacity still holds lower priority work off`() {
        val policy = nativeSolveSettings()
        val sweep = job(ExperimentSpec("status-sweep@abc", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        store.setPriority(sweep, 100)
        solveAdmissionAllowed = false
        queue(policy = policy).reconcile(); prepare(sweep, 1); backend.reconcile(); queue(policy = policy).reconcile()
        assertTrue(store.job(sweep)!!.setupDone)
        assertTrue(liveSolves(sweep).isEmpty())
        // Prepared, with rows waiting and no session to run them, the sweep needs the machine.
        val ordinary = job()
        assertFalse(NativePriority(store, policy.nativeHeadroomCores).allows(ordinary))
        queue(policy = policy).reconcile()
        assertTrue(store.execution.sessions(ordinary).isEmpty())
        // Once the sweep claims its only row, the ordinary job can backfill the remaining cores.
        solveAdmissionAllowed = true
        queue(policy = policy).reconcile()
        val solve = liveSolves(sweep).single()
        assertEquals(1000, solve.budget.cpuMillis)
        val token = solveToken(solve)
        store.execution.bind(solve.id, token, "sweep-alloc", "native", "release")
        assertNotNull(store.execution.claim(solve.id, token, "sweep-alloc"))
        queue(policy = policy).reconcile()
        assertTrue(store.execution.placement(store.execution.sessions(ordinary).single().id).native)
    }

    @Test fun `a backfilled native worker yields at its next claim when the sweep needs room again`() {
        val policy = nativeSolveSettings()
        val sweep = runningSweep(policy)
        val ordinary = job()
        queue(policy = policy).reconcile(); prepare(ordinary, 6); backend.reconcile(); queue(policy = policy).reconcile()
        val solves = liveSolves(ordinary)
        assertEquals(2, solves.size, "backfill packs 4,000 mCPU (4 cases) + 2,000 mCPU (2 cases) into the remaining 7 cores")
        assertEquals(listOf(2000, 4000), solves.map { it.budget.cpuMillis }.sorted())
        assertTrue(solves.all { store.execution.placement(it.id).native })
        val solve = solves.first()
        val token = solveToken(solve)
        store.execution.bind(solve.id, token, "backfill", "native", "release")
        val first = "1".repeat(32); val second = "2".repeat(32)
        val claim = assertNotNull(backend.claim(solve.id, token, "backfill", claimId = first))
        // The sweep's worker is lost: its row returns to QUEUED and waits for a native session again.
        store.execution.loseSession(liveSolves(sweep).single().id, "infrastructure:lost")
        assertFalse(NativePriority(store).allows(ordinary))
        assertEquals(claim, backend.claim(solve.id, token, "backfill", claimId = first), "a retried claim keeps its row")
        assertNull(backend.claim(solve.id, token, "backfill", claimId = second))
        assertEquals(Desired.RUN, store.execution.session(solve.id)!!.desired, "its running row is not killed")
    }

    @Test fun `native work admitted beyond a measured run's headroom yields between rows until the total fits`() {
        val sweep = runningSweep(nativeSolveSettings())
        // Admitted as if before the headroom applied: 4,000 + 2,000 mCPU beside the sweep leaves one core free.
        val unlimited = nativeSolveSettings().copy(nativeHeadroomCores = 0)
        val ordinary = job(ExperimentSpec("portable", host = HostPlacement.AUTO))
        queue(policy = unlimited).reconcile(); prepare(ordinary, 6); backend.reconcile(); queue(policy = unlimited).reconcile()
        val solves = liveSolves(ordinary)
        assertEquals(listOf(2000, 4000), solves.map { it.budget.cpuMillis }.sorted())
        assertEquals(7000L, store.execution.nativeReservation().first)
        val solve = solves.maxBy { it.budget.cpuMillis }
        val token = solveToken(solve)
        store.execution.bind(solve.id, token, "backfill", "native", "release")
        val headroom = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            nativeCapacity = ResourceBudget(8000, 8192), nativeHeadroomCores = 2)
        assertNull(headroom.claim(solve.id, token, "backfill"))
        assertEquals(Desired.DRAIN, store.execution.session(solve.id)!!.desired)
        assertTrue(liveSolves(sweep).all { it.desired == Desired.RUN }, "the measured run keeps its session")
    }

    @Test fun `paused reserved work lets idle native capacity contribute to auto jobs`() {
        val sweep = job(ExperimentSpec("status-sweep@abc", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        store.setPaused(sweep, true)
        val ordinary = job()
        queue().reconcile()
        assertTrue(store.execution.sessions(sweep).isEmpty())
        assertContains(store.execution.submission(store.execution.sessions(ordinary).single().id), "advisory-native")
    }

    @Test fun `the native worker takes adapter resource jobs only when this machine has GNU time`() {
        val native = target(NomadPlatform.MAC, "native"); val cloud = target(NomadPlatform.LINUX, "cloud")
        val measured = ExperimentSpec("measured", bench = BenchSpec("bench.json", adapterResources = true))
        val asked = mutableListOf<String>()
        fun timer(present: Boolean) = { os: String -> asked += os; present }
        assertTrue(recordsAdapterResources(native, measured, timer(true)))
        assertFalse(recordsAdapterResources(native, measured, timer(false)), "a Mac without gtime leaves the job to the cloud")
        assertEquals(listOf("mac", "mac"), asked)
        assertTrue(recordsAdapterResources(cloud, measured, timer(false)), "cloud workers carry GNU time")
        assertTrue(recordsAdapterResources(native, ExperimentSpec("plain", bench = BenchSpec("bench.json")), timer(false)))
        assertEquals(2, asked.size, "only a measured job on the native worker asks")
    }

    @Test fun `a bench manifest a commit lacks refuses the job while another read failure is retried`() {
        val sha = "6eb7da3240629e154518940ea437f3f64e536b9b"
        val calls = mutableListOf<List<String>>()
        fun git(show: Pair<Int, String>, tree: Pair<Int, String>) = { args: Array<String> ->
            calls += args.toList()
            if (args[0] == "show") show else tree
        }
        assertEquals("{}", committedManifest(git(0 to "{}", 1 to ""), sha, "bench/lab/bench.json"))
        assertEquals(listOf(listOf("show", "$sha:bench/lab/bench.json")), calls)
        // An A/B whose base predates a manifest's rename and whose head follows it: no path exists at both commits.
        val absent = assertFailsWith<AdmissionRejected> { committedManifest(git(128 to "fatal: path does not exist", 0 to ""), sha, "bench/lab/old.json") }
        assertEquals("bench manifest bench/lab/old.json does not exist at commit 6eb7da324; every arm's commit must have the manifest at the submitted path",
            absent.message)
        assertTrue(absent.rejectsAdmission)
        assertEquals(listOf("ls-tree", "--name-only", sha, "--", "bench/lab/old.json"), calls.last())
        // The file is there, or the tree cannot be read: the lab's own failure, which a retry may clear.
        assertFailsWith<IllegalStateException> { committedManifest(git(128 to "fatal: unable to read", 0 to "bench/lab/old.json"), sha, "bench/lab/old.json") }
        assertFailsWith<IllegalStateException> { committedManifest(git(128 to "fatal", 128 to "fatal: not a tree object"), sha, "bench/lab/old.json") }
    }

    @Test fun `missing source fails once while network failures remain queued for retry`() {
        val missing = job()
        var missingCalls = 0
        val missingQueue = NomadQueue(config, store, backend, artifacts, settings, { true }, source = { _, _, _ ->
            missingCalls++
            throw IllegalArgumentException("source ref 'absent' was not found after a successful fetch")
        })
        repeat(2) { missingQueue.reconcile() }
        assertEquals(Status.FAILED, store.job(missing)!!.status)
        assertContains(store.job(missing)!!.error!!, "source ref 'absent'")
        assertEquals(1, missingCalls)
        assertTrue(store.execution.sessions(missing).isEmpty())

        val network = job()
        var networkCalls = 0
        val networkQueue = NomadQueue(config, store, backend, artifacts, settings, { true }, source = { _, _, _ ->
            networkCalls++
            throw java.io.IOException("GitHub connection timed out")
        })
        repeat(2) { networkQueue.reconcile() }
        assertEquals(Status.QUEUED, store.job(network)!!.status)
        assertEquals(2, networkCalls)
        assertTrue(store.execution.sessions(network).isEmpty())
    }

    @Test fun `cloud preparation prefers the largest fitting shape regardless of configuration order`() {
        val large = target(NomadPlatform.LINUX, "large")
        val small = large.copy(template = large.template.copy(nodeClass = "small", cpuCapacity = NomadCpuCapacity(2000, 2), budget = ResourceBudget(2000, 2048, 2)))
        val policy = settings.copy(targets = listOf(small, large))
        val id = job(ExperimentSpec("large-cloud", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = policy).reconcile()
        assertContains(store.execution.submission(store.execution.sessions(id).single().id), "\"RTarget\":\"large\"")
    }

    @Test fun `cloud preparation fills a running small node before launching a large one`() {
        val large = target(NomadPlatform.LINUX, "large")
        val small = large.copy(template = large.template.copy(nodeClass = "small", cpuCapacity = NomadCpuCapacity(3000, 3), budget = ResourceBudget(3000, 2048, 2)))
        control.nodeInventory["warm"] = buildJsonObject {
            put("ID", "warm"); put("NodeClass", "small"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "3000"); put("cpu.numcores", "3") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 2048) } }
        }
        val id = job(ExperimentSpec("reuse-small-cloud", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = settings.copy(targets = listOf(large, small))).reconcile()
        assertContains(store.execution.submission(store.execution.sessions(id).single().id), "\"RTarget\":\"small\"")
    }

    @Test fun `a higher maxSessionVcpus selects the large pool in one session`() {
        val large = target(NomadPlatform.LINUX, "large").let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(16000, 16), budget = ResourceBudget(16000, 64512)))
        }
        val small = large.copy(template = large.template.copy(nodeClass = "small", cpuCapacity = NomadCpuCapacity(2000, 2), budget = ResourceBudget(2000, 5120)))
        val policy = settings.copy(targets = listOf(small, large), caseMemoryMiB = 4096, sessionMemoryMiB = 512, maxSessionsPerJob = 6, maxVcpusPerJob = 6, maxSessionVcpus = 6)
        val id = job(ExperimentSpec("large-solves", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = policy).reconcile(); prepare(id, 6); backend.reconcile()
        repeat(1) {
            queue(policy = policy).reconcile()
            val session = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.node == null }
            val submission = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
            val nodeClass = submission.getValue("Constraints").jsonArray.map { it.jsonObject }
                .single { it["LTarget"]?.jsonPrimitive?.content == "${'$'}{node.class}" }.getValue("RTarget").jsonPrimitive.content
            assertEquals("large", nodeClass)
            assertFalse(submission.getValue("Constraints").jsonArray.any { it.jsonObject["LTarget"]?.jsonPrimitive?.content == "${'$'}{node.unique.id}" })
            val token = submission.getValue("TaskGroups").jsonArray[0].jsonObject.getValue("Tasks").jsonArray[0].jsonObject
                .getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
            store.execution.bind(session.id, token, "allocation-${session.id}", "large-node", "release")
        }
        repeat(2) { queue(policy = policy).reconcile() }
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        // Six vCPUs: one session of six cases, not six single-case workers.
        assertEquals(1, solves.size)
        assertEquals(ResourceBudget(6000, 512 + 6 * 512, 6), solves.single().budget)
        assertEquals(setOf("large-node"), solves.map { it.node }.toSet())
    }

    /** Two Spot classes of one size, the preferred one with more memory, and their pools. */
    private fun twoSpotClasses(): Pair<NomadQueueSettings, CapacitySettings> {
        val preferred = target(NomadPlatform.LINUX, "preferred")
        val other = preferred.copy(template = preferred.template.copy(nodeClass = "other", budget = ResourceBudget(4000, 3072, 2)))
        return settings.copy(targets = listOf(other, preferred)) to CapacitySettings(listOf(
            CapacityPool("preferred-spot", "preferred", 8, 8192, 2, setOf("arch:x86_64")), CapacityPool("other-spot", "other", 8, 8192, 2, setOf("arch:x86_64"))))
    }

    @Test fun `a cloud preparation avoids a Spot pool its provider cannot fill`() {
        val (policy, capacity) = twoSpotClasses()
        val usual = job(ExperimentSpec("usual-cloud", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = policy, capacity = capacity).reconcile()
        assertEquals("preferred", store.execution.placement(store.execution.sessions(usual).single().id).nodeClass)
        val short = job(ExperimentSpec("short-cloud", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = policy, capacity = capacity, shortages = { setOf("preferred-spot") }).reconcile()
        assertEquals("other", store.execution.placement(store.execution.sessions(short).single().id).nodeClass)
        val both = job(ExperimentSpec("both-short-cloud", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = policy, capacity = capacity, shortages = { setOf("preferred-spot", "other-spot") }).reconcile()
        assertEquals("preferred", store.execution.placement(store.execution.sessions(both).single().id).nodeClass, "no pool to prefer: the usual order")
    }

    @Test fun `cloud work goes to the pool where it costs least unless its provider cannot fill it`() {
        val (policy, unpriced) = twoSpotClasses()
        val capacity = unpriced.copy(pools = unpriced.pools.map { it.copy(hourlyUsd = if (it.id == "other-spot") 0.05 else 0.10) })
        fun placed(name: String, short: Set<String>): String? {
            val id = job(ExperimentSpec(name, problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
            queue(policy = policy, capacity = capacity, shortages = { short }).reconcile()
            return store.execution.placement(store.execution.sessions(id).single().id).nodeClass
        }
        assertEquals("other", placed("cheapest", emptySet()))
        assertEquals("preferred", placed("cheapest-short", setOf("other-spot")))
    }

    @Test fun `queue target selection skips a quota-limited or unlaunchable cheaper quotaGroup`() {
        val (policy, base) = twoSpotClasses()
        val capacity = CapacitySettings(
            pools = base.pools.map { pool ->
                if (pool.id == "other-spot") pool.copy(hourlyUsd = 0.05, quotaGroup = "cheap")
                else pool.copy(hourlyUsd = 0.10, quotaGroup = "fallback")
            },
            quotaGroups = mapOf("cheap" to 8, "fallback" to 24),
        )
        val snap = CapacitySnapshot(
            generatedAt = 1000L, ageMs = 0L,
            decision = CapacityDecision(mapOf("other-spot" to 1, "preferred-spot" to 0), emptyList(), emptyList(), emptyMap()),
            nodes = emptyList(), failures = emptyMap(), pools = capacity.pools, quotaLimitedPools = setOf("other-spot"),
        )
        // Cold admission skips the cheaper pool when its quotaGroup is full and picks the alternative group.
        val coldJob = job(ExperimentSpec("spill-cold", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = policy, capacity = capacity, snapshot = { snap }).reconcile()
        assertEquals("preferred", store.execution.placement(store.execution.sessions(coldJob).single().id).nodeClass)

        // A statically unlaunchable quotaGroup (limit < pool.vcpus) is skipped even without a snapshot.
        val unlaunchable = capacity.copy(quotaGroups = mapOf("cheap" to 4, "fallback" to 24))
        val staticJob = job(ExperimentSpec("spill-static", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = policy, capacity = unlaunchable).reconcile()
        assertEquals("preferred", store.execution.placement(store.execution.sessions(staticJob).single().id).nodeClass)
    }

    @Test fun `waiting preparations and solves spill over off a full quotaGroup without churning booting nodes`() {
        val (policy, base) = twoSpotClasses()
        val capacity = CapacitySettings(
            pools = base.pools.map { pool ->
                if (pool.id == "other-spot") pool.copy(hourlyUsd = 0.05, quotaGroup = "cheap")
                else pool.copy(hourlyUsd = 0.10, quotaGroup = "fallback")
            },
            quotaGroups = mapOf("cheap" to 8, "fallback" to 24),
        )
        var snap: CapacitySnapshot? = null
        fun makeSnapshot(limited: Set<String>, waiting: List<CapacityWait> = emptyList()) = CapacitySnapshot(
            generatedAt = 1000L, ageMs = 0L,
            decision = CapacityDecision(mapOf("other-spot" to 1, "preferred-spot" to 0), emptyList(), waiting, emptyMap()),
            nodes = emptyList(), failures = emptyMap(), pools = capacity.pools, quotaLimitedPools = limited,
        )

        // 1. A waiting preparation pinned to a now-full quotaGroup hands off and re-admits onto the alternative group.
        val prepJob = job(ExperimentSpec("spill-prep", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        var now = store.job(prepJob)!!.createdAt
        val q = queue(policy = policy, capacity = capacity, clock = { now }, snapshot = { snap })
        q.reconcile()
        val initialPrep = store.execution.sessions(prepJob).single { it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN }
        assertEquals("other", store.execution.placement(initialPrep.id).nodeClass)
        // Not in decision.waiting (e.g. covered by a booting node): must NOT churn.
        snap = makeSnapshot(setOf("other-spot"), waiting = emptyList())
        q.reconcile()
        assertEquals(initialPrep.id, store.execution.sessions(prepJob).single { it.desired == Desired.RUN }.id)
        // Reported as waiting on quota: hands off via QUOTA_ALTERNATIVE and re-admits on "preferred".
        snap = makeSnapshot(setOf("other-spot"), waiting = listOf(CapacityWait(initialPrep.id, "capacity or vCPU limit")))
        q.reconcile(); backend.reconcile()
        assertEquals(Desired.STOP, store.execution.session(initialPrep.id)!!.desired)
        assertEquals(QUOTA_ALTERNATIVE, store.execution.reports(prepJob).single { it.session.id == initialPrep.id }.observation)
        val movedPrep = store.execution.sessions(prepJob).single { it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN }
        assertEquals("preferred", store.execution.placement(movedPrep.id).nodeClass)

        // 2. Waiting solves pinned to a full quotaGroup spill over only when reported as waiting on quota.
        store.requestCancel(prepJob); backend.reconcile()
        snap = null
        val solveJob = job(ExperimentSpec("spill-solve", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        val sq = queue(policy = policy, capacity = capacity, clock = { now }, snapshot = { snap })
        sq.reconcile(); prepare(solveJob, 3); backend.reconcile(); sq.reconcile()
        fun liveSolves() = store.execution.sessions(solveJob).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        val waitingSolves = liveSolves()
        assertTrue(waitingSolves.isNotEmpty() && waitingSolves.all { store.execution.placement(it.id).nodeClass == "other" })
        // Not in decision.waiting: stays put.
        snap = makeSnapshot(setOf("other-spot"), waiting = emptyList())
        sq.reconcile()
        assertEquals(waitingSolves, liveSolves())
        // In decision.waiting with quota reason: moves via QUOTA_ALTERNATIVE to "preferred".
        snap = makeSnapshot(setOf("other-spot"), waiting = waitingSolves.map { CapacityWait(it.id, "capacity or vCPU limit") })
        sq.reconcile(); backend.reconcile()
        assertTrue(waitingSolves.all { store.execution.session(it.id)!!.desired == Desired.STOP })
        assertTrue(store.execution.reports(solveJob).filter { r -> waitingSolves.any { it.id == r.session.id } }.all { it.observation == QUOTA_ALTERNATIVE })
        val movedSolves = liveSolves()
        assertEquals(waitingSolves.size, movedSolves.size)
        assertTrue(movedSolves.all { store.execution.placement(it.id).nodeClass == "preferred" })
    }

    @Test fun `pending solves keep the Spot move cooldown across a restarted admission queue`() {
        val (policy, capacity) = twoSpotClasses()
        var short = emptySet<String>()
        val id = job(ExperimentSpec("moving-solves", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        var now = store.job(id)!!.createdAt
        fun newQueue() = queue(policy = policy, capacity = capacity, clock = { now }, shortages = { short })
        val admission = newQueue()
        admission.reconcile(); prepare(id, 3); backend.reconcile(); admission.reconcile()
        fun pending() = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        val waiting = pending()
        assertTrue(waiting.isNotEmpty() && waiting.all { store.execution.placement(it.id).nodeClass == "preferred" })
        short = setOf("preferred-spot", "other-spot")
        admission.reconcile()
        assertEquals(waiting, pending(), "with every pool short the solves keep their place")
        short = setOf("preferred-spot")
        admission.reconcile(); backend.reconcile()
        assertTrue(waiting.all { store.execution.session(it.id)!!.desired == Desired.STOP })
        assertTrue(store.execution.reports(id).filter { report -> waiting.any { it.id == report.session.id } }.all { it.observation == SPOT_ALTERNATIVE })
        val moved = pending()
        assertEquals(waiting.size, moved.size)
        assertTrue(moved.all { store.execution.placement(it.id).nodeClass == "other" })
        short = setOf("other-spot")
        val restarted = newQueue()
        restarted.reconcile(); backend.reconcile()
        assertEquals(moved, pending(), "a restart must not reopen the job's cooldown")
        now += SpotFallback.RETRY_SPOT_MS
        restarted.reconcile()
        assertEquals(moved, pending(), "the entire cooldown is honored")
        now++
        restarted.reconcile()
        val movedAgain = pending()
        assertEquals(moved.size, movedAgain.size)
        assertTrue(movedAgain.all { store.execution.placement(it.id).nodeClass == "preferred" })
    }

    @Test fun `a job the local machine could run waits for it before a cloud node is started for its preparation`() {
        val policy = settings.copy(localFirstMs = 600_000)
        val portable = job(ExperimentSpec("portable-waits", problems = listOf(mapOf("suite" to "s")), host = HostPlacement.AUTO))
        val cloudOnly = cloudJob("cloud-only-starts")
        var now = store.job(portable)!!.createdAt
        fun admit() = queue(policy = policy, capacity = pools(), nativeFree = false, clock = { now }).reconcile()
        admit()
        assertTrue(store.execution.sessions(portable).isEmpty(), "the busy local machine is still the first choice")
        assertEquals("portable-spot", store.execution.placement(store.execution.sessions(cloudOnly).single().id).nodeClass)
        now += policy.localFirstMs - 1_000
        admit()
        assertTrue(store.execution.sessions(portable).isEmpty())
        now += 1_000
        admit()
        assertEquals("portable-spot", store.execution.placement(store.execution.sessions(portable).single().id).nodeClass,
            "the queue has piled up: the cloud takes the job")
    }

    @Test fun `a cloud node that already has room takes a job the local machine could run at once`() {
        val policy = settings.copy(localFirstMs = 600_000)
        fun admit() = queue(policy = policy, capacity = pools(), nativeFree = false).reconcile()
        val warm = job(ExperimentSpec("portable-on-warm-node", problems = listOf(mapOf("suite" to "s")), host = HostPlacement.AUTO))
        control.nodeInventory["warm"] = buildJsonObject {
            put("ID", "warm"); put("NodeClass", "portable-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        admit()
        assertEquals("portable-spot", store.execution.placement(store.execution.sessions(warm).single().id).nodeClass,
            "a cloud node that already has room costs nothing more")
    }

    @Test fun `a manual retry readmits frozen preparation when the native worker is occupied`() {
        val policy = settings.copy(localFirstMs = 600_000)
        val admission = queue(policy = policy, capacity = pools())
        val id = job(ExperimentSpec("retry-preparation", host = HostPlacement.AUTO, simultaneousArms = true,
            nodeTags = NodeSelector(exclude = setOf("on-demand")),
            configs = listOf(mapOf("label" to "base"), mapOf("label" to "candidate"))))
        store.setPriority(id, 4)
        admission.reconcile()
        val native = store.execution.sessions(id).single()
        assertTrue(store.execution.placement(native.id).native)
        val (claim, frozen) = preparing(id)
        store.execution.phase(claim.owner, "preparing")
        store.execution.preparationProgress(claim.owner, PreparationProgress("selection", 700, 500, emptyMap()))
        store.execution.rejectBuild(claim.owner, "missing source in native cache")
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertTrue(store.retry(id))

        // Reconciliation can run before admission, even while the old native target still has room.
        backend.reconcile()
        assertEquals(listOf(native.id), store.execution.sessions(id).map { it.id })
        val holder = job(ExperimentSpec("native-reservation", host = HostPlacement.LOCAL))
        val nativeTarget = policy.targets.single { it.native }
        val reserved = nativeTarget.template.budget.copy(parallel = 1)
        val nativeTemplate = nativeTarget.template.copy(budget = reserved, nativeCapacity = nativeTarget.template.budget)
        val holderToken = ExecutionStore.token()
        val occupied = store.execution.createSession("native-reservation", holder, ExecutionClass.PREPARE, "release", reserved,
            holderToken, nativeTemplate.render().toString())
        store.execution.bind(occupied.id, holderToken, "native-holder", "native", "release")
        control.allocations["native-holder"] = NomadAllocation("native-holder", occupied.nomadJobId, "native", "running", "run")
        assertEquals(reserved.cpuMillis.toLong() to reserved.memoryMiB.toLong(), store.execution.nativeReservation())
        admission.reconcile()
        assertEquals(listOf(native.id), store.execution.sessions(id).map { it.id })

        control.nodeInventory["warm"] = buildJsonObject {
            put("ID", "warm"); put("NodeClass", "portable-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        val restartedBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val restartedAdmission = queue(policy = policy, capacity = pools(), admitting = restartedBackend)
        restartedAdmission.reconcile()
        val replacement = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertEquals("portable-spot", store.execution.placement(replacement.id).nodeClass)
        repeat(2) { restartedBackend.reconcile(); restartedAdmission.reconcile() }
        assertEquals(replacement.id, store.execution.sessions(id).single { it.desired == Desired.RUN }.id)
        assertEquals(frozen.copy(session = replacement.id, budget = replacement.budget), store.execution.manifest(replacement.id))
        assertEquals(1, publications)
        assertEquals(2, store.execution.sessions(id).size)
        assertEquals(4, store.job(id)!!.priority)
        val failed = store.execution.reports(id).single { it.session.id == native.id }
        assertEquals("source-build-failed", failed.phase)
        assertEquals(700L, failed.preparation?.progress?.elapsedMs)

        store.execution.loseSession(replacement.id, "infrastructure:failed")
        restartedBackend.reconcile()
        val afterLoss = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertEquals("portable-spot", store.execution.placement(afterLoss.id).nodeClass)
        val finalPreparation = frozen.copy(session = afterLoss.id, budget = afterLoss.budget)
        assertEquals(finalPreparation, store.execution.manifest(afterLoss.id))
        prepare(id, count = 1, requiredTags = setOf("platform:linux", "arch:x86_64"), session = afterLoss)
        restartedBackend.reconcile(); restartedAdmission.reconcile()
        assertEquals(finalPreparation, store.execution.acceptedPreparationManifest(id))
        val solve = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertEquals("portable-spot", store.execution.placement(solve.id).nodeClass)
        val token = solveToken(solve)
        store.execution.bind(solve.id, token, "retry-pair", "warm", "release")
        assertEquals(setOf(0, 1), store.execution.claim(solve.id, token, "retry-pair")!!.indices.toSet())
        assertEquals(1, publications)
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `automatic retry follows approvals from the last preparation worker release`(approved: Boolean) {
        fun policy(release: String, replaces: Set<String>) = settings.copy(release = release, workerReplaces = replaces,
            targets = settings.targets.map { target ->
                if (!target.native) target else target.copy(template =
                    target.template.copy(command = listOf("/releases/$release/bin/eignex-lab", "worker")))
            })
        fun runtimeBackend(policy: NomadQueueSettings) = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            workerRuntime = NomadWorkerRuntime(policy)::replace)
        val id = job()
        queue().reconcile()
        val initial = store.execution.sessions(id).single()
        store.execution.loseSession(initial.id, "infrastructure:failed")
        runtimeBackend(policy("patched", setOf("release"))).reconcile()
        val patched = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertEquals("patched", patched.release)
        val (claim, frozen) = preparing(id, patched)
        store.execution.rejectBuild(claim.owner, "failed on patched release")
        assertTrue(store.retry(id))

        val current = policy("current-worker", if (approved) setOf("patched") else emptySet())
        val admitting = runtimeBackend(current)
        admitting.reconcile()
        queue(policy = current, admitting = admitting).reconcile()
        val retry = store.execution.sessions(id).single { it.desired == Desired.RUN }
        val expected = if (approved) "current-worker" else "patched"
        assertEquals(expected, retry.release)
        assertContains(store.execution.submission(retry.id), "/releases/$expected/bin/eignex-lab")
        assertEquals(frozen.copy(session = retry.id, release = expected, budget = retry.budget), store.execution.manifest(retry.id))
        assertEquals(1, publications)
    }

    @Test fun `solves the local machine has no room for start no cloud node until the job has waited`() {
        val policy = settings.copy(localFirstMs = 600_000)
        val id = job(ExperimentSpec("solves-wait", host = HostPlacement.AUTO))
        var now = store.job(id)!!.createdAt
        queue().reconcile(); prepare(id, 8); backend.reconcile()
        fun cloudSolves() = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN &&
            !store.execution.placement(it.id).native }
        queue(cores = 4, policy = policy, clock = { now }).reconcile()
        assertTrue(cloudSolves().isEmpty())
        assertTrue(store.execution.sessions(id).any { it.executionClass == ExecutionClass.SOLVE && store.execution.placement(it.id).native })
        now += policy.localFirstMs
        queue(cores = 4, policy = policy, clock = { now }).reconcile()
        assertTrue(cloudSolves().isNotEmpty(), "the remaining rows spill once the job has waited")
    }

    private fun pools() = CapacitySettings(listOf(CapacityPool("fixture-spot", "portable-spot", 8, 8192, 2,
        setOf("arch:x86_64"), minPriority = 0)))

    @Test fun `low priority local work does not reserve cloud slots that cannot grow capacity`() {
        val id = job(ExperimentSpec("background", priority = -2, host = HostPlacement.AUTO))
        store.setPriority(id, -2)
        queue(capacity = pools()).reconcile(); prepare(id, 8); backend.reconcile()
        queue(cores = 4, capacity = pools()).reconcile()
        val active = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        assertEquals(1, active.size)
        assertTrue(active.all { store.execution.placement(it.id).native })
    }

    @Test fun `unbound cloud intent yields its slot to native capacity without touching bound workers`() {
        val id = job(ExperimentSpec("reclaim", priority = -2, host = HostPlacement.AUTO))
        store.setPriority(id, -2)
        queue().reconcile(); prepare(id, 8); backend.reconcile()
        val preparationRunMs = store.job(id)!!.runMs
        assertNull(store.job(id)!!.runningSince, "accepted preparation retains its elapsed time before waiting for a solve worker")
        // Initial policy predates capacity-aware admission and fills the remaining slot with a cloud intent.
        queue(cores = 4).reconcile()
        val pending = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE &&
            it.desired == Desired.RUN && !store.execution.placement(it.id).native }
        val frozen = store.execution.manifest(pending.id)
        queue(capacity = pools()).reconcile()
        assertEquals(Desired.STOP, store.execution.session(pending.id)!!.desired)
        assertEquals(frozen, store.execution.manifest(pending.id))
        assertTrue(store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
            .all { store.execution.placement(it.id).native })
        assertEquals(preparationRunMs, store.job(id)!!.runMs, "an unbound handoff must neither refund preparation time nor charge solve execution")
        assertNull(store.job(id)!!.runningSince)
        assertTrue(store.execution.events(id).any { it.detail == "lost:placement-native-capacity" })
    }

    @ParameterizedTest @ValueSource(ints = [18432, 25088])
    fun `pending cloud solve yields only when the Mac fits all six simultaneous arms`(nativeMemoryMiB: Int) {
        val policy = settings.copy(sessionMemoryMiB = 512, targets = settings.targets.map { target ->
            val memoryMiB = if (target.native) nativeMemoryMiB else 61843
            target.copy(template = target.template.copy(budget = ResourceBudget(8000, memoryMiB, 6)))
        })
        val id = job(ExperimentSpec("six-arm-native-handoff", host = HostPlacement.AUTO, simultaneousArms = true,
            configs = List(6) { mapOf("label" to "arm-$it") }))
        val cloudOnlyAvailable = queue(policy = policy, nativeFree = false)
        cloudOnlyAvailable.reconcile(); prepare(id, count = 1, caseMemoryMiB = 4096); backend.reconcile()
        cloudOnlyAvailable.reconcile()
        fun liveSolve() = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        val pending = liveSolve()
        assertFalse(store.execution.placement(pending.id).native)
        assertNull(pending.allocation)
        assertEquals(ResourceBudget(6000, 25088, 6), pending.budget)

        val nativeAvailable = queue(policy = policy)
        repeat(3) { nativeAvailable.reconcile() }
        val solve = liveSolve()
        if (nativeMemoryMiB < pending.budget.memoryMiB) {
            assertEquals(pending.id, solve.id, "partial native capacity must not withdraw the pending cloud allocation")
        } else {
            assertEquals(Desired.STOP, store.execution.session(pending.id)!!.desired)
            assertTrue(store.execution.placement(solve.id).native)
        }
        assertEquals(pending.budget, solve.budget)
        val token = solveToken(solve)
        store.execution.bind(solve.id, token, "six-arm-allocation", "worker", "release")
        val claim = store.execution.claim(solve.id, token, "six-arm-allocation")!!
        assertEquals((0..5).toSet(), claim.indices.toSet())
    }

    @Test fun `a cloud row that bound before native handoff keeps its owner and complete attempt`() {
        val id = job(ExperimentSpec("bound-cloud", priority = -2, host = HostPlacement.AUTO))
        store.setPriority(id, -2)
        queue().reconcile(); prepare(id, 8); backend.reconcile(); queue(cores = 4).reconcile()
        val cloud = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE &&
            it.desired == Desired.RUN && !store.execution.placement(it.id).native }
        val submitted = Json.parseToJsonElement(store.execution.submission(cloud.id)).jsonObject
        val token = submitted.getValue("TaskGroups").jsonArray[0].jsonObject.getValue("Tasks").jsonArray[0].jsonObject
            .getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
        store.execution.bind(cloud.id, token, "cloud-bound", "cloud-node", "release")
        val claim = store.execution.claim(cloud.id, token, "cloud-bound")!!
        store.execution.phase(claim.owner, "executing")
        queue(capacity = pools()).reconcile()
        assertEquals(Desired.RUN, store.execution.session(cloud.id)!!.desired)
        assertEquals("cloud-node", store.execution.session(cloud.id)!!.node)
        store.execution.renew(claim.owner)
    }

    @Test fun `cloud only background work can still request capacity below the native priority floor`() {
        val id = job(ExperimentSpec("cloud-background", priority = -2, host = Experiments.AWS_HOST))
        store.setPriority(id, -2)
        queue(capacity = pools()).reconcile()
        assertTrue(store.execution.sessions(id).isNotEmpty())
        assertFalse(store.execution.placement(store.execution.sessions(id).single().id).native)
    }

    @Test fun `cloud preparation reuses a running larger shape before starting a small one`() {
        val large = target(NomadPlatform.LINUX, "large")
        val small = large.copy(template = large.template.copy(nodeClass = "small", cpuCapacity = NomadCpuCapacity(2000, 2), budget = ResourceBudget(2000, 2048, 2)))
        control.nodeInventory["warm"] = buildJsonObject {
            put("ID", "warm"); put("NodeClass", "large"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 4096) } }
        }
        val id = job(ExperimentSpec("reuse-cloud", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = settings.copy(targets = listOf(small, large))).reconcile()
        assertContains(store.execution.submission(store.execution.sessions(id).single().id), "\"RTarget\":\"large\"")
    }

    @Test fun `a cloud preparation grows into a running node's idle CPUs but never into placed or waiting work`() {
        // An eight-vCPU node with a placed four-vCPU solve: four vCPUs idle. Two compiler slots give each preparation
        // at most four of its eight vCPUs, and the target allows four.
        control.nodeInventory["busy"] = buildJsonObject {
            put("ID", "busy"); put("NodeClass", "portable-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 16384) } }
        }
        control.nodeTasks["busy"] = listOf(buildJsonObject {
            put("ClientStatus", "running")
            putJsonObject("AllocatedResources") { putJsonObject("Tasks") { putJsonObject("worker") {
                putJsonObject("Cpu") { put("CpuShares", 4000) }; putJsonObject("Memory") { put("MemoryMB", 4096) }
            } } }
        })
        fun preparation(id: Long) = store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE }
        val first = cloudJob("first-idle")
        queue().reconcile()
        // The three-vCPU minimum grows to four, with memory in the configured 1000:512 proportion.
        assertEquals(ResourceBudget(4000, 2048), preparation(first).budget)
        assertEquals(ResourceBudget(4000, 2048), store.execution.manifest(preparation(first).id).budget)
        val second = cloudJob("second-idle")
        queue().reconcile()
        // The first preparation still waits for its node and holds those four, leaving the second at its minimum.
        assertEquals(ResourceBudget(3000, 1536), preparation(second).budget)
        assertEquals(ResourceBudget(4000, 2048), preparation(first).budget)
    }

    private val root = testDir("nomad-queue")
    private val store = Store(root.resolve("lab.db"))
    private val artifacts = LocalArtifactStore(root.resolve("artifacts"))
    private val control = RecordingNomad()
    private var solveAdmissionAllowed = true
    private val backend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, solveAllowed = { solveAdmissionAllowed })
    private fun target(platform: NomadPlatform, name: String, market: CapacityMarket = CapacityMarket.SPOT): NomadQueueTarget {
        val mac = platform == NomadPlatform.MAC
        return NomadQueueTarget(NomadBatchJob("template", platform, name, NomadCpuCapacity(8000, 8), ResourceBudget(4000, 4096, 2),
            if (mac) listOf("/releases/fixture/bin/eignex-lab", "worker") else listOf("worker"),
            if (mac) null else "registry/worker@sha256:" + "d".repeat(64)), setOf(if (mac) "arch:arm64" else "arch:x86_64"), market)
    }
    /** Eight vCPUs: more than one four-vCPU worker holds. */
    private val wide = ExperimentSpec("portable", host = HostPlacement.AUTO)
    private val settings = NomadQueueSettings("release", "http://127.0.0.1:8091",
        listOf(target(NomadPlatform.MAC, "native"), target(NomadPlatform.LINUX, "portable-spot")),
        // The total cap matches the largest fixture job's vCPUs, eight, so a job of eight spreads only where one worker is too small.
        ResourceBudget(1000, 512), caseMemoryMiB = 512, sessionMemoryMiB = 256, maxSessionsPerJob = 4, maxVcpusPerJob = 8,
        // Most fixtures spill to the cloud at once; the wait for the local machine has its own tests.
        localFirstMs = 0)
    private val file = root.resolve("queue.json").also { Files.writeString(it, Json.encodeToString(settings)) }
    private val config = Config(dataDir = root, jobsDir = root.resolve("jobs"), minFreeBytes = 0, cores = 8,
        cpuCapabilities = CpuCapabilities("arm64", setOf("neon"), "fixture", true), nomadQueueSettings = file)
    private var publications = 0
    private fun input(job: Long, os: String, arch: String): WorkerBundle {
        val text = "fixture"
        val bytes = ByteArrayOutputStream().also { output -> ZipOutputStream(output).use { zip ->
            // The same source must retain its digest when jobs are created across ZIP's two-second timestamp boundary.
            zip.putNextEntry(ZipEntry("fixture").apply { time = 0 }); zip.write(text.toByteArray()); zip.closeEntry()
        } }.toByteArray()
        val sha = sha256Hex(bytes)
        artifacts.put(job, sha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
        return WorkerBundle(sha, listOf(InputFile("fixture", ExecutionStore.digest(text), text.length.toLong())), Repositories.DEFAULT,
            "a".repeat(40), os, arch, "fixture")
    }
    private fun queue(cores: Int = config.cores, policy: NomadQueueSettings = settings, capacity: CapacitySettings? = null,
                      admitting: NomadBackend = backend, shortages: () -> Set<String> = { emptySet() }, nativeFree: Boolean = true,
                      clock: Clock = Clock.SYSTEM, of: Config = config.copy(cores = cores),
                      snapshot: () -> CapacitySnapshot? = { null }, allowed: () -> Boolean = { true }) = NomadQueue(of, store, admitting, artifacts, policy, allowed,
        nativeAllowed = { nativeFree }, capacitySettings = capacity, clock = clock, spotShortages = shortages, capacitySnapshot = snapshot,
        source = { job, targets, _ ->
            publications++
            Experiments.arms(job.experiment!!).map { PlannedArm(it, "a".repeat(40)) } to targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
        })
    private fun job(spec: ExperimentSpec = ExperimentSpec("portable", host = HostPlacement.AUTO)): Long {
        val generic = if (spec.isProfile || spec.work.bench != null) spec else spec.copy(problems = emptyList(), bench = BenchSpec("bench.json"))
        return store.create(generic.name, "main", emptyList(), experiment = generic)
    }
    private fun preparing(id: Long, session: ExecutionSession = store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE }): Pair<IterationClaim, WorkManifest> {
        val recipe = store.execution.manifest(session.id)
        val submission = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
        val token = submission.getValue("TaskGroups").jsonArray[0].jsonObject.getValue("Tasks").jsonArray[0].jsonObject.getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
        val allocation = "prep-${session.id}"
        store.execution.bind(session.id, token, allocation, "preparation-node", session.release)
        return store.execution.claim(session.id, token, allocation)!! to recipe
    }
    private fun prepare(id: Long, count: Int = 3, caseMemoryMiB: Long = 512, requiredTags: Set<String> = emptySet(),
                        session: ExecutionSession = store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE },
                        timeoutSeconds: Long = 1, caseCpus: Int? = null,
                        selections: (WorkManifest, com.eignex.lab.bench.BenchPlan) -> List<BenchSelectionEntry> = { _, _ -> emptyList() }) {
        val (claim, recipe) = preparing(id, session)
        val bundle = recipe.bundles.first { it.os == if (store.execution.placement(session.id).native) "mac" else "linux" }.copy(build = null)
        val outputs = mapOf("preparation/${bundle.commit}.zip" to bundle.sha256)
        store.execution.phase(claim.owner, "preparing")
        val resources = com.eignex.lab.bench.BenchResources(caseCpus ?: recipe.arms.maxOf { it.arm.cores }, caseMemoryMiB, timeoutSeconds, requiredTags)
        val frozen = recipe.experiment.work.bench?.frozenCases.orEmpty()
        val plan = com.eignex.lab.bench.BenchPlan(List(count) {
            (frozen.getOrNull(it) ?: com.eignex.lab.bench.BenchCase("p$it")).copy(resources = resources)
        })
        val selected = backend.selectPreparation(claim.owner, listOf(plan.cases.map(BenchRuns::problem)))
        val result = PreparationResult(selected, listOf(bundle), artifacts = outputs, benchPlan = plan,
            benchDescriptor = com.eignex.lab.bench.BenchDescriptor("fixture", "generic queue fixture"),
            armPlans = recipe.arms.associate { it.arm.label to plan }, selectionCache = selections(recipe, plan))
        store.execution.phase(claim.owner, "uploading")
        backend.commit(claim.owner, IterationResult(emptyList(), outputs, preparation = result))
    }

    /** A queue that publishes buildable bench sources for cloud workers, whose accepted archives are regional. */
    private fun reusing(clock: () -> Long = { 1_000_000L }, policy: NomadQueueSettings = settings.copy(reuseAcceptedBuilds = true, maxConcurrentBuildsPerNode = 8)) =
        NomadQueue(config, store, backend, object : ArtifactStore by artifacts { override fun regional(job: Long, sha: String) = true }, policy, { true },
            nativeAllowed = { false }, clock = clock, source = { job, targets, _ ->
                publications++
                Experiments.arms(job.experiment!!).map { PlannedArm(it, "a".repeat(40)) } to targets.distinctBy { it.os to it.arch }.map {
                    input(job.id, it.os, it.arch).copy(build = WorkerBuild(benchManifest = "bench.json"))
                }
            })
    private fun cloudJob(name: String) = job(ExperimentSpec(name, problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
    /** Accept [id]'s cloud preparation as a worker that built (or reused) its commit with build [identity]. */
    private fun prepareBuilt(id: Long, identity: String = "f".repeat(64)) {
        val (claim, recipe) = preparing(id)
        val source = recipe.bundles.single()
        val bundle = source.copy(build = null)
        val outputs = mapOf(preparationArtifact(bundle) to bundle.sha256)
        store.execution.phase(claim.owner, "preparing")
        val plan = com.eignex.lab.bench.BenchPlan(List(2) { com.eignex.lab.bench.BenchCase("p$it",
            resources = com.eignex.lab.bench.BenchResources(1, 512, 1)) })
        val selected = backend.selectPreparation(claim.owner, listOf(plan.cases.map(BenchRuns::problem)))
        val result = PreparationResult(selected, listOf(bundle), artifacts = outputs, benchPlan = plan,
            benchDescriptor = com.eignex.lab.bench.BenchDescriptor("fixture", "generic queue fixture"),
            armPlans = recipe.arms.associate { it.arm.label to plan },
            builds = listOf(PreparedBuild(bundle.commit, source.os, source.arch, identity, "commit:${bundle.commit}")))
        store.execution.phase(claim.owner, "uploading")
        backend.commit(claim.owner, IterationResult(emptyList(), outputs, preparation = result))
    }
    private fun offered(id: Long) = store.execution.manifest(store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE }.id).reusableBuilds

    @Test fun `a later cloud preparation of the same build is offered the accepted archive`() {
        val queue = reusing()
        val first = cloudJob("first-build"); queue.reconcile()
        val recipe = store.execution.manifest(store.execution.sessions(first).single().id)
        // Offering nothing still asks the worker for its build reports: protocol 9.
        assertEquals(emptyList(), recipe.reusableBuilds)
        assertEquals(9, recipe.schemaVersion)
        prepareBuilt(first); queue.reconcile()
        assertTrue(store.job(first)!!.setupDone)

        val second = cloudJob("second-build"); queue.reconcile()
        val accepted = store.execution.acceptedPreparation(first)!!.bundles.single()
        assertEquals(listOf(ReusableBuild("f".repeat(64), accepted, "commit:${accepted.commit}")), offered(second))

        // Without the queue setting, manifests stay at their earlier protocol and offer nothing.
        val plain = reusing(policy = settings.copy(maxConcurrentBuildsPerNode = 8))
        val third = cloudJob("plain-build"); plain.reconcile()
        assertNull(offered(third))
        assertTrue(store.execution.manifest(store.execution.sessions(third).single().id).schemaVersion < 9)
    }

    @Test fun `an archive that is not regional or a build report without an offer is never recorded`() {
        val local = NomadQueue(config, store, backend, artifacts, settings.copy(reuseAcceptedBuilds = true, maxConcurrentBuildsPerNode = 8), { true },
            nativeAllowed = { false }, source = { job, targets, _ ->
                Experiments.arms(job.experiment!!).map { PlannedArm(it, "a".repeat(40)) } to targets.distinctBy { it.os to it.arch }.map {
                    input(job.id, it.os, it.arch).copy(build = WorkerBuild(benchManifest = "bench.json"))
                }
            })
        val first = cloudJob("local-archive"); local.reconcile(); prepareBuilt(first); local.reconcile()
        val second = cloudJob("after-local-archive"); local.reconcile()
        assertEquals(emptyList(), offered(second), "a coordinator-held archive cannot be read by cloud workers of another job")

        // A worker may not report builds that the manifest did not ask about.
        val third = cloudJob("unasked")
        reusing(policy = settings.copy(maxConcurrentBuildsPerNode = 8)).reconcile()
        assertFailsWith<IllegalArgumentException> { prepareBuilt(third) }
    }

    @Test fun `a preparation waits a bounded time for an identical build another job is preparing`() {
        var at = 1_000_000L
        val queue = reusing({ at })
        val first = cloudJob("building"); queue.reconcile()
        assertEquals(1, store.execution.sessions(first).size)

        val second = cloudJob("waiting"); queue.reconcile()
        assertEquals(emptyList(), store.execution.sessions(second), "an identical build is in flight")
        at += BUILD_WAIT_MS - 1; queue.reconcile()
        assertEquals(emptyList(), store.execution.sessions(second))
        at += 1; queue.reconcile()
        assertEquals(emptyList(), offered(second), "after the bound the job builds itself")

        // A job that arrives while it waits receives the archive as soon as the build it waited for is accepted.
        val third = cloudJob("reusing"); queue.reconcile()
        assertEquals(emptyList(), store.execution.sessions(third))
        prepareBuilt(first); queue.reconcile()
        assertEquals("f".repeat(64), offered(third)?.single()?.identity)
    }

    @Test fun `operator example decodes into pinned native and Spot worker templates`() {
        val example = Json.decodeFromString<NomadQueueSettings>(Files.readString(repositoryFile("deploy/nomad/queue.example.json")))
        assertEquals(setOf("mac", "linux"), example.targets.map { it.os }.toSet())
        assertEquals(CapacityMarket.SPOT, example.targets.single { it.os == "linux" }.market)
        example.targets.forEach { it.template.render() }
    }

    @Test fun `queue automatically prepares once publishes its plan and shares native and Spot workers`() {
        val id = job(wide); queue().reconcile()
        assertEquals(listOf(ExecutionClass.PREPARE), store.execution.sessions(id).map { it.executionClass })
        assertEquals(ResourceBudget(3000, 1536), store.execution.sessions(id).single().budget)
        queue().reconcile(); assertEquals(1, publications)
        prepare(id, 6); queue().reconcile()
        val planned = store.job(id)!!
        assertTrue(planned.setupDone); assertEquals(6, planned.commands.size)
        assertEquals("a".repeat(40), planned.sha)
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        // The preparation holds 3 native vCPUs and 1,536 MiB (leaving room for one 4-case native solve), so the remaining 2 cases spill to Spot.
        assertEquals(2, solves.size)
        assertEquals(1, solves.count { store.execution.submission(it.id).contains("advisory-native") })
        assertEquals(1, solves.count { store.execution.submission(it.id).contains("hard-quota") })
        assertEquals(listOf(ResourceBudget(2000, 256 + 2 * 512, 2), ResourceBudget(4000, 256 + 4 * 512, 4)),
            solves.map { it.budget }.sortedBy { it.cpuMillis })
        queue().reconcile(); assertEquals(2, store.execution.sessions(id).count { it.executionClass == ExecutionClass.SOLVE })
        assertEquals(1, publications)
    }

    @Test fun `accepted selections are found by key from a later preparation and leave with their job`() {
        val descriptor = com.eignex.lab.bench.BenchDescriptor("fixture", "generic queue fixture")
        fun entries(key: Char) = { recipe: WorkManifest, plan: com.eignex.lab.bench.BenchPlan ->
            recipe.arms.mapIndexed { index, arm -> BenchSelectionEntry("$key$index".padEnd(64, key), arm.arm.label, descriptor, plan, "e".repeat(64)) }
        }
        val first = job(); queue().reconcile(); queue().reconcile()
        prepare(first, selections = entries('c'))
        val stored = entries('c')(store.execution.manifest(store.execution.sessions(first).first().id),
            com.eignex.lab.bench.BenchPlan(List(3) { com.eignex.lab.bench.BenchCase("p$it",
                resources = com.eignex.lab.bench.BenchResources(1, 512, 1)) }))
        // The accepted preparation keeps no copy; the cache table does.
        assertTrue(store.execution.acceptedPreparation(first)!!.selectionCache.isEmpty())

        val second = job(); queue().reconcile(); queue().reconcile()
        val (claim, _) = preparing(second)
        store.execution.phase(claim.owner, "preparing")
        assertEquals(stored.take(1), store.execution.benchSelections(claim.owner, listOf(stored.first().key, "d".repeat(64))))
        val plan = store.executionRead { db ->
            db.sqlRows("EXPLAIN QUERY PLAN SELECT entry FROM bench_selections WHERE selection_key = ?", stored.first().key) { it.getString(4) }
        }
        assertTrue(plan.single().contains("USING INDEX"), plan.toString())
        val cascade = store.executionRead { db ->
            db.sqlRows("EXPLAIN QUERY PLAN DELETE FROM bench_selections WHERE job_id = ?", first) { it.getString(4) }
        }
        assertTrue(cascade.single().contains("USING INDEX bench_selection_job"), cascade.toString())
        // Capacity collection reads live sessions and the sessions of observed allocations, never the whole table.
        val live = store.execution.liveSessions()
        assertTrue(live.isNotEmpty() && live.all { it.desired != Desired.STOP })
        assertEquals(live.map { it.id }.toSet(), store.execution.sessionsOfNomadJobs(live.map { it.nomadJobId } + "unknown").map { it.id }.toSet())
        for (query in listOf("SELECT id FROM execution_sessions INDEXED BY session_live WHERE desired != 'stop'",
                "SELECT id FROM execution_sessions WHERE nomad_job_id IN (?)")) {
            val sessionPlan = store.executionRead { db -> db.sqlRows("EXPLAIN QUERY PLAN $query", *(if ("?" in query) arrayOf<Any>("x") else emptyArray())) { it.getString(4) } }
            assertTrue(sessionPlan.none { it.startsWith("SCAN execution_sessions") && "INDEX" !in it }, "$query: $sessionPlan")
        }

        // An offered plan that is not the accepted one is refused with the whole commit.
        val third = job(); queue().reconcile(); queue().reconcile()
        assertFailsWith<IllegalArgumentException> { prepare(third, selections = { recipe, plan ->
            entries('f')(recipe, plan.copy(cases = plan.cases.drop(1))) }) }

        // Deleting the job row (its sessions need not stop here) fires this table's own cascade.
        store.finish(first, Status.CANCELLED)
        store.executionTransaction { db -> db.sqlUpdate("DELETE FROM jobs WHERE id = ?", first) }
        assertEquals(emptyList(), store.execution.benchSelections(claim.owner, stored.map { it.key }))
    }

    @Test fun `normal API submissions choose Nomad and provider neutral cloud placement`() = testApplication {
        application { api(config.copy(auth = Auth.Disabled), store, HostReport("fixture", 4, "java")) }
        val response = client.post("/experiments") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"api-nomad","description":"exercise automatic admission","bench":{"manifest":"bench.json"},"base":{"ref":"${"a".repeat(40)}"},"tags":["cloud"]}""")
        }
        assertEquals(HttpStatusCode.Created, response.status)
        val job = store.active().single()
        assertEquals(Backend.NOMAD, job.backend)
        assertEquals(Experiments.AWS_HOST, job.experiment!!.host)
    }

    @Test fun `normal API accepts a bounded cloud profile under Nomad`() = testApplication {
        application { api(config.copy(auth = Auth.Disabled), store, HostReport("fixture", 4, "java")) }
        val response = client.post("/experiments") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"cloud-profile","description":"bounded Spot profile","profile":{"main":"com.eignex.Main","classpath":["tools/lib/*"],"runTimeoutSec":600},"base":{"ref":"${"a".repeat(40)}"},"tags":["cloud","spot"]}""")
        }
        assertEquals(HttpStatusCode.Created, response.status)
        val job = store.active().single()
        assertEquals(Backend.NOMAD, job.backend)
        assertEquals(Experiments.AWS_HOST, job.experiment!!.host)
        assertEquals(600L, job.experiment!!.work.profile!!.runTimeoutSec)
        Experiments.validate(job.experiment!!, 4)
    }

    @Test fun `one case cannot reserve a nonexistent parallel slot and native saturation spills to Spot`() {
        val id = job(wide); queue().reconcile(); prepare(id, 6); backend.reconcile()
        NomadQueue(config.copy(cores = 4), store, backend, artifacts, settings, { true }, nativeAllowed = { true },
            source = { _, _, _ -> error("source already pinned") }).reconcile()
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        assertEquals(1, solves.count { store.execution.submission(it.id).contains("advisory-native") })
        assertEquals(1, solves.count { store.execution.submission(it.id).contains("hard-quota") })
        assertEquals(listOf(ResourceBudget(2000, 1280, 2), ResourceBudget(4000, 2304, 4)),
            solves.map { it.budget }.sortedBy { it.cpuMillis })
        // Default maxSessionVcpus=4 packs 4 cases into 4,000 mCPU.
        assertEquals(ResourceBudget(4000, 2304, 4), settings.solveBudget(settings.targets.first(), store.job(job())!!))
    }

    @Test fun `restart preserves admitted templates release and budgets when operator settings change`() {
        val id = job(); queue().reconcile(); prepare(id)
        val changed = settings.copy(release = "different-release", caseMemoryMiB = 1024, maxSessionsPerJob = 1)
        NomadQueue(config, Store(root.resolve("lab.db")), backend, artifacts, changed, { true }, nativeAllowed = { true },
            source = { _, _, _ -> error("source already pinned") }).reconcile()
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        assertEquals(1, solves.size)
        assertTrue(solves.all { it.release == "release" && it.budget == ResourceBudget(3000, 1792, 3) })
        assertEquals(1, publications)
    }

    @Test fun `without a per host cap a job's cloud sessions place together within its CPU limit`() {
        val id = job(ExperimentSpec("cloud-fanout", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue().reconcile(); prepare(id, 6); backend.reconcile(); queue().reconcile()
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        assertTrue(solves.size > 1, "unplaced sessions no longer wait for each other's node")
        assertTrue(solves.all { it.node == null })
        assertTrue(solves.sumOf { it.budget.cpuMillis } <= settings.maxVcpusPerJob * 1000, "the live total cap still bounds its sessions")
    }

    @Test fun `explicit cloud per host cap is independent of worker CPU requests`() {
        val id = job(ExperimentSpec("cloud-slots", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        val perHost = settings.copy(perHostParallel = 2, maxSessionVcpus = 1)
        queue(policy = perHost).reconcile(); prepare(id, 4); backend.reconcile(); queue(policy = perHost).reconcile()
        fun solves() = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        fun bind(session: ExecutionSession, node: String) {
            val spec = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
            val token = spec.getValue("TaskGroups").jsonArray[0].jsonObject.getValue("Tasks").jsonArray[0].jsonObject
                .getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
            store.execution.bind(session.id, token, "allocation-${session.id}", node, "release")
        }
        assertEquals(1, solves().size)
        queue(policy = perHost).reconcile(); assertEquals(1, solves().size, "an unplaced session must not cause duplicate placements")
        bind(solves().single { it.node == null }, "cloud-node-a")
        queue(policy = perHost).reconcile(); assertEquals(2, solves().size)
        bind(solves().single { it.node == null }, "cloud-node-a")
        queue(policy = perHost).reconcile(); assertEquals(3, solves().size)
        val thirdSession = solves().single { it.node == null }
        val third = Json.parseToJsonElement(store.execution.submission(thirdSession.id)).jsonObject
        val exclusion = third.getValue("Constraints").jsonArray.map { it.jsonObject }
            .single { it["LTarget"]?.jsonPrimitive?.content == "${'$'}{node.unique.id}" }
        assertEquals("!=", exclusion.getValue("Operand").jsonPrimitive.content)
        assertEquals("cloud-node-a", exclusion.getValue("RTarget").jsonPrimitive.content)
        bind(thirdSession, "cloud-node-b")
        queue(policy = perHost).reconcile(); assertEquals(4, solves().size)
        val fourth = store.execution.submission(solves().single { it.node == null }.id)
        assertTrue(fourth.contains("cloud-node-a"))
        assertFalse(fourth.contains("cloud-node-b"), "the other host still has an experiment parallel slot")
    }

    @Test fun `default cloud workers share nodes and a live vCPU limit bounds frozen jobs`() {
        val id = job(ExperimentSpec("sharing", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue().reconcile(); prepare(id, 6); backend.reconcile()
        val policy = settings.copy(maxVcpusPerJob = 6)
        repeat(4) {
            queue(policy = policy).reconcile()
            store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.node == null }.forEach { session ->
                val spec = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
                assertFalse(spec.getValue("Constraints").jsonArray.any { it.jsonObject["LTarget"]?.jsonPrimitive?.content == "${'$'}{node.unique.id}" })
                val token = spec.getValue("TaskGroups").jsonArray[0].jsonObject.getValue("Tasks").jsonArray[0].jsonObject.getValue("Env").jsonObject.getValue("LAB_WORKER_TOKEN").jsonPrimitive.content
                store.execution.bind(session.id, token, "allocation-${session.id}", "same-node", "release")
            }
        }
        val sessions = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        assertEquals(2, sessions.size)
        assertEquals(listOf(ResourceBudget(2000, 1280, 2), ResourceBudget(4000, 2304, 4)), sessions.map { it.budget }.sortedBy { it.cpuMillis })
        assertEquals(setOf("same-node"), sessions.map { it.node }.toSet())
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `simultaneous arms wait for a session that holds a whole row instead of narrowing one`(simultaneous: Boolean) {
        val id = job(ExperimentSpec("rows", problems = listOf(mapOf("suite" to "s")), grid = mapOf("x" to listOf("1", "2")),
            simultaneousArms = simultaneous, host = Experiments.AWS_HOST))
        val policy = settings.copy(maxVcpusPerJob = 5)
        queue(policy = policy).reconcile(); prepare(id, 8); backend.reconcile()
        repeat(3) { queue(policy = policy).reconcile() }
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        // Five vCPUs a job: simultaneous pairs pack 4 slots (4,000 mCPU) and leave the 1,000 mCPU gap unallocated;
        // sequential pairs fill the remaining 1,000 mCPU with a 1-slot session.
        val expected = if (simultaneous)
            listOf(ResourceBudget(4000, 256 + 4 * 512, 4))
        else
            listOf(ResourceBudget(1000, 256 + 512, 1), ResourceBudget(4000, 256 + 4 * 512, 4))
        assertEquals(expected, solves.map { it.budget }.sortedBy { it.cpuMillis })
        assertFalse(store.job(id)!!.status.isTerminal)
    }

    @ParameterizedTest @ValueSource(strings = ["cpu-limit", "parallel-limit"])
    fun `simultaneous arms fail admission cleanly when configured worker limits cannot fit a whole row`(limit: String) {
        val policy = when (limit) {
            "cpu-limit" -> settings.copy(maxVcpusPerJob = 1)
            "parallel-limit" -> settings.copy(perHostParallel = 1)
            else -> settings
        }
        val frozen = List(4) { com.eignex.lab.bench.BenchCase("p$it") }
        val spec = ExperimentSpec("too-narrow", bench = BenchSpec("bench.json", frozenCases = frozen),
            grid = mapOf("param.mode" to listOf("1", "2")), simultaneousArms = true, host = Experiments.LAB_HOST)
        val queueFile = root.resolve("row-limits.json").also { Files.writeString(it, Json.encodeToString(policy)) }
        val limits = config.copy(nomadQueueSettings = queueFile)
        val early = assertFailsWith<IllegalArgumentException> {
            requireFrozenAdmission(limits, spec, JobOrigin.of(spec.name), Experiments.arms(spec))
        }
        val id = job(spec)
        val admission = queue(policy = policy, of = limits)
        admission.reconcile(); prepare(id, 4); backend.reconcile(); admission.reconcile()
        val job = store.job(id)!!
        assertEquals(Status.FAILED, job.status)
        val error = assertNotNull(job.error)
        val remedy = when (limit) {
            "cpu-limit" -> "configured CPU limits"
            else -> "per-host case limit of 1"
        }
        assertContains(error, remedy)
        assertContains(assertNotNull(early.message), remedy)
        assertTrue(store.execution.sessions(id).none { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP })
    }

    @Test fun `a planner CPU increase on simultaneousArms automatically sizes the solve session to fit without pausing`() {
        val cloud = settings.targets.single { !it.native }
        val policy = settings.copy(targets = settings.targets.map { target ->
            if (target.native) target else target.copy(template = cloud.template.copy(budget = ResourceBudget(8000, 4096, 4)))
        })
        val queueFile = root.resolve("wide-cloud.json").also { Files.writeString(it, Json.encodeToString(policy)) }
        val limits = config.copy(nomadQueueSettings = queueFile)
        val spec = ExperimentSpec("planner-pair", host = HostPlacement.AUTO, simultaneousArms = true,
            configs = listOf(mapOf("label" to "baseline"), mapOf("label" to "candidate")),
            bench = BenchSpec("bench.json", runTimeoutSec = 60))
        val id = job(spec)
        val initial = queue(policy = policy, of = limits)
        initial.reconcile()
        val preparation = store.execution.sessions(id).single()
        val pinned = store.execution.manifest(preparation.id)
        prepare(id, count = 1, caseCpus = 3)
        backend.reconcile()
        initial.reconcile()

        val admitted = assertNotNull(store.job(id))
        assertFalse(admitted.paused)
        assertNull(admitted.error)
        assertEquals(pinned, store.execution.manifest(preparation.id))
        assertEquals(1, publications)
        val solve = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE }
        assertEquals(ResourceBudget(6000, 1280, 2), solve.budget)
        assertEquals(cloud.template.nodeClass, store.execution.placement(solve.id).nodeClass)
        val token = solveToken(solve)
        store.execution.bind(solve.id, token, "solve-allocation", "compatible-cloud", solve.release)
        val claim = assertNotNull(store.execution.claim(solve.id, token, "solve-allocation"))
        assertEquals(listOf(0, 1), claim.indices.sorted())
        store.execution.phase(claim.owner, "uploading")
        val results = claim.indices.map { ExecutionCaseResult(it, 0, now() - 1, now(), "{}") }
        assertTrue(backend.commit(claim.owner, IterationResult(results)))
        assertEquals(listOf(0, 1), store.execution.acceptedIndices(id).single { it.first != ExecutionStore.PREPARATION }.second.sorted())
        assertTrue(store.job(id)!!.commands.all { it.host == RecordedHost.of("compatible-cloud") })
    }

    @Test fun `long prepared plans start solving immediately without hours confirmation`() {
        val spec = ExperimentSpec("long-plan", host = HostPlacement.AUTO,
            bench = BenchSpec("bench.json", runTimeoutSec = 60))
        val id = job(spec)
        val admission = queue()
        admission.reconcile()
        prepare(id, count = 200, timeoutSeconds = 3600)
        backend.reconcile()
        admission.reconcile()
        val running = assertNotNull(store.job(id))
        assertTrue(running.setupDone)
        assertFalse(running.paused)
        assertTrue(store.execution.sessions(id).any { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN })
    }

    @ParameterizedTest @ValueSource(strings = ["mac", "linux", "unconfigured"])
    fun `prepared simultaneous arms report platform and memory blockers without blaming sufficient CPU`(platform: String) {
        val policy = settings.copy(sessionMemoryMiB = 512, targets = settings.targets.map { target ->
            val memoryMiB = if (target.native) 18432 else 61587
            target.copy(tags = setOf("arch:arm64"), template = target.template.copy(budget = ResourceBudget(8000, memoryMiB, 6)))
        })
        val id = job(ExperimentSpec("prepared-pair", host = HostPlacement.AUTO, simultaneousArms = true,
            configs = listOf(mapOf("label" to "base"), mapOf("label" to "candidate"))))
        val admission = queue(policy = policy, nativeFree = platform == "mac")
        admission.reconcile()
        val requiredTags = when (platform) {
            "mac" -> setOf("platform:mac", "arch:arm64")
            "linux" -> setOf("platform:linux", "arch:arm64")
            else -> setOf("platform:linux", "arch:x86_64")
        }
        prepare(id, count = 1, caseMemoryMiB = 16384, requiredTags = requiredTags)
        backend.reconcile(); admission.reconcile()
        val preparation = store.execution.acceptedPreparation(id)
        assertNotNull(preparation)
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        if (platform == "linux") {
            val solve = solves.single()
            assertEquals(Desired.RUN, solve.desired)
            assertFalse(store.execution.placement(solve.id).native)
            assertEquals(ResourceBudget(2000, 33280, 2), solve.budget)
            val token = solveToken(solve)
            store.execution.bind(solve.id, token, "linux-pair", "cloud", "release")
            assertEquals(setOf(0, 1), store.execution.claim(solve.id, token, "linux-pair")!!.indices.toSet())
        } else {
            val rejected = store.job(id)!!
            assertEquals(Status.FAILED, rejected.status)
            val error = assertNotNull(rejected.error)
            assertContains(error, "fresh recipe whose output and runtime match")
            assertFalse(error.contains("raise sessionVcpus"))
            if (platform == "mac") {
                assertContains(error, "33280 MiB")
                assertContains(error, "18432 MiB")
                assertContains(error, "platform:mac")
                val receipt = store.execution.acceptedPreparationManifest(id)
                assertTrue(store.retry(id))
                backend.reconcile(); queue(policy = policy, nativeFree = false).reconcile()
                assertEquals(Status.FAILED, store.job(id)!!.status)
                assertEquals(error, store.job(id)!!.error)
                assertEquals(preparation, store.execution.acceptedPreparation(id))
                assertEquals(receipt, store.execution.acceptedPreparationManifest(id))
                assertEquals(listOf(ExecutionClass.PREPARE), store.execution.sessions(id).map { it.executionClass })
            } else {
                assertContains(error, "arch:x86_64")
                assertContains(error, "no configured worker matches")
            }
            assertTrue(solves.isEmpty())
        }
    }

    @Test fun `an explicit preparation output requires a compatible worker even with a bigger alternate platform`() {
        val policy = settings.copy(sessionMemoryMiB = 512, targets = settings.targets.map { target ->
            val memoryMiB = if (target.native) 18432 else 61587
            target.copy(template = target.template.copy(budget = ResourceBudget(8000, memoryMiB, 6)))
        })
        val declaration = WorkerPreparation(setOf("platform:mac", "arch:arm64"), WorkerBuildTarget("mac", "arm64"))
        val id = job(ExperimentSpec("platform-bound", host = HostPlacement.AUTO, simultaneousArms = true,
            configs = listOf(mapOf("label" to "base"), mapOf("label" to "candidate"))))
        val admission = NomadQueue(config, store, backend, artifacts, policy, { true }, nativeAllowed = { true },
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { target ->
                        input(job.id, target.os, target.arch).copy(
                            build = WorkerBuild(benchManifest = "bench.json", preparation = declaration))
                    }
            })
        admission.reconcile(); prepare(id, count = 1, caseMemoryMiB = 16384); backend.reconcile(); admission.reconcile()
        val accepted = assertNotNull(store.execution.acceptedPreparation(id))
        assertTrue(accepted.armPlans.values.all { BenchCases.resources(it).requiredTags.isEmpty() })
        assertEquals(Status.FAILED, store.job(id)!!.status)
        val error = assertNotNull(store.job(id)!!.error)
        assertContains(error, "33280 MiB")
        assertContains(error, "arch:arm64, platform:mac")
        assertContains(error, "offer at most 18432 MiB")
        assertContains(error, "fresh recipe whose output and runtime match")
        assertFalse(error.contains("raise sessionVcpus"))
        assertTrue(store.execution.sessions(id).none { it.executionClass == ExecutionClass.SOLVE })
    }

    @Test fun `prepared simultaneous arms wait for occupied native memory when the configured budget fits`() {
        val nativeBudget = ResourceBudget(8000, 33280, 2)
        val native = settings.targets.single { it.native }
        val policy = settings.copy(sessionMemoryMiB = 512,
            targets = listOf(native.copy(template = native.template.copy(budget = nativeBudget))))
        val id = job(ExperimentSpec("occupied-pair", host = HostPlacement.AUTO, simultaneousArms = true,
            configs = listOf(mapOf("label" to "base"), mapOf("label" to "candidate"))))
        val admission = queue(policy = policy)
        admission.reconcile(); prepare(id, count = 1, caseMemoryMiB = 16384, requiredTags = setOf("platform:mac", "arch:arm64"))
        backend.reconcile()
        val background = job(ExperimentSpec("memory-reservation", host = Experiments.LAB_HOST, priority = -2))
        store.setPriority(background, -2)
        val held = ResourceBudget(1000, 512)
        val template = native.template.copy(budget = held, nativeCapacity = nativeBudget)
        store.execution.createSession("memory-reservation", background, ExecutionClass.PREPARE, "release", held,
            ExecutionStore.token(), template.render().toString())
        admission.reconcile()
        assertTrue(store.job(id)!!.setupDone)
        assertFalse(store.job(id)!!.status.isTerminal)
        assertTrue(store.execution.sessions(id).none { it.executionClass == ExecutionClass.SOLVE })

        store.execution.loseSession("memory-reservation", "fixture releases native memory")
        store.finish(background, Status.DONE)
        admission.reconcile()
        val solve = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE }
        assertEquals(ResourceBudget(2000, 33280, 2), solve.budget)
    }

    @ParameterizedTest @ValueSource(ints = [1, 4, 8])
    fun `cloud jobs auto-pack up to maxSessionVcpus and fan out within maxVcpusPerJob`(cap: Int) {
        val admission = queue(policy = settings.copy(maxVcpusPerJob = cap))
        val id = job(ExperimentSpec("one-vcpu", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        admission.reconcile(); prepare(id, 8); backend.reconcile()
        repeat(3) { admission.reconcile() }
        val solves = liveSolves(id)
        val expected = when (cap) {
            1 -> listOf(ResourceBudget(1000, 768, 1)) // Single-case minimum uses 1 vCPU without overhead.
            4 -> listOf(ResourceBudget(4000, 2304, 4)) // One auto-packed 4-vCPU session runs 4 cases.
            else -> listOf(ResourceBudget(4000, 2304, 4), ResourceBudget(4000, 2304, 4)) // Two 4-vCPU sessions = 8 cases.
        }
        assertEquals(expected, solves.map { it.budget })
        assertTrue(solves.none { store.execution.submission(it.id).contains("node.unique.id") })
    }

    @ParameterizedTest @ValueSource(ints = [8, 16])
    fun `a job spreads auto-packed sessions over several workers up to the live total cap`(total: Int) {
        val id = job(ExperimentSpec("spread", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        val policy = settings.copy(maxVcpusPerJob = total)
        queue(policy = policy).reconcile(); prepare(id, 16); backend.reconcile()
        repeat(3) { queue(policy = policy).reconcile() }
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        assertEquals(total / 4, solves.size)
        assertTrue(solves.all { it.budget.cpuMillis == 4000 && it.budget.parallel == 4 }, "each session auto-packs to maxSessionVcpus")
        assertEquals(total * 1000, solves.sumOf { it.budget.cpuMillis })
        assertTrue(solves.none { store.execution.placement(it.id).native })
    }

    @Test fun `on the native machine a scheduled job auto-packs and fans out across free local cores`() {
        val id = job(ExperimentSpec("native-sweep@abc", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        queue().reconcile(); prepare(id, 8); backend.reconcile()
        repeat(3) { queue().reconcile() }
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
        assertEquals(2, solves.size, "scheduled runs fan out across local cores up to maxParallel=6 with 4+2 sessions")
        assertEquals(listOf(ResourceBudget(2000, 1280, 2), ResourceBudget(4000, 2304, 4)),
            solves.map { it.budget }.sortedBy { it.cpuMillis })
        assertTrue(solves.all { store.execution.placement(it.id).native })
    }

    @Test fun `on the native machine an ordinary submitted job auto-packs and scales multiple sessions across free local cores`() {
        val id = job(ExperimentSpec("submitted-native", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        val policy = nativeSolveSettings().copy(maxSessionsPerJob = 8)
        queue(policy = policy).reconcile(); prepare(id, 8); backend.reconcile()
        repeat(3) { queue(policy = policy).reconcile() }
        val solves = liveSolves(id)
        assertEquals(2, solves.size, "eight cores fit 4-case + 2-case sessions (6 cases total) within maxParallel=6")
        assertEquals(listOf(ResourceBudget(2000, 1280, 2), ResourceBudget(4000, 2304, 4)),
            solves.map { it.budget }.sortedBy { it.cpuMillis })
        assertTrue(solves.all { store.execution.placement(it.id).native })
        assertEquals(6000L, store.execution.nativeReservation().first)
    }

    @Test fun `an ended job's unstopped native session no longer holds the native budget`() {
        val ended = job(ExperimentSpec("ended-native", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        val live = job(ExperimentSpec("live-native", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        queue(cores = 6).reconcile()
        assertEquals(6000L to 3072L, store.execution.nativeReservation())
        // Ended without its session being stopped, as when observing the job keeps failing.
        store.finish(ended, Status.FAILED, "lost")
        assertEquals(3000L to 1536L, store.execution.nativeReservation())
        assertTrue(store.execution.sessions(live).isNotEmpty())
    }

    @Test fun `automatic preparation skips a native build pool smaller than three cores`() {
        val id = job(ExperimentSpec("small-build-pool", host = HostPlacement.AUTO))
        queue(of = config.copy(buildCores = 2)).reconcile()
        val session = store.execution.sessions(id).single()
        assertFalse(store.execution.placement(session.id).native)
        assertEquals(3000, session.budget.cpuMillis)
    }

    @Test fun `a pending cloud build that cannot fit the native build pool leaves native solves runnable`() {
        val low = job(ExperimentSpec("native-solve", host = Experiments.LAB_HOST))
        queue().reconcile(); prepare(low, 4); backend.reconcile()
        val high = job(ExperimentSpec("cloud-build", host = HostPlacement.AUTO))
        store.setPriority(high, 20)
        val split = config.copy(buildCores = 2)
        val scheduler = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            nativeCapacity = nativeCapacity(split, settings), nativeBuildCores = split.buildCores, nativeNodeTags = split.localNodeTags)
        queue(of = split, admitting = scheduler).reconcile()
        val pending = store.execution.sessions(high).single()
        assertFalse(store.execution.placement(pending.id).native)
        assertNull(pending.allocation)
        val solves = liveSolves(low)
        assertTrue(solves.isNotEmpty() && solves.all { store.execution.placement(it.id).native })
        val solve = solves.first()
        scheduler.reconcile()
        assertEquals(Desired.RUN, store.execution.session(solve.id)!!.desired)
        val token = solveToken(solve)
        store.execution.bind(solve.id, token, "backfill", "native", "release")
        assertNotNull(scheduler.claim(solve.id, token, "backfill"))
    }

    @Test fun `preparations with cores of their own start beside solves that fill the performance cores`() {
        val policy = nativeSolveSettings()
        val split = config.copy(cores = 4, buildCores = 6)
        val solving = job(ExperimentSpec("full-width", host = Experiments.LAB_HOST))
        queue(policy = policy, of = split).reconcile(); prepare(solving, 6); backend.reconcile(); queue(policy = policy, of = split).reconcile()
        assertEquals(4000, liveSolves(solving).sumOf { it.budget.cpuMillis })

        val building = job(ExperimentSpec("building", host = Experiments.LAB_HOST))
        queue(policy = policy, of = split).reconcile()
        val preparation = store.execution.sessions(building).single()
        assertEquals(ExecutionClass.PREPARE, preparation.executionClass)
        assertTrue(store.execution.placement(preparation.id).native)
        assertEquals(4000L, store.execution.nativeReservation(NativeCpu.SOLVES).first)
        assertEquals(3000L, store.execution.nativeReservation(NativeCpu.BUILDS).first)

        // Two preparations fit alongside the full solve allocation.
        val waiting = job(ExperimentSpec("waiting-build", host = Experiments.LAB_HOST))
        queue(policy = policy, of = split).reconcile()
        assertEquals(6000L, store.execution.nativeReservation(NativeCpu.BUILDS).first)
        prepare(building, 6); backend.reconcile(); queue(policy = policy, of = split).reconcile()
        assertTrue(liveSolves(building).isEmpty(), "no solve goes beyond the performance cores")
        assertEquals(4000L, store.execution.nativeReservation(NativeCpu.SOLVES).first)
        assertTrue(store.execution.nativeReservation(NativeCpu.BUILDS).first <= 6000L)
        assertTrue(store.execution.sessions(waiting).all { it.executionClass == ExecutionClass.PREPARE })
    }

    @Test fun `native preparations share CPU and memory budgets and overflow spills to Spot`() {
        val first = job(ExperimentSpec("first-native", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        val second = job(ExperimentSpec("second-native", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        val waiting = job(ExperimentSpec("waiting-native", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        val automatic = job(ExperimentSpec("automatic", problems = listOf(mapOf("suite" to "s")), host = Experiments.AUTO_HOST))
        queue(cores = 6).reconcile()
        assertEquals(1, store.execution.sessions(first).size)
        assertEquals(1, store.execution.sessions(second).size)
        assertEquals(6000L to 3072L, store.execution.nativeReservation())
        assertTrue(store.execution.sessions(waiting).isEmpty())
        assertTrue(store.execution.submission(store.execution.sessions(automatic).single().id).contains("hard-quota"))
        store.requestCancel(first); backend.reconcile(); queue(cores = 6).reconcile()
        assertEquals(1, store.execution.sessions(waiting).size)
        assertEquals(0, store.execution.failureCount(waiting))
    }

    @Test fun `native replacement waits for resource capacity rather than experiment ownership`() {
        val waiting = job(ExperimentSpec("retry-native", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        queue(cores = 3).reconcile()
        store.execution.loseSession(store.execution.sessions(waiting).single().id, "infrastructure:lost")
        val owner = job(ExperimentSpec("owner-native", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        queue(cores = 3).reconcile(); backend.reconcile()
        assertEquals(1, store.execution.sessions(waiting).size)
        store.requestCancel(owner); backend.reconcile(); backend.reconcile()
        assertEquals(2, store.execution.sessions(waiting).size)
        assertEquals(1, store.execution.sessions(waiting).count { it.desired == Desired.RUN })
    }

    @Test fun `native ownership is fenced atomically even when admission and replacement race`() {
        val owner = job(ExperimentSpec("atomic-owner", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        queue().reconcile()
        val waiting = job(ExperimentSpec("atomic-waiting", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST))
        val original = store.execution.sessions(owner).single()
        val manifest = store.execution.manifest(original.id).copy(session = java.util.UUID.randomUUID().toString(), experiment = store.job(waiting)!!.experiment!!)
        val template = settings.targets.single { it.os == "mac" }.template.copy(budget = manifest.budget)
        assertFailsWith<IllegalStateException> { backend.enqueue(waiting, manifest, template, settings.workerApi) }
        assertTrue(store.execution.sessions(waiting).isEmpty())
        assertEquals(Status.QUEUED, store.job(waiting)!!.status)
        store.requestCancel(owner); backend.reconcile()
        backend.enqueue(waiting, manifest, template, settings.workerApi)
        assertEquals(manifest.session, store.execution.sessions(waiting).single().id)
    }

    @Test fun `repeated Spot losses replenish workers without failing healthy siblings or republishing source`() {
        val id = job(wide); queue().reconcile(); prepare(id, 6); backend.reconcile(); queue(cores = 4).reconcile()
        val siblings = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && store.execution.submission(it.id).contains("advisory-native") }.map { it.id }.toSet()
        repeat(8) {
            val active = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP && store.execution.submission(it.id).contains("hard-quota") }
            store.execution.loseSession(active.id, "infrastructure:spot")
            queue(cores = 4).reconcile()
            assertEquals(Status.RUNNING, store.job(id)!!.status)
            assertNull(store.job(id)!!.error)
            assertEquals(2, store.execution.sessions(id).count { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP })
            assertTrue(store.execution.sessions(id).filter { it.id in siblings }.all { it.desired == Desired.RUN })
        }
        assertTrue(store.job(id)!!.commands.all { it.status == Status.QUEUED })
        assertEquals(8, store.execution.failureCount(id))
        assertEquals(1, store.execution.accepted(id).size)
        assertEquals(1, publications)
    }

    @Test fun `holds pauses and cancellation never admit new work`() {
        val id = job(); queue { false }.reconcile(); assertTrue(store.execution.sessions(id).isEmpty())
        store.setPaused(id, true); queue().reconcile(); assertTrue(store.execution.sessions(id).isEmpty())
        store.setPaused(id, false); queue().reconcile(); prepare(id)
        store.requestCancel(id); queue().reconcile()
        assertFalse(store.job(id)!!.setupDone)
        assertEquals(listOf(ExecutionClass.PREPARE), store.execution.sessions(id).map { it.executionClass })
    }

    @Test fun `cloud selection uses Spot unless explicitly on demand`() {
        val spec = ExperimentSpec("cloud", profile = ProfileMain(main = "com.eignex.Main", runTimeoutSec = 60, classpath = listOf("tools/lib/*")), nodeTags = NodeSelector(require = setOf("cloud")))
        assertEquals(listOf(CapacityMarket.SPOT), settings.matching(spec, spec.name).map { it.market })
        assertEquals(Experiments.AWS_HOST, Placement.host(spec, spec.name, config.workers))
        assertTrue(settings.matching(spec.copy(nodeTags = NodeSelector(require = setOf("on-demand"))), spec.name).isEmpty())
        val stored = Json.encodeToString(WorkManifest.serializer(),
            WorkManifest("s", "r", spec, listOf(PlannedArm(Arm("base", emptyMap()), "a".repeat(40))), emptyList(),
                listOf(input(1, "linux", "amd64")), ResourceBudget(1000, 1024), solveJavaOptions = "-Xmx256m", preparationTimeoutSec = 60))
        assertEquals("-Xmx256m", Json.decodeFromString<WorkManifest>(stored).solveJavaOptions)
    }

    @Test fun `a lost worker is replenished while other sessions keep solving without publishing source again`() {
        val id = job(wide); queue().reconcile(); prepare(id, 6); queue().reconcile()
        val solve = store.execution.sessions(id).first { it.executionClass == ExecutionClass.SOLVE }
        store.execution.loseSession(solve.id, "infrastructure:spot")
        queue().reconcile()
        assertEquals(2, store.execution.sessions(id).count { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP })
        assertEquals(1, publications)
        assertEquals(6, store.job(id)!!.commands.size)
    }

    @Test fun `solve sessions carrying a source build size memory for the build independently of remaining solve slots`() {
        val cloud = settings.targets.single { !it.native }.let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(24000, 8), budget = ResourceBudget(8000, 28672, 6)))
        }
        val native = settings.targets.single { it.native }.let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(32000, 10), budget = ResourceBudget(8000, 24576, 6)))
        }
        val tiny = cloud.copy(template = cloud.template.copy(nodeClass = "tiny-cloud",
            cpuCapacity = NomadCpuCapacity(4000, 2), budget = ResourceBudget(2000, 3840, 1)))
        val policy = settings.copy(targets = listOf(native, cloud, tiny),
            preparationBudget = ResourceBudget(2000, 4096), sessionMemoryMiB = 512, maxVcpusPerJob = 5)
        val spec = ExperimentSpec("mps-build-mem", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val jobId = job(spec)
        val job = store.job(jobId)!!
        val plan = com.eignex.lab.bench.BenchPlan(listOf(com.eignex.lab.bench.BenchCase("c1",
            resources = com.eignex.lab.bench.BenchResources(cpus = 1, memoryMiB = 3072, timeoutSeconds = 60))))
        val builtMac = input(jobId, "mac", "arm64").copy(build = null)
        val sourceLinux = input(jobId, "linux", "amd64").copy(build = WorkerBuild(benchManifest = "bench.json"))
        val bundles = listOf(builtMac, sourceLinux)

        // A narrowed 1-slot cloud solve with a source build gets the job's preparation memory (8192 MiB), not 3584 MiB.
        val cloudBuildMem = policy.solveBuildMemoryMiB(cloud, bundles)
        assertEquals(8192, cloudBuildMem)
        val narrowed = assertNotNull(policy.solveBudget(cloud, job, plan, maxCases = 1, cpuCeiling = 1000, minMemoryMiB = cloudBuildMem))
        assertEquals(ResourceBudget(1000, 8192, 1), narrowed)

        // A same-platform prebuilt archive adds no build memory overhead.
        assertEquals(0, policy.solveBuildMemoryMiB(native, bundles))
        val prebuilt = assertNotNull(policy.solveBudget(native, job, plan, maxCases = 1, cpuCeiling = 1000, minMemoryMiB = 0))
        assertEquals(ResourceBudget(1000, 3584, 1), prebuilt)

        // A target smaller than preparationBudget.memoryMiB cannot host a source-building solve, though it fits prebuilt work.
        val tinyBuildMem = policy.solveBuildMemoryMiB(tiny, bundles)
        assertEquals(4096, tinyBuildMem)
        assertNull(policy.solveBudget(tiny, job, plan, maxCases = 1, minMemoryMiB = tinyBuildMem))
        assertEquals(ResourceBudget(1000, 3584, 1),
            policy.solveBudget(tiny, job, plan, maxCases = 1, minMemoryMiB = 0))

        // End-to-end: after Mac preparation with 3072 MiB cases, a narrowed one-slot cloud solve needing a source build gets 8192 MiB.
        val q = NomadQueue(config.copy(cores = 3, maxParallel = 6), store, backend, artifacts,
            policy.copy(targets = listOf(native, cloud), maxVcpusPerJob = 4), { true }, nativeAllowed = { true },
            source = { j, targets, _ ->
                Experiments.arms(j.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { t -> input(j.id, t.os, t.arch).copy(build = WorkerBuild(benchManifest = "bench.json")) }
            })
        q.reconcile()
        val (claim, recipe) = preparing(jobId)
        val macPrepared = recipe.bundles.single { it.os == "mac" && it.arch == "arm64" }.copy(build = null)
        val fourCases = com.eignex.lab.bench.BenchPlan((1..4).map { idx ->
            com.eignex.lab.bench.BenchCase("c$idx", resources = com.eignex.lab.bench.BenchResources(1, 3072, 60))
        })
        store.execution.phase(claim.owner, "preparing")
        val selected = backend.selectPreparation(claim.owner, listOf(fourCases.cases.map(BenchRuns::problem)))
        store.execution.phase(claim.owner, "uploading")
        backend.commit(claim.owner, IterationResult(emptyList(),
            artifacts = mapOf("preparation/${macPrepared.commit}.zip" to macPrepared.sha256),
            preparation = PreparationResult(selected, listOf(macPrepared),
                artifacts = mapOf("preparation/${macPrepared.commit}.zip" to macPrepared.sha256),
                benchPlan = fourCases, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("mps", "mps"),
                armPlans = recipe.arms.associate { it.arm.label to fourCases })))
        // Native takes 3 vCPUs for 3 cases (leaving 1 vCPU of maxVcpusPerJob=4 for cloud), forcing cloud to narrow to 1 solve slot.
        backend.reconcile()
        q.reconcile()
        val cloudSolve = store.execution.sessions(jobId).single {
            it.executionClass == ExecutionClass.SOLVE && store.execution.placement(it.id).enforcement == CpuEnforcement.HARD_QUOTA
        }
        assertEquals(1000, cloudSolve.budget.cpuMillis)
        assertEquals(1, cloudSolve.budget.parallel)
        assertEquals(8192, cloudSolve.budget.memoryMiB)
    }

    @Test fun `simultaneous arms reject when source build memory eliminates the only target fitting a whole row`() {
        val native = settings.targets.single { it.native }.let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(12000, 4), budget = ResourceBudget(4000, 12288, 1)))
        }
        val smallCloud = settings.targets.single { !it.native }.let {
            it.copy(template = it.template.copy(nodeClass = "small-cloud",
                cpuCapacity = NomadCpuCapacity(16000, 8), budget = ResourceBudget(8000, 3584, 4)))
        }
        val policy = settings.copy(
            targets = listOf(native, smallCloud),
            preparationBudget = ResourceBudget(2000, 4096, 1),
            sessionMemoryMiB = 512,
            maxVcpusPerJob = 4,
            localFirstMs = 0,
        )
        // Two arms per row (rowWidth = 2), 1024 MiB per case => row needs 2560 MiB.
        // smallCloud (3584 MiB) fits the row's case memory but cannot fit the 4096 MiB source-build floor.
        // native is prebuilt (0 build floor) and fits 1 case (maxParallel = 1), so it cannot host a 2-arm paired row.
        val spec = ExperimentSpec("paired-build-mem", bench = BenchSpec("bench.json"),
            grid = mapOf("arm" to listOf("a", "b")), simultaneousArms = true, host = HostPlacement.AUTO)
        val jobId = job(spec)
        val q = NomadQueue(config.copy(cores = 4, maxParallel = 1), store, backend, artifacts,
            policy, { true }, nativeAllowed = { true },
            source = { j, targets, _ ->
                Experiments.arms(j.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { t -> input(j.id, t.os, t.arch).copy(build = WorkerBuild(benchManifest = "bench.json")) }
            })
        q.reconcile()
        val (claim, recipe) = preparing(jobId)
        val macPrepared = recipe.bundles.single { it.os == "mac" && it.arch == "arm64" }.copy(build = null)
        val plan = com.eignex.lab.bench.BenchPlan(listOf(
            com.eignex.lab.bench.BenchCase("c1", resources = com.eignex.lab.bench.BenchResources(1, 1024, 60)),
        ))
        store.execution.phase(claim.owner, "preparing")
        val selected = backend.selectPreparation(claim.owner, listOf(plan.cases.map(BenchRuns::problem)))
        store.execution.phase(claim.owner, "uploading")
        backend.commit(claim.owner, IterationResult(emptyList(),
            artifacts = mapOf("preparation/${macPrepared.commit}.zip" to macPrepared.sha256),
            preparation = PreparationResult(selected, listOf(macPrepared),
                artifacts = mapOf("preparation/${macPrepared.commit}.zip" to macPrepared.sha256),
                benchPlan = plan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("paired", "paired"),
                armPlans = recipe.arms.associate { it.arm.label to plan })))
        backend.reconcile()
        q.reconcile()
        val failed = store.job(jobId)!!
        assertEquals(Status.FAILED, failed.status)
        assertTrue(failed.error.orEmpty().contains("simultaneousArms needs 2 case slots"), "got: ${failed.error}")
    }

    @Test fun `cross-platform solve manifests carry planner-staged source inputs while same-platform archives omit them`() {
        val spec = ExperimentSpec("staged-source-cross", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val id = job(spec)
        val q = NomadQueue(config.copy(cores = 3, maxParallel = 1), store, backend, artifacts,
            settings.copy(maxVcpusPerJob = 4), { true }, nativeAllowed = { true },
            source = { j, targets, _ ->
                Experiments.arms(j.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { t -> input(j.id, t.os, t.arch).copy(build = WorkerBuild(benchManifest = "bench.json")) }
            })
        q.reconcile()
        val (claim, recipe) = preparing(id)
        val stagedPath = "klause-bench/build/lab-inputs/${"b".repeat(64)}/input-normalized-ppp_1-12_16.opb"
        val stagedFile = InputFile(stagedPath, "b".repeat(64), 42)
        val macPrepared = recipe.bundles.single { it.os == "mac" && it.arch == "arm64" }.let {
            it.copy(build = null, files = it.files + stagedFile)
        }
        val sharedSource = SharedInput(stagedFile, "input-blobs/${"b".repeat(64)}")
        val plan = com.eignex.lab.bench.BenchPlan(List(2) { i ->
            com.eignex.lab.bench.BenchCase("p$i",
                inputs = listOf(com.eignex.lab.bench.BenchInput(stagedPath, com.eignex.lab.bench.BenchInputRoot.SOURCE, "model", "b".repeat(64))),
                resources = com.eignex.lab.bench.BenchResources(1, 512, 60))
        })
        store.execution.phase(claim.owner, "preparing")
        val selected = backend.selectPreparation(claim.owner, listOf(plan.cases.map(BenchRuns::problem)))
        store.execution.phase(claim.owner, "uploading")
        backend.commit(claim.owner, IterationResult(emptyList(),
            artifacts = mapOf("preparation/${macPrepared.commit}.zip" to macPrepared.sha256),
            preparation = PreparationResult(selected, listOf(macPrepared),
                artifacts = mapOf("preparation/${macPrepared.commit}.zip" to macPrepared.sha256),
                benchPlan = plan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("pb", "pb"),
                armPlans = recipe.arms.associate { it.arm.label to plan },
                sharedSourceInputs = listOf(sharedSource))))
        backend.reconcile()
        q.reconcile()

        val sessions = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        val nativeManifest = store.execution.manifest(sessions.single { store.execution.placement(it.id).native }.id)
        val cloudManifest = store.execution.manifest(sessions.single { !store.execution.placement(it.id).native }.id)
        // Mac solve uses the Mac prepared bundle which already holds the staged source input.
        assertTrue(nativeManifest.sharedSourceInputs.isEmpty())
        assertTrue(nativeManifest.schemaVersion <= 10)
        // Linux solve builds from git source and receives sharedSourceInputs with protocol 11.
        assertEquals(listOf(sharedSource), cloudManifest.sharedSourceInputs)
        assertEquals(11, cloudManifest.schemaVersion)
    }

    @Test fun `cloud preparation skips undersized workers for both wide jobs and Native links`() {
        val large = target(NomadPlatform.LINUX, "gcp-general-spot").let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(8000, 8), budget = ResourceBudget(8000, 28672, 6)))
        }
        val small = large.copy(template = large.template.copy(nodeClass = "gcp-general-small-spot",
            cpuCapacity = NomadCpuCapacity(2000, 2), budget = ResourceBudget(2000, 6144, 2)))
        val policy = settings.copy(
            targets = listOf(small, large),
            preparationBudget = ResourceBudget(2000, 4096, 1),
            maxVcpusPerJob = 16,
        )
        val capacity = CapacitySettings(listOf(
            CapacityPool("small", "gcp-general-small-spot", 2, 6144, 4, setOf("arch:x86_64"), hourlyUsd = 0.02),
            CapacityPool("large", "gcp-general-spot", 8, 28672, 4, setOf("arch:x86_64"), hourlyUsd = 0.08),
        ))
        // A warm two-vCPU node cannot host preparation, even when it costs less.
        control.nodeInventory["warm-small"] = buildJsonObject {
            put("ID", "warm-small"); put("NodeClass", "gcp-general-small-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "2000"); put("cpu.numcores", "2") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 6144) } }
        }
        val wideId = job(ExperimentSpec("wide-prep", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = policy, capacity = capacity).reconcile()
        val widePrep = store.execution.sessions(wideId).single()
        assertEquals("gcp-general-spot", store.execution.placement(widePrep.id).nodeClass)
        assertEquals(ResourceBudget(3000, 6144, 1), widePrep.budget)

        // A Kotlin/Native link needs 16 GiB even at the minimum preparation CPU allocation.
        val linkSpec = ExperimentSpec("kn-link",
            profile = ProfileMain(script = "run.sh", buildTasks = listOf(":klause:linkLpProfileReleaseExecutableLinuxX64")), host = Experiments.AWS_HOST)
        val linkId = job(linkSpec)
        val linkQueue = NomadQueue(config, store, backend, artifacts, policy, { true }, capacitySettings = capacity,
            source = { j, targets, _ ->
                Experiments.arms(j.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { t ->
                        input(j.id, t.os, t.arch).copy(build = WorkerBuild(listOf(":klause:linkLpProfileReleaseExecutableLinuxX64")))
                    }
            })
        linkQueue.reconcile()
        val linkPrep = store.execution.sessions(linkId).single()
        assertEquals("gcp-general-spot", store.execution.placement(linkPrep.id).nodeClass)
        assertEquals(ResourceBudget(3000, 16384, 1), linkPrep.budget)

        // An 8 GiB worker can run ordinary cloud builds but cannot fit the Native linker.
        val smallOnlyPolicy = policy.copy(targets = listOf(small.copy(template = small.template.copy(
            cpuCapacity = NomadCpuCapacity(3000, 3), budget = ResourceBudget(3000, 8192)))))
        val rejectedId = job(linkSpec.copy(name = "kn-link-too-small"))
        val smallOnlyQueue = NomadQueue(config, store, backend, artifacts, smallOnlyPolicy, { true },
            source = { j, targets, _ ->
                Experiments.arms(j.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { t ->
                        input(j.id, t.os, t.arch).copy(build = WorkerBuild(listOf(":klause:linkLpProfileReleaseExecutableLinuxX64")))
                    }
            })
        smallOnlyQueue.reconcile()
        val rejected = store.job(rejectedId)!!
        assertEquals(Status.FAILED, rejected.status)
        assertTrue(rejected.error.orEmpty().contains("16384 MiB"), "got: ${rejected.error}")

        // Committed bench manifests expose their buildTasks so bench Kotlin/Native link builds enforce the same floor.
        val manifestJson = Json.parseToJsonElement(
            """{"main":"fixture.Bench","classpath":["build/classes"],"buildTasks":[":klause:linkLpProfileReleaseExecutableLinuxX64"]}""").jsonObject
        val benchTasks = committedBuildTasks(manifestJson)
        assertEquals(listOf(":klause:linkLpProfileReleaseExecutableLinuxX64"), benchTasks)
        assertEquals(16384, policy.preparationMemoryFloorMiB(listOf(
            input(wideId, "linux", "amd64").copy(build = WorkerBuild(benchTasks, benchManifest = "bench.json")))))
    }

    @Test fun `manual retry of a cloud-only failed preparation readmits on live targets independently of solve width`() {
        val large = target(NomadPlatform.LINUX, "gcp-general-spot").let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(8000, 8), budget = ResourceBudget(8000, 28672, 6)))
        }
        val small = large.copy(template = large.template.copy(nodeClass = "gcp-general-small-spot",
            cpuCapacity = NomadCpuCapacity(3000, 3), budget = ResourceBudget(3000, 6144, 2)))
        val initialPolicy = settings.copy(targets = listOf(small, large), preparationBudget = ResourceBudget(2000, 4096, 1), maxVcpusPerJob = 16)
        control.nodeInventory["warm-small"] = buildJsonObject {
            put("ID", "warm-small"); put("NodeClass", "gcp-general-small-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "3000"); put("cpu.numcores", "3") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 6144) } }
        }
        val id = job(ExperimentSpec("cloud-retry-prep", problems = listOf(mapOf("suite" to "s")), host = Experiments.AWS_HOST))
        queue(policy = initialPolicy).reconcile()
        val first = store.execution.sessions(id).single()
        assertEquals("gcp-general-small-spot", store.execution.placement(first.id).nodeClass)
        assertEquals(ResourceBudget(3000, 6144, 1), first.budget)

        val (claim, _) = preparing(id, first)
        store.execution.rejectBuild(claim.owner, "oom during linking")
        assertEquals(Status.FAILED, store.job(id)!!.status)

        // Small node class is retired before manual retry; backend.reconcile must yield to NomadQueue.
        control.nodeInventory.remove("warm-small")
        assertTrue(store.retry(id))
        backend.reconcile()
        assertEquals(listOf(first.id), store.execution.sessions(id).map { it.id })

        val updatedPolicy = initialPolicy.copy(targets = listOf(large))
        queue(policy = updatedPolicy).reconcile()
        val retried = store.execution.sessions(id).single { it.desired == Desired.RUN }
        assertEquals("gcp-general-spot", store.execution.placement(retried.id).nodeClass)
        assertEquals(ResourceBudget(3000, 6144, 1), retried.budget)
    }

    @Test fun `lower priority work cannot enter a warm cloud node or alternate pool while higher priority cloud work is unallocated`() {
        val armTarget = target(NomadPlatform.LINUX, "arm-spot").let {
            it.copy(template = it.template.copy(budget = ResourceBudget(8000, 8192, 6)), tags = setOf("arch:arm64"))
        }
        val amdTarget = target(NomadPlatform.LINUX, "amd-spot").let {
            it.copy(template = it.template.copy(budget = ResourceBudget(8000, 8192, 6)), tags = setOf("arch:x86_64"))
        }
        val policy = settings.copy(targets = listOf(armTarget, amdTarget), localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("arm", "arm-spot", 8, 8192, 2, setOf("arch:arm64"), hourlyUsd = 0.10),
            CapacityPool("amd", "amd-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.20),
        ))
        val high = job(ExperimentSpec("high-p20", host = HostPlacement.AUTO))
        store.setPriority(high, 20)
        val low = job(ExperimentSpec("low-p0", host = HostPlacement.AUTO))
        store.execution.queueRecipe(high, policy.copy(preparationBudget = ResourceBudget(6000, 3072)))
        // The warm node fits the three-vCPU minimum but not the high-priority job's six-vCPU build.
        control.nodeInventory["warm-amd"] = buildJsonObject {
            put("ID", "warm-amd"); put("NodeClass", "amd-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        control.nodeTasks["warm-amd"] = listOf(buildJsonObject {
            put("ID", "busy"); put("ClientStatus", "running")
            putJsonObject("AllocatedResources") {
                putJsonObject("Tasks") {
                    putJsonObject("worker") {
                        putJsonObject("Cpu") { put("CpuShares", 5000) }
                        putJsonObject("Memory") { put("MemoryMB", 2048) }
                    }
                }
            }
        })
        queue(policy = policy, capacity = cap, nativeFree = false).reconcile()
        val highPrep = store.execution.sessions(high).single()
        assertEquals("arm-spot", store.execution.placement(highPrep.id).nodeClass)
        assertEquals("70", Json.parseToJsonElement(store.execution.submission(highPrep.id)).jsonObject.getValue("Priority").jsonPrimitive.content)
        assertTrue(store.execution.sessions(low).isEmpty(), "smaller low-priority job must not slip into warm amd-spot ahead of unallocated p20")

        // Once the p20 preparation binds, low-priority work may immediately reuse the warm amd-spot capacity.
        store.execution.bind(highPrep.id, solveToken(highPrep), "prep-high", "arm-node", "release")
        queue(policy = policy, capacity = cap, nativeFree = false).reconcile()
        val lowPrep = store.execution.sessions(low).single()
        assertEquals("amd-spot", store.execution.placement(lowPrep.id).nodeClass)
        assertEquals("50", Json.parseToJsonElement(store.execution.submission(lowPrep.id)).jsonObject.getValue("Priority").jsonPrimitive.content)
    }

    @Test fun `reprioritizing to p20 revokes lower priority unallocated cloud solves without touching bound workers`() {
        val cloudOnly = settings.copy(targets = settings.targets.filter { !it.native }, maxSessionsPerJob = 2, maxVcpusPerJob = 8, localFirstMs = 0)
        val cloudBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            cloudPriority = CloudPriority(store, cloudOnly.targets, setOf("portable-spot"))::allows)
        val low = job(ExperimentSpec("low", host = HostPlacement.AUTO))
        val promoted = job(ExperimentSpec("promoted", host = HostPlacement.AUTO))
        val admission = queue(policy = cloudOnly, capacity = pools(), admitting = cloudBackend, nativeFree = false)
        admission.reconcile()
        prepare(low, 6); prepare(promoted, 6)
        cloudBackend.reconcile()
        admission.reconcile()
        val lowSolves = store.execution.sessions(low).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertEquals(2, lowSolves.size)
        // Bind one of low's workers; leave the second unallocated.
        val bound = lowSolves.first()
        val unbound = lowSolves.last()
        control.allocations["bound-low"] = NomadAllocation("bound-low", bound.nomadJobId, "n1", "running", "run")
        store.execution.bind(bound.id, solveToken(bound), "bound-low", "n1", "release")

        // Bump promoted to priority 20: low's unallocated cloud session is retired and not resurrected, while bound keeps running.
        store.setPriority(promoted, 20)
        cloudBackend.reconcile()
        assertEquals(Desired.RUN, store.execution.session(bound.id)!!.desired)
        assertEquals(Desired.STOP, store.execution.session(unbound.id)!!.desired)
        assertEquals("priority", store.execution.reports(low).single { it.session.id == unbound.id }.observation)
        admission.reconcile()
        assertEquals(listOf(bound.id), store.execution.sessions(low).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }.map { it.id })

        // Once promoted binds all of its sessions, low can open its second solve again.
        for ((i, s) in store.execution.sessions(promoted).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }.withIndex()) {
            control.allocations["prom-$i"] = NomadAllocation("prom-$i", s.nomadJobId, "n2", "running", "run")
            store.execution.bind(s.id, solveToken(s), "prom-$i", "n2", "release")
        }
        admission.reconcile()
        assertEquals(2, store.execution.sessions(low).count { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN })
    }

    @Test fun `higher priority preparation preempts a lower priority unbound cloud compiler slot`() {
        val cloudOnly = settings.copy(targets = settings.targets.filter { !it.native }, maxConcurrentBuildsPerNode = 2, localFirstMs = 0)
        val first = job(ExperimentSpec("low-1", host = Experiments.AWS_HOST))
        val second = job(ExperimentSpec("low-2", host = Experiments.AWS_HOST))
        val admission = queue(policy = cloudOnly, capacity = pools(), nativeFree = false)
        admission.reconcile()
        assertEquals(1, store.execution.sessions(first).count { it.desired == Desired.RUN })
        assertEquals(1, store.execution.sessions(second).count { it.desired == Desired.RUN })

        val urgent = job(ExperimentSpec("urgent-p20", host = Experiments.AWS_HOST))
        store.setPriority(urgent, 20)
        admission.reconcile()
        assertEquals(1, store.execution.sessions(urgent).count { it.desired == Desired.RUN })
        assertEquals(Desired.STOP, store.execution.sessions(second).single().desired, "newest lower-priority unbound prepare yields its slot")
    }

    @Test fun `a piled up lower priority backlog lets newer higher priority auto work enter cloud first`() {
        val policy = settings.copy(localFirstMs = 600_000)
        val olderLow = job(ExperimentSpec("older-low", host = HostPlacement.AUTO))
        val olderCreated = store.job(olderLow)!!.createdAt
        while (now() <= olderCreated) Thread.sleep(2)
        val newerHigh = job(ExperimentSpec("newer-high", host = HostPlacement.AUTO))
        store.setPriority(newerHigh, 20)
        val highCreated = store.job(newerHigh)!!.createdAt
        val fakeNow = olderCreated + policy.localFirstMs
        assertTrue(fakeNow - olderCreated >= policy.localFirstMs)
        assertTrue(fakeNow - highCreated < policy.localFirstMs, "newerHigh itself has not waited localFirstMs")

        queue(policy = policy, capacity = pools(), nativeFree = false, clock = { fakeNow }).reconcile()
        assertEquals(1, store.execution.sessions(newerHigh).size, "p20 takes the cloud ahead of older p0")
        assertTrue(store.execution.sessions(olderLow).isEmpty(), "older p0 does not jump ahead of p20")
    }

    @Test fun `an older cloud-tagged auto job does not let a fresh native-eligible job skip localFirstMs`() {
        val policy = settings.copy(localFirstMs = 600_000)
        val olderCloudTagged = job(ExperimentSpec("older-cloud-tag", host = HostPlacement.AUTO,
            nodeTags = NodeSelector(require = setOf("cloud"))))
        val olderCreated = store.job(olderCloudTagged)!!.createdAt
        while (now() <= olderCreated) Thread.sleep(2)
        val freshLocal = job(ExperimentSpec("fresh-local-p20", host = HostPlacement.AUTO))
        store.setPriority(freshLocal, 20)
        val fakeNow = olderCreated + policy.localFirstMs
        assertTrue(fakeNow - store.job(freshLocal)!!.createdAt < policy.localFirstMs)

        queue(policy = policy, capacity = pools(), nativeFree = false, clock = { fakeNow }).reconcile()
        assertTrue(store.execution.sessions(freshLocal).isEmpty(), "cloud-tagged job is not locally eligible and must not waive localFirstMs")
        assertEquals(1, store.execution.sessions(olderCloudTagged).size)
    }

    @Test fun `an unallocated cloud preparation hands off to the native worker without republishing source`() {
        val high = job(ExperimentSpec("handoff-prep", host = HostPlacement.AUTO))
        store.setPriority(high, 20)
        val low = job(ExperimentSpec("low-native", host = Experiments.LAB_HOST))

        // Mac is busy initially: high admits an unallocated cloud prepare.
        queue(capacity = pools(), nativeFree = false).reconcile()
        val cloudPrep = store.execution.sessions(high).single()
        assertFalse(store.execution.placement(cloudPrep.id).native)
        assertEquals(1, publications)
        assertFalse(NativePriority(store).allows(low), "unallocated cloud prepare still holds native priority")

        // Mac frees up: high hands off its frozen preparation to native and low stays behind high.
        queue(capacity = pools(), nativeFree = true).reconcile()
        assertEquals(Desired.STOP, store.execution.session(cloudPrep.id)!!.desired)
        assertEquals("placement-native-capacity", store.execution.reports(high).single { it.session.id == cloudPrep.id }.observation)
        val nativePrep = store.execution.sessions(high).single { it.desired == Desired.RUN }
        assertTrue(store.execution.placement(nativePrep.id).native)
        assertTrue(store.execution.sessions(low).isEmpty(), "lower-priority local job stays behind high")
        assertEquals(1, publications, "handoff reuses the frozen preparation manifest")
        // Reconciling backend does not resurrect the retired cloud preparation.
        backend.reconcile()
        assertEquals(listOf(nativePrep.id), store.execution.sessions(high).filter { it.desired == Desired.RUN }.map { it.id })
    }

    @Test fun `unallocated cloud solve moves from a full pool to another compatible warm pool with cooldown`() {
        val armTarget = target(NomadPlatform.LINUX, "arm-spot").copy(tags = setOf("arch:arm64"))
        val amdTarget = target(NomadPlatform.LINUX, "amd-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(armTarget, amdTarget), maxSessionsPerJob = 1, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("arm", "arm-spot", 8, 8192, 2, setOf("arch:arm64"), hourlyUsd = 0.10),
            CapacityPool("amd", "amd-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.20),
        ))
        var now = 1_000_000L
        val id = job(ExperimentSpec("warm-move", host = HostPlacement.AUTO))
        store.setPriority(id, 20)
        val admission = queue(policy = policy, capacity = cap, nativeFree = false, clock = { now })
        admission.reconcile(); prepare(id, 4); backend.reconcile()
        admission.reconcile()
        val initial = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertEquals("arm-spot", store.execution.placement(initial.id).nodeClass)

        // A ready node opens up on amd-spot while arm-spot has no free capacity.
        control.nodeInventory["warm-amd"] = buildJsonObject {
            put("ID", "warm-amd"); put("NodeClass", "amd-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        now += 1_000
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            cloudPriority = CloudPriority(store, policy.targets, setOf("arm-spot", "amd-spot"))::allows)
        queue(policy = policy, capacity = cap, admitting = freshBackend, nativeFree = false, clock = { now }).reconcile()
        assertEquals(Desired.STOP, store.execution.session(initial.id)!!.desired)
        assertEquals(WARM_CLOUD_ALTERNATIVE, store.execution.reports(id).single { it.session.id == initial.id }.observation)
        val moved = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertEquals("amd-spot", store.execution.placement(moved.id).nodeClass)
        freshBackend.reconcile()
        assertEquals(listOf(moved.id), store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }.map { it.id })
    }

    @Test fun `a priority-retired cloud preparation returns to queue admission and can take an available native worker`() {
        val cloudBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") },
            cloudPriority = CloudPriority(store, settings.targets, setOf("portable-spot"))::allows)
        val low = job(ExperimentSpec("low-auto", host = HostPlacement.AUTO))
        // Initially native is busy, so low opens an unallocated cloud preparation.
        queue(capacity = pools(), admitting = cloudBackend, nativeFree = false).reconcile()
        val cloudPrep = store.execution.sessions(low).single()
        assertFalse(store.execution.placement(cloudPrep.id).native)
        assertEquals(1, publications)

        // A higher-priority cloud-only job arrives and takes cloud priority; reconciler retires low's cloud prepare.
        val highCloud = job(ExperimentSpec("high-cloud-only", host = Experiments.AWS_HOST))
        store.setPriority(highCloud, 20)
        queue(capacity = pools(), admitting = cloudBackend, nativeFree = false).reconcile()
        assertEquals(1, store.execution.sessions(highCloud).size)
        assertEquals(2, publications)
        cloudBackend.reconcile()
        assertEquals(Desired.STOP, store.execution.session(cloudPrep.id)!!.desired)
        assertEquals("priority", store.execution.reports(low).single { it.session.id == cloudPrep.id }.observation)

        // Native becomes free while highCloud is still unallocated on cloud: low's frozen preparation moves to native.
        queue(capacity = pools(), admitting = cloudBackend, nativeFree = true).reconcile()
        val nativePrep = store.execution.sessions(low).single { it.desired == Desired.RUN }
        assertTrue(store.execution.placement(nativePrep.id).native)
        assertEquals(2, publications, "re-admitting the retired preparation reuses its frozen manifest")
    }

    @Test fun `scheduled sweep auto-packs and fans out across free native cores just like submitted jobs`() {
        val id = job(ExperimentSpec("klause-sweep@abc", host = Experiments.LAB_HOST,
            problems = listOf(mapOf("suite" to "s")), configs = listOf(mapOf("label" to "a"), mapOf("label" to "b"))))
        val policy = nativeSolveSettings()
        val q = queue(policy = policy)
        q.reconcile(); prepare(id, 6); backend.reconcile(); q.reconcile()
        val solves = liveSolves(id)
        assertEquals(2, solves.size, "8 native cores with maxSessionVcpus=4 fit 4-case + 2-case sessions for 6 pending rows")
        assertEquals(listOf(ResourceBudget(2000, 1280, 2), ResourceBudget(4000, 2304, 4)),
            solves.map { it.budget }.sortedBy { it.cpuMillis })
    }

    @Test fun `already-paid hourly warm cloud nodes beat cheaper per-second warm nodes while near-rollover nodes yield`() {
        val gcp = target(NomadPlatform.LINUX, "gcp-spot").copy(tags = setOf("arch:arm64"))
        val hetzner = target(NomadPlatform.LINUX, "hetzner-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(gcp, hetzner), maxSessionsPerJob = 1, localFirstMs = 0)
        val gcpPool = CapacityPool("gcp", "gcp-spot", 8, 8192, 2, setOf("arch:arm64"), hourlyUsd = 0.10)
        val hetznerPool = CapacityPool("hetzner", "hetzner-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.20,
            billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000)
        val cap = CapacitySettings(listOf(gcpPool, hetznerPool))
        val now = 10_000_000L
        control.nodeInventory["gcp-1"] = buildJsonObject {
            put("ID", "gcp-1"); put("NodeClass", "gcp-spot"); put("Status", "ready")
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "g1") }
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        control.nodeInventory["hetzner-1"] = buildJsonObject {
            put("ID", "hetzner-1"); put("NodeClass", "hetzner-spot"); put("Status", "ready")
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "h1") }
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        fun snapshot(hetznerLaunchedAt: Long) = CapacitySnapshot(
            generatedAt = now, ageMs = 0L,
            decision = CapacityDecision(mapOf("gcp" to 1, "hetzner" to 1), emptyList(), emptyList(), emptyMap()),
            nodes = listOf(
                CapacityNode("gcp:g1", "gcp", CapacityNodeState.READY, launchedAt = null),
                CapacityNode("hetzner:h1", "hetzner", CapacityNodeState.READY, launchedAt = hetznerLaunchedAt),
            ),
            failures = emptyMap(), pools = cap.pools,
        )

        // 40 minutes remaining in Hetzner's paid hour: Hetzner wins preparation and solves over cheaper per-second GCP.
        val paidSnap = snapshot(hetznerLaunchedAt = now - 1_200_000L)
        val paidJob = job(ExperimentSpec("use-paid-hourly", host = Experiments.AWS_HOST))
        val paidQueue = queue(policy = policy, capacity = cap, nativeFree = false, clock = { now }, snapshot = { paidSnap })
        paidQueue.reconcile()
        val paidPrep = store.execution.sessions(paidJob).single()
        assertEquals("hetzner-spot", store.execution.placement(paidPrep.id).nodeClass)
        prepare(paidJob, 2, session = paidPrep); backend.reconcile()
        paidQueue.reconcile()
        val paidSolve = store.execution.sessions(paidJob).single { it.executionClass == ExecutionClass.SOLVE }
        assertEquals("hetzner-spot", store.execution.placement(paidSolve.id).nodeClass)
        store.requestCancel(paidJob); backend.reconcile()

        // 3 minutes remaining (inside the 5-minute retirement window): per-second GCP wins so Hetzner stays empty and retires.
        val rolloverSnap = snapshot(hetznerLaunchedAt = now - 3_420_000L)
        val rolloverJob = job(ExperimentSpec("avoid-rollover-hourly", host = Experiments.AWS_HOST))
        val rolloverQueue = queue(policy = policy, capacity = cap, nativeFree = false, clock = { now }, snapshot = { rolloverSnap })
        rolloverQueue.reconcile()
        val rolloverPrep = store.execution.sessions(rolloverJob).single()
        assertEquals("gcp-spot", store.execution.placement(rolloverPrep.id).nodeClass)
        prepare(rolloverJob, 2, session = rolloverPrep); backend.reconcile()
        rolloverQueue.reconcile()
        val rolloverSolve = store.execution.sessions(rolloverJob).single { it.executionClass == ExecutionClass.SOLVE }
        assertEquals("gcp-spot", store.execution.placement(rolloverSolve.id).nodeClass)
    }

    @Test fun `auto preparation prefers warm cloud nodes over free Mac and does not hand off back to Mac`() {
        val policy = settings.copy(localFirstMs = 600_000)
        // Without any warm cloud node, an auto job still prepares on the free Mac.
        val coldAuto = job(ExperimentSpec("cold-auto-mac", host = HostPlacement.AUTO))
        queue(policy = policy, capacity = pools(), nativeFree = true).reconcile()
        assertTrue(store.execution.placement(store.execution.sessions(coldAuto).single().id).native)
        store.requestCancel(coldAuto); backend.reconcile()

        // With a warm cloud node ready, an auto job prepares on warm cloud and stays there while unallocated.
        control.nodeInventory["warm"] = buildJsonObject {
            put("ID", "warm"); put("NodeClass", "portable-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val warmAuto = job(ExperimentSpec("warm-auto-cloud", host = HostPlacement.AUTO))
        val q = queue(policy = policy, capacity = pools(), admitting = freshBackend, nativeFree = true)
        q.reconcile()
        val cloudPrep = store.execution.sessions(warmAuto).single()
        assertEquals("portable-spot", store.execution.placement(cloudPrep.id).nodeClass)
        // Reconciling again before Nomad binds must NOT yank the warm cloud preparation back to Mac.
        q.reconcile()
        assertEquals(Desired.RUN, store.execution.session(cloudPrep.id)!!.desired)
        assertEquals(listOf(cloudPrep.id), store.execution.sessions(warmAuto).map { it.id })

        // Even once Nomad places the preparation on that node (consuming its free room while pulling the image before
        // worker registration), handoff must preserve the assigned cloud preparation rather than retiring it to Mac.
        control.nodeTasks["warm"] = listOf(buildJsonObject {
            put("ID", "alloc-prep"); put("JobID", cloudPrep.nomadJobId); put("ClientStatus", "pending")
            putJsonObject("AllocatedResources") { putJsonObject("Tasks") { putJsonObject("worker") {
                putJsonObject("Cpu") { put("CpuShares", 8000) }; putJsonObject("Memory") { put("MemoryMB", 8192) }
            } } }
        })
        val resampledBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val resampledQueue = queue(policy = policy, capacity = pools(), admitting = resampledBackend, nativeFree = true)
        assertFalse(resampledBackend.hasCapacity(policy.targets.single { !it.native }.template, cloudPrep.budget))
        resampledQueue.reconcile()
        assertEquals(Desired.RUN, store.execution.session(cloudPrep.id)!!.desired)
        assertEquals(listOf(cloudPrep.id), store.execution.sessions(warmAuto).map { it.id })

        // Likewise when NomadReconciler has already recorded pending.node before worker registration.
        control.nodeTasks.remove("warm")
        control.nodeInventory.remove("warm")
        store.execution.preparationNode(cloudPrep.id, "warm")
        val hintBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        queue(policy = policy, capacity = pools(), admitting = hintBackend, nativeFree = true).reconcile()
        assertEquals(Desired.RUN, store.execution.session(cloudPrep.id)!!.desired)
        assertEquals(listOf(cloudPrep.id), store.execution.sessions(warmAuto).map { it.id })

        // Local-only jobs still prepare on the Mac even when cloud nodes are warm.
        val localOnly = job(ExperimentSpec("local-only-mac", host = Experiments.LAB_HOST))
        q.reconcile()
        assertTrue(store.execution.placement(store.execution.sessions(localOnly).single().id).native)
    }

    @Test fun `saturated Mac solve cores send auto preparation to cold cloud once localFirstMs elapses`() {
        val policy = settings.copy(localFirstMs = 0)
        val split = config.copy(cores = 2, buildCores = 4)
        // A local-only job fills both Mac performance cores while all 4 build cores remain free.
        val filler = job(ExperimentSpec("local-filler", host = Experiments.LAB_HOST))
        val q = queue(policy = policy, capacity = pools(), of = split)
        q.reconcile(); prepare(filler, 2); backend.reconcile(); q.reconcile()
        assertEquals(2000L, store.execution.nativeReservation(NativeCpu.SOLVES).first)
        assertEquals(0L, store.execution.nativeReservation(NativeCpu.BUILDS).first)

        // An auto job eligible for cold cloud prepares on cloud rather than trapping itself on the saturated Mac.
        val autoJob = job(ExperimentSpec("auto-spill-prep", host = HostPlacement.AUTO))
        q.reconcile()
        val cloudPrep = store.execution.sessions(autoJob).single()
        assertEquals("portable-spot", store.execution.placement(cloudPrep.id).nodeClass)
        // Still stays on cloud while Mac solve cores remain full (no handoff oscillation).
        q.reconcile()
        assertEquals(Desired.RUN, store.execution.session(cloudPrep.id)!!.desired)

        // Once the Mac's solve cores free up while cloud is still booting, preparation hands off to Mac.
        store.requestCancel(filler); backend.reconcile()
        q.reconcile()
        assertEquals(Desired.STOP, store.execution.session(cloudPrep.id)!!.desired)
        assertEquals("placement-native-capacity", store.execution.reports(autoJob).single { it.session.id == cloudPrep.id }.observation)
        assertTrue(store.execution.placement(store.execution.sessions(autoJob).single { it.desired == Desired.RUN }.id).native)
    }

    @Test fun `prebuilt warm cloud solves outrank source-building Mac and cloud Gradle builds reserve 8192 MiB`() {
        val cloud = settings.targets.single { !it.native }.let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(24000, 8), budget = ResourceBudget(8000, 28672, 6)))
        }
        val native = settings.targets.single { it.native }.let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(32000, 10), budget = ResourceBudget(8000, 24576, 6)))
        }
        val policy = settings.copy(targets = listOf(native, cloud),
            preparationBudget = ResourceBudget(2000, 4096), sessionMemoryMiB = 512, maxSessionsPerJob = 1, maxVcpusPerJob = 4, localFirstMs = 0)
        val cap = CapacitySettings(listOf(CapacityPool("cloud", cloud.template.nodeClass, 8, 28672, 2, setOf("arch:x86_64"))))
        control.nodeInventory["warm-cloud"] = buildJsonObject {
            put("ID", "warm-cloud"); put("NodeClass", cloud.template.nodeClass); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "24000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 28672) } }
        }
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val spec = ExperimentSpec("prebuilt-cloud-wins", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val jobId = job(spec)
        val j = store.job(jobId)!!
        val linuxSource = input(jobId, "linux", "amd64").copy(build = WorkerBuild(benchManifest = "bench.json"))
        // Hard-quota cloud Gradle builds reserve 8,192 MiB on large nodes rather than thrashing in 6,144 MiB.
        assertEquals(8192, policy.cloudBuildMemoryFloorMiB(cloud, listOf(linuxSource)))
        assertEquals(8192, policy.solveBuildMemoryMiB(cloud, listOf(linuxSource)))

        val q = NomadQueue(config.copy(cores = 4), store, freshBackend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap,
            source = { jobItem, targets, _ ->
                Experiments.arms(jobItem.experiment!!).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { t -> input(jobItem.id, t.os, t.arch).copy(build = WorkerBuild(benchManifest = "bench.json")) }
            })
        // Warm cloud takes preparation for the auto job, producing a prebuilt linux/amd64 archive while mac/arm64 stays source-only.
        q.reconcile()
        val prep = store.execution.sessions(jobId).single()
        assertEquals(cloud.template.nodeClass, store.execution.placement(prep.id).nodeClass)
        val (claim, recipe) = preparing(jobId, prep)
        val linuxPrepared = recipe.bundles.single { it.os == "linux" && it.arch == "amd64" }.copy(build = null)
        val plan = com.eignex.lab.bench.BenchPlan(listOf(
            com.eignex.lab.bench.BenchCase("c1", resources = com.eignex.lab.bench.BenchResources(1, 3072, 60)),
        ))
        store.execution.phase(claim.owner, "preparing")
        val selected = freshBackend.selectPreparation(claim.owner, listOf(plan.cases.map(BenchRuns::problem)))
        store.execution.phase(claim.owner, "uploading")
        freshBackend.commit(claim.owner, IterationResult(emptyList(),
            artifacts = mapOf("preparation/${linuxPrepared.commit}.zip" to linuxPrepared.sha256),
            preparation = PreparationResult(selected, listOf(linuxPrepared),
                artifacts = mapOf("preparation/${linuxPrepared.commit}.zip" to linuxPrepared.sha256),
                benchPlan = plan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
                armPlans = recipe.arms.associate { it.arm.label to plan })))
        freshBackend.reconcile()

        // Solve lands on the prebuilt warm cloud node instead of compiling from source on the Mac, and does not churn to Mac.
        q.reconcile()
        val solve = store.execution.sessions(jobId).single { it.executionClass == ExecutionClass.SOLVE }
        assertEquals(cloud.template.nodeClass, store.execution.placement(solve.id).nodeClass)
        q.reconcile()
        assertEquals(Desired.RUN, store.execution.session(solve.id)!!.desired)
        assertEquals(listOf(solve.id), store.execution.sessions(jobId).filter { it.executionClass == ExecutionClass.SOLVE }.map { it.id })
    }

    @Test fun `preparation steers away from cloud pool with pending solve backlog onto uncongested pool`() {
        val arm = target(NomadPlatform.LINUX, "gcp-arm-spot").copy(tags = setOf("arch:arm64"))
        val x86 = target(NomadPlatform.LINUX, "hetzner-x86-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(arm, x86), maxSessionsPerJob = 4, localFirstMs = 0)
        val armPool = CapacityPool("arm", "gcp-arm-spot", 8, 32768, 4, setOf("arch:arm64"), hourlyUsd = 0.10)
        val x86Pool = CapacityPool("x86", "hetzner-x86-spot", 8, 32768, 4, setOf("arch:x86_64"), hourlyUsd = 0.20)
        val cap = CapacitySettings(listOf(armPool, x86Pool))
        val q = queue(policy = policy, capacity = cap, nativeFree = false)

        // First job prepares on cheaper arm pool and leaves an unallocated pending solve waiting on arm.
        val first = job(ExperimentSpec("arm-backlog", host = Experiments.AWS_HOST))
        q.reconcile()
        val firstPrep = store.execution.sessions(first).single()
        assertEquals("gcp-arm-spot", store.execution.placement(firstPrep.id).nodeClass)
        prepare(first, 2, session = firstPrep); backend.reconcile()
        q.reconcile()
        assertTrue(store.execution.pendingCloudSessions().any {
            it.jobId == first && it.executionClass == ExecutionClass.SOLVE && it.nodeClass == "gcp-arm-spot" && it.node == null
        })

        // Second job avoids piling onto the congested arm pool and prepares on uncongested x86 instead.
        val second = job(ExperimentSpec("spill-to-x86", host = Experiments.AWS_HOST))
        q.reconcile()
        val secondPrep = store.execution.sessions(second).single()
        assertEquals("hetzner-x86-spot", store.execution.placement(secondPrep.id).nodeClass)
    }

    @Test fun `preparation prefers cloud architecture with cached accepted builds over cheaper cold architecture`() {
        val arm = target(NomadPlatform.LINUX, "gcp-arm-spot").copy(tags = setOf("arch:arm64"))
        val x86 = target(NomadPlatform.LINUX, "gcp-x86-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(arm, x86), maxSessionsPerJob = 1, localFirstMs = 0, reuseAcceptedBuilds = true)
        val armPool = CapacityPool("arm", "gcp-arm-spot", 8, 32768, 4, setOf("arch:arm64"), hourlyUsd = 0.10)
        val x86Pool = CapacityPool("x86", "gcp-x86-spot", 8, 32768, 4, setOf("arch:x86_64"), hourlyUsd = 0.20)
        val cap = CapacitySettings(listOf(armPool, x86Pool))
        val sha = "a".repeat(40)
        val builtSha = "b".repeat(64)
        val x86Source = WorkerBundle("1".repeat(64), listOf(InputFile("src.bundle", "1".repeat(64), 10)),
            Repositories.DEFAULT, sha, "linux", "amd64", "jdk25", build = WorkerBuild(benchManifest = "bench.json"))
        val armSource = x86Source.copy(os = "linux", arch = "arm64")
        val builtBundle = WorkerBundle(builtSha, listOf(InputFile("app.jar", "2".repeat(64), 10)),
            Repositories.DEFAULT, sha, "linux", "amd64", "jdk25", build = null)
        val spec = ExperimentSpec("reuse-x86", bench = BenchSpec("bench.json"), host = Experiments.AWS_HOST)
        val arms = Experiments.arms(spec).map { PlannedArm(it, sha) }
        val priorRecipe = WorkManifest("prior", policy.release, spec, arms, emptyList(), listOf(x86Source), ResourceBudget(3000, 8192),
            preparationTimeoutSec = 600)
        val priorPrep = PreparationResult(
            listOf(listOf(Problem("s", "p"))), listOf(builtBundle),
            artifacts = mapOf("preparation/$sha.zip" to builtSha),
            builds = listOf(PreparedBuild(sha, "linux", "amd64", "c".repeat(64), "commit:$sha")),
        )
        AcceptedBuilds(config.dataDir.resolve("nomad/accepted-builds")).remember(1L, priorRecipe, priorPrep, { true }, 1_000L)

        val jobId = job(spec)
        val q = NomadQueue(config, store, backend, artifacts, policy, { true },
            nativeAllowed = { false }, capacitySettings = cap, clock = Clock { 2_000L },
            source = { _, _, _ -> arms to listOf(armSource, x86Source) })
        q.reconcile()
        val prep = store.execution.sessions(jobId).single()
        assertEquals("gcp-x86-spot", store.execution.placement(prep.id).nodeClass,
            "preparation must pick x86_64 with cached accepted build over cheaper arm64 without one")
    }

    @Test fun `in-flight native preparation spills a second auto job to cloud when Mac solve cores are tight`() {
        val policy = settings.copy(localFirstMs = 0)
        val split = config.copy(cores = 2, buildCores = 4)
        val q = queue(policy = policy, capacity = pools(), of = split)

        val first = job(ExperimentSpec("first-mac-prep", host = HostPlacement.AUTO))
        q.reconcile()
        val firstPrep = store.execution.sessions(first).single()
        assertTrue(store.execution.placement(firstPrep.id).native)

        // First job's in-flight native prep reserves expected solve capacity (1.5 cores of 2.0), leaving < 1.5 cores
        // for a second job's solve — so the second auto job spills preparation to cloud instead of locking onto Mac.
        val second = job(ExperimentSpec("second-auto-spill", host = HostPlacement.AUTO))
        q.reconcile()
        val secondPrep = store.execution.sessions(second).single()
        assertEquals("portable-spot", store.execution.placement(secondPrep.id).nodeClass)
    }

    @Test fun `saturated Mac build cores do not trap auto preparation while localFirstMs defers cold cloud`() {
        val policy = settings.copy(localFirstMs = 600_000)
        val split = config.copy(cores = 2, buildCores = 4)
        var now = 10_000_000L
        val filler = job(ExperimentSpec("local-filler", host = Experiments.LAB_HOST))
        val q = queue(policy = policy, capacity = pools(), of = split, clock = { now })
        q.reconcile(); prepare(filler, 2); backend.reconcile(); q.reconcile()
        assertEquals(2000L, store.execution.nativeReservation(NativeCpu.SOLVES).first)
        assertEquals(0L, store.execution.nativeReservation(NativeCpu.BUILDS).first)

        // New auto job arrives while Mac solve cores are full and cold cloud is deferred by localFirstMs:
        // must wait instead of falling through to Mac build cores and locking itself to macOS.
        val autoJob = job(ExperimentSpec("auto-no-mac-trap", host = HostPlacement.AUTO))
        now = store.job(autoJob)!!.createdAt
        q.reconcile()
        assertTrue(store.execution.sessions(autoJob).isEmpty(), "must not fall back to saturated Mac build cores")

        // Once localFirstMs elapses, preparation starts on cloud.
        now += policy.localFirstMs
        q.reconcile()
        val cloudPrep = store.execution.sessions(autoJob).single()
        assertEquals("portable-spot", store.execution.placement(cloudPrep.id).nodeClass)
    }

    @Test fun `warm paid cloud pool at quota limit still wins preparation over Mac and cold cloud`() {
        val gcp = target(NomadPlatform.LINUX, "gcp-spot").copy(tags = setOf("arch:arm64"))
        val hetzner = target(NomadPlatform.LINUX, "hetzner-spot").copy(tags = setOf("arch:x86_64"))
        val native = settings.targets.single { it.native }
        val policy = settings.copy(targets = listOf(native, gcp, hetzner), maxSessionsPerJob = 1, localFirstMs = 0)
        val gcpPool = CapacityPool("gcp", "gcp-spot", 8, 8192, 2, setOf("arch:arm64"), hourlyUsd = 0.10)
        val hetznerPool = CapacityPool("hetzner", "hetzner-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.20,
            billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000)
        val cap = CapacitySettings(listOf(gcpPool, hetznerPool))
        val now = 10_000_000L
        control.nodeInventory["hetzner-1"] = buildJsonObject {
            put("ID", "hetzner-1"); put("NodeClass", "hetzner-spot"); put("Status", "ready")
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "h1") }
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        // Hetzner is at its quota limit (cannot launch a NEW node), yet its ready paid node is completely idle.
        val snap = CapacitySnapshot(
            generatedAt = now, ageMs = 0L,
            decision = CapacityDecision(mapOf("gcp" to 0, "hetzner" to 1), emptyList(), emptyList(), emptyMap()),
            nodes = listOf(CapacityNode("hetzner:h1", "hetzner", CapacityNodeState.READY, launchedAt = now - 600_000L)),
            failures = emptyMap(), pools = cap.pools, quotaLimitedPools = setOf("hetzner"),
        )
        val id = job(ExperimentSpec("warm-quota-limited-hetzner", host = HostPlacement.AUTO))
        val q = queue(policy = policy, capacity = cap, nativeFree = true, clock = { now }, snapshot = { snap })
        q.reconcile()
        val prep = store.execution.sessions(id).single()
        assertEquals("hetzner-spot", store.execution.placement(prep.id).nodeClass,
            "idle paid warm node must still beat Mac and cold cloud even when its pool is at its quota limit")
    }

    @Test fun `handoffPendingPreparation moves Spot-short cloud prep to another cloud pool before a saturated Mac`() {
        val arm = target(NomadPlatform.LINUX, "arm-spot").copy(tags = setOf("arch:arm64"))
        val amd = target(NomadPlatform.LINUX, "amd-spot").copy(tags = setOf("arch:x86_64"))
        val native = settings.targets.single { it.native }
        val policy = settings.copy(targets = listOf(native, arm, amd), maxSessionsPerJob = 1, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("arm", "arm-spot", 8, 8192, 2, setOf("arch:arm64"), hourlyUsd = 0.10),
            CapacityPool("amd", "amd-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.20),
        ))
        val split = config.copy(cores = 2, buildCores = 4)
        var short = emptySet<String>()
        val now = 10_000_000L
        val q = NomadQueue(split, store, backend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap, clock = Clock { now },
            spotShortages = { short },
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            })
        // Fill Mac solve cores with a local-only job while Mac build cores remain free.
        val filler = job(ExperimentSpec("mac-filler", host = Experiments.LAB_HOST))
        q.reconcile(); prepare(filler, 2); backend.reconcile(); q.reconcile()

        // Auto job prepares on cheaper arm-spot (Mac solve cores are full).
        val autoJob = job(ExperimentSpec("spot-short-prep", host = HostPlacement.AUTO))
        q.reconcile()
        val armPrep = store.execution.sessions(autoJob).single()
        assertEquals("arm-spot", store.execution.placement(armPrep.id).nodeClass)

        // arm-spot now suffers a Spot shortage: handoff must move prep to amd-spot, NOT saturated Mac build cores.
        short = setOf("arm")
        q.reconcile()
        assertEquals(Desired.STOP, store.execution.session(armPrep.id)!!.desired)
        assertEquals(SPOT_ALTERNATIVE, store.execution.reports(autoJob).single { it.session.id == armPrep.id }.observation)
        val movedPrep = store.execution.sessions(autoJob).single { it.desired == Desired.RUN }
        assertEquals("amd-spot", store.execution.placement(movedPrep.id).nodeClass)
    }

    @Test fun `Mac-pinned auto bench job supplementally prepares and solves on idle warm cloud node when Mac is busy`() {
        val hetzner = target(NomadPlatform.LINUX, "hetzner-spot").copy(tags = setOf("arch:x86_64"))
        val native = settings.targets.single { it.native }
        val policy = settings.copy(targets = listOf(native, hetzner), maxSessionsPerJob = 4, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("hetzner", "hetzner-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.20,
                billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000),
        ))
        val split = config.copy(cores = 4, buildCores = 4)
        val now = 10_000_000L
        val sha = "a".repeat(40)
        val spec = ExperimentSpec("mac-pinned-fzn", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val id = job(spec)
        val q = NomadQueue(split, store, backend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap, clock = Clock { now },
            capacitySnapshot = {
                if ("hetzner-1" !in control.nodeInventory) null else CapacitySnapshot(
                    generatedAt = now, ageMs = 0L,
                    decision = CapacityDecision(mapOf("hetzner" to 1), emptyList(), emptyList(), emptyMap()),
                    nodes = listOf(CapacityNode("hetzner:h1", "hetzner", CapacityNodeState.READY, launchedAt = now - 600_000L)),
                    failures = emptyMap(), pools = cap.pools,
                )
            },
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, sha) } to
                    targets.distinctBy { it.os to it.arch }.map {
                        input(job.id, it.os, it.arch).copy(build = WorkerBuild(benchManifest = "bench.json"))
                    }
            })

        // Initially no cloud nodes are warm and Mac is free: job prepares on Mac and gets Mac-pinned requiredTags.
        q.reconcile()
        val macPrep = store.execution.sessions(id).single()
        assertTrue(store.execution.placement(macPrep.id).native)
        prepare(id, count = 3, caseMemoryMiB = 512, requiredTags = setOf("platform:mac", "arch:arm64"), session = macPrep)
        backend.reconcile()

        // Higher-priority local-only job now fills all 4 Mac solve cores.
        val blocker = job(ExperimentSpec("local-blocker", host = Experiments.LAB_HOST))
        store.setPriority(blocker, 10)
        q.reconcile(); prepare(blocker, 4); backend.reconcile(); q.reconcile()
        assertEquals(4000L, store.execution.nativeReservation(NativeCpu.SOLVES).first)

        // An idle paid Hetzner x86_64 node is ready: Mac-pinned job triggers supplemental preparation on Hetzner.
        control.nodeInventory["hetzner-1"] = buildJsonObject {
            put("ID", "hetzner-1"); put("NodeClass", "hetzner-spot"); put("Status", "ready")
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "h1") }
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val freshQueue = NomadQueue(split, store, freshBackend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap, clock = Clock { now },
            capacitySnapshot = {
                CapacitySnapshot(
                    generatedAt = now, ageMs = 0L,
                    decision = CapacityDecision(mapOf("hetzner" to 1), emptyList(), emptyList(), emptyMap()),
                    nodes = listOf(CapacityNode("hetzner:h1", "hetzner", CapacityNodeState.READY, launchedAt = now - 600_000L)),
                    failures = emptyMap(), pools = cap.pools,
                )
            })
        freshQueue.reconcile()
        val suppPrep = store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN }
        assertEquals("hetzner-spot", store.execution.placement(suppPrep.id).nodeClass)
        assertEquals("preparation:linux:amd64", store.execution.placement(suppPrep.id).preparationIteration)

        // Reconciling while supplemental prep is in flight must NOT prematurely retire it as "prepared".
        freshBackend.reconcile()
        assertEquals(Desired.RUN, store.execution.session(suppPrep.id)!!.desired)

        // Worker runs supplemental preparation on linux/amd64 and commits Linux-pinned plan.
        val token = solveToken(suppPrep)
        store.execution.bind(suppPrep.id, token, "alloc-supp-prep", "hetzner-1", policy.release)
        val claim = store.execution.claim(suppPrep.id, token, "alloc-supp-prep")!!
        assertEquals("preparation:linux:amd64", claim.owner.iteration)
        store.execution.phase(claim.owner, "preparing")
        val linuxBundle = input(id, "linux", "amd64").copy(build = null)
        val linuxPlan = com.eignex.lab.bench.BenchPlan((0 until 3).map { idx ->
            com.eignex.lab.bench.BenchCase("p$idx",
                resources = com.eignex.lab.bench.BenchResources(1, 512, 1, setOf("platform:linux", "arch:x86_64")))
        })
        val offered = listOf(linuxPlan.cases.map(BenchRuns::problem))
        val selected = freshBackend.selectPreparation(claim.owner, offered)
        assertEquals(offered, selected)
        store.execution.phase(claim.owner, "uploading")
        val prepResult = PreparationResult(selected, listOf(linuxBundle),
            artifacts = mapOf("preparation/$sha.zip" to linuxBundle.sha256),
            benchPlan = linuxPlan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
            armPlans = store.plans.arms(id).associate { it.arm.label to linuxPlan })
        assertTrue(freshBackend.commit(claim.owner, IterationResult(emptyList(), prepResult.artifacts, preparation = prepResult)))
        freshBackend.reconcile()
        assertEquals(Desired.STOP, store.execution.session(suppPrep.id)!!.desired)

        // Now admission immediately places solve sessions on the idle Hetzner node using the Linux preparation!
        freshQueue.reconcile()
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertTrue(solves.isNotEmpty(), "Mac-pinned job must now solve on idle Hetzner node via supplemental preparation")
        assertTrue(solves.all { store.execution.placement(it.id).nodeClass == "hetzner-spot" })
        val solveManifest = store.execution.manifest(solves.first().id)
        assertTrue(solveManifest.cases.all { it.executionCase?.resources?.requiredTags == setOf("platform:linux", "arch:x86_64") })
        assertTrue(solveManifest.bundles.any { it.os == "linux" && it.arch == "amd64" && it.build == null })
    }

    @Test fun `supplemental preparation failure rejects only that platform without failing the already-prepared job`() {
        val hetzner = target(NomadPlatform.LINUX, "hetzner-spot").copy(tags = setOf("arch:x86_64"))
        val native = settings.targets.single { it.native }
        val policy = settings.copy(targets = listOf(native, hetzner), maxSessionsPerJob = 2, localFirstMs = 0)
        val cap = CapacitySettings(listOf(CapacityPool("hetzner", "hetzner-spot", 8, 8192, 2, setOf("arch:x86_64"))))
        val split = config.copy(cores = 4, buildCores = 4)
        val sha = "a".repeat(40)
        val spec = ExperimentSpec("supp-fail-safe", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val id = job(spec)
        val q = NomadQueue(split, store, backend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap,
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, sha) } to
                    targets.distinctBy { it.os to it.arch }.map {
                        input(job.id, it.os, it.arch).copy(build = WorkerBuild(benchManifest = "bench.json"))
                    }
            })
        q.reconcile()
        prepare(id, count = 2, caseMemoryMiB = 512, requiredTags = setOf("platform:mac", "arch:arm64"))
        backend.reconcile()

        // Fill Mac solve cores and let supplemental prep start on Hetzner.
        val blocker = job(ExperimentSpec("local-blocker", host = Experiments.LAB_HOST))
        store.setPriority(blocker, 10)
        q.reconcile(); prepare(blocker, 2); backend.reconcile(); q.reconcile()

        val suppPrep = store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN }
        val token = solveToken(suppPrep)
        store.execution.bind(suppPrep.id, token, "alloc-fail", "hetzner-1", policy.release)
        val claim = store.execution.claim(suppPrep.id, token, "alloc-fail")!!
        store.execution.phase(claim.owner, "preparing")
        store.execution.rejectBuild(claim.owner, "gradle rate limit")

        // Job stays active, supplemental session stops, and linux/amd64 is not retried in a loop.
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertNull(store.job(id)!!.error)
        assertEquals(Desired.STOP, store.execution.session(suppPrep.id)!!.desired)
        assertTrue("preparation:linux:amd64" in store.execution.rejectedSupplementalPreparations(id))
        q.reconcile()
        assertEquals(2, store.execution.sessions(id).count { it.executionClass == ExecutionClass.PREPARE })
    }

    @Test fun `cloud-pinned bench job whose node closes supplementally prepares and moves pending solves to idle other-arch node`() {
        val arm = target(NomadPlatform.LINUX, "gcp-arm-spot").copy(tags = setOf("arch:arm64"))
        val x86 = target(NomadPlatform.LINUX, "hetzner-x86-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(arm, x86), maxSessionsPerJob = 2, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("arm", "gcp-arm-spot", 8, 8192, 2, setOf("arch:arm64"), hourlyUsd = 0.10),
            CapacityPool("x86", "hetzner-x86-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.20,
                billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000),
        ))
        val now = 10_000_000L
        val sha = "a".repeat(40)
        val spec = ExperimentSpec("arm-node-closed-fzn", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val id = job(spec)

        // First reconcile fills maxSessionsPerJob = 1 with a pending arm64 solve while no x86 node is warm yet.
        val policy1 = policy.copy(maxSessionsPerJob = 1)
        val initialQ1 = NomadQueue(config, store, backend, artifacts, policy1, { true },
            nativeAllowed = { false }, capacitySettings = cap, clock = Clock { now },
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, sha) } to
                    targets.distinctBy { it.os to it.arch }.map {
                        input(job.id, it.os, it.arch).copy(build = WorkerBuild(benchManifest = "bench.json"))
                    }
            })
        initialQ1.reconcile()
        val armPrep = store.execution.sessions(id).single()
        assertEquals("gcp-arm-spot", store.execution.placement(armPrep.id).nodeClass)
        prepare(id, count = 2, caseMemoryMiB = 512, requiredTags = setOf("platform:linux", "arch:arm64"), session = armPrep)
        backend.reconcile()
        // Enqueue the single allowed solve session on arm64 (reaching active.size >= limit) BEFORE x86 becomes warm.
        initialQ1.reconcile()
        val armSolves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertEquals(1, armSolves.size)
        assertEquals("gcp-arm-spot", store.execution.placement(armSolves.single().id).nodeClass)

        // The arm64 node is now gone (closed) while active.size == limit, and a paid x86_64 node is idle.
        control.nodeInventory["hetzner-1"] = buildJsonObject {
            put("ID", "hetzner-1"); put("NodeClass", "hetzner-x86-spot"); put("Status", "ready")
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "h1") }
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val freshQ = NomadQueue(config, store, freshBackend, artifacts, policy1, { true },
            nativeAllowed = { false }, capacitySettings = cap, clock = Clock { now },
            capacitySnapshot = {
                CapacitySnapshot(
                    generatedAt = now, ageMs = 0L,
                    decision = CapacityDecision(mapOf("arm" to 0, "x86" to 1), emptyList(), emptyList(), emptyMap()),
                    nodes = listOf(CapacityNode("x86:h1", "x86", CapacityNodeState.READY, launchedAt = now - 600_000L)),
                    failures = emptyMap(), pools = cap.pools,
                )
            })
        freshQ.reconcile()

        // Even with active.size == limit (1 pending arm64 solve), supplemental prep starts on the idle x86_64 node!
        val suppPrep = store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN }
        assertEquals("hetzner-x86-spot", store.execution.placement(suppPrep.id).nodeClass)
        assertEquals("preparation:linux:amd64", store.execution.placement(suppPrep.id).preparationIteration)

        // Commit supplemental linux/amd64 preparation (deliberately returned in reversed planner order to verify
        // offered order is preserved), then run hourly manifest cleanup to verify supplemental bundles are retained.
        val token = solveToken(suppPrep)
        store.execution.bind(suppPrep.id, token, "alloc-x86-prep", "hetzner-1", policy1.release)
        val claim = store.execution.claim(suppPrep.id, token, "alloc-x86-prep")!!
        store.execution.phase(claim.owner, "preparing")
        val x86Bundle = input(id, "linux", "amd64").copy(build = null)
        val x86Plan = com.eignex.lab.bench.BenchPlan((1 downTo 0).map { idx ->
            com.eignex.lab.bench.BenchCase("p$idx",
                resources = com.eignex.lab.bench.BenchResources(1, 512, 1, setOf("platform:linux", "arch:x86_64")))
        })
        val offered = listOf(x86Plan.cases.map(BenchRuns::problem))
        val selected = freshBackend.selectPreparation(claim.owner, offered)
        assertEquals(offered, selected, "supplemental selection must preserve offered planner order")
        store.execution.phase(claim.owner, "uploading")
        // An arm plan with tampered workload input bytes must be rejected against the frozen primary preparation.
        val tamperedArmPlan = com.eignex.lab.bench.BenchPlan(x86Plan.cases.map {
            it.copy(attributes = it.attributes + ("labInputDigest" to "tampered"))
        })
        val tamperedResult = PreparationResult(selected, listOf(x86Bundle),
            artifacts = mapOf("preparation/$sha.zip" to x86Bundle.sha256),
            benchPlan = x86Plan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
            armPlans = store.plans.arms(id).associate { it.arm.label to tamperedArmPlan })
        assertFailsWith<IllegalArgumentException> {
            freshBackend.commit(claim.owner, IterationResult(emptyList(), tamperedResult.artifacts, preparation = tamperedResult))
        }
        val prepResult = PreparationResult(selected, listOf(x86Bundle),
            artifacts = mapOf("preparation/$sha.zip" to x86Bundle.sha256),
            benchPlan = x86Plan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
            armPlans = store.plans.arms(id).associate { it.arm.label to x86Plan })
        assertTrue(freshBackend.commit(claim.owner, IterationResult(emptyList(), prepResult.artifacts, preparation = prepResult)))
        freshBackend.reconcile()
        store.executionMaintenance.dropUnusedManifestParts()
        val retainedSupp = store.execution.acceptedPreparations(id).single { it.first == "preparation:linux:amd64" }.second
        assertEquals(listOf(x86Bundle), retainedSupp.bundles,
            "dropUnusedManifestParts must retain bundle parts referenced by supplemental preparations")

        // Next reconcile immediately moves the pending arm64 solve onto the idle x86_64 node using the prebuilt bundle!
        freshQ.reconcile()
        assertTrue(armSolves.all { store.execution.session(it.id)!!.desired == Desired.STOP })
        val x86Solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertTrue(x86Solves.isNotEmpty() && x86Solves.all { store.execution.placement(it.id).nodeClass == "hetzner-x86-spot" })
        assertTrue(store.execution.manifest(x86Solves.single().id).bundles.any { it.os == "linux" && it.arch == "amd64" && it.build == null })
    }

    @Test fun `supplemental preparation validates corpus inputs against frozen primary while allowing platform compiler bytes`() {
        val hetzner = target(NomadPlatform.LINUX, "hetzner-spot").copy(tags = setOf("arch:x86_64"))
        val native = settings.targets.single { it.native }
        val policy = settings.copy(targets = listOf(native, hetzner), maxSessionsPerJob = 2, localFirstMs = 0)
        val cap = CapacitySettings(listOf(CapacityPool("hetzner", "hetzner-spot", 8, 8192, 2, setOf("arch:x86_64"))))
        val split = config.copy(cores = 4, buildCores = 4)
        val sha = "a".repeat(40)
        val spec = ExperimentSpec("supp-input-validation", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val id = job(spec)
        val q = NomadQueue(split, store, backend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap,
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, sha) } to
                    targets.distinctBy { it.os to it.arch }.map {
                        input(job.id, it.os, it.arch).copy(build = WorkerBuild(benchManifest = "bench.json"))
                    }
            })
        q.reconcile()
        val macPrep = store.execution.sessions(id).single()
        val (macClaim, macRecipe) = preparing(id, macPrep)
        val macBundle = macRecipe.bundles.first { it.os == "mac" }.copy(build = null)
        fun corpusZip(path: String, content: String): WorkerBundle {
            val bytes = ByteArrayOutputStream().also { out ->
                ZipOutputStream(out).use { zip ->
                    zip.putNextEntry(ZipEntry(path).apply { time = 0 }); zip.write(content.toByteArray()); zip.closeEntry()
                }
            }.toByteArray()
            val zipSha = sha256Hex(bytes)
            artifacts.put(id, zipSha, bytes.size.toLong(), 0, ByteArrayInputStream(bytes))
            return WorkerBundle(zipSha, listOf(InputFile(path, ExecutionStore.digest(content), content.length.toLong())),
                Repositories.DEFAULT, sha, "mac", "arm64", "corpus-v1")
        }
        val corpusBundle = corpusZip("mzn/model.mzn", "var 1..3: x; solve satisfy;")
        val modelSha = corpusBundle.files.single().sha256
        val corpusInputs = listOf(
            com.eignex.lab.bench.BenchInput("mzn/model.mzn", com.eignex.lab.bench.BenchInputRoot.CORPUS, "model", modelSha),
            com.eignex.lab.bench.BenchInput("klause-bench/build/lab-runtime/minizinc", com.eignex.lab.bench.BenchInputRoot.SOURCE, "compiler", null),
        )
        val macCompilerFile = SharedInput(InputFile("klause-bench/build/lab-runtime/minizinc", "2".repeat(64), 100), "input-blobs/${"2".repeat(64)}")
        val linuxCompilerFile = SharedInput(InputFile("klause-bench/build/lab-runtime/minizinc", "3".repeat(64), 100), "input-blobs/${"3".repeat(64)}")
        val macCase0 = com.eignex.lab.bench.BenchCase("p0", inputs = corpusInputs,
            resources = com.eignex.lab.bench.BenchResources(1, 512, 1, setOf("platform:mac", "arch:arm64")),
            attributes = mapOf("labInputDigest" to "mac-digest", "seed" to "7"))
        val macCase1 = macCase0.copy(id = "p1")
        val macPlan = com.eignex.lab.bench.BenchPlan(listOf(macCase0, macCase1))
        store.execution.phase(macClaim.owner, "preparing")
        val macSelected = backend.selectPreparation(macClaim.owner, listOf(macPlan.cases.map(BenchRuns::problem)))
        store.execution.phase(macClaim.owner, "uploading")
        val macLogBytes = "mac setup log\n".toByteArray()
        val macLogSha = sha256Hex(macLogBytes)
        artifacts.put(id, macLogSha, macLogBytes.size.toLong(), 0, ByteArrayInputStream(macLogBytes))
        val macResult = PreparationResult(macSelected, listOf(macBundle), corpus = corpusBundle,
            artifacts = mapOf("preparation/$sha.zip" to macBundle.sha256, "preparation/corpus.zip" to corpusBundle.sha256,
                "preparation/setup.log" to macLogSha),
            benchPlan = macPlan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
            armPlans = macRecipe.arms.associate { it.arm.label to macPlan },
            sharedSourceInputs = listOf(macCompilerFile))
        assertTrue(backend.commit(macClaim.owner, IterationResult(emptyList(), macResult.artifacts, preparation = macResult)))
        backend.reconcile()

        // Fill Mac solve cores so supplemental prep starts on Hetzner.
        val blocker = job(ExperimentSpec("local-blocker", host = Experiments.LAB_HOST))
        store.setPriority(blocker, 10)
        q.reconcile(); prepare(blocker, 2); backend.reconcile(); q.reconcile()
        val suppPrep = store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN }
        val suppManifest = store.execution.manifest(suppPrep.id)
        assertEquals(corpusBundle, suppManifest.inputCorpus, "supplemental preparation manifest must carry primary frozen corpus")
        val token = solveToken(suppPrep)
        store.execution.bind(suppPrep.id, token, "alloc-supp-val", "hetzner-1", policy.release)
        val claim = store.execution.claim(suppPrep.id, token, "alloc-supp-val")!!
        store.execution.phase(claim.owner, "preparing")
        val linuxBundle = input(id, "linux", "amd64").copy(build = null)

        val okCase0 = macCase0.copy(
            resources = com.eignex.lab.bench.BenchResources(1, 512, 1, setOf("platform:linux", "arch:x86_64")),
            attributes = mapOf("labInputDigest" to "linux-digest", "seed" to "7"))
        val okCase1 = okCase0.copy(id = "p1")
        val okPlan = com.eignex.lab.bench.BenchPlan(listOf(okCase0, okCase1))
        val okSelected = backend.selectPreparation(claim.owner, listOf(okPlan.cases.map(BenchRuns::problem)))
        store.execution.phase(claim.owner, "uploading")

        // Changing corpus file bytes must be rejected, even when approved in selection.
        val tamperedCorpus = corpusZip("mzn/model.mzn", "var 1..9: x; solve satisfy;")
        val badResult = PreparationResult(okSelected, listOf(linuxBundle), corpus = tamperedCorpus,
            artifacts = mapOf("preparation/$sha.zip" to linuxBundle.sha256, "preparation/corpus.zip" to tamperedCorpus.sha256),
            benchPlan = okPlan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
            armPlans = store.plans.arms(id).associate { it.arm.label to okPlan },
            sharedSourceInputs = listOf(linuxCompilerFile))
        val failure = assertFailsWith<IllegalArgumentException> {
            backend.commit(claim.owner, IterationResult(emptyList(), badResult.artifacts, preparation = badResult))
        }
        assertContains(failure.message!!, "supplemental preparation resolved different corpus bytes")

        // Changing seed control must also be rejected.
        val badSeedPlan = com.eignex.lab.bench.BenchPlan(listOf(okCase0.copy(attributes = okCase0.attributes + ("seed" to "99")), okCase1))
        val badSeedResult = PreparationResult(okSelected, listOf(linuxBundle), corpus = corpusBundle,
            artifacts = mapOf("preparation/$sha.zip" to linuxBundle.sha256, "preparation/corpus.zip" to corpusBundle.sha256),
            benchPlan = okPlan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
            armPlans = store.plans.arms(id).associate { it.arm.label to badSeedPlan },
            sharedSourceInputs = listOf(linuxCompilerFile))
        assertFailsWith<IllegalArgumentException> {
            backend.commit(claim.owner, IterationResult(emptyList(), badSeedResult.artifacts, preparation = badSeedResult))
        }

        // Keeping corpus bytes identical while changing only staged compiler bytes and labInputDigest succeeds.
        val linuxLogBytes = "linux setup log\n".toByteArray()
        val linuxLogSha = sha256Hex(linuxLogBytes)
        artifacts.put(id, linuxLogSha, linuxLogBytes.size.toLong(), 0, ByteArrayInputStream(linuxLogBytes))
        val okResult = PreparationResult(okSelected, listOf(linuxBundle), corpus = corpusBundle,
            artifacts = mapOf("preparation/$sha.zip" to linuxBundle.sha256, "preparation/corpus.zip" to corpusBundle.sha256,
                "preparation/setup.log" to linuxLogSha),
            benchPlan = okPlan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
            armPlans = store.plans.arms(id).associate { it.arm.label to okPlan },
            sharedSourceInputs = listOf(linuxCompilerFile))
        assertTrue(backend.commit(claim.owner, IterationResult(emptyList(), okResult.artifacts, preparation = okResult)))

        // Both primary and supplemental preparation artifacts and archives stay independently accessible.
        val accepted = store.execution.acceptedArtifacts(id)
        assertEquals(macLogSha, accepted["preparation/setup.log"], "primary preparation/setup.log must not be overwritten")
        assertEquals(linuxLogSha, accepted["preparation/linux-amd64/setup.log"], "supplemental setup.log must be namespaced")
        val archives = com.eignex.lab.web.PreparedArchiveFiles(config, store, artifacts)
        val listed = archives.entries(id).associate { it.path to it.sha256 }
        assertEquals(macBundle.sha256, listed["preparation/$sha.zip"])
        assertEquals(linuxBundle.sha256, listed["preparation/linux-amd64/$sha.zip"])
        assertEquals(linuxBundle.sha256, archives.resolve(id, listOf("preparation", "linux-amd64", "$sha.zip"))?.sha256)
    }

    @Test fun `saturated Mac build cores do not oscillate with quota-limited cloud pools`() {
        val arm = target(NomadPlatform.LINUX, "arm-spot").copy(tags = setOf("arch:arm64"))
        val amd = target(NomadPlatform.LINUX, "amd-spot").copy(tags = setOf("arch:x86_64"))
        val native = settings.targets.single { it.native }
        val policy = settings.copy(targets = listOf(native, arm, amd), maxSessionsPerJob = 1, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("arm", "arm-spot", 8, 8192, 2, setOf("arch:arm64"), hourlyUsd = 0.10),
            CapacityPool("amd", "amd-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.20),
        ))
        val split = config.copy(cores = 2, buildCores = 4)
        val now = 10_000_000L
        var waiting = emptyList<CapacityWait>()
        fun snap() = CapacitySnapshot(
            generatedAt = now, ageMs = 0L,
            decision = CapacityDecision(mapOf("arm" to 2, "amd" to 2), emptyList(), waiting, emptyMap()),
            nodes = emptyList(), failures = emptyMap(), pools = cap.pools,
            quotaLimitedPools = setOf("arm", "amd"),
        )
        val q = NomadQueue(split, store, backend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap, clock = Clock { now },
            capacitySnapshot = ::snap,
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            })
        // Fill Mac solve cores with a local-only job while Mac build cores remain free.
        val filler = job(ExperimentSpec("mac-filler", host = Experiments.LAB_HOST))
        q.reconcile(); prepare(filler, 2); backend.reconcile(); q.reconcile()
        assertEquals(2000L, store.execution.nativeReservation(NativeCpu.SOLVES).first)
        assertEquals(0L, store.execution.nativeReservation(NativeCpu.BUILDS).first)

        // All cloud pools are quota-limited with no warm nodes: auto job uses saturated Mac build cores directly
        // instead of deferring to quota-limited cloud and ping-ponging via placement-native-capacity.
        val direct = job(ExperimentSpec("auto-direct-native", host = HostPlacement.AUTO))
        q.reconcile(); q.reconcile(); q.reconcile()
        val directSessions = store.execution.sessions(direct)
        assertEquals(1, directSessions.size, "must not churn preparation sessions across reconciles")
        assertTrue(store.execution.placement(directSessions.single().id).native)

        // Now both Mac solve cores AND Mac build cores are busy: a second auto job queues on quota-limited cloud.
        val queuedCloud = job(ExperimentSpec("auto-queued-cloud", host = HostPlacement.AUTO))
        q.reconcile()
        val cloudPrep = store.execution.sessions(queuedCloud).single()
        assertFalse(store.execution.placement(cloudPrep.id).native)

        // Mac build cores free up (Mac solve cores stay full), but cloudPrep is not reported as waiting on quota
        // (e.g. a booting node covers it): handoff must leave it on cloud.
        store.requestCancel(direct); backend.reconcile()
        q.reconcile(); q.reconcile()
        assertEquals(Desired.RUN, store.execution.session(cloudPrep.id)!!.desired)
        assertEquals(1, store.execution.sessions(queuedCloud).size)

        // Once the capacity decision reports cloudPrep waiting on quota, handoff moves it ONCE to Mac without looping.
        waiting = listOf(CapacityWait(cloudPrep.id, "capacity or vCPU limit"))
        q.reconcile(); q.reconcile(); q.reconcile()
        val finalSessions = store.execution.sessions(queuedCloud)
        assertEquals(2, finalSessions.size, "handoff must replace once on native and never loop")
        assertEquals("placement-native-capacity", store.execution.reports(queuedCloud).single { it.session.id == cloudPrep.id }.observation)
        assertTrue(store.execution.placement(finalSessions.single { it.desired == Desired.RUN }.id).native)
    }

    @Test fun `handoffPendingPreparation does not move uncongested cold cloud prep toward a congested warm pool`() {
        val arm = target(NomadPlatform.LINUX, "arm-spot").copy(tags = setOf("arch:arm64"))
        val amd = target(NomadPlatform.LINUX, "amd-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(arm, amd), maxSessionsPerJob = 4, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("arm", "arm-spot", 8, 8192, 4, setOf("arch:arm64"), hourlyUsd = 0.10),
            CapacityPool("amd", "amd-spot", 8, 8192, 4, setOf("arch:x86_64"), hourlyUsd = 0.20),
        ))
        var now = 10_000_000L
        // First job prepares on arm-spot and leaves an unallocated solve waiting there, marking arm-spot congested.
        val first = job(ExperimentSpec("arm-congested", host = Experiments.AWS_HOST))
        val q = NomadQueue(config, store, backend, artifacts, policy, { true },
            nativeAllowed = { false }, capacitySettings = cap, clock = Clock { now },
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            })
        q.reconcile()
        prepare(first, 2, session = store.execution.sessions(first).single()); backend.reconcile()
        q.reconcile()
        assertTrue(store.execution.pendingCloudSessions().any {
            it.jobId == first && it.executionClass == ExecutionClass.SOLVE && it.nodeClass == "arm-spot" && it.node == null
        })

        // Add a warm arm-spot node (still congested by the waiting solve) so arm-spot is tier 5 while cold amd-spot is tier 4.
        control.nodeInventory["warm-arm"] = buildJsonObject {
            put("ID", "warm-arm"); put("NodeClass", "arm-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val freshQueue = NomadQueue(config, store, freshBackend, artifacts, policy, { true },
            nativeAllowed = { false }, capacitySettings = cap, clock = Clock { now },
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            })

        val second = job(ExperimentSpec("cold-uncongested-amd", host = Experiments.AWS_HOST))
        freshQueue.reconcile()
        val amdPrep = store.execution.sessions(second).single()
        assertEquals("amd-spot", store.execution.placement(amdPrep.id).nodeClass)

        // Subsequent reconciles (even past WARM_CLOUD_COOLDOWN_MS) must keep amd-spot instead of churning toward congested arm-spot.
        now += WARM_CLOUD_COOLDOWN_MS + 1_000L
        freshQueue.reconcile()
        assertEquals(Desired.RUN, store.execution.session(amdPrep.id)!!.desired)
        assertEquals(listOf(amdPrep.id), store.execution.sessions(second).map { it.id })
    }

    @Test fun `solve admission stops mid-loop when unclaimed work finishes before the next enqueue`() {
        val cloud = target(NomadPlatform.LINUX, "cloud-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(cloud), maxSessionsPerJob = 4, localFirstMs = 0)
        val spec = ExperimentSpec("finish-mid-admit", host = Experiments.AWS_HOST)
        val id = job(spec)
        val q = NomadQueue(config, store, backend, artifacts, policy, { true }, nativeAllowed = { false },
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            })
        q.reconcile()
        prepare(id, 4, session = store.execution.sessions(id).single())
        backend.reconcile()

        // Simulate all remaining rows finishing right as the first solve session is admitted.
        var completedRows = false
        val finishingBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, changed = {
            if (!completedRows) {
                completedRows = true
                store.executionTransaction { db ->
                    db.sqlUpdate("UPDATE commands SET status = 'DONE', exit_code = 0 WHERE job_id = ?", id)
                }
            }
        })
        val finishingQueue = NomadQueue(config, store, finishingBackend, artifacts, policy, { true }, nativeAllowed = { false })
        finishingQueue.reconcile()

        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE }
        assertEquals(1, solves.size, "must stop admitting additional solve sessions once unclaimed rows hit 0")
    }

    @Test fun `admission stops scanning lower-priority backlog as soon as higher-priority source publication completes`() {
        val cloud = target(NomadPlatform.LINUX, "cloud-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(cloud), maxSessionsPerJob = 4, localFirstMs = 0)
        val low = job(ExperimentSpec("low-prepared", priority = -2, host = Experiments.AWS_HOST))
        store.setPriority(low, -2)
        val prepQueue = NomadQueue(config, store, backend, artifacts, policy, { true }, nativeAllowed = { false },
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            })
        prepQueue.reconcile()
        prepare(low, 4, session = store.execution.sessions(low).single())
        backend.reconcile()

        // High-priority job defers once on async source publication; simulate completion mid-pass before low gets all 4 solves.
        val high = job(ExperimentSpec("high-new", priority = 0, host = Experiments.AWS_HOST))
        var generation = 0L
        val interruptingBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") }, changed = {
            generation++
        })
        val q = NomadQueue(config, store, interruptingBackend, artifacts, policy, { true }, nativeAllowed = { false },
            source = { job, targets, _ ->
                if (generation == 0L) null
                else Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            },
            asyncGeneration = { generation })

        // First pass: high defers on source(), low admits only 1 solve before generation bumps and pass returns early.
        q.reconcile()
        assertEquals(0, store.execution.sessions(high).size)
        assertEquals(1, store.execution.sessions(low).count { it.executionClass == ExecutionClass.SOLVE })

        // Next pass immediately admits high's preparation.
        q.reconcile()
        assertEquals(1, store.execution.sessions(high).count { it.executionClass == ExecutionClass.PREPARE })
    }

    @Test fun `cloud preparations backpressure once two prepared jobs wait for solves and cap congested nodes to one build`() {
        val cloud = target(NomadPlatform.LINUX, "cloud-spot").copy(tags = setOf("arch:x86_64"))
        val native = settings.targets.single { it.native }
        val policy = settings.copy(targets = listOf(native, cloud), maxSessionsPerJob = 2, maxConcurrentBuildsPerNode = 2, localFirstMs = 0)
        val cap = CapacitySettings(listOf(CapacityPool("cloud", "cloud-spot", 8, 32768, 2, setOf("arch:x86_64"))))
        val split = config.copy(cores = 2, buildCores = 4)
        val q = NomadQueue(split, store, backend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap,
            source = { job, targets, _ ->
                Experiments.arms(job.experiment).map { PlannedArm(it, "a".repeat(40)) } to
                    targets.distinctBy { it.os to it.arch }.map { input(job.id, it.os, it.arch) }
            })

        // Occupy Mac solve cores so auto jobs cannot solve on Mac.
        val localBlocker = job(ExperimentSpec("local-blocker", host = Experiments.LAB_HOST))
        q.reconcile(); prepare(localBlocker, 2); backend.reconcile(); q.reconcile()

        // First cloud job prepares and leaves an unallocated solve waiting on cloud-spot (congested = 1).
        val first = job(ExperimentSpec("backlog-1", host = Experiments.AWS_HOST))
        q.reconcile(); prepare(first, 2, session = store.execution.sessions(first).single()); backend.reconcile(); q.reconcile()
        assertTrue(store.execution.pendingCloudSessions().any { it.jobId == first && it.executionClass == ExecutionClass.SOLVE })

        // Second cloud job still prepares while backlog < 2, but marks per-node preparation slots = 1 so two 3-vCPU
        // builds cannot strand 2 vCPUs on an 8-vCPU node while solves wait.
        val second = job(ExperimentSpec("backlog-2", host = Experiments.AWS_HOST))
        q.reconcile()
        val secondPrep = store.execution.sessions(second).single { it.executionClass == ExecutionClass.PREPARE }
        assertEquals(1, store.execution.placement(secondPrep.id).preparationSlots)
        prepare(second, 2, session = secondPrep); backend.reconcile(); q.reconcile()

        // With 2 distinct p0 jobs waiting for cloud solves, a 3rd equal-priority auto job waits instead of piling up
        // builds on cloud OR falling back onto saturated Mac build cores.
        val third = job(ExperimentSpec("backlog-3-auto", host = HostPlacement.AUTO))
        q.reconcile()
        assertTrue(store.execution.sessions(third).isEmpty(), "equal-priority job must wait while 2 prepared jobs wait for cloud solves")

        // A higher-priority job still bypasses lower-priority solve backlog.
        val urgent = job(ExperimentSpec("urgent-cloud", host = Experiments.AWS_HOST))
        store.setPriority(urgent, 20)
        q.reconcile()
        assertEquals(1, store.execution.sessions(urgent).count { it.executionClass == ExecutionClass.PREPARE })
    }

    @Test fun `prebuilt cloud solves stay on their prebuilt architecture instead of moving to a cheaper or warm source-building pool`() {
        val arm = target(NomadPlatform.LINUX, "gcp-arm-spot").copy(tags = setOf("arch:arm64"))
        val x86 = target(NomadPlatform.LINUX, "oci-x86-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(arm, x86), maxSessionsPerJob = 2, maxVcpusPerJob = 8, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("arm", "gcp-arm-spot", 8, 32768, 2, setOf("arch:arm64"), hourlyUsd = 0.11),
            CapacityPool("x86", "oci-x86-spot", 8, 32768, 2, setOf("arch:x86_64"), hourlyUsd = 0.07),
        ))
        val now = 10_000_000L
        val sha = "a".repeat(40)
        val spec = ExperimentSpec("stay-prebuilt-arm", bench = BenchSpec("bench.json"), host = Experiments.AWS_HOST)
        val id = job(spec)
        // Warm arm node takes preparation; x86 stays source-only.
        control.nodeInventory["arm-1"] = buildJsonObject {
            put("ID", "arm-1"); put("NodeClass", "gcp-arm-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 32768) } }
        }
        val q1 = NomadQueue(config, store, backend, artifacts, policy, { true },
            nativeAllowed = { false }, capacitySettings = cap, clock = Clock { now },
            source = { j, targets, _ ->
                Experiments.arms(j.experiment).map { PlannedArm(it, sha) } to
                    targets.distinctBy { it.os to it.arch }.map {
                        input(j.id, it.os, it.arch).copy(build = WorkerBuild(benchManifest = "bench.json"))
                    }
            })
        q1.reconcile()
        val armPrep = store.execution.sessions(id).single()
        assertEquals("gcp-arm-spot", store.execution.placement(armPrep.id).nodeClass)
        val (claim, recipe) = preparing(id, armPrep)
        val armBuilt = recipe.bundles.single { it.os == "linux" && it.arch == "arm64" }.copy(build = null)
        val plan = com.eignex.lab.bench.BenchPlan(List(4) { idx ->
            com.eignex.lab.bench.BenchCase("c$idx", resources = com.eignex.lab.bench.BenchResources(1, 512, 60))
        })
        store.execution.phase(claim.owner, "preparing")
        val selected = backend.selectPreparation(claim.owner, listOf(plan.cases.map(BenchRuns::problem)))
        store.execution.phase(claim.owner, "uploading")
        backend.commit(claim.owner, IterationResult(emptyList(),
            artifacts = mapOf("preparation/$sha.zip" to armBuilt.sha256),
            preparation = PreparationResult(selected, listOf(armBuilt),
                artifacts = mapOf("preparation/$sha.zip" to armBuilt.sha256),
                benchPlan = plan, benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
                armPlans = recipe.arms.associate { it.arm.label to plan })))
        backend.reconcile()

        // Now arm-1 is full (no free capacity) and quota-limited, while cheaper oci-x86-spot has an idle warm node
        // (no prebuilt bundle). Solves must stay on prebuilt gcp-arm-spot instead of routing/moving to source-building x86.
        control.nodeInventory.remove("arm-1")
        control.nodeInventory["x86-1"] = buildJsonObject {
            put("ID", "x86-1"); put("NodeClass", "oci-x86-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 32768) } }
        }
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val snap = CapacitySnapshot(
            generatedAt = now, ageMs = 0L,
            decision = CapacityDecision(mapOf("arm" to 2, "x86" to 1), emptyList(), emptyList(), emptyMap()),
            nodes = emptyList(), failures = emptyMap(), pools = cap.pools, quotaLimitedPools = setOf("arm"),
        )
        val q2 = NomadQueue(config, store, freshBackend, artifacts, policy, { true },
            nativeAllowed = { false }, capacitySettings = cap, clock = Clock { now }, capacitySnapshot = { snap })
        q2.reconcile()
        val solves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertTrue(solves.isNotEmpty())
        assertTrue(solves.all { store.execution.placement(it.id).nodeClass == "gcp-arm-spot" },
            "solves must stay on prebuilt arm64 pool rather than launching source-building solves on cheaper/warm x86")
        // Reconciling again must not move the prebuilt waiting solves onto source-building warm x86.
        q2.reconcile()
        val solvesAfter = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertEquals(solves.map { it.id }, solvesAfter.map { it.id })
    }

    @Test fun `ordinary Mac-prepared bench job triggers supplemental cloud preparation once instead of source-building solves`() {
        val hetzner = target(NomadPlatform.LINUX, "hetzner-spot").copy(tags = setOf("arch:x86_64"))
        val native = settings.targets.single { it.native }
        val policy = settings.copy(targets = listOf(native, hetzner), maxSessionsPerJob = 4, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("hetzner", "hetzner-spot", 8, 32768, 2, setOf("arch:x86_64"), hourlyUsd = 0.20,
                billingIncrementMs = 3_600_000, billingRolloverBufferMs = 300_000),
        ))
        val split = config.copy(cores = 4, buildCores = 4)
        val now = 10_000_000L
        val sha = "a".repeat(40)
        val spec = ExperimentSpec("mac-portable-bench", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val id = job(spec)
        val q = NomadQueue(split, store, backend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap, clock = Clock { now },
            source = { j, targets, _ ->
                Experiments.arms(j.experiment).map { PlannedArm(it, sha) } to
                    targets.distinctBy { it.os to it.arch }.map {
                        input(j.id, it.os, it.arch).copy(build = WorkerBuild(benchManifest = "bench.json"))
                    }
            })

        // Prepare on Mac with NO platform-specific requiredTags (portable JVM bench).
        q.reconcile()
        val macPrep = store.execution.sessions(id).single()
        assertTrue(store.execution.placement(macPrep.id).native)
        prepare(id, count = 6, caseMemoryMiB = 512, requiredTags = emptySet(), session = macPrep)
        backend.reconcile()

        // Higher-priority local-only job fills Mac solve cores; a warm Linux node is idle.
        val blocker = job(ExperimentSpec("local-blocker", host = Experiments.LAB_HOST))
        store.setPriority(blocker, 10)
        q.reconcile(); prepare(blocker, 3); backend.reconcile(); q.reconcile()
        control.nodeInventory["hetzner-1"] = buildJsonObject {
            put("ID", "hetzner-1"); put("NodeClass", "hetzner-spot"); put("Status", "ready")
            putJsonObject("Meta") { put(CapacityWire.CAPACITY_ID_META, "h1") }
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 32768) } }
        }
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val freshQ = NomadQueue(split, store, freshBackend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap, clock = Clock { now },
            capacitySnapshot = {
                CapacitySnapshot(
                    generatedAt = now, ageMs = 0L,
                    decision = CapacityDecision(mapOf("hetzner" to 1), emptyList(), emptyList(), emptyMap()),
                    nodes = listOf(CapacityNode("hetzner:h1", "hetzner", CapacityNodeState.READY, launchedAt = now - 600_000L)),
                    failures = emptyMap(), pools = cap.pools,
                )
            })
        freshQ.reconcile()

        // Must trigger ONE supplemental linux/amd64 preparation rather than admitting source-building cloud solves.
        val cloudSolves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && !store.execution.placement(it.id).native }
        assertTrue(cloudSolves.isEmpty(), "must not admit source-building cloud solves while supplemental prep can build once")
        val suppPrep = store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN }
        assertEquals("hetzner-spot", store.execution.placement(suppPrep.id).nodeClass)
        assertEquals("preparation:linux:amd64", store.execution.placement(suppPrep.id).preparationIteration)
    }

    @Test fun `statically unlaunchable prebuilt pool yields to viable source-building pool without looping`() {
        val arm = target(NomadPlatform.LINUX, "gcp-arm-spot").copy(tags = setOf("arch:arm64"))
        val x86 = target(NomadPlatform.LINUX, "hetzner-x86-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(arm, x86), maxSessionsPerJob = 1, maxVcpusPerJob = 4, localFirstMs = 0)
        // arm's quota group holds fewer vCPUs than one 8-vCPU node (maxNodesFor == 0, statically unlaunchable), while x86 is launchable.
        val cap = CapacitySettings(listOf(
            CapacityPool("arm", "gcp-arm-spot", 8, 32768, 2, setOf("arch:arm64"), hourlyUsd = 0.10, quotaGroup = "zero"),
            CapacityPool("x86", "hetzner-x86-spot", 8, 32768, 2, setOf("arch:x86_64"), hourlyUsd = 0.20),
        ), quotaGroups = mapOf("zero" to 4))
        val now = 10_000_000L
        val sha = "a".repeat(40)
        // Non-bench profile job (ineligible for supplemental prep) prebuilt on arm, now arm is statically unlaunchable.
        val spec = ExperimentSpec("unlaunchable-prebuilt-fallback", host = Experiments.AWS_HOST,
            profile = ProfileMain(main = "com.eignex.Main", classpath = listOf("tools/lib/*")))
        val id = job(spec)
        // Initially prepare on arm (using an unrestricted cap), then switch to quotaGroup=0.
        val initialCap = CapacitySettings(listOf(
            CapacityPool("arm", "gcp-arm-spot", 8, 32768, 2, setOf("arch:arm64"), hourlyUsd = 0.10),
            CapacityPool("x86", "hetzner-x86-spot", 8, 32768, 2, setOf("arch:x86_64"), hourlyUsd = 0.20),
        ))
        val q1 = NomadQueue(config, store, backend, artifacts, policy, { true },
            nativeAllowed = { false }, capacitySettings = initialCap, clock = Clock { now },
            source = { j, targets, _ ->
                Experiments.arms(j.experiment).map { PlannedArm(it, sha) } to
                    targets.distinctBy { it.os to it.arch }.map {
                        input(j.id, it.os, it.arch).copy(build = WorkerBuild(listOf("installDist")))
                    }
            })
        q1.reconcile()
        val armPrep = store.execution.sessions(id).single()
        assertEquals("gcp-arm-spot", store.execution.placement(armPrep.id).nodeClass)
        val (claim, recipe) = preparing(id, armPrep)
        val armBuilt = recipe.bundles.single { it.os == "linux" && it.arch == "arm64" }.copy(build = null)
        val problems = listOf(listOf(Experiments.profileProblem(spec)))
        store.execution.phase(claim.owner, "preparing")
        val selected = backend.selectPreparation(claim.owner, problems)
        store.execution.phase(claim.owner, "uploading")
        backend.commit(claim.owner, IterationResult(emptyList(),
            artifacts = mapOf("preparation/$sha.zip" to armBuilt.sha256),
            preparation = PreparationResult(selected, listOf(armBuilt),
                artifacts = mapOf("preparation/$sha.zip" to armBuilt.sha256))))
        backend.reconcile()

        // Now arm has maxNodesFor == 0 and no ready nodes: solve must route to viable x86 instead of sticking on arm.
        val snap = CapacitySnapshot(
            generatedAt = now, ageMs = 0L,
            decision = CapacityDecision(mapOf("arm" to 0, "x86" to 0), emptyList(), emptyList(), emptyMap()),
            nodes = emptyList(), failures = emptyMap(), pools = cap.pools, quotaLimitedPools = setOf("arm"),
        )
        val q2 = NomadQueue(config, store, backend, artifacts, policy, { true },
            nativeAllowed = { false }, capacitySettings = cap, clock = Clock { now }, capacitySnapshot = { snap })
        q2.reconcile()
        val solve = store.execution.sessions(id).single { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN }
        assertEquals("hetzner-x86-spot", store.execution.placement(solve.id).nodeClass)
    }

    @Test fun `Mac-prepared portable bench job with active native solve triggers cold supplemental cloud prep to fan out`() {
        val hetzner = target(NomadPlatform.LINUX, "hetzner-spot").copy(tags = setOf("arch:x86_64"))
        val native = settings.targets.single { it.native }
        val policy = settings.copy(targets = listOf(native, hetzner), maxSessionsPerJob = 4, maxVcpusPerJob = 16, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("hetzner", "hetzner-spot", 8, 32768, 2, setOf("arch:x86_64"), hourlyUsd = 0.20),
        ))
        val split = config.copy(cores = 4, buildCores = 4)
        val now = 10_000_000L
        val sha = "a".repeat(40)
        val spec = ExperimentSpec("mac-cold-fanout", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
        val id = job(spec)
        val q = NomadQueue(split, store, backend, artifacts, policy, { true },
            nativeAllowed = { true }, capacitySettings = cap, clock = Clock { now },
            source = { j, targets, _ ->
                Experiments.arms(j.experiment).map { PlannedArm(it, sha) } to
                    targets.distinctBy { it.os to it.arch }.map {
                        input(j.id, it.os, it.arch).copy(build = WorkerBuild(benchManifest = "bench.json"))
                    }
            })

        // Prepare on Mac with 12 rows (more than the single 3-case Mac solve session can cover) and no warm cloud nodes.
        q.reconcile()
        val macPrep = store.execution.sessions(id).single()
        assertTrue(store.execution.placement(macPrep.id).native)
        prepare(id, count = 12, caseMemoryMiB = 512, requiredTags = emptySet(), session = macPrep)
        backend.reconcile()

        // Reconcile admits the Mac solve session AND triggers a cold supplemental cloud preparation so the autoscaler
        // sees cloud demand and the job fans out across cloud once prepared.
        q.reconcile()
        val nativeSolves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && store.execution.placement(it.id).native }
        assertEquals(1, nativeSolves.size)
        val cloudSolves = store.execution.sessions(id).filter { it.executionClass == ExecutionClass.SOLVE && !store.execution.placement(it.id).native }
        assertTrue(cloudSolves.isEmpty(), "must defer source-building cloud solves in favor of one supplemental preparation")
        val suppPrep = store.execution.sessions(id).single { it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN }
        assertEquals("hetzner-spot", store.execution.placement(suppPrep.id).nodeClass)
        assertEquals("preparation:linux:amd64", store.execution.placement(suppPrep.id).preparationIteration)
    }

    @Test fun `cloud solve shrinks to fill warm CPU and memory gaps on running nodes before scaling`() {
        val cloud = target(NomadPlatform.LINUX, "cloud-spot").let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(24000, 8), budget = ResourceBudget(8000, 29184, 8)))
        }
        val policy = settings.copy(targets = listOf(cloud), caseMemoryMiB = 4096, sessionMemoryMiB = 512,
            maxSessionsPerJob = 4, maxVcpusPerJob = 16, localFirstMs = 0)
        val cap = CapacitySettings(listOf(CapacityPool("cloud", "cloud-spot", 8, 32768, 1, setOf("arch:x86_64"), reserveMemoryMiB = 3584)))

        val id = job(ExperimentSpec("gap-fill", host = Experiments.AWS_HOST))
        val prepQueue = queue(policy = policy, capacity = cap, nativeFree = false)
        prepQueue.reconcile(); prepare(id, count = 7, caseMemoryMiB = 4096); backend.reconcile()

        // Node 1 has 4.0 vCPU / 16,896 MiB already allocated (4 cases of 4096 MiB), leaving 4.0 vCPU / 12,288 MiB free
        // (too small in memory for another 4-case 16,896 MiB session, but enough for a shrunk 2-case 8,704 MiB session).
        // Node 2 has 7.0 vCPU / 17,920 MiB allocated (e.g. 4-vCPU solve + 3-vCPU prep), leaving 1.0 vCPU / 11,264 MiB free.
        control.nodeInventory["node-mem-gap"] = buildJsonObject {
            put("ID", "node-mem-gap"); put("NodeClass", "cloud-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "24001"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 29184) } }
        }
        control.nodeTasks["node-mem-gap"] = listOf(buildJsonObject {
            put("ClientStatus", "running"); put("JobID", "other-1")
            putJsonObject("AllocatedResources") {
                putJsonObject("Tasks") {
                    putJsonObject("worker") {
                        putJsonObject("Cpu") { put("CpuShares", 12000) }
                        putJsonObject("Memory") { put("MemoryMB", 16896) }
                    }
                }
            }
        })
        control.nodeInventory["node-cpu-gap"] = buildJsonObject {
            put("ID", "node-cpu-gap"); put("NodeClass", "cloud-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "24001"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 29184) } }
        }
        control.nodeTasks["node-cpu-gap"] = listOf(buildJsonObject {
            put("ClientStatus", "running"); put("JobID", "other-2")
            putJsonObject("AllocatedResources") {
                putJsonObject("Tasks") {
                    putJsonObject("worker") {
                        // 21,001 MHz used leaves 3,000 MHz free: exact 1.0 vCPU on a 24,001 MHz 8-core node.
                        putJsonObject("Cpu") { put("CpuShares", 21001) }
                        putJsonObject("Memory") { put("MemoryMB", 17920) }
                    }
                }
            }
        })

        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        queue(policy = policy, capacity = cap, admitting = freshBackend, nativeFree = false).reconcile()

        val solves = liveSolves(id).map { it.budget }
        // First fills the 2-case memory gap (2000 mCPU / 8704 MiB), then fills the 1-case CPU gap (1000 mCPU / 4608 MiB),
        // then admits a full 4-case session (4000 mCPU / 16896 MiB) for the remaining 4 cases.
        assertEquals(
            setOf(ResourceBudget(2000, 8704, 2), ResourceBudget(1000, 4608, 1), ResourceBudget(4000, 16896, 4)),
            solves.toSet(),
        )
        assertEquals(3, solves.size)
        // Verify both warm gaps were consumed in NomadCpuPlacement's cache (no warm capacity remains for even 1 case).
        assertFalse(freshBackend.hasCapacity(cloud.template, ResourceBudget(1000, 4608, 1)))
    }

    @Test fun `solve admission prefers full warm pool over shrunk warm gap and shrunk warm gap over cold pool`() {
        val fullPool = target(NomadPlatform.LINUX, "full-spot").copy(tags = setOf("arch:x86_64"))
        val gapPool = target(NomadPlatform.LINUX, "gap-spot").copy(tags = setOf("arch:x86_64"))
        val coldPool = target(NomadPlatform.LINUX, "cold-spot").copy(tags = setOf("arch:x86_64"))
        val policy = settings.copy(targets = listOf(coldPool, gapPool, fullPool), maxSessionsPerJob = 4, maxVcpusPerJob = 10, localFirstMs = 0)
        val cap = CapacitySettings(listOf(
            CapacityPool("cold", "cold-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.05),
            CapacityPool("gap", "gap-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.20),
            CapacityPool("full", "full-spot", 8, 8192, 2, setOf("arch:x86_64"), hourlyUsd = 0.30),
        ))
        val id = job(ExperimentSpec("warm-priority", host = Experiments.AWS_HOST))
        val prepQueue = queue(policy = policy, capacity = cap, nativeFree = false)
        prepQueue.reconcile(); prepare(id, count = 10); backend.reconcile()

        control.nodeInventory["warm-full"] = buildJsonObject {
            put("ID", "warm-full"); put("NodeClass", "full-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
            putJsonObject("ReservedResources") { putJsonObject("Memory") { put("MemoryMB", 0) } }
        }
        control.nodeTasks["warm-full"] = listOf(buildJsonObject {
            put("ClientStatus", "running"); put("JobID", "busy-full")
            putJsonObject("AllocatedResources") {
                putJsonObject("Tasks") { putJsonObject("worker") { putJsonObject("Cpu") { put("CpuShares", 4000) }; putJsonObject("Memory") { put("MemoryMB", 2048) } } }
            }
        })
        control.nodeInventory["warm-gap"] = buildJsonObject {
            put("ID", "warm-gap"); put("NodeClass", "gap-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        control.nodeTasks["warm-gap"] = listOf(buildJsonObject {
            put("ClientStatus", "running"); put("JobID", "busy-gap")
            putJsonObject("AllocatedResources") {
                putJsonObject("Tasks") { putJsonObject("worker") { putJsonObject("Cpu") { put("CpuShares", 6000) }; putJsonObject("Memory") { put("MemoryMB", 4096) } } }
            }
        })
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        queue(policy = policy, capacity = cap, admitting = freshBackend, nativeFree = false).reconcile()

        val solves = liveSolves(id).map { store.execution.placement(it.id).nodeClass to it.budget.cpuMillis }.sortedBy { it.first }
        assertEquals(listOf("cold-spot" to 4000, "full-spot" to 4000, "gap-spot" to 2000), solves)
    }

    @Test fun `unplaced cloud solve shrinks into a newly available warm gap on the same pool without churning extra sessions`() {
        val cloud = target(NomadPlatform.LINUX, "cloud-spot").let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(8000, 8), budget = ResourceBudget(8000, 8192, 8)))
        }
        val policy = settings.copy(targets = listOf(cloud), maxSessionsPerJob = 4, maxVcpusPerJob = 8, localFirstMs = 0)
        val cap = CapacitySettings(listOf(CapacityPool("cloud", "cloud-spot", 8, 8192, 1, setOf("arch:x86_64"))))
        var now = 1_000_000L
        val id = job(ExperimentSpec("same-pool-gap", host = Experiments.AWS_HOST))
        val initialQueue = queue(policy = policy, capacity = cap, nativeFree = false, clock = { now })
        initialQueue.reconcile(); prepare(id, count = 8); backend.reconcile()
        initialQueue.reconcile()
        val waiting = liveSolves(id)
        assertEquals(listOf(4000, 4000), waiting.map { it.budget.cpuMillis })

        // A ready node on the same pool now has a 2-vCPU gap (too small for a 4-vCPU session, big enough for 2 vCPUs).
        control.nodeInventory["warm-same"] = buildJsonObject {
            put("ID", "warm-same"); put("NodeClass", "cloud-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 8192) } }
        }
        control.nodeTasks["warm-same"] = listOf(buildJsonObject {
            put("ClientStatus", "running"); put("JobID", "other-job")
            putJsonObject("AllocatedResources") {
                putJsonObject("Tasks") { putJsonObject("worker") { putJsonObject("Cpu") { put("CpuShares", 6000) }; putJsonObject("Memory") { put("MemoryMB", 4096) } } }
            }
        })
        now += 1_000
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        queue(policy = policy, capacity = cap, admitting = freshBackend, nativeFree = false, clock = { now }).reconcile()

        // Only one of the two waiting 4-vCPU sessions is moved; the second stays untouched, and the moved one is replaced
        // by a 2-vCPU warm-gap session plus a 2-vCPU overflow session.
        assertEquals(Desired.STOP, store.execution.session(waiting[0].id)!!.desired)
        assertEquals(WARM_CLOUD_ALTERNATIVE, store.execution.reports(id).single { it.session.id == waiting[0].id }.observation)
        assertEquals(Desired.RUN, store.execution.session(waiting[1].id)!!.desired)
        assertEquals(listOf(2000, 2000, 4000), liveSolves(id).map { it.budget.cpuMillis }.sorted())
    }

    @Test fun `fast running solve within cold-node payback retires unplaced cold sessions and still uses warm capacity`() {
        val cloud = target(NomadPlatform.LINUX, "cloud-spot").let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(8000, 8), budget = ResourceBudget(8000, 16384, 8)))
        }
        val policy = settings.copy(targets = listOf(cloud), maxSessionsPerJob = 8, maxVcpusPerJob = 16, localFirstMs = 0)
        val cap = CapacitySettings(listOf(CapacityPool("cloud", "cloud-spot", 8, 16384, 4, setOf("arch:x86_64"))))
        var now = 1_000_000L
        val id = job(ExperimentSpec("fast-solve", host = Experiments.AWS_HOST))
        val admission = queue(policy = policy, capacity = cap, nativeFree = false, clock = { now })
        admission.reconcile(); prepare(id, count = 20); backend.reconcile()
        admission.reconcile()
        val initial = liveSolves(id)
        assertEquals(4, initial.size, "unmeasured job with 0 running workers starts with full fan-out")

        // Bind one 4-vCPU worker and complete 4 fast cases (10s each): 16 unclaimed cases * 10s / 4 = 40s <= 180s payback.
        val bound = initial.first()
        control.allocations["fast-alloc"] = NomadAllocation("fast-alloc", bound.nomadJobId, "n1", "running", "run")
        store.execution.bind(bound.id, solveToken(bound), "fast-alloc", "n1", "release")
        java.sql.DriverManager.getConnection("jdbc:sqlite:${config.database}").use { conn ->
            conn.prepareStatement("UPDATE commands SET status = 'DONE', host = 'n1', started_at = ?, finished_at = ? WHERE job_id = ? AND idx < 4").use { ps ->
                ps.setLong(1, now - 10_000L)
                ps.setLong(2, now)
                ps.setLong(3, id)
                ps.executeUpdate()
            }
        }

        // Unplaced cold sessions are retired and no new cold sessions are opened.
        admission.reconcile()
        assertEquals(listOf(bound.id), liveSolves(id).map { it.id })
        assertTrue(initial.drop(1).all { s ->
            store.execution.reports(id).single { it.session.id == s.id }.observation == COLD_GROWTH_UNNEEDED
        })

        // If a warm ready cloud node becomes available, the fast job still fills that warm node immediately.
        control.nodeInventory["warm-fast"] = buildJsonObject {
            put("ID", "warm-fast"); put("NodeClass", "cloud-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 16384) } }
        }
        val warmBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        queue(policy = policy, capacity = cap, admitting = warmBackend, nativeFree = false, clock = { now }).reconcile()
        assertEquals(3, liveSolves(id).size, "warm node accepts 2 additional 4-vCPU sessions without booting cold nodes")
    }

    @Test fun `unmeasured solve running on warm capacity caps burst cold demand until probe window elapses`() {
        val cloud = target(NomadPlatform.LINUX, "cloud-spot").let {
            it.copy(template = it.template.copy(cpuCapacity = NomadCpuCapacity(8000, 8), budget = ResourceBudget(8000, 16384, 8)))
        }
        val policy = settings.copy(targets = listOf(cloud), maxSessionsPerJob = 8, maxVcpusPerJob = 24, localFirstMs = 0)
        val cap = CapacitySettings(listOf(CapacityPool("cloud", "cloud-spot", 8, 16384, 4, setOf("arch:x86_64"))))
        var now = 1_000_000L
        val id = job(ExperimentSpec("warm-probe", host = Experiments.AWS_HOST))
        val prepQueue = queue(policy = policy, capacity = cap, nativeFree = false, clock = { now })
        prepQueue.reconcile(); prepare(id, count = 30); backend.reconcile()

        // One warm node with 4 vCPU free (4 vCPU used by another job): job takes the 4 vCPU warm slot and caps
        // unmeasured cold burst to 8 vCPU (2 sessions) instead of immediately opening 5 cold sessions (20 vCPU).
        control.nodeInventory["warm-half"] = buildJsonObject {
            put("ID", "warm-half"); put("NodeClass", "cloud-spot"); put("Status", "ready")
            putJsonObject("Attributes") { put("kernel.name", "linux"); put("cpu.usablecompute", "8000"); put("cpu.numcores", "8") }
            putJsonObject("NodeResources") { putJsonObject("Memory") { put("MemoryMB", 16384) } }
        }
        control.nodeTasks["warm-half"] = listOf(buildJsonObject {
            put("ClientStatus", "running"); put("JobID", "other-job")
            putJsonObject("AllocatedResources") {
                putJsonObject("Tasks") { putJsonObject("worker") { putJsonObject("Cpu") { put("CpuShares", 4000) }; putJsonObject("Memory") { put("MemoryMB", 4096) } } }
            }
        })
        val freshBackend = NomadBackend(store, control, artifacts, { root.resolve("jobs/$it") })
        val admission = queue(policy = policy, capacity = cap, admitting = freshBackend, nativeFree = false, clock = { now })
        admission.reconcile()
        assertEquals(3, liveSolves(id).size, "1 warm session + at most 2 cold sessions (8 vCPU) during probe window")

        // A second admission pass before the warm session binds (as triggered by NomadBackend.enqueue waking admission)
        // must preserve warm-admitted accounting and keep the cold cap intact.
        now += 1_000
        admission.reconcile()
        assertEquals(3, liveSolves(id).size, "reconciling before warm bind must not bypass the cold probe cap")

        // Bind the warm session; once the 30s probe window elapses without fast completions, full cold fan-out resumes.
        val warmSession = liveSolves(id).first()
        control.allocations["warm-alloc"] = NomadAllocation("warm-alloc", warmSession.nomadJobId, "warm-half", "running", "run")
        store.execution.bind(warmSession.id, solveToken(warmSession), "warm-alloc", "warm-half", "release")
        now += COLD_FANOUT_PROBE_MS
        admission.reconcile()
        assertEquals(6, liveSolves(id).size, "slow unmeasured job scales to full 24 vCPU after probe window")
    }
}
