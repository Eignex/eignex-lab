package com.eignex.lab.capacity

import com.eignex.lab.analysis.*
import com.eignex.lab.bench.BenchPlan
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

/**
 * Recheck native work between iterations, as well as at admission and replacement. Another job comes first when it
 * ranks higher and still needs the native worker: its work waits, is not already running on cloud workers, and could
 * use more of the machine than it holds. A job preparing on a cloud node, or whose rows cloud workers are running, would
 * leave the local machine idle for nothing if it held lower-ranked work off; once it waits again (prepared, or its
 * cloud workers gone), it comes first again, and native work yields between rows.
 *
 * A job whose native solve sessions already hold its vCPUs cannot use more of the machine, so lower-ranked work
 * backfills the rest: a one-vCPU sweep or confirmation no longer keeps the machine to itself. While a measured run
 * ranked above it holds a native session, backfilled work leaves cores unreserved, so the run's timed cases keep spare
 * CPU and memory bandwidth ([headroom]): [headroomCores] beside a schedule's run, [confirmationHeadroomCores] beside a
 * confirmation, which decides whether a regression is real.
 */
internal class NativePriority(
    private val store: Store,
    private val headroomCores: Int = 0,
    private val confirmationHeadroomCores: Int = 0,
    private val preparationCpuCeiling: Int = Int.MAX_VALUE,
    private val nativeMaxParallel: Int? = null,
    private val maxVcpusPerJob: Int? = null,
    private val perHostParallel: Int? = null,
    private val maxSessionsPerJob: Int? = null,
    private val nativeSolveCpuCapacity: Long? = null,
    private val nativeMemoryCapacityMiB: Long? = null,
    private val defaultCaseMemoryMiB: Int? = null,
    private val defaultSessionMemoryMiB: Int? = null,
    private val queueSettings: NomadQueueSettings? = null,
    private val nativeBuildsApart: Boolean = false,
) {
    /** Outcome of evaluating native admission for one job: allowed headroom (null if blocked), blocking higher-ranked jobs, and other jobs currently holding native sessions. */
    internal data class Assessment(
        val headroomMillis: Long?,
        val blockers: List<Job> = emptyList(),
        val nativeHolders: List<Job> = emptyList(),
    )

    /** Whether job [id] may start native work now on a worker with [tags] (every native worker when null). */
    fun allows(id: Long, tags: Set<String>? = null): Boolean = headroom(id, tags) != null

    /**
     * The native CPU, in thousandths of a core, job [id] must leave unreserved beside everything the native worker
     * holds: the most any measured run ranked above it that holds a native session asks for ([confirmationHeadroomCores]
     * for a confirmation, [headroomCores] for another schedule's run), else 0. Null when a job ranked above it needs the
     * native worker, so it may not start native work at all.
     */
    fun headroom(id: Long, tags: Set<String>? = null): Long? = assess(id, tags).headroomMillis

    /** Per-pass read snapshot shared across repeated [assess] calls (e.g. `GET /placement`). */
    internal class Snapshot(
        val active: List<Job>,
        val schedules: List<Schedule>,
        private val store: Store,
        pendingCloud: List<ExecutionStore.PendingCloudSession>? = null,
    ) {
        val native: Map<Long, ExecutionStore.NativeJobWork> by lazy { store.execution.nativeWork() }
        val cloud: Pair<Set<Long>, Set<Long>> by lazy { store.execution.cloudWork() }
        val pendingCloudPrepare: Map<Long, List<ExecutionStore.PendingCloudSession>> by lazy {
            (pendingCloud ?: store.execution.pendingCloudSessions())
                .filter { it.executionClass != ExecutionClass.SOLVE }
                .groupBy { it.jobId }
        }
        private val unclaimedCache = HashMap<Long, Int>()
        private val pendingRowsCache = HashMap<Long, Int>()
        private val recipeCache = HashMap<Long, NomadQueueSettings?>()
        private val acceptedPrepsCache = HashMap<Long, List<PreparationSummary>>()
        private val prepManifestCache = HashMap<Long, Result<Pair<ManifestSummary, List<BundleSummary>>>>()
        private val maxRowWidthCache = HashMap<Long, Int?>()
        private val pendingRetryCache = HashMap<Long, PreparationRetry?>()

        fun unclaimed(jobId: Long): Int = unclaimedCache.getOrPut(jobId) { store.unclaimed(jobId) }
        fun pendingRows(jobId: Long): Int = pendingRowsCache.getOrPut(jobId) { store.plans.pendingRowCount(jobId) }
        fun recipe(jobId: Long): NomadQueueSettings? = recipeCache.getOrPut(jobId) { store.execution.storedQueueRecipe(jobId) }
        fun acceptedPreps(jobId: Long): List<PreparationSummary> = acceptedPrepsCache.getOrPut(jobId) {
            store.execution.acceptedPreparationSummaries(jobId)
        }
        fun prepManifest(jobId: Long): Pair<ManifestSummary, List<BundleSummary>> = prepManifestCache.getOrPut(jobId) {
            runCatching { store.execution.acceptedPreparationManifestSummary(jobId) }
        }.getOrThrow()
        fun maxRowWidth(jobId: Long): Int? = maxRowWidthCache.getOrPut(jobId) { store.plans.maxRowWidth(jobId) }
        fun pendingPrepRetry(jobId: Long): PreparationRetry? = pendingRetryCache.getOrPut(jobId) {
            store.execution.pendingPreparationRetry(jobId)
        }
    }

    /** Full native-priority assessment for [id], naming any higher-ranked jobs that block it and any other jobs holding native sessions. */
    fun assess(id: Long, tags: Set<String>? = null, snapshot: Snapshot? = null): Assessment {
        val active = snapshot?.active ?: store.activeJobs()
        val job = active.firstOrNull { it.id == id } ?: store.jobsByIds(listOf(id)).singleOrNull()
            ?: return Assessment(null)
        val schedules = snapshot?.schedules ?: store.schedules.all()
        fun reserved(job: Job): Boolean = Placement.localOnly(job.experiment, job.origin, Placement.cloudSchedule(job.origin, schedules))
        fun ranksAbove(higher: Job, lower: Job): Boolean =
            higher.priority > lower.priority || (higher.priority == lower.priority && !reserved(lower) && reserved(higher))
        val native = snapshot?.native ?: store.execution.nativeWork()
        val nativeHolders = active.filter { it.id != id && it.id in native }
            .sortedWith(compareByDescending<Job> { it.priority }.thenBy { it.id })
        val above = active.filter {
            val spec = it.experiment
            it.id != id && !it.paused && !it.cancelRequested &&
                spec.host != Experiments.AWS_HOST && (tags == null || NodeTags.matches(spec.nodeTags, tags)) &&
                ranksAbove(it, job)
        }
        if (above.isEmpty()) return Assessment(0L, emptyList(), nativeHolders)
        val cloud by lazy { snapshot?.cloud ?: store.execution.cloudWork() }
        val pendingCloudPrepare by lazy {
            snapshot?.pendingCloudPrepare
                ?: store.execution.pendingCloudSessions().filter { it.executionClass != ExecutionClass.SOLVE }.groupBy { it.jobId }
        }
        // A job whose pending or retired cloud preparation's committed contract or frozen recipe excludes this native worker cannot hand off here.
        fun cloudOnlyPreparation(jobId: Long): Boolean {
            val sessionIds = pendingCloudPrepare[jobId].orEmpty().map { it.id }.ifEmpty {
                listOfNotNull(snapshot?.pendingPrepRetry(jobId)?.session ?: store.execution.pendingPreparationRetry(jobId)?.session)
            }
            if (sessionIds.isEmpty()) return false
            val recipe = if (snapshot != null) snapshot.recipe(jobId) else store.execution.storedQueueRecipe(jobId)
            val eligible = recipe?.targets?.filter { it.native && recipe.fitsPreparation(it, preparationCpuCeiling) }
            if (eligible != null && eligible.isEmpty()) return true
            if (tags == null) return false
            return sessionIds.all { sessionId ->
                val manifest = runCatching { store.execution.manifestSummary(sessionId) }.getOrNull() ?: return@all false
                val bundles = runCatching { store.execution.manifestBundles(manifest) }.getOrNull().orEmpty()
                val placementTags = if (manifest.preparationTimeoutSec == null) manifest.experiment.nodeTags
                else bundles.firstOrNull()?.build?.preparation?.selector(manifest.experiment.nodeTags) ?: manifest.experiment.nodeTags
                val required = bundles.flatMap { it.build?.let { build -> build.preparation?.requiredTags ?: build.requiredTags }.orEmpty() }.toSet()
                val memoryFloor = recipe?.preparationMemoryFloorMiB(bundles) ?: 0
                !NodeTags.matches(placementTags, tags) ||
                    (required.isNotEmpty() && !NodeTags.matches(NodeSelector(require = required), tags)) ||
                    (eligible != null && eligible.none { it.template.budget.memoryMiB >= memoryFloor })
            }
        }
        val blockers = above.filter {
            when {
                it.experiment.isAnalysis -> true
                !it.setupDone -> it.id !in cloud.first && !cloudOnlyPreparation(it.id)
                it.id in cloud.second || (snapshot?.unclaimed(it.id) ?: store.unclaimed(it.id)) == 0 -> false
                // Every job scales across free native cores up to maxVcpusPerJob and per-host parallel limits; it stops
                // blocking backfill once its own cap is met or another minimum session cannot fit beside non-preemptible
                // native work (e.g. a peer local-only job holding cores a 4-CPU run cannot fit alongside).
                else -> {
                    val held = native[it.id] ?: ExecutionStore.NativeJobWork()
                    val recipe by lazy { if (snapshot != null) snapshot.recipe(it.id) else store.execution.storedQueueRecipe(it.id) }
                    val policy = recipe ?: queueSettings
                    val sessionsCap = maxSessionsPerJob ?: queueSettings?.maxSessionsPerJob ?: recipe?.maxSessionsPerJob
                    if (sessionsCap != null && held.solveSessions >= sessionsCap) false
                    else {
                        val parallelCap = listOfNotNull(nativeMaxParallel, perHostParallel ?: queueSettings?.perHostParallel ?: recipe?.perHostParallel).minOrNull()
                        val minCases = if (it.experiment.simultaneousArms) {
                            (if (snapshot != null) snapshot.maxRowWidth(it.id) else store.plans.maxRowWidth(it.id))
                                ?: runCatching { Experiments.arms(it.experiment).size }.getOrDefault(1).coerceAtLeast(1)
                        } else 1
                        val coveredRows = if (held.solveSessions > 0) maxOf(held.solveSessions, held.solveParallel / minCases) else 0
                        if (held.solveSessions > 0 && (snapshot?.pendingRows(it.id) ?: store.plans.pendingRowCount(it.id)) <= coveredRows) {
                            false
                        } else {
                        val cpuCap = maxVcpusPerJob ?: queueSettings?.maxVcpusPerJob ?: recipe?.maxVcpusPerJob
                        val nativeTarget = (policy?.targets ?: queueSettings?.targets)?.firstOrNull { target ->
                            target.native && (tags == null || NodeTags.matches(it.experiment.nodeTags, target.capabilities))
                        }
                        // Local observed tags (Config.localNodeTags) omit platform:mac, while bench plans emit platform:mac;
                        // augment local tags with the native platform so Mac-pinned higher-priority jobs still preempt lower work.
                        val effectiveTags = tags?.let { t ->
                            if ("local" in t && t.none { tag -> tag.startsWith("platform:") }) t + "platform:${nativeTarget?.os ?: "mac"}" else t
                        }
                        val acceptedPreps = snapshot?.acceptedPreps(it.id) ?: store.execution.acceptedPreparationSummaries(it.id)
                        fun matchesTags(accepted: PreparationSummary): Boolean {
                            val req = accepted.caseResources?.requiredTags.orEmpty()
                            return effectiveTags == null || req.isEmpty() || NodeTags.matches(NodeSelector(require = req), effectiveTags)
                        }
                        val prep = acceptedPreps.firstOrNull(::matchesTags) ?: acceptedPreps.firstOrNull()
                        if (prep != null && !matchesTags(prep)) {
                            false
                        } else {
                            val caseResources = prep?.caseResources
                            val caseCpus = (caseResources?.cpus
                                ?: runCatching { Experiments.caseCpus(it.experiment) }.getOrDefault(1)).coerceAtLeast(1)
                            val minCaseCpu = maxOf(MIN_SOLVE_CPU_MILLIS.toLong(), caseCpus * 1000L)
                            val nonPreemptible = active.filter { other ->
                                other.id in native && (other.id == it.id || !ranksAbove(it, other))
                            }
                            val nonPreemptibleCpu = nonPreemptible.sumOf { other ->
                                native.getValue(other.id).solvePoolCpuMillis(nativeBuildsApart)
                            }
                            val nonPreemptibleMem = nonPreemptible.sumOf { other ->
                                native.getValue(other.id).totalMemoryMiB
                            }
                            val headroomAboveIt = active.filter { other ->
                                other.id != it.id && other.id in native && !other.paused && !other.cancelRequested &&
                                    ranksAbove(other, it)
                            }.maxOfOrNull { other ->
                                when (other.origin) {
                                    is JobOrigin.Confirmation -> confirmationHeadroomCores
                                    is JobOrigin.Scheduled -> headroomCores
                                    is JobOrigin.Submitted -> 0
                                } * 1000L
                            } ?: 0L
                            val hostCpuCeiling = nativeSolveCpuCapacity?.let { cap ->
                                (cap - headroomAboveIt - nonPreemptibleCpu).coerceAtLeast(0L)
                            } ?: Long.MAX_VALUE
                            if (nativeTarget != null && policy != null) {
                                val prepManifest = prep?.let { _ ->
                                    snapshot?.prepManifest(it.id) ?: store.execution.acceptedPreparationManifestSummary(it.id)
                                }
                                val buildTarget = prepManifest?.second?.firstOrNull()?.build?.preparation?.target
                                if (buildTarget != null &&
                                    !prepManifest.first.arms.all { arm -> prep.bundles.any { b -> b.commit == arm.sha && b.os == nativeTarget.os && b.arch == nativeTarget.arch } }) {
                                    false
                                } else {
                                    val preparedBundles = acceptedPreps.flatMap { entry -> entry.bundles }
                                    val bundles = if (prep == null || prepManifest == null) emptyList()
                                    else if (buildTarget != null) prep.bundles
                                    else prepManifest.second.map { orig ->
                                        preparedBundles.lastOrNull { b -> b.commit == orig.commit && b.os == orig.os && b.arch == orig.arch } ?: orig
                                    }
                                    val buildMemoryMiB = if (bundles.isEmpty()) 0 else policy.solveBuildMemoryMiB(
                                        nativeTarget, bundles,
                                        sessionCpuMillis = maxOf(Math.multiplyExact(policy.maxSessionVcpus, 1000), sessionCpuMillis(minCases, caseCpus)),
                                        cpuCeiling = nativeSolveCpuCapacity?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: Int.MAX_VALUE)
                                    val remainingParallel = parallelCap?.let { cap -> (cap - held.solveParallel).coerceAtLeast(0) } ?: Int.MAX_VALUE
                                    val jobCpuCeiling = cpuCap?.let { cap -> maxOf(minCaseCpu, cap * 1000L) - held.solveCpuMillis } ?: Long.MAX_VALUE
                                    val remainingCpu = minOf(jobCpuCeiling, hostCpuCeiling).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                                    val hostMemCap = nativeMemoryCapacityMiB ?: nativeTarget.template.budget.memoryMiB.toLong()
                                    val remainingMem = (hostMemCap - nonPreemptibleMem).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                                    policy.solveBudgetForResources(nativeTarget, it, caseResources, remainingParallel,
                                        cpuCeiling = remainingCpu, memoryCeiling = remainingMem,
                                        minCases = minCases, minMemoryMiB = buildMemoryMiB) != null
                                }
                            } else {
                                val minSessionCpu = if (minCases > 1)
                                    maxOf(minCaseCpu, Math.addExact(Math.multiplyExact(minCases.toLong(), caseCpus.toLong()), 1L) * 1000L)
                                else minCaseCpu
                                val caseMemMiB = caseResources?.memoryMiB
                                    ?: (defaultCaseMemoryMiB ?: recipe?.caseMemoryMiB)?.toLong()
                                val sessionMemMiB = (defaultSessionMemoryMiB ?: recipe?.sessionMemoryMiB)?.toLong()
                                val minSessionMemoryMiB = if (caseMemMiB != null && sessionMemMiB != null)
                                    sessionMemMiB + minCases.toLong() * caseMemMiB
                                else null
                                (parallelCap == null || held.solveParallel + minCases <= parallelCap) &&
                                    (cpuCap == null || held.solveCpuMillis + minSessionCpu <= maxOf(minCaseCpu, cpuCap * 1000L)) &&
                                    (nativeSolveCpuCapacity == null || minSessionCpu <= hostCpuCeiling) &&
                                    (nativeMemoryCapacityMiB == null || minSessionMemoryMiB == null ||
                                        nonPreemptibleMem + minSessionMemoryMiB <= nativeMemoryCapacityMiB)
                            }
                        }
                        }
                    }
                }
            }
        }.sortedWith(compareByDescending<Job> { it.priority }.thenBy { it.id })
        if (blockers.isNotEmpty()) return Assessment(null, blockers, nativeHolders)
        val headroomMillis = above.filter { it.id in native }.maxOfOrNull { when (it.origin) {
            is JobOrigin.Confirmation -> confirmationHeadroomCores
            is JobOrigin.Scheduled -> headroomCores
            is JobOrigin.Submitted -> 0
        } * 1000L } ?: 0L
        return Assessment(headroomMillis, emptyList(), nativeHolders)
    }
}
