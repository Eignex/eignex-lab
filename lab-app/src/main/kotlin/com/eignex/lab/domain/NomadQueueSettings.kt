package com.eignex.lab.domain

import com.eignex.lab.util.*

import kotlinx.serialization.Serializable
import com.eignex.lab.domain.NomadBatchJob
import com.eignex.lab.domain.NomadPlatform

internal const val MIN_SOLVE_CPU_MILLIS = 1500
internal const val DEFAULT_MAX_SESSION_VCPUS = 4
private const val MIN_PREPARATION_CPU_MILLIS = 3000
internal const val NATIVE_LINK_MEMORY_MIB = 8192
/** Hard-quota Linux Gradle builds (Kotlin in-process compiler plus child JVMs like AOT cache assembly) thrash or OOM below 8 GiB. */
internal const val CLOUD_SOURCE_BUILD_MEMORY_MIB = 8192

/**
 * CPU reservation in mCPU for a solve session running [cases] concurrent cases of [caseCpus] CPUs each:
 * one single-CPU case reserves [MIN_SOLVE_CPU_MILLIS] (0.5 vCPU worker overhead); one multi-CPU case reserves its
 * own CPUs; multiple concurrent cases reserve `cases × caseCpus + 1` vCPUs so the worker JVM and helpers share one core.
 */
