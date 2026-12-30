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

import kotlin.test.*

class NativePriorityTest {
    private val store = Store(testDir("native-priority").resolve("lab.db"))
    private val priority = NativePriority(store)
    private val tags = setOf("local", "arch:arm64", "platform:mac")
    private fun job(name: String, value: Int = 0, host: HostPlacement = Experiments.AUTO_HOST, selector: NodeSelector? = null): Long =
        store.create(name, "main", emptyList(), priority = value,
            experiment = ExperimentSpec(name, problems = listOf(mapOf("suite" to "s")), host = host, nodeTags = selector))

    @Test fun `equal automatic jobs and equal pinned jobs do not preempt each other`() {
        val first = job("first")
        val second = job("second")
        assertTrue(priority.allows(first, tags)); assertTrue(priority.allows(second, tags))
        val pinned = job("sweep@a", host = Experiments.LAB_HOST)
        val other = job("sweep@b", host = Experiments.LAB_HOST)
        assertTrue(priority.allows(pinned, tags)); assertTrue(priority.allows(other, tags))
        assertFalse(priority.allows(first, tags), "pinned jobs retain preference over automatic work at equal priority")
    }

    @Test fun `priority edits in either direction affect the next native claim`() {
        val first = job("first")
        val second = job("second")
        store.setPriority(second, 1)
        assertFalse(priority.allows(first, tags)); assertTrue(priority.allows(second, tags))
        store.setPriority(second, -1)
        assertTrue(priority.allows(first, tags)); assertFalse(priority.allows(second, tags))
    }

    @Test fun `paused cancelled and finished jobs do not preempt`() {
        val current = job("current")
        val waiting = job("waiting", 1)
        store.setPaused(waiting, true)
        assertTrue(priority.allows(current, tags))
        store.setPaused(waiting, false)
        assertFalse(priority.allows(current, tags))
        store.requestCancel(waiting)
        assertTrue(priority.allows(current, tags))
        val finished = job("finished", 1)
        store.finish(finished, Status.DONE)
        assertTrue(priority.allows(current, tags))
    }

    @Test fun `cloud only jobs and incompatible tags do not preempt native work`() {
        val current = job("current")
        job("cloud", 1, host = Experiments.AWS_HOST)
        job("x86", 1, selector = NodeSelector(require = setOf("arch:x86_64")))
        job("exclude-local", 1, selector = NodeSelector(exclude = setOf("local")))
        assertTrue(priority.allows(current, tags))
        job("arm", 1, selector = NodeSelector(require = setOf("arch:arm64")))
        assertFalse(priority.allows(current, tags))
    }

    @Test fun `a prepared higher priority job with no unclaimed cases does not preempt`() {
        val current = job("current")
        val waiting = job("waiting", 1)
        val spec = store.job(waiting)!!.experiment!!
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        store.plan(waiting, arms, listOf(Problem("s", "p")), Experiments.cases(1, arms.size, spec.seeds), listOf("true" to 5L))
        store.setup(waiting, "a".repeat(40))
        assertFalse(priority.allows(current, tags))
        store.commandStarted(waiting, 0, "another-host")
        assertTrue(priority.allows(current, tags))
        store.commandFinished(waiting, 0, 0)
        assertTrue(priority.allows(current, tags), "pending result checks must not block native work")
    }

    @Test fun `higher priority submitted and scheduled jobs both hold native priority while scaling across free cores`() {
        val low = job("low")
        fun prepareTwo(id: Long) {
            val spec = store.job(id)!!.experiment
            val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
            val problems = listOf(Problem("s", "p1"), Problem("s", "p2"))
            store.plan(id, arms, problems, Experiments.cases(2, arms.size, spec.seeds), listOf("true" to 5L, "true" to 5L))
            store.setup(id, "a".repeat(40))
        }
        fun startNativeSolve(id: Long, sessionId: String) {
            val budget = ResourceBudget(1500, 1024)
            val payload = NomadBatchJob("fixture", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8), budget,
                listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
            store.execution.createSession(sessionId, id, ExecutionClass.SOLVE, "release", budget, ExecutionStore.token(), payload)
        }
        val submitted = job("high-submitted", 10)
        prepareTwo(submitted)
        startNativeSolve(submitted, "sub-1")
        assertFalse(priority.allows(low, tags), "submitted job with unclaimed cases can still add more native sessions")

        store.finish(submitted, Status.DONE)
        val sweep = job("klause-sweep@abc", 10, host = Experiments.LAB_HOST)
        prepareTwo(sweep)
        startNativeSolve(sweep, "sweep-1")
        assertFalse(priority.allows(low, tags), "scheduled sweep with unclaimed cases also scales across free native cores")
    }

