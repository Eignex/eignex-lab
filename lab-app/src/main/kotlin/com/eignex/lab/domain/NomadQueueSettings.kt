package com.eignex.lab.domain

import com.eignex.lab.util.*

import kotlinx.serialization.Serializable
import com.eignex.lab.domain.NomadBatchJob
import com.eignex.lab.domain.NomadPlatform

private const val SINGLE_CPU_CLOUD_OVERHEAD_MILLIS = 250
internal const val NATIVE_LINK_MEMORY_MIB = 8192
/** Hard-quota Linux Gradle builds (Kotlin in-process compiler plus child JVMs like AOT cache assembly) OOM in 4 GiB. */
internal const val CLOUD_SOURCE_BUILD_MEMORY_MIB = 6144

/** Whether [task] invokes Kotlin/Native LLVM linking, which exceeds 4 GiB alongside Gradle. */
internal fun isNativeLinkTask(task: String): Boolean {
    val name = task.substringAfterLast(':')
    if (!name.startsWith("link") || name.length <= 4 || !name[4].isUpperCase()) return false
    return name.contains("Executable") || name.contains("Shared") || name.contains("Static") ||
        name.contains("Framework") || name.contains("Linux") || name.contains("Macos") || name.contains("Mingw")
}

@Serializable
data class NomadQueueTarget(val template: NomadBatchJob, val tags: Set<String>, val market: CapacityMarket = CapacityMarket.SPOT) {
    init {
        require(tags.count { it.startsWith("arch:") } == 1)
        require(tags.none { it in setOf("local", "cloud", "spot", "on-demand") })
        NodeTags.validate(NodeSelector(require = tags))
    }
    /** Whether its workers are the local machine's native worker, which the lab reserves for itself ([CpuEnforcement]). */
    val native get() = template.platform == NomadPlatform.MAC
    val os get() = if (native) "mac" else "linux"
    val arch get() = when (tags.single { it.startsWith("arch:") }) {
        "arch:arm64" -> "arm64"
        "arch:x86_64" -> "amd64"
        else -> error("worker architecture must be arm64 or x86_64")
    }
    val capabilities get() = tags + "platform:$os" + if (native) setOf("local") else setOf("cloud", market.tag)
}

