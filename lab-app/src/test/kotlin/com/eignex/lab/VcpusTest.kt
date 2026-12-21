package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.store.Store

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

/** An experiment's `sessionVcpus`: its input and stored key, defaults, and the solve and preparation budgets it buys. */
class VcpusTest {
    private val spec = ExperimentSpec("e", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
    private fun job(sessionVcpus: Int, experiment: ExperimentSpec = spec) =
        Job(1, "e", "main", status = Status.QUEUED, cancelRequested = false, setupDone = false, createdAt = 0, sessionVcpus = sessionVcpus, experiment = experiment)
    private fun target(cpuMillis: Int, memoryMiB: Int, logicalCpus: Int = 16) = NomadQueueTarget(NomadBatchJob("t", NomadPlatform.LINUX, "linux-$cpuMillis",
        NomadCpuCapacity(logicalCpus * 1000, logicalCpus), ResourceBudget(cpuMillis, memoryMiB), listOf("worker"), "registry/worker@sha256:" + "d".repeat(64)), setOf("arch:x86_64"))
    private val wide = target(16000, 65536)
    private val settings = NomadQueueSettings("release", "http://localhost:8091", listOf(wide), caseMemoryMiB = 1024, sessionMemoryMiB = 512)
    private fun input(text: String) = Json.decodeFromJsonElement(ExperimentSpec.serializer(), experimentInput(Json.parseToJsonElement(text).jsonObject))

    @Test fun `sessionVcpus is the submitted and stored field while vcpus and parallel are rejected`() {
        val base = """"name":"e","bench":{"manifest":"bench.json"}"""
        assertEquals(4, input("{$base,\"sessionVcpus\":4}").sessionVcpus)
        assertNull(input("{$base}").sessionVcpus)
        assertNull(input("{$base,\"sessionVcpus\":null}").sessionVcpus)
        for (retired in listOf("vcpus", "parallel")) {
            val stray = assertFailsWith<IllegalArgumentException>(retired) { input("{$base,\"$retired\":4}") }
            assertContains(stray.message!!, "sessionVcpus")
        }
        val stored = Json.encodeToJsonElement(ExperimentSpec.serializer(), spec.copy(sessionVcpus = 3)).jsonObject
        assertEquals(3, stored["sessionVcpus"]!!.jsonPrimitive.int)
        assertNull(stored["parallel"])
        assertEquals(3, storedExperiment(stored.toString()).sessionVcpus)
        val public = scheduleExperiment(spec.copy(sessionVcpus = 3))
        assertEquals(3, public["sessionVcpus"]!!.jsonPrimitive.int)
        assertNull(public["parallel"])
        assertNull(public["vcpus"])
        assertEquals(3, input(public.toString()).sessionVcpus)
    }

    @Test fun `default sessionVcpus is one for ordinary jobs and row width for simultaneous arms`() {
        val twoArms = spec.copy(configs = listOf(mapOf("label" to "a"), mapOf("label" to "b")))
        val fourArms = spec.copy(grid = mapOf("param.mode" to listOf("1", "2", "3", "4")))
        val twoCpu4Arms = spec.copy(
            configs = listOf(mapOf("label" to "a", "processors" to "4"), mapOf("label" to "b", "processors" to "4")),
            simultaneousArms = true,
        )
        assertEquals(1, Defaults.DEFAULT_PARALLEL)
        assertEquals(1, Experiments.defaultSessionVcpus(spec, Defaults.DEFAULT_PARALLEL, maxSessionVcpus = 8))
        assertEquals(1, Experiments.defaultSessionVcpus(twoArms, Defaults.DEFAULT_PARALLEL, maxSessionVcpus = 8))
        assertEquals(1, Experiments.defaultSessionVcpus(spec.copy(simultaneousArms = true), Defaults.DEFAULT_PARALLEL, maxSessionVcpus = 8))
        assertEquals(3, Experiments.defaultSessionVcpus(twoArms.copy(simultaneousArms = true), Defaults.DEFAULT_PARALLEL, maxSessionVcpus = 8))
        assertEquals(5, Experiments.defaultSessionVcpus(fourArms.copy(simultaneousArms = true), Defaults.DEFAULT_PARALLEL, maxSessionVcpus = 8))
        assertEquals(4, Experiments.defaultSessionVcpus(fourArms.copy(simultaneousArms = true), Defaults.DEFAULT_PARALLEL, maxSessionVcpus = 4))
        assertEquals(9, Experiments.defaultSessionVcpus(twoCpu4Arms, Defaults.DEFAULT_PARALLEL, maxSessionVcpus = 16))
        assertEquals(6, Experiments.defaultSessionVcpus(twoArms.copy(sessionVcpus = 6), Defaults.DEFAULT_PARALLEL, maxSessionVcpus = 8))
    }

    @Test fun `recording modes default to one vCPU`() {
        assertEquals(1, input("""{"name":"e","bench":{"manifest":"bench.json"},"measurement":"resources"}""").sessionVcpus)
        assertEquals(2, input("""{"name":"e","bench":{"manifest":"bench.json"},"measurement":"resources","sessionVcpus":2}""").sessionVcpus)
    }

    @Test fun `recorded vCPU width is readable and does not change the workload fingerprint`() {
        val recorded = storedExperiment(Json.encodeToString(ExperimentSpec.serializer(), spec.copy(sessionVcpus = 1)))
        assertEquals(1, recorded.sessionVcpus)
        assertEquals(Experiments.fingerprint(recorded), Experiments.fingerprint(recorded.copy(sessionVcpus = 16)))
    }

    @Test fun `changing a bench schedule's worker width reruns the current revision`() {
        val store = Store(testDir("schedule width").resolve("lab.db"))
        val id = store.schedules.create("bench", "main", spec.copy(sessionVcpus = 1), 3600)
        store.schedules.ran(id, "abc", 1)

        store.schedules.update(id, spec.copy(sessionVcpus = 2), intervalSec = null)

        val schedule = store.schedules.all().single()
        assertEquals(2, schedule.experiment.sessionVcpus)
        assertNull(schedule.lastSha)
    }

    @Test fun `a session runs all but one of its vcpus as cases, divided by a case's cpus`() {
        assertEquals(listOf(1, 1, 3, 15), listOf(1, 2, 4, 16).map { Experiments.caseConcurrency(it, 1) })
        assertEquals(listOf(1, 1, 3, 7), listOf(1, 4, 13, 30).map { Experiments.caseConcurrency(it, 4) })
    }

    @Test fun `a solve session reserves the job's vcpus within its target`() {
        fun budget(vcpus: Int, target: NomadQueueTarget = wide, maxCases: Int = Int.MAX_VALUE) =
            NomadQueueSettings("release", "http://localhost:8091", listOf(target), caseMemoryMiB = 1024, sessionMemoryMiB = 512)
                .solveBudget(target, job(vcpus), maxCases = maxCases)
        assertEquals(ResourceBudget(1250, 1536, 1), budget(1))
        assertEquals(ResourceBudget(4000, 512 + 3 * 1024, 3), budget(4))
        assertEquals(ResourceBudget(16000, 512 + 15 * 1024, 15), budget(16))
        // Capped by the target's CPUs, the session keeps one of them for the worker.
        assertEquals(ResourceBudget(8000, 512 + 7 * 1024, 7), budget(16, target(8000, 65536)))
        // Memory for four cases only: their CPUs and the worker's one.
        assertEquals(ResourceBudget(5000, 512 + 4 * 1024, 4), budget(16, target(16000, 512 + 4 * 1024)))
        // The native worker's case cap does the same, and its vCPUs stay within the local cores.
        assertEquals(ResourceBudget(7000, 512 + 6 * 1024, 6), budget(16, maxCases = 6))
        assertEquals(ResourceBudget(4000, 512 + 3 * 1024, 3), settings.solveBudget(wide, job(16), cpuCeiling = 4000))
        assertEquals(ResourceBudget(3000, 512 + 2 * 1024, 2), settings.solveBudget(wide, job(4), memoryCeiling = 512 + 2 * 1024))
        assertNull(settings.solveBudget(wide, job(4), memoryCeiling = 512 + 1024 - 1))
        // A case wider than the job's vcpus still gets its CPUs; one wider than the target cannot run there.
        val wideCase = spec.copy(base = mapOf("processors" to "4"))
        val plan = com.eignex.lab.bench.BenchPlan(listOf(com.eignex.lab.bench.BenchCase("c", resources = com.eignex.lab.bench.BenchResources(4, 1024, 10))))
        assertEquals(ResourceBudget(4000, 1536, 1), settings.solveBudget(wide, job(1, wideCase), plan))
        assertEquals(ResourceBudget(16000, 512 + 3 * 1024, 3), settings.solveBudget(wide, job(16, wideCase), plan))
        assertNull(settings.solveBudget(target(3000, 65536), job(16, wideCase), plan))
    }

    @Test fun `one CPU cloud worker overhead respects both ceilings and buys no extra slots`() {
        assertEquals(ResourceBudget(1100, 1536), settings.solveBudget(target(1100, 4096), job(1)))
        assertEquals(ResourceBudget(1050, 1536), settings.solveBudget(wide, job(1), cpuCeiling = 1050))
        assertEquals(ResourceBudget(1250, 4096), settings.solveBudget(wide, job(1), minMemoryMiB = 4096))
        assertEquals(ResourceBudget(1000, 1536), settings.solveBudget(wide, job(1), cpuCeiling = 1000))
        assertNull(settings.solveBudget(wide, job(1), cpuCeiling = 999))
        assertNull(settings.solveBudget(wide, job(1), minCases = 2))
        assertEquals(ResourceBudget(2000, 1536), settings.solveBudget(wide, job(2)))
    }

    @Test fun `simultaneous arms refuse a session narrower than a row instead of shrinking it`() {
        // Four CPU1 arms need five vCPUs; the 13729 grants: 5,000 mCPU and 16,896 MiB held four, 2,000 mCPU held one.
        val four = settings.copy(caseMemoryMiB = 4096)
        assertEquals(ResourceBudget(5000, 512 + 4 * 4096, 4), four.solveBudget(wide, job(5), minCases = 4))
        assertNull(four.solveBudget(wide, job(5), cpuCeiling = 2000, minCases = 4))
        assertEquals(1, four.solveBudget(wide, job(5), cpuCeiling = 2000)?.parallel)
        assertNull(four.solveBudget(wide, job(5), memoryCeiling = 512 + 3 * 4096, minCases = 4))
        assertNull(four.solveBudget(wide, job(4), minCases = 4))
        assertNull(four.solveBudget(wide, job(16), maxCases = 3, minCases = 4))
    }

    @Test fun `simultaneous arms are optional and affect the execution fingerprint`() {
        assertTrue(input("""{"name":"e","bench":{"manifest":"bench.json"},"sessionVcpus":5,"simultaneousArms":true}""").simultaneousArms)
        assertFalse(input("""{"name":"e","bench":{"manifest":"bench.json"}}""").simultaneousArms)
        assertNotEquals(Experiments.fingerprint(spec), Experiments.fingerprint(spec.copy(simultaneousArms = true)))
        assertFalse(Json.encodeToString(ExperimentSpec.serializer(), spec).contains("simultaneousArms"))
    }

    @Test fun `a preparation grows with the job's vcpus from the configured floor within its target`() {
        val floor = settings.copy(preparationBudget = ResourceBudget(2000, 4096, 1), maxVcpusPerJob = 32)
        assertEquals(ResourceBudget(2000, 4096), floor.preparationBudget(wide, job(1)))
        assertEquals(ResourceBudget(2000, 4096), floor.preparationBudget(wide, job(2)))
        assertEquals(ResourceBudget(4000, 8192), floor.preparationBudget(wide, job(4)))
        assertEquals(ResourceBudget(16000, 32768), floor.preparationBudget(wide, job(16)))
        // The target's CPUs, its memory, the local cores and the queue's per-job ceiling each cap it.
        assertEquals(ResourceBudget(8000, 16384), floor.preparationBudget(target(8000, 65536), job(16)))
        assertEquals(ResourceBudget(16000, 12288), floor.preparationBudget(target(16000, 12288), job(16)))
        assertEquals(ResourceBudget(6000, 12288), floor.preparationBudget(wide, job(16), cpuCeiling = 6000))
        assertEquals(ResourceBudget(8000, 16384), floor.copy(maxVcpusPerJob = 8).preparationBudget(wide, job(16)))
    }

    @Test fun `a cloud preparation grows into one running node's idle share within its target`() {
        val floor = settings.copy(preparationBudget = ResourceBudget(2000, 4096, 1), maxVcpusPerJob = 32)
        val one = floor.preparationBudget(wide, job(1))
        fun grown(vararg idle: Pair<Long, Long>, target: NomadQueueTarget = wide, slots: Int = 2, of: ResourceBudget = one) =
            floor.idlePreparationBudget(target, of, idle.toList(), slots)
        // No running node, or none with more than the job's own budget idle: the job's budget.
        assertEquals(one, grown())
        assertEquals(one, grown(1500L to 65536L))
        // An idle sixteen-vCPU node: half of it per compiler slot, with memory in the configured proportion.
        assertEquals(ResourceBudget(8000, 16384), grown(16000L to 65536L))
        assertEquals(ResourceBudget(4000, 8192), grown(16000L to 65536L, slots = 4))
        // What is free on the best node, in whole vCPUs; its free memory bounds the vCPUs that memory would scale to.
        assertEquals(ResourceBudget(5000, 10240), grown(5500L to 65536L, 3000L to 65536L))
        assertEquals(ResourceBudget(3000, 6144), grown(16000L to 6144L))
        // The target's ceilings and the per-job vCPU cap still hold, and a wider job keeps its larger budget.
        assertEquals(ResourceBudget(6000, 12288), grown(16000L to 65536L, target = target(6000, 65536)))
        assertEquals(ResourceBudget(4000, 8192), floor.copy(maxVcpusPerJob = 4).idlePreparationBudget(wide, one, listOf(16000L to 65536L)))
        val sixteen = floor.preparationBudget(wide, job(16))
        assertEquals(sixteen, grown(16000L to 65536L, of = sixteen))
    }

    @Test fun `the operator queue example still validates with its one-case preparation budget`() {
        val example = Json.decodeFromString<NomadQueueSettings>(Files.readString(repositoryFile("deploy/nomad/queue.example.json")))
        assertEquals(ResourceBudget(2000, 4096, 1), example.preparationBudget)
        val cloud = example.targets.single { !it.native }
        assertEquals(ResourceBudget(6000, 12288), example.preparationBudget(cloud, job(16)))
        assertEquals(ResourceBudget(6000, 512 + 5 * 4096, 5), example.solveBudget(cloud, job(16)))
    }

    @Test fun `Kotlin Native link builds enforce an 8 GiB preparation memory floor across scaling and idle growth`() {
        val floor = settings.copy(preparationBudget = ResourceBudget(2000, 4096, 1), maxVcpusPerJob = 32)
        val linkBundle = WorkerBundle("a".repeat(64), listOf(InputFile("build.gradle.kts", "b".repeat(64), 1)),
            "Eignex/klause", "c".repeat(40), "linux", "amd64", "jdk25",
            build = WorkerBuild(listOf(":klause:linkLpProfileReleaseExecutableLinuxX64")))
        val jvmBundle = linkBundle.copy(build = WorkerBuild(listOf(":klause-cli:installDist")))
        assertEquals(8192, floor.preparationMemoryFloorMiB(listOf(linkBundle)))
        assertEquals(4096, floor.preparationMemoryFloorMiB(listOf(jvmBundle)))

        // At 1-2 vCPUs the link floor still reserves 8,192 MiB; at 8 vCPUs proportional scaling (16,384 MiB) wins.
        val twoVcpuLink = floor.preparationBudget(wide, job(2), minMemoryMiB = floor.preparationMemoryFloorMiB(listOf(linkBundle)))
        assertEquals(ResourceBudget(2000, 8192), twoVcpuLink)
        assertEquals(ResourceBudget(8000, 16384),
            floor.preparationBudget(wide, job(8), minMemoryMiB = floor.preparationMemoryFloorMiB(listOf(linkBundle))))
        // Idle growth preserves the 8,192 MiB floor even when a node has only 3 vCPUs (6,144 MiB proportional) idle.
        assertEquals(ResourceBudget(3000, 8192), floor.idlePreparationBudget(wide, twoVcpuLink, listOf(3000L to 16384L)))
        assertEquals(twoVcpuLink, floor.idlePreparationBudget(wide, twoVcpuLink, listOf(8000L to 6144L)))
        assertEquals(8192, floor.solveBuildMemoryMiB(wide, job(2), listOf(linkBundle)))
    }
}
