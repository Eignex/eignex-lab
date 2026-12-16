package com.eignex.lab.nomad

import com.eignex.lab.bench.BenchResources
import com.eignex.lab.domain.*

internal fun NomadQueueSettings.solveTargets(spec: ExperimentSpec, origin: JobOrigin, cloudSchedule: Boolean = false) =
    matching(spec, origin, cloudSchedule)
        .filter { if (it.native) spec.host != Experiments.AWS_HOST else spec.host != Experiments.LAB_HOST }

/**
 * A frozen selection fixes the workload count, but its resource values describe a prior plan. Test only what
 * follows from the expanded arms, configured workers and the minimum resources a successful plan can declare.
 */
internal fun requireFrozenAdmission(config: Config, spec: ExperimentSpec, origin: JobOrigin, vcpus: Int, arms: List<Arm>) {
    val workloads = spec.work.bench?.frozenCases?.size?.takeIf { it > 0 } ?: return
    val policy = config.nomadQueue ?: return
    val referenceOnly = arms.all { it.values["backend"] == REFERENCE_BACKEND }
    val minimumResources = arms.map { arm ->
        // Reference execution replaces the planner's CPU and timeout with the arm's settings.
        val reference = arm.values["backend"] == REFERENCE_BACKEND
        BenchResources(cpus = if (reference) arm.cores else 1, memoryMiB = 1,
            timeoutSeconds = if (reference) Experiments.caseTimeoutSec(arm) else 1)
    }
    if (!spec.confirm) {
        val rows = workloads.toLong() * spec.repeats
        val work = benchWork(minimumResources.asSequence())
        requireBenchHours(config, rows * arms.size, Experiments.caseConcurrency(vcpus, arms.maxOf { it.cores }),
            BenchWork(work.seconds * rows, work.coreSeconds * rows), minimum = !referenceOnly)
    }
    if (spec.simultaneousArms && arms.size > 1) {
        val resources = minimumResources.maxBy { it.cpus }
        val cpuLimit = maxOf(policy.maxVcpusPerJob, resources.cpus) * 1000
        // Build outputs and runtime tags may further narrow this set. Occupancy does not constrain it.
        requirePairedRowFits(config, policy, policy.solveTargets(spec, origin), vcpus,
            resources, resources.cpus, arms.size, cpuLimit, policy.perHostParallel)
    }
}

internal data class BenchWork(val seconds: Double, val coreSeconds: Double)

internal fun benchWork(resources: Sequence<BenchResources>): BenchWork {
    var seconds = 0.0
    var coreSeconds = 0.0
    for (resource in resources) {
        seconds += resource.timeoutSeconds
        coreSeconds += resource.timeoutSeconds.toDouble() * resource.cpus
    }
    return BenchWork(seconds, coreSeconds)
}

internal fun requireBenchHours(config: Config, caseCount: Long, concurrency: Int, work: BenchWork,
                               minimum: Boolean = false, preparedVcpus: Int? = null) {
    val hours = maxOf(work.seconds / concurrency, work.coreSeconds / config.cores) / 3600
    requireExperimentHours(config, caseCount, hours, minimum, preparedVcpus)
}

internal fun requireExperimentHours(config: Config, caseCount: Long, hours: Double,
                                    minimum: Boolean = false, preparedVcpus: Int? = null) {
    if (hours <= config.maxExperimentHours) return
    val estimate = if (minimum) "the estimate for $caseCount cases is at least $hours h" else "$caseCount cases could take $hours h"
    if (preparedVcpus != null) throw PreparedAdmissionRequired(PreparedAdmissionHold.Hours, preparedVcpus, estimate)
    throw AdmissionRejected("$estimate; resubmit with confirm=true")
}

/** The evaluated width travels with a decision, including one returned by the asynchronous planning lane. */
internal class PreparedAdmissionRequired(val hold: PreparedAdmissionHold, val evaluatedVcpus: Int, message: String) :
    IllegalArgumentException(message)

/** Check the configured shape at idle. Active reservations are considered later when placing a solve. */
internal fun requirePairedRowFits(config: Config, policy: NomadQueueSettings, targets: List<NomadQueueTarget>,
                                  vcpus: Int, resources: BenchResources?, caseCpus: Int, rowWidth: Int, cpuLimit: Int,
                                  perHostParallel: Int?, buildTarget: WorkerBuildTarget? = null, prepared: Boolean = false,
                                  resizeLimit: Int = 0) {
    val perHost = perHostParallel ?: Int.MAX_VALUE
    fun parallelLimit(target: NomadQueueTarget) = if (target.native) minOf(config.maxParallel, perHost) else perHost
    fun cpuCeiling(target: NomadQueueTarget) = if (target.native) minOf(config.cores * 1000, cpuLimit) else cpuLimit
    fun fits(width: Int) = targets.any {
        policy.solveBudget(it, width, resources, caseCpus, parallelLimit(it), cpuCeiling(it), minCases = rowWidth) != null
    }
    if (fits(vcpus)) return

    val requiredTags = resources?.requiredTags.orEmpty()
    val capabilities = requiredTags + buildTarget?.tags.orEmpty()
    val source = if (prepared) "the accepted preparation" else "the submitted recipe"
    val placement = if (capabilities.isEmpty()) source else
        "$source's required capabilities (${capabilities.sorted().joinToString()})"
    val compatible = targets.filter { NodeTags.matches(NodeSelector(require = requiredTags), it.capabilities) }
    val neededMemory = rowWidth * (resources?.memoryMiB ?: policy.caseMemoryMiB.toLong()) + policy.sessionMemoryMiB
    val memoryFits = compatible.filter { it.template.budget.memoryMiB >= neededMemory }
    val parallelFits = memoryFits.filter { parallelLimit(it) >= rowWidth }
    val neededVcpus = rowWidth.toLong() * caseCpus + 1
    val compatibleWorker = "Use a compatible worker that fits the whole row, or submit a fresh recipe whose output and runtime match such a worker."
    val reason = when {
        compatible.isEmpty() -> "no configured worker matches $placement. $compatibleWorker"
        memoryFits.isEmpty() -> "the row requires $neededMemory MiB including session overhead, but workers matching $placement " +
            "offer at most ${compatible.maxOf { it.template.budget.memoryMiB }} MiB. $compatibleWorker"
        parallelFits.isEmpty() -> "workers matching $placement with enough memory have a per-host case limit of " +
            "${memoryFits.maxOf(::parallelLimit)}. Use a worker and per-host limit that allow all $rowWidth arms."
        parallelFits.maxOf { minOf(it.template.budget.cpuMillis, cpuCeiling(it)) / 1000 } < neededVcpus ->
            "the row requires $neededVcpus vCPUs, but the configured CPU limits cannot supply them on a worker matching $placement. " +
                "Use a compatible worker and a lab CPU limit that allow $neededVcpus vCPUs."
        vcpus < neededVcpus -> "the row requires $neededVcpus vCPUs; raise vcpus to at least $neededVcpus."
        else -> "no configured worker can fit the whole row with $source. $compatibleWorker"
    }
    val message = "simultaneousArms needs $rowWidth case slots per session, one per arm of a row; $reason"
    if (neededVcpus > vcpus && neededVcpus <= resizeLimit && fits(neededVcpus.toInt()))
        throw PreparedAdmissionRequired(PreparedAdmissionHold.Width(neededVcpus.toInt()), vcpus, message)
    throw AdmissionRejected(message)
}