/** Provider-neutral, pinned workers and bounded per-allocation budgets; no provider credentials. */
@Serializable
data class NomadQueueSettings(
    val release: String, val workerApi: String, val targets: List<NomadQueueTarget>,
    val preparationBudget: ResourceBudget = ResourceBudget(2000, 4096), val preparationTimeoutSec: Long = 3600,
    val caseMemoryMiB: Int = 4096, val sessionMemoryMiB: Int = 512, val maxSessionsPerJob: Int = 64,
    /** Infrastructure policy, independent of frozen experiment inputs and per-worker parallelism. [maxVcpusPerJob] caps
     *  the vCPUs of all of a job's solve sessions together, while the job's own vCPUs are the width of each one
     *  ([solveBudget]); a job's preparation, one session, gets no more than it. [preparationBudget] is the least a
     *  preparation gets; one grows with its job's vCPUs ([preparationBudget]) and, in the cloud, into what a running
     *  node leaves idle ([idlePreparationBudget]). */
    val maxVcpusPerJob: Int = 16, val perHostParallel: Int? = null, val maxConcurrentBuildsPerNode: Int = 2,
    /** How long a job the local machine could run waits for it before a cloud node is started for its work. A cloud
     *  node that already has room takes it at once; 0 starts cloud nodes as soon as the local machine is full. */
    val localFirstMs: Long = 600_000,
    /** Cores lower-ranked work leaves unreserved on the native worker while a schedule's run ranked above it holds a
     *  session there and lets it backfill ([com.eignex.lab.capacity.NativePriority]): the run's timed cases keep spare
     *  CPU and memory bandwidth. 0 lets backfill fill the cores solves may hold ([Config.cores]), which on a Mac
     *  already leave the efficiency cores free. */
    val nativeHeadroomCores: Int = 0,
    /** [nativeHeadroomCores] beside a confirmation, which decides whether a regression is real, so it may keep more. */
    val confirmationHeadroomCores: Int = 0,
    /** Explicitly approved infrastructure releases this worker can replace, preserving consumer inputs. */
    val workerReplaces: Set<String> = emptySet(),
    /** Enable only after every pinned target supports worker protocol 7. Frozen older recipes keep their format. */
    val packedSourceSnapshots: Boolean = false,
    /**
     * Offer cloud bench preparations the accepted archive of an identical build, and let a preparation wait a bounded
     * time for an identical build another job is preparing. Enable only after every pinned cloud target supports worker
     * protocol 9.
     */
    val reuseAcceptedBuilds: Boolean = false,
    /** Enable only after every pinned target supports worker protocol 10: prepare manifests then carry bench selection
     *  source identities read from the commit at admission ([com.eignex.lab.domain.WorkManifest.selectionSources]). */
    val committedSelectionKeys: Boolean = false,
) {
    init {
        require(release.isNotBlank() && targets.isNotEmpty() && targets.map { it.template.nodeClass }.distinct().size == targets.size)
        require(preparationTimeoutSec in 1..7200 && preparationBudget.parallel == 1)
        require(maxVcpusPerJob in 1..1024 && (perHostParallel == null || perHostParallel > 0) && maxConcurrentBuildsPerNode in 1..64)
        require(localFirstMs >= 0)
        require(nativeHeadroomCores in 0..1024 && confirmationHeadroomCores in 0..1024)
        require(caseMemoryMiB >= 512 && sessionMemoryMiB >= 256 && maxSessionsPerJob in 1..1024)
        val api = java.net.URI.create(workerApi)
        require(api.scheme in setOf("https", "http") && api.userInfo == null && api.rawQuery == null)
        targets.forEach { it.arch }
        require(targets.groupBy { it.os to it.arch }.values.all { group -> group.map { it.template.image }.distinct().size == 1 }) {
            "workers sharing prepared binaries must use the same pinned image for each platform"
        }
    }
    /**
     * These settings with [cpu], the local machine's detected CPU, on its native targets, whose worker runs on the machine
     * that probed it: a native target that declares no `cpu:` tag gets the detected family's ([CpuCapabilities.family]),
     * and one that declares another family is refused. Without a detected family the declarations stand. Cloud targets
     * keep their declared tags, which their pool's hosts are checked against when they boot.
     */
    fun withLocalCpu(cpu: CpuCapabilities): NomadQueueSettings {
        val family = cpu.family?.takeIf { cpu.detected } ?: return this
        return copy(targets = targets.map { target ->
            if (!target.native) return@map target
            val declared = NodeTags.family(target.tags)
            require(declared == null || declared == family) {
                "native queue target ${target.template.nodeClass} declares ${NodeTags.CPU}$declared, but this machine's CPU is ${NodeTags.CPU}$family"
            }
            target.copy(tags = target.tags + (NodeTags.CPU + family))
        })
    }

    fun matching(spec: ExperimentSpec, origin: JobOrigin, cloudSchedule: Boolean = false,
                 selector: NodeSelector? = spec.nodeTags): List<NomadQueueTarget> = targets.filter { target ->
        NodeTags.matches(selector, target.capabilities) &&
            (target.native || Placement.localOnlyReason(spec, origin, cloudSchedule) == null &&
                target.market == NodeTags.market(spec.nodeTags))
    }

    /** [matching] for a job known only by its [name] ([JobOrigin.of]). */
    fun matching(spec: ExperimentSpec, name: String, cloudSchedule: Boolean = false): List<NomadQueueTarget> =
        matching(spec, JobOrigin.of(name), cloudSchedule)
    /**
     * What a solve session of [job] reserves on [target]: the job's vCPUs (at least its largest case's CPUs) plus
     * fractional worker overhead for a one-CPU cloud job, within both CPU ceilings. It runs [Experiments.caseConcurrency] cases,
     * at most [maxCases] and as many as the target's memory holds; [cpuCeiling] is the local cores for the native worker.
     * [memoryCeiling] can fit a new native session into unreserved memory without reducing any case's requirements.
     * [minMemoryMiB] raises the session's memory floor (for example when it must run a source build, [solveBuildMemoryMiB])
     * independently of how many solve slots remain. A session claims whole paired rows until they fill those case slots
     * ([ExecutionStore.claim]); null when fewer than [minCases] cases fit (a whole row, for [ExperimentSpec.simultaneousArms])
     * or [minMemoryMiB] does not fit within the target and [memoryCeiling].
     */
    fun solveBudget(target: NomadQueueTarget, job: Job, plan: com.eignex.lab.bench.BenchPlan? = null, maxCases: Int = Int.MAX_VALUE,
                    cpuCeiling: Int = Int.MAX_VALUE, memoryCeiling: Int = Int.MAX_VALUE, minCases: Int = 1,
                    minMemoryMiB: Int = 0): ResourceBudget? {
        val resources = plan?.let(BenchCases::resources)
        val caseCpus = resources?.cpus ?: Experiments.caseCpus(job.experiment)
        return solveBudget(target, job.sessionVcpus, resources, caseCpus, maxCases, cpuCeiling, memoryCeiling, minCases, minMemoryMiB)
    }

    internal fun solveBudget(target: NomadQueueTarget, jobVcpus: Int, resources: com.eignex.lab.bench.BenchResources?,
                             caseCpus: Int, maxCases: Int, cpuCeiling: Int,
                             memoryCeiling: Int = Int.MAX_VALUE, minCases: Int = 1,
                             minMemoryMiB: Int = 0): ResourceBudget? {
        val memory = resources?.memoryMiB?.let(Math::toIntExact) ?: caseMemoryMiB
        if (resources != null && !NodeTags.matches(NodeSelector(require = resources.requiredTags), target.capabilities)) return null
        val maximum = target.template.budget
        val availableMemory = minOf(maximum.memoryMiB, memoryCeiling)
        if (minMemoryMiB > availableMemory) return null
        val availableCpu = minOf(maximum.cpuMillis, cpuCeiling)
        val vcpus = maxOf(jobVcpus, caseCpus).coerceAtMost(availableCpu / 1000)
        if (vcpus < caseCpus) return null
        val concurrency = Experiments.caseConcurrency(vcpus, caseCpus)
        val cases = minOf(concurrency, maxCases, (availableMemory - sessionMemoryMiB) / memory)
        if (cases < maxOf(1, minCases)) return null
        // Memory may hold fewer cases than the vCPUs would run: then reserve only their CPUs and the worker's one.
        val cpus = if (cases == concurrency) vcpus else minOf(vcpus, Math.addExact(Math.multiplyExact(cases, caseCpus), 1))
        // A single-threaded cloud solve otherwise shares its entire hard quota with the worker JVM.
        // Keep one-CPU targets and the last whole CPU under the job cap usable.
        val cpuMillis = if (!target.native && jobVcpus == 1 && caseCpus == 1)
            minOf(1000 + SINGLE_CPU_CLOUD_OVERHEAD_MILLIS, availableCpu)
        else Math.multiplyExact(cpus, 1000)
        return ResourceBudget(cpuMillis, maxOf(sessionMemoryMiB + cases * memory, minMemoryMiB), cases)
    }

    /**
     * Minimum memory a preparation session needs for [bundles]: at least [preparationBudget]'s memory, and at least
     * [NATIVE_LINK_MEMORY_MIB] when any bundle runs a Kotlin/Native link task, whose LLVM linker exceeds 4 GiB
     * alongside Gradle.
     */
    fun preparationMemoryFloorMiB(bundles: List<WorkerBundle>): Int =
        if (bundles.any { it.build?.tasks.orEmpty().any(::isNativeLinkTask) })
            maxOf(preparationBudget.memoryMiB, NATIVE_LINK_MEMORY_MIB)
        else preparationBudget.memoryMiB

    /**
     * Hard-quota cloud Gradle builds (Kotlin in-process compilation plus child JVMs) need more headroom than 4 GiB;
     * raise the floor to [CLOUD_SOURCE_BUILD_MEMORY_MIB] whenever [target] fits it.
     */
    internal fun cloudBuildMemoryFloorMiB(target: NomadQueueTarget, bundles: List<WorkerBundle>): Int =
        if (!target.native && target.template.budget.memoryMiB >= CLOUD_SOURCE_BUILD_MEMORY_MIB &&
            bundles.any { it.build != null && (it.build.tasks.isNotEmpty() || it.build.benchManifest != null) })
            CLOUD_SOURCE_BUILD_MEMORY_MIB
        else 0

    /**
     * Compatible preparation targets that satisfy [minMemoryMiB] and, among cloud targets, do not narrow below the
     * largest attainable preparation memory and CPU budget for [job]. Empty when no compatible target meets
     * [minMemoryMiB].
     */
    fun sizedPreparationTargets(job: Job, compatible: List<NomadQueueTarget>, minMemoryMiB: Int,
                                bundles: List<WorkerBundle> = emptyList()): List<NomadQueueTarget> {
        val memorySized = compatible.filter { it.template.budget.memoryMiB >= minMemoryMiB }
        val cloudCompatible = memorySized.filter { !it.native }
        if (cloudCompatible.size <= 1) return memorySized
        val cloudBudgets = cloudCompatible.associateWith { target ->
            val floor = maxOf(minMemoryMiB, cloudBuildMemoryFloorMiB(target, bundles.filter { it.os == target.os && it.arch == target.arch }))
            preparationBudget(target, job, Int.MAX_VALUE, floor)
        }
        val bestMemory = cloudBudgets.values.maxOf { it.memoryMiB }
        val bestCpu = cloudBudgets.values.filter { it.memoryMiB == bestMemory }.maxOf { it.cpuMillis }
        val bestCloud = cloudCompatible.filter {
            val b = cloudBudgets.getValue(it)
            b.memoryMiB >= bestMemory && b.cpuMillis >= bestCpu
        }.toSet()
        return memorySized.filter { it.native || it in bestCloud }
    }

    /**
     * Minimum memory a solve session on [target] needs when [bundles] carry a source build for its platform, sized
     * for that build ([preparationBudget]) independently of how many solve slots remain. 0 when [bundles] already
     * supply prebuilt archives for [target].
     */
    fun solveBuildMemoryMiB(target: NomadQueueTarget, job: Job, bundles: List<WorkerBundle>, cpuCeiling: Int = Int.MAX_VALUE): Int {
        val platform = bundles.filter { it.os == target.os && it.arch == target.arch && it.build != null }
        if (platform.isEmpty()) return 0
        val floor = maxOf(preparationMemoryFloorMiB(platform), cloudBuildMemoryFloorMiB(target, platform))
        return maxOf(floor, preparationBudget(target, job, cpuCeiling, minMemoryMiB = floor).memoryMiB)
    }

    /**
     * What [job]'s preparation reserves on [target]: the job's vCPUs, at least [preparationBudget]'s, with memory scaled
     * from it in proportion (and at least [minMemoryMiB], e.g. [preparationMemoryFloorMiB]); both within the target's
     * ceilings and [cpuCeiling] (the local machine's cores for its native worker), never above [maxVcpusPerJob]. Builds
     * take their heap and Gradle workers from it ([WorkerBuildCache]), so a job that asks for more vCPUs also prepares
     * faster.
     */
    fun preparationBudget(target: NomadQueueTarget, job: Job, cpuCeiling: Int = Int.MAX_VALUE, minMemoryMiB: Int = 0): ResourceBudget {
        val base = preparationBudget
        val maximum = target.template.budget
        val asked = Math.multiplyExact(job.sessionVcpus.coerceAtMost(maxVcpusPerJob), 1000)
        val cpu = minOf(maxOf(base.cpuMillis, asked), maximum.cpuMillis, cpuCeiling)
        val scaled = (base.memoryMiB.toLong() * cpu / base.cpuMillis).coerceIn(1, maximum.memoryMiB.toLong()).toInt()
        val memory = maxOf(scaled, minMemoryMiB).coerceAtMost(maximum.memoryMiB)
        return ResourceBudget(cpu, memory)
    }

    /**
     * [floor], a job's [preparationBudget] on cloud [target], grown into what one running node of it leaves idle. [idle]
     * is each such node's free thousandths of a vCPU and MiB, after work already placed there and work still waiting to
     * be. The grown preparation takes at most that node's share per compiler slot ([slots], the live
     * [maxConcurrentBuildsPerNode]), so another preparation still fits beside it, the target's ceilings and
     * [maxVcpusPerJob], in whole vCPUs with memory in [preparationBudget]'s proportion (never below [floor]'s memory).
     * The build then compiles with that many workers on a node that would otherwise sit idle
     * ([com.eignex.lab.worker.WorkerBuildCache]); [floor] itself when no running node has more to give.
     */
    fun idlePreparationBudget(target: NomadQueueTarget, floor: ResourceBudget, idle: List<Pair<Long, Long>>,
                              slots: Int = maxConcurrentBuildsPerNode): ResourceBudget {
        val base = preparationBudget
        val maximum = target.template.budget
        val share = target.template.cpuCapacity.logicalCpus.toLong() * 1000 / slots
        val ceiling = minOf(share, maximum.cpuMillis.toLong(), maxVcpusPerJob * 1000L)
        val cpu = idle.maxOfOrNull { (cpu, memory) ->
            val cappedMemory = minOf(memory, maximum.memoryMiB.toLong())
            if (cappedMemory < floor.memoryMiB) return@maxOfOrNull 0L
            val byMemory = cappedMemory * base.cpuMillis / base.memoryMiB
            minOf(cpu, ceiling, byMemory) / 1000 * 1000
        } ?: return floor
        if (cpu <= floor.cpuMillis) return floor
        val memory = (base.memoryMiB.toLong() * cpu / base.cpuMillis).coerceIn(floor.memoryMiB.toLong(), maximum.memoryMiB.toLong()).toInt()
        return ResourceBudget(cpu.toInt(), memory)
    }
}
