package com.eignex.lab

import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.store.Store

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.*

/** Automatic solve-session sizing (`maxSessionVcpus`, per-case CPUs, `simultaneousArms`) and rejection of retired width fields. */
class VcpusTest {
    private val spec = ExperimentSpec("e", bench = BenchSpec("bench.json"), host = HostPlacement.AUTO)
    private fun job(experiment: ExperimentSpec = spec) =
        Job(1, "e", "main", status = Status.QUEUED, cancelRequested = false, setupDone = false, createdAt = 0, experiment = experiment)
    private fun target(cpuMillis: Int, memoryMiB: Int, logicalCpus: Int = 16) = NomadQueueTarget(NomadBatchJob("t", NomadPlatform.LINUX, "linux-$cpuMillis",
        NomadCpuCapacity(logicalCpus * 1000, logicalCpus), ResourceBudget(cpuMillis, memoryMiB), listOf("worker"), "registry/worker@sha256:" + "d".repeat(64)), setOf("arch:x86_64"))
    private val wide = target(16000, 65536)
    private val settings = NomadQueueSettings("release", "http://localhost:8091", listOf(wide), caseMemoryMiB = 1024, sessionMemoryMiB = 512)
    private fun input(text: String) = Json.decodeFromJsonElement(ExperimentSpec.serializer(), experimentInput(Json.parseToJsonElement(text).jsonObject))

    @Test fun `sessionVcpus, vcpus and parallel are rejected on input while stored historical specs still decode`() {
        val base = """"name":"e","bench":{"manifest":"bench.json"}"""
        assertEquals("e", input("{$base}").name)
        for (retired in listOf("sessionVcpus", "vcpus", "parallel")) {
            val stray = assertFailsWith<IllegalArgumentException>(retired) { input("{$base,\"$retired\":4}") }
            assertContains(stray.message!!, retired)
            assertContains(stray.message!!, "automatically")
        }
        val legacy = storedExperiment("""{"name":"e","sessionVcpus":4,"bench":{"manifest":"bench.json"}}""")
        assertEquals("e", legacy.name)
        val public = scheduleExperiment(spec)
        assertNull(public["sessionVcpus"])
        assertNull(public["parallel"])
        assertNull(public["vcpus"])
        assertEquals("e", input(public.toString()).name)
    }

    @Test fun `recording modes stay at one case per session while ordinary jobs auto-pack up to maxSessionVcpus`() {
        val recording = spec.copy(measurement = Measurement.RESOURCES)
        assertEquals(ResourceBudget(1000, 1536, 1), settings.solveBudget(wide, job(recording)))
        // Default maxSessionVcpus = 4 packs 4 single-CPU cases in 4,000 mCPU.
        assertEquals(ResourceBudget(4000, 512 + 4 * 1024, 4), settings.solveBudget(wide, job()))
    }

    @Test fun `sessionCpuMillis reserves exact case CPUs without extra worker overhead`() {
        assertEquals(1000, sessionCpuMillis(1, 1))
        assertEquals(2000, sessionCpuMillis(1, 2))
        assertEquals(4000, sessionCpuMillis(1, 4))
        assertEquals(2000, sessionCpuMillis(2, 1))
        assertEquals(3000, sessionCpuMillis(3, 1))
        assertEquals(4000, sessionCpuMillis(4, 1))
        assertEquals(8000, sessionCpuMillis(8, 1))
        assertEquals(8000, sessionCpuMillis(2, 4))
    }

    @Test fun `a session runs all of its vcpus as cases, divided by a case's cpus`() {
        assertEquals(listOf(1, 2, 4, 16), listOf(1, 2, 4, 16).map { Experiments.caseConcurrency(it, 1) })
        assertEquals(listOf(1, 1, 3, 7), listOf(1, 4, 13, 30).map { Experiments.caseConcurrency(it, 4) })
    }