internal fun sessionCpuMillis(cases: Int, caseCpus: Int): Int {
    val count = cases.coerceAtLeast(1)
    val perCase = caseCpus.coerceAtLeast(1)
    return if (count == 1) maxOf(MIN_SOLVE_CPU_MILLIS, Math.multiplyExact(perCase, 1000))
    else Math.multiplyExact(Math.addExact(Math.multiplyExact(count, perCase), 1), 1000)
}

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
    val preparationBudget: ResourceBudget = ResourceBudget(MIN_PREPARATION_CPU_MILLIS, 6144), val preparationTimeoutSec: Long = 3600,
    val caseMemoryMiB: Int = 4096, val sessionMemoryMiB: Int = 512, val maxSessionsPerJob: Int = 64,
    /** Infrastructure policy, independent of frozen experiment inputs and per-worker parallelism. [maxVcpusPerJob] caps
     *  the vCPUs of all of a job's solve sessions together, subject to the minimum for one case and its worker.
     *  [maxSessionVcpus] caps each auto-packed solve session (default 4: 3 single-CPU cases per session, amortizing
     *  worker overhead while leaving room beside 3-vCPU builds on 8-vCPU nodes); wide cases and simultaneous rows
     *  override it upward automatically to fit one row.
     *  Preparation has a separate floor and can grow into idle cloud capacity ([idlePreparationBudget]). */
    val maxVcpusPerJob: Int = 16, val maxSessionVcpus: Int = DEFAULT_MAX_SESSION_VCPUS,
    val perHostParallel: Int? = null, val maxConcurrentBuildsPerNode: Int = 2,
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
        require(maxVcpusPerJob in 1..1024 && maxSessionVcpus in 1..1024 && (perHostParallel == null || perHostParallel > 0) && maxConcurrentBuildsPerNode in 1..64)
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
     * What a solve session of [job] reserves on [target]: the coordinator auto-packs concurrent cases up to
     * [maxSessionVcpus] (or the minimum for one row when [minCases] / [caseCpus] needs more), within [target]'s budget,
     * [cpuCeiling], [memoryCeiling] and [maxCases]. Multi-case sessions reserve `cases × caseCpus + 1` vCPUs; single-case
     * sessions reserve `max(1.5 vCPUs, caseCpus)` so worker overhead stays bounded without wasting a whole core on one
     * case. When [minCases] > 1 (`simultaneousArms`), granted slots are rounded down to whole multiples of [minCases].
     * [minMemoryMiB] raises the session's memory floor (for example when it must run a source build, [solveBuildMemoryMiB])
     * independently of how many solve slots remain. Null when fewer than [minCases] cases fit or [minMemoryMiB] does not
     * fit within the target and [memoryCeiling].
     */
    fun solveBudget(target: NomadQueueTarget, job: Job, plan: com.eignex.lab.bench.BenchPlan? = null, maxCases: Int = Int.MAX_VALUE,
                    cpuCeiling: Int = Int.MAX_VALUE, memoryCeiling: Int = Int.MAX_VALUE, minCases: Int = 1,
                    minMemoryMiB: Int = 0): ResourceBudget? =
        solveBudgetForResources(target, job, plan?.let(BenchCases::resources), maxCases, cpuCeiling, memoryCeiling, minCases, minMemoryMiB)

    internal fun solveBudgetForResources(target: NomadQueueTarget, job: Job, resources: com.eignex.lab.bench.BenchResources?,
                                         maxCases: Int = Int.MAX_VALUE, cpuCeiling: Int = Int.MAX_VALUE,
                                         memoryCeiling: Int = Int.MAX_VALUE, minCases: Int = 1,
                                         minMemoryMiB: Int = 0): ResourceBudget? {
        val caseCpus = resources?.cpus ?: Experiments.caseCpus(job.experiment)
        val effectiveMaxCases = if (job.experiment.measuresCli) minOf(maxCases, maxOf(1, minCases)) else maxCases
        return solveBudget(target, resources, caseCpus, effectiveMaxCases, cpuCeiling, memoryCeiling, minCases, minMemoryMiB)
    }

    internal fun solveBudget(target: NomadQueueTarget, resources: com.eignex.lab.bench.BenchResources?,
                             caseCpus: Int, maxCases: Int = Int.MAX_VALUE, cpuCeiling: Int = Int.MAX_VALUE,
                             memoryCeiling: Int = Int.MAX_VALUE, minCases: Int = 1,
                             minMemoryMiB: Int = 0): ResourceBudget? {
        val memory = resources?.memoryMiB?.let(Math::toIntExact) ?: caseMemoryMiB
        if (resources != null && !NodeTags.matches(NodeSelector(require = resources.requiredTags), target.capabilities)) return null
        val maximum = target.template.budget
        val availableMemory = minOf(maximum.memoryMiB, memoryCeiling)
        if (minMemoryMiB > availableMemory) return null
        val perCase = caseCpus.coerceAtLeast(1)
        val row = maxOf(1, minCases)
        val minCpuMillis = sessionCpuMillis(row, perCase)
        val sessionCapMillis = maxOf(Math.multiplyExact(maxSessionVcpus, 1000), minCpuMillis)
        val availableCpu = minOf(maximum.cpuMillis, cpuCeiling, sessionCapMillis)
        if (availableCpu < minCpuMillis) return null
        val maxByCpu = maxOf(1, ((availableCpu / 1000) - 1) / perCase)
        val maxByMemory = (availableMemory - sessionMemoryMiB) / memory
        val rawCases = minOf(maxByCpu, maxCases, maxByMemory)
        val cases = (rawCases / row) * row
        if (cases < row) return null
        val cpuMillis = sessionCpuMillis(cases, perCase)
        if (cpuMillis > availableCpu) return null
        return ResourceBudget(cpuMillis, maxOf(sessionMemoryMiB + cases * memory, minMemoryMiB), cases)
    }

    /**
     * Minimum memory a preparation session needs for [bundles]: at least [preparationBudget]'s memory, and at least
     * [NATIVE_LINK_MEMORY_MIB] when any bundle runs a Kotlin/Native link task, whose LLVM linker exceeds 4 GiB
     * alongside Gradle.
     */
    fun preparationMemoryFloorMiB(bundles: List<BundleDescriptor>): Int =
        if (bundles.any { it.build?.tasks.orEmpty().any(::isNativeLinkTask) })
            maxOf(preparationBudget.memoryMiB, NATIVE_LINK_MEMORY_MIB)
        else preparationBudget.memoryMiB

    // Older queue files may specify a smaller budget. Keep their memory ratio when raising the CPU floor.
    val preparationCpuMillis: Int get() = maxOf(MIN_PREPARATION_CPU_MILLIS, preparationBudget.cpuMillis)

    fun fitsPreparation(target: NomadQueueTarget, cpuCeiling: Int = Int.MAX_VALUE): Boolean =
        minOf(target.template.budget.cpuMillis, cpuCeiling) >= preparationCpuMillis &&
            target.template.budget.memoryMiB >= preparationBudget.memoryMiB

    /**
     * Hard-quota cloud Gradle builds (Kotlin in-process compilation plus child JVMs) thrash the cgroup memory ceiling
     * at 6 GiB; raise the floor to [CLOUD_SOURCE_BUILD_MEMORY_MIB] whenever [target] fits it.
     */
    internal fun cloudBuildMemoryFloorMiB(target: NomadQueueTarget, bundles: List<BundleDescriptor>): Int =
        if (!target.native && target.template.budget.memoryMiB >= CLOUD_SOURCE_BUILD_MEMORY_MIB &&
            bundles.any { it.build != null && (it.build!!.tasks.isNotEmpty() || it.build!!.benchManifest != null) })
            CLOUD_SOURCE_BUILD_MEMORY_MIB
        else 0

    fun sizedPreparationTargets(compatible: List<NomadQueueTarget>, minMemoryMiB: Int,
                                bundles: List<BundleDescriptor>): List<NomadQueueTarget> {
        val sized = compatible.filter { fitsPreparation(it) && it.template.budget.memoryMiB >= minMemoryMiB }
        val cloudMemory = sized.filterNot { it.native }.associateWith { target ->
            val platform = bundles.filter { it.os == target.os && it.arch == target.arch }
            preparationBudget(target, maxOf(minMemoryMiB, cloudBuildMemoryFloorMiB(target, platform))).memoryMiB
        }
        val bestMemory = cloudMemory.values.maxOrNull()
        return sized.filter { it.native || cloudMemory[it] == bestMemory }
    }

    /**
     * Minimum memory a solve session on [target] needs when [bundles] carry a source build for its platform, sized
     * for that build ([preparationBudget]) independently of how many solve slots remain. 0 when [bundles] already
     * supply prebuilt archives for [target].
     */
    fun solveBuildMemoryMiB(target: NomadQueueTarget, bundles: List<BundleDescriptor>,
                            sessionCpuMillis: Int = Math.multiplyExact(maxSessionVcpus, 1000),
                            cpuCeiling: Int = Int.MAX_VALUE): Int {
        val platform = bundles.filter { it.os == target.os && it.arch == target.arch && it.build != null }
        if (platform.isEmpty()) return 0
        val floor = maxOf(preparationMemoryFloorMiB(platform), cloudBuildMemoryFloorMiB(target, platform))
        val requested = minOf(sessionCpuMillis, Math.multiplyExact(maxVcpusPerJob, 1000))
        val cpu = minOf(maxOf(preparationCpuMillis, requested), target.template.budget.cpuMillis, cpuCeiling)
        return maxOf(floor, scaledBuildMemory(target, cpu))
    }

    private fun scaledBuildMemory(target: NomadQueueTarget, cpuMillis: Int): Int =
        (preparationBudget.memoryMiB.toLong() * cpuMillis / preparationBudget.cpuMillis)
            .coerceIn(1, target.template.budget.memoryMiB.toLong()).toInt()

    /** Preparation is independent of the solve session width. Only compatible targets can reserve it. */
    fun preparationBudget(target: NomadQueueTarget, minMemoryMiB: Int = 0): ResourceBudget {
        require(fitsPreparation(target) && minMemoryMiB <= target.template.budget.memoryMiB)
        return ResourceBudget(preparationCpuMillis, maxOf(scaledBuildMemory(target, preparationCpuMillis), minMemoryMiB))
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