    @Test fun `submitted job releases native priority once parallel session or CPU admission limits prevent another session`() {
        val low = job("low")
        val high = job("high-capped", 10)
        val spec = store.job(high)!!.experiment
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        val problems = listOf(Problem("s", "p1"), Problem("s", "p2"), Problem("s", "p3"))
        store.plan(high, arms, problems, Experiments.cases(3, arms.size, spec.seeds), List(3) { "true" to 5L })
        store.setup(high, "a".repeat(40))
        val budget = ResourceBudget(1500, 1024, 1)
        val payload = NomadBatchJob("fixture", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8), budget,
            listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
        store.execution.createSession("high-1", high, ExecutionClass.SOLVE, "release", budget, ExecutionStore.token(), payload)

        assertFalse(NativePriority(store, nativeMaxParallel = 2, maxVcpusPerJob = 16, maxSessionsPerJob = 4).allows(low, tags),
            "still room for another native session under all limits")
        assertTrue(NativePriority(store, nativeMaxParallel = 1, maxVcpusPerJob = 16, maxSessionsPerJob = 4).allows(low, tags),
            "LAB_MAX_PARALLEL reached")
        assertTrue(NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 16, perHostParallel = 1, maxSessionsPerJob = 4).allows(low, tags),
            "perHostParallel reached")
        assertTrue(NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 16, maxSessionsPerJob = 1).allows(low, tags),
            "maxSessionsPerJob reached")
        assertTrue(NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 2, maxSessionsPerJob = 4).allows(low, tags),
            "remaining maxVcpusPerJob budget (500 mCPU) cannot fit another 1.5-vCPU session")
    }

    @Test fun `submitted simultaneous-arms job releases native priority when remaining CPU cannot fit a whole row`() {
        val low = job("low")
        val spec = ExperimentSpec("sim-pair", problems = listOf(mapOf("suite" to "s")),
            simultaneousArms = true, configs = listOf(mapOf("label" to "a"), mapOf("label" to "b")))
        val high = store.create("sim-pair", "main", emptyList(), priority = 10, experiment = spec)
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        val problems = listOf(Problem("s", "p1"), Problem("s", "p2"), Problem("s", "p3"))
        val cases = Experiments.cases(3, arms.size, spec.seeds)
        store.plan(high, arms, problems, cases, List(cases.size) { "true" to 5L })
        store.setup(high, "a".repeat(40))
        val budget = ResourceBudget(2000, 2048, 2)
        val payload = NomadBatchJob("fixture", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8), budget,
            listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
        store.execution.createSession("sim-1", high, ExecutionClass.SOLVE, "release", budget, ExecutionStore.token(), payload)
        val priority = NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 5, maxSessionsPerJob = 4)
        assertFalse(priority.allows(low, tags), "3 vCPUs remain under maxVcpusPerJob=5, enough for another 2-vCPU two-arm session")

        store.execution.createSession("sim-2", high, ExecutionClass.SOLVE, "release", budget, ExecutionStore.token(), payload)
        assertTrue(priority.allows(low, tags), "only 1 vCPU remains under maxVcpusPerJob=5, too small for a complete two-arm row")
    }

    @Test fun `submitted bench job uses accepted plan case CPUs when checking remaining native CPU headroom`() {
        val low = job("low")
        val spec = ExperimentSpec("planned-4cpu", bench = BenchSpec("bench.json"))
        val high = store.create("planned-4cpu", "main", emptyList(), priority = 10, experiment = spec)
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        val planCase1 = com.eignex.lab.bench.BenchCase("c1", resources = com.eignex.lab.bench.BenchResources(4, 1024, 60))
        val planCase2 = com.eignex.lab.bench.BenchCase("c2", resources = com.eignex.lab.bench.BenchResources(4, 1024, 60))
        val plan = com.eignex.lab.bench.BenchPlan(listOf(planCase1, planCase2))
        val prepBudget = ResourceBudget(3000, 6144, 1)
        val prepPayload = NomadBatchJob("prep", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8), prepBudget,
            listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
        val prepToken = ExecutionStore.token()
        store.execution.createSession("prep-1", high, ExecutionClass.PREPARE, "release", prepBudget, prepToken, prepPayload)
        store.execution.bind("prep-1", prepToken, "alloc-prep", "native", "release")
        val claim = store.execution.claim("prep-1", prepToken, "alloc-prep")!!
        val selected = listOf(plan.cases.map(BenchRuns::problem))
        store.execution.phase(claim.owner, "preparing")
        store.execution.phase(claim.owner, "uploading")
        store.execution.commit(claim.owner, IterationResult(emptyList(),
            preparation = PreparationResult(selected, emptyList(), benchPlan = plan,
                benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
                armPlans = arms.associate { it.arm.label to plan })))
        store.execution.loseSession("prep-1", "done")
        store.plan(high, arms, selected.single(), Experiments.cases(2, arms.size, spec.seeds), List(2) { "true" to 5L })
        store.setup(high, "a".repeat(40))
        val solveBudget = ResourceBudget(4000, 2048, 1)
        val solvePayload = NomadBatchJob("solve", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8), solveBudget,
            listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
        store.execution.createSession("solve-1", high, ExecutionClass.SOLVE, "release", solveBudget, ExecutionStore.token(), solvePayload)

        val priority = NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 6, maxSessionsPerJob = 4)
        assertTrue(priority.allows(low, tags), "only 2 vCPUs remain under maxVcpusPerJob=6, below the accepted plan's 4-CPU case requirement")
    }

    @Test fun `submitted job releases native priority when another minimum session does not fit native CPU or memory capacity`() {
        val low = job("low")
        val spec = ExperimentSpec("three-cpu", problems = listOf(mapOf("suite" to "s")), base = mapOf("processors" to "3"),
            host = Experiments.LAB_HOST)
        val high = store.create("three-cpu", "main", emptyList(), priority = 10, experiment = spec)
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        val problems = listOf(Problem("s", "p1"), Problem("s", "p2"), Problem("s", "p3"))
        store.plan(high, arms, problems, Experiments.cases(3, arms.size, spec.seeds), List(3) { "true" to 5L })
        store.setup(high, "a".repeat(40))
        val budget = ResourceBudget(3000, 4608, 1)
        val payload = NomadBatchJob("fixture", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8), budget,
            listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
        store.execution.createSession("three-1", high, ExecutionClass.SOLVE, "release", budget, ExecutionStore.token(), payload)
        val cpuBounded = NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 16, maxSessionsPerJob = 8,
            nativeSolveCpuCapacity = 8000L, nativeMemoryCapacityMiB = 16384L, defaultCaseMemoryMiB = 4096, defaultSessionMemoryMiB = 512)
        assertFalse(cpuBounded.allows(low, tags), "5 cores remain on the 8-core native worker, enough for a second 3-CPU session")

        store.execution.createSession("three-2", high, ExecutionClass.SOLVE, "release", budget, ExecutionStore.token(), payload)
        assertTrue(cpuBounded.allows(low, tags), "only 2 cores remain on the 8-core native worker, so a third 3-CPU session cannot fit")

        val memBounded = NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 16, maxSessionsPerJob = 8,
            nativeSolveCpuCapacity = 16000L, nativeMemoryCapacityMiB = 12000L, defaultCaseMemoryMiB = 4096, defaultSessionMemoryMiB = 512)
        assertTrue(memBounded.allows(low, tags), "remaining native memory cannot fit another 4608 MiB session")
    }

    @Test fun `submitted job with source-only Mac bundle includes build memory floor before blocking native backfill`() {
        val low = job("low")
        val spec = ExperimentSpec("source-mac", bench = BenchSpec("bench.json"))
        val high = store.create("source-mac", "main", emptyList(), priority = 10, experiment = spec)
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        val nativeTarget = NomadQueueTarget(
            NomadBatchJob("native", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8),
                ResourceBudget(8000, 16384, 6), listOf("/release/bin/eignex-lab", "worker")),
            setOf("arch:arm64"))
        val cloudTarget = NomadQueueTarget(
            NomadBatchJob("cloud", NomadPlatform.LINUX, "cloud", NomadCpuCapacity(28000, 8),
                ResourceBudget(8000, 16384, 6), listOf("worker"), image = "registry/worker@sha256:" + "d".repeat(64)),
            setOf("arch:x86_64"))
        val policy = NomadQueueSettings("release", "http://127.0.0.1:8091", listOf(nativeTarget, cloudTarget),
            preparationBudget = ResourceBudget(3000, 6144), caseMemoryMiB = 1024, sessionMemoryMiB = 512)
        val sha = "a".repeat(40)
        val files = listOf(InputFile("fixture", "3".repeat(64), 1))
        val macSource = WorkerBundle("1".repeat(64), files, Repositories.DEFAULT, sha, "mac", "arm64", "jdk25",
            build = WorkerBuild(benchManifest = "bench.json"))
        val linuxBuilt = WorkerBundle("2".repeat(64), files, Repositories.DEFAULT, sha, "linux", "amd64", "jdk25", build = null)
        val manifest = WorkManifest("prep-cloud", "release", spec, arms, emptyList(), listOf(macSource, linuxBuilt),
            ResourceBudget(3000, 6144), preparationTimeoutSec = 600)
        val prepPayload = cloudTarget.template.copy(id = "prep-cloud", budget = ResourceBudget(3000, 6144)).render().toString()
        val prepToken = ExecutionStore.token()
        store.execution.createSession("prep-cloud", high, ExecutionClass.PREPARE, "release", ResourceBudget(3000, 6144),
            prepToken, prepPayload, manifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), manifest))
        store.execution.bind("prep-cloud", prepToken, "alloc-cloud", "cloud-node", "release")
        val claim = store.execution.claim("prep-cloud", prepToken, "alloc-cloud")!!
        val plan = com.eignex.lab.bench.BenchPlan(List(3) {
            com.eignex.lab.bench.BenchCase("c$it", resources = com.eignex.lab.bench.BenchResources(1, 1024, 60))
        })
        val selected = listOf(plan.cases.map(BenchRuns::problem))
        store.execution.phase(claim.owner, "preparing")
        store.execution.phase(claim.owner, "uploading")
        store.execution.commit(claim.owner, IterationResult(emptyList(),
            preparation = PreparationResult(selected, listOf(linuxBuilt), benchPlan = plan,
                benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
                armPlans = arms.associate { it.arm.label to plan })))
        store.execution.loseSession("prep-cloud", "done")
        store.plan(high, arms, selected.single(), Experiments.cases(3, arms.size, spec.seeds), List(3) { "true" to 5L })
        store.setup(high, sha)

        val solveBudget = ResourceBudget(1500, 6144, 1)
        val solvePayload = nativeTarget.template.copy(id = "solve", budget = solveBudget,
            nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
        store.execution.createSession("mac-1", high, ExecutionClass.SOLVE, "release", solveBudget, ExecutionStore.token(), solvePayload)
        val priority = NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 16, maxSessionsPerJob = 8,
            nativeSolveCpuCapacity = 8000L, nativeMemoryCapacityMiB = 16384L, queueSettings = policy)
        assertFalse(priority.allows(low, tags), "10240 MiB remain, enough for a second 6144 MiB source-building session")

        store.execution.createSession("mac-2", high, ExecutionClass.SOLVE, "release", solveBudget, ExecutionStore.token(), solvePayload)
        assertTrue(priority.allows(low, tags), "only 4096 MiB remain, below the 6144 MiB source-build floor for another native session")
    }

    @Test fun `submitted job accounts for higher-ranked native reservations and headroom before blocking backfill`() {
        val low = job("low")
        val sweepSpec = ExperimentSpec("klause-sweep@abc", problems = listOf(mapOf("suite" to "s")), base = mapOf("processors" to "3"), host = Experiments.LAB_HOST)
        val sweep = store.create("klause-sweep@abc", "main", emptyList(), priority = 100, experiment = sweepSpec)
        val midSpec = ExperimentSpec("mid-3cpu", problems = listOf(mapOf("suite" to "s")), base = mapOf("processors" to "3"),
            host = Experiments.LAB_HOST)
        val mid = store.create("mid-3cpu", "main", emptyList(), priority = 10, experiment = midSpec)
        fun planCases(id: Long, spec: ExperimentSpec, count: Int = 3) {
            val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
            val problems = List(count) { Problem("s", "p${it + 1}") }
            store.plan(id, arms, problems, Experiments.cases(count, arms.size, spec.seeds), List(count) { "true" to 5L })
            store.setup(id, "a".repeat(40))
        }
        planCases(sweep, sweepSpec, count = 1)
        planCases(mid, midSpec)
        val threeCpu = ResourceBudget(3000, 4608, 1)
        val payload = NomadBatchJob("fixture", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8), threeCpu,
            listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
        val sweepToken = ExecutionStore.token()
        store.execution.createSession("sweep-1", sweep, ExecutionClass.SOLVE, "release", threeCpu, sweepToken, payload)
        store.execution.bind("sweep-1", sweepToken, "alloc-sweep", "native", "release")
        store.execution.claim("sweep-1", sweepToken, "alloc-sweep")
        store.execution.createSession("mid-1", mid, ExecutionClass.SOLVE, "release", threeCpu, ExecutionStore.token(), payload)

        // Sweep (3 cores) + mid (3 cores) leave only 2 cores on an 8-core Mac, so mid cannot add another 3-CPU session.
        val noHeadroom = NativePriority(store, headroomCores = 0, nativeMaxParallel = 6, maxVcpusPerJob = 16, maxSessionsPerJob = 8,
            nativeSolveCpuCapacity = 8000L, nativeMemoryCapacityMiB = 16384L, defaultCaseMemoryMiB = 4096, defaultSessionMemoryMiB = 512)
        assertTrue(noHeadroom.allows(low, tags), "sweep and mid together leave only 2 cores, so mid cannot fit another 3-CPU session")

        // On a 10-core Mac with 2 cores of sweep headroom, 10 - 2 - 6 = 2 cores remain, still too small for mid's 3-CPU session.
        val withHeadroom = NativePriority(store, headroomCores = 2, nativeMaxParallel = 6, maxVcpusPerJob = 16, maxSessionsPerJob = 8,
            nativeSolveCpuCapacity = 10000L, nativeMemoryCapacityMiB = 16384L, defaultCaseMemoryMiB = 4096, defaultSessionMemoryMiB = 512)
        assertTrue(withHeadroom.allows(low, tags), "headroom above mid leaves only 2 cores for mid, so low may backfill")

        // Without headroom on a 10-core Mac, 4 cores remain, so mid can still add a second 3-CPU session.
        val roomy = NativePriority(store, headroomCores = 0, nativeMaxParallel = 6, maxVcpusPerJob = 16, maxSessionsPerJob = 8,
            nativeSolveCpuCapacity = 10000L, nativeMemoryCapacityMiB = 16384L, defaultCaseMemoryMiB = 4096, defaultSessionMemoryMiB = 512)
        assertFalse(roomy.allows(low, tags), "4 cores remain on a 10-core Mac, so mid can still take another 3-CPU session")
    }

    @Test fun `unplaceable 4-CPU scheduled run does not deadlock backfill beside a running peer local-only job`() {
        val autoWaiter = job("auto-waiter", value = 1, host = Experiments.AUTO_HOST)
        val btSpec = ExperimentSpec("klause-regression-bt@abc", problems = listOf(mapOf("suite" to "s")), host = Experiments.LAB_HOST)
        val bt = store.create("klause-regression-bt@abc", "main", emptyList(), priority = 1, experiment = btSpec)
        val parSpec = ExperimentSpec("klause-regression-parallel@abc", bench = BenchSpec("bench.json"), host = Experiments.LAB_HOST)
        val par = store.create("klause-regression-parallel@abc", "main", emptyList(), priority = 1, experiment = parSpec)
        val sha = "a".repeat(40)
        val btArms = Experiments.arms(btSpec).map { PlannedArm(it, sha) }
        store.plan(bt, btArms, listOf(Problem("s", "p1")), Experiments.cases(1, btArms.size, btSpec.seeds), listOf("true" to 5L))
        store.setup(bt, sha)
        val parArms = Experiments.arms(parSpec).map { PlannedArm(it, sha) }
        val parPlan = com.eignex.lab.bench.BenchPlan(listOf(
            com.eignex.lab.bench.BenchCase("c1", resources = com.eignex.lab.bench.BenchResources(4, 3072, 60, setOf("platform:mac", "arch:arm64"))),
        ))
        val prepBudget = ResourceBudget(3000, 6144, 1)
        val macBuilt = WorkerBundle("2".repeat(64), listOf(InputFile("fixture", "3".repeat(64), 1)),
            Repositories.DEFAULT, sha, "mac", "arm64", "jdk25", build = null)
        val parManifest = WorkManifest("par-prep", "release", parSpec, parArms, emptyList(), listOf(macBuilt),
            prepBudget, preparationTimeoutSec = 600)
        val prepPayload = NomadBatchJob("prep", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 4), prepBudget,
            listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(4000, 16384)).render().toString()
        val prepToken = ExecutionStore.token()
        store.execution.createSession("par-prep", par, ExecutionClass.PREPARE, "release", prepBudget, prepToken, prepPayload,
            manifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), parManifest))
        store.execution.bind("par-prep", prepToken, "alloc-prep", "native", "release")
        val claim = store.execution.claim("par-prep", prepToken, "alloc-prep")!!
        val selected = listOf(parPlan.cases.map(BenchRuns::problem))
        store.execution.phase(claim.owner, "preparing")
        store.execution.phase(claim.owner, "uploading")
        store.execution.commit(claim.owner, IterationResult(emptyList(),
            preparation = PreparationResult(selected, listOf(macBuilt), benchPlan = parPlan,
                benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
                armPlans = parArms.associate { it.arm.label to parPlan })))
        store.execution.loseSession("par-prep", "done")
        store.plan(par, parArms, selected.single(), Experiments.cases(1, parArms.size, parSpec.seeds), listOf("true" to 5L))
        store.setup(par, sha)

        val btBudget = ResourceBudget(1500, 3584, 1)
        val btPayload = NomadBatchJob("bt", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 4), btBudget,
            listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(4000, 16384)).render().toString()
        val btToken = ExecutionStore.token()
        store.execution.createSession("bt-solve", bt, ExecutionClass.SOLVE, "release", btBudget, btToken, btPayload)
        store.execution.bind("bt-solve", btToken, "alloc-bt", "native", "release")
        store.execution.claim("bt-solve", btToken, "alloc-bt")

        val nativeTarget = NomadQueueTarget(
            NomadBatchJob("native", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 4),
                ResourceBudget(4000, 16384, 4), listOf("/release/bin/eignex-lab", "worker")),
            setOf("arch:arm64"))
        val policy = NomadQueueSettings("release", "http://127.0.0.1:8091", listOf(nativeTarget),
            preparationBudget = ResourceBudget(3000, 6144), caseMemoryMiB = 3072, sessionMemoryMiB = 512)
        val withPolicy = NativePriority(store, nativeMaxParallel = 4, maxVcpusPerJob = 16, maxSessionsPerJob = 8,
            nativeSolveCpuCapacity = 4000L, nativeMemoryCapacityMiB = 16384L, queueSettings = policy)
        val withoutPolicy = NativePriority(store, nativeMaxParallel = 4, maxVcpusPerJob = 16, maxSessionsPerJob = 8,
            nativeSolveCpuCapacity = 4000L, nativeMemoryCapacityMiB = 16384L, defaultCaseMemoryMiB = 3072, defaultSessionMemoryMiB = 512)

        // While bt holds 1.5 cores on the 4-core Mac, peer par (4-CPU cases) cannot fit in the 2.5 free cores and must
        // not block auto-waiter from backfilling them.
        assertTrue(withPolicy.allows(autoWaiter, tags), "unplaceable 4-CPU scheduled run must release idle 2.5 cores for backfill")
        assertTrue(withoutPolicy.allows(autoWaiter, tags), "fallback path must also release idle 2.5 cores for backfill")

        // Once peer bt finishes, all 4 cores are free and par immediately reclaims priority over auto-waiter.
        store.execution.loseSession("bt-solve", "done")
        store.finish(bt, Status.DONE)
        assertFalse(withPolicy.allows(autoWaiter, tags), "once peer bt finishes, 4-CPU par fits and preempts auto-waiter")
        assertFalse(withoutPolicy.allows(autoWaiter, tags), "fallback path also lets par reclaim priority once 4 cores are free")
    }

    @Test fun `higher-priority job whose planned cases require linux does not block native Mac work`() {
        val low = job("low", value = 0, host = Experiments.LAB_HOST)
        val highSpec = ExperimentSpec("linux-prepared", bench = BenchSpec("bench.json"), host = Experiments.AUTO_HOST)
        val high = store.create("linux-prepared", "main", emptyList(), priority = 10, experiment = highSpec)
        val sha = "a".repeat(40)
        val arms = Experiments.arms(highSpec).map { PlannedArm(it, sha) }
        val plan = com.eignex.lab.bench.BenchPlan(listOf(
            com.eignex.lab.bench.BenchCase("c1", resources = com.eignex.lab.bench.BenchResources(1, 1024, 60, setOf("platform:linux", "arch:arm64"))),
        ))
        val prepBudget = ResourceBudget(3000, 6144, 1)
        val prepPayload = NomadBatchJob("prep", NomadPlatform.LINUX, "cloud", NomadCpuCapacity(28000, 8), prepBudget,
            listOf("worker"), image = "registry/worker@sha256:" + "d".repeat(64)).render().toString()
        val prepToken = ExecutionStore.token()
        store.execution.createSession("linux-prep", high, ExecutionClass.PREPARE, "release", prepBudget, prepToken, prepPayload)
        store.execution.bind("linux-prep", prepToken, "alloc-prep", "cloud-node", "release")
        val claim = store.execution.claim("linux-prep", prepToken, "alloc-prep")!!
        val selected = listOf(plan.cases.map(BenchRuns::problem))
        store.execution.phase(claim.owner, "preparing")
        store.execution.phase(claim.owner, "uploading")
        store.execution.commit(claim.owner, IterationResult(emptyList(),
            preparation = PreparationResult(selected, emptyList(), benchPlan = plan,
                benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
                armPlans = arms.associate { it.arm.label to plan })))
        store.execution.loseSession("linux-prep", "done")
        store.plan(high, arms, selected.single(), Experiments.cases(1, arms.size, highSpec.seeds), listOf("true" to 5L))
        store.setup(high, sha)

        assertTrue(priority.allows(low, tags), "a job whose planned cases require platform:linux cannot run on Mac")
    }

    @Test fun `higher-priority Mac-pinned job still preempts lower Mac work when localNodeTags omits platform mac`() {
        val low = job("low-ref", value = 1, host = Experiments.LAB_HOST)
        val highSpec = ExperimentSpec("klause-sweep@abc", bench = BenchSpec("bench.json"), host = Experiments.LAB_HOST)
        val high = store.create("klause-sweep@abc", "main", emptyList(), priority = 100, experiment = highSpec)
        val sha = "a".repeat(40)
        val arms = Experiments.arms(highSpec).map { PlannedArm(it, sha) }
        val plan = com.eignex.lab.bench.BenchPlan(listOf(
            com.eignex.lab.bench.BenchCase("c1", resources = com.eignex.lab.bench.BenchResources(1, 1024, 60, setOf("platform:mac", "arch:arm64"))),
        ))
        val prepBudget = ResourceBudget(3000, 6144, 1)
        val prepPayload = NomadBatchJob("prep", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 4), prepBudget,
            listOf("/release/bin/eignex-lab", "worker")).render().toString()
        val prepToken = ExecutionStore.token()
        store.execution.createSession("mac-prep", high, ExecutionClass.PREPARE, "release", prepBudget, prepToken, prepPayload)
        store.execution.bind("mac-prep", prepToken, "alloc-prep", "native", "release")
        val claim = store.execution.claim("mac-prep", prepToken, "alloc-prep")!!
        val selected = listOf(plan.cases.map(BenchRuns::problem))
        store.execution.phase(claim.owner, "preparing")
        store.execution.phase(claim.owner, "uploading")
        store.execution.commit(claim.owner, IterationResult(emptyList(),
            preparation = PreparationResult(selected, emptyList(), benchPlan = plan,
                benchDescriptor = com.eignex.lab.bench.BenchDescriptor("b", "b"),
                armPlans = arms.associate { it.arm.label to plan })))
        store.execution.loseSession("mac-prep", "done")
        store.plan(high, arms, selected.single(), Experiments.cases(1, arms.size, highSpec.seeds), listOf("true" to 5L))
        store.setup(high, sha)

        // Matches Config.localNodeTags in production (arch:arm64 + local, without platform:mac).
        val observedLocalTags = setOf("local", "arch:arm64", "cpu:apple-m4")
        assertFalse(priority.allows(low, observedLocalTags),
            "higher-priority Mac-pinned job must preempt lower-priority Mac work even when localNodeTags omits platform:mac")
    }
}