    @Test fun `a solve session auto-packs up to maxSessionVcpus and shrinks cleanly to remaining CPU, memory, and pending cases`() {
        fun budget(maxSessionVcpus: Int = DEFAULT_MAX_SESSION_VCPUS, target: NomadQueueTarget = wide,
                   maxCases: Int = Int.MAX_VALUE, cpuCeiling: Int = Int.MAX_VALUE, memoryCeiling: Int = Int.MAX_VALUE) =
            NomadQueueSettings("release", "http://localhost:8091", listOf(target), caseMemoryMiB = 1024, sessionMemoryMiB = 512,
                maxSessionVcpus = maxSessionVcpus)
                .solveBudget(target, job(), maxCases = maxCases, cpuCeiling = cpuCeiling, memoryCeiling = memoryCeiling)
        // Default maxSessionVcpus = 4 packs 4 cases into 4,000 mCPU.
        assertEquals(ResourceBudget(4000, 512 + 4 * 1024, 4), budget())
        // Remaining 2,500 mCPU fits 2 cases and reserves 2,000 mCPU.
        assertEquals(ResourceBudget(2000, 512 + 2 * 1024, 2), budget(cpuCeiling = 2500))
        // Shrinking to remaining pending cases avoids over-reserving CPU.
        assertEquals(ResourceBudget(2000, 512 + 2 * 1024, 2), budget(maxCases = 2))
        assertEquals(ResourceBudget(1000, 1536, 1), budget(maxCases = 1))
        // Higher operator maxSessionVcpus packs wider sessions within target CPU and memory.
        assertEquals(ResourceBudget(16000, 512 + 16 * 1024, 16), budget(maxSessionVcpus = 16))
        assertEquals(ResourceBudget(8000, 512 + 8 * 1024, 8), budget(maxSessionVcpus = 16, target = target(8000, 65536)))
        assertEquals(ResourceBudget(4000, 512 + 4 * 1024, 4), budget(maxSessionVcpus = 16, target = target(16000, 512 + 4 * 1024)))
        assertEquals(ResourceBudget(6000, 512 + 6 * 1024, 6), budget(maxSessionVcpus = 16, maxCases = 6))
        assertEquals(ResourceBudget(4000, 512 + 4 * 1024, 4), budget(maxSessionVcpus = 16, cpuCeiling = 4000))
        assertEquals(ResourceBudget(2000, 512 + 2 * 1024, 2), budget(memoryCeiling = 512 + 2 * 1024))
        assertNull(budget(memoryCeiling = 512 + 1024 - 1))
        // A case wider than maxSessionVcpus overrides it upward; one wider than the target cannot run there.
        val wideCase = spec.copy(base = mapOf("processors" to "4"))
        val plan = com.eignex.lab.bench.BenchPlan(listOf(com.eignex.lab.bench.BenchCase("c", resources = com.eignex.lab.bench.BenchResources(4, 1024, 10))))
        assertEquals(ResourceBudget(4000, 1536, 1), settings.solveBudget(wide, job(wideCase), plan))
        assertEquals(ResourceBudget(8000, 512 + 2 * 1024, 2), settings.copy(maxSessionVcpus = 8).solveBudget(wide, job(wideCase), plan))
        assertEquals(ResourceBudget(16000, 512 + 4 * 1024, 4), settings.copy(maxSessionVcpus = 16).solveBudget(wide, job(wideCase), plan))
        assertNull(settings.solveBudget(target(3000, 65536), job(wideCase), plan))
    }

    @Test fun `one CPU sessions fit into a single free vCPU without extra overhead`() {
        assertNull(settings.solveBudget(target(999, 4096), job()))
        assertNull(settings.solveBudget(wide, job(), cpuCeiling = 999))
        assertEquals(ResourceBudget(1000, 1536), settings.solveBudget(target(1000, 4096), job()))
        assertEquals(ResourceBudget(1000, 1536), settings.solveBudget(wide, job(), cpuCeiling = 1000))
        assertEquals(ResourceBudget(1000, 4096), settings.solveBudget(wide, job(), cpuCeiling = 1000, minMemoryMiB = 4096))
        assertEquals(ResourceBudget(4000, 512 + 4 * 1024, 4), settings.solveBudget(wide, job(), minCases = 2))
    }

    @Test fun `simultaneous arms override maxSessionVcpus for a whole row, round to row multiples, and refuse narrower grants`() {
        val four = settings.copy(caseMemoryMiB = 4096)
        // Five CPU1 arms need 5 vCPUs (overriding default maxSessionVcpus = 4).
        assertEquals(ResourceBudget(5000, 512 + 5 * 4096, 5), four.solveBudget(wide, job(), minCases = 5))
        // Four CPU1 arms fit within default maxSessionVcpus = 4 (4,000 mCPU).
        assertEquals(ResourceBudget(4000, 512 + 4 * 4096, 4), four.solveBudget(wide, job(), minCases = 4))
        // Two CPU1 arms under maxSessionVcpus = 4 pack 2 simultaneous rows (4 slots, 4,000 mCPU).
        assertEquals(ResourceBudget(4000, 512 + 4 * 4096, 4), four.solveBudget(wide, job(), minCases = 2))
        // Under maxSessionVcpus = 6, two CPU1 arms fit 3 simultaneous rows (6 slots, 6,000 mCPU).
        assertEquals(ResourceBudget(6000, 512 + 6 * 4096, 6), four.copy(maxSessionVcpus = 6).solveBudget(wide, job(), minCases = 2))
        // Narrower CPU, memory, or case cap returns null rather than splitting a row.
        assertNull(four.solveBudget(wide, job(), cpuCeiling = 3000, minCases = 4))
        assertEquals(2, four.solveBudget(wide, job(), cpuCeiling = 2000)?.parallel)
        assertNull(four.solveBudget(wide, job(), memoryCeiling = 512 + 3 * 4096, minCases = 4))
        assertNull(four.solveBudget(wide, job(), maxCases = 3, minCases = 4))
    }

    @Test fun `simultaneous arms are optional and affect the execution fingerprint`() {
        assertTrue(input("""{"name":"e","bench":{"manifest":"bench.json"},"simultaneousArms":true}""").simultaneousArms)
        assertFalse(input("""{"name":"e","bench":{"manifest":"bench.json"}}""").simultaneousArms)
        assertNotEquals(Experiments.fingerprint(spec), Experiments.fingerprint(spec.copy(simultaneousArms = true)))
        assertFalse(Json.encodeToString(ExperimentSpec.serializer(), spec).contains("simultaneousArms"))
    }

    @Test fun `preparation enforces three vcpus for legacy budgets and preserves larger reservations`() {
        val legacy = settings.copy(preparationBudget = ResourceBudget(2000, 4096))
        assertEquals(ResourceBudget(3000, 6144), legacy.preparationBudget(wide))
        assertFalse(legacy.fitsPreparation(target(2999, 65536)))
        assertFalse(legacy.fitsPreparation(wide, cpuCeiling = 2999))
        assertTrue(legacy.fitsPreparation(wide, cpuCeiling = 3000))
        assertEquals(ResourceBudget(4000, 8192), settings.copy(preparationBudget = ResourceBudget(4000, 8192)).preparationBudget(wide))
    }

    @Test fun `a cloud preparation grows into one running node's idle share within its target`() {
        val floor = settings.copy(preparationBudget = ResourceBudget(2000, 4096, 1), maxVcpusPerJob = 32)
        val one = floor.preparationBudget(wide)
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
        // The target's ceilings and the per-job vCPU cap still hold, and a larger preparation floor still holds.
        assertEquals(ResourceBudget(6000, 12288), grown(16000L to 65536L, target = target(6000, 65536)))
        assertEquals(ResourceBudget(4000, 8192), floor.copy(maxVcpusPerJob = 4).idlePreparationBudget(wide, one, listOf(16000L to 65536L)))
        val sixteen = ResourceBudget(16000, 32768)
        assertEquals(sixteen, grown(16000L to 65536L, of = sixteen))
    }

    @Test fun `the operator queue example still validates with its one-case preparation budget`() {
        val example = Json.decodeFromString<NomadQueueSettings>(Files.readString(repositoryFile("deploy/nomad/queue.example.json")))
        assertEquals(ResourceBudget(3000, 6144, 1), example.preparationBudget)
        val cloud = example.targets.single { !it.native }
        assertEquals(ResourceBudget(3000, 6144), example.preparationBudget(cloud))
        assertEquals(ResourceBudget(4000, 512 + 4 * 4096, 4), example.solveBudget(cloud, job()))
    }

    @Test fun `Kotlin Native link builds enforce a 16 GiB preparation memory floor across scaling and idle growth`() {
        val floor = settings.copy(preparationBudget = ResourceBudget(2000, 4096, 1), maxVcpusPerJob = 32)
        val linkBundle = WorkerBundle("a".repeat(64), listOf(InputFile("build.gradle.kts", "b".repeat(64), 1)),
            "Eignex/klause", "c".repeat(40), "linux", "amd64", "jdk25",
            build = WorkerBuild(listOf(":klause:linkLpProfileReleaseExecutableLinuxX64")))
        val jvmBundle = linkBundle.copy(build = WorkerBuild(listOf(":klause-cli:installDist")))
        assertEquals(16384, floor.preparationMemoryFloorMiB(listOf(linkBundle)))
        assertEquals(4096, floor.preparationMemoryFloorMiB(listOf(jvmBundle)))

        val link = floor.preparationBudget(wide, minMemoryMiB = floor.preparationMemoryFloorMiB(listOf(linkBundle)))
        assertEquals(ResourceBudget(3000, 16384), link)
        assertEquals(ResourceBudget(8000, 16384), floor.idlePreparationBudget(wide, link, listOf(8000L to 16384L)))
        assertEquals(link, floor.idlePreparationBudget(wide, link, listOf(8000L to 8192L)))
        assertEquals(16384, floor.solveBuildMemoryMiB(wide, listOf(linkBundle)))
    }
}
