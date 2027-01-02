package com.eignex.lab.nomad

import com.eignex.lab.analysis.*
import com.eignex.lab.bench.BenchPlan
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*

import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.time.Duration

/**
 * The longest a preparation waits for an identical build that another job is preparing: about one cold build of a
 * small cloud preparation, so that waiting is never much slower than building, and usually much cheaper.
 */
internal const val BUILD_WAIT_MS = 10 * 60_000L

/** Why a pending solve left a Spot pool its provider could not fill; queue admission places its successor. */
internal const val SPOT_ALTERNATIVE = "placement-spot-alternative"

/** Why a pending cloud session left a full pool for another compatible cloud pool that already has free room. */
internal const val WARM_CLOUD_ALTERNATIVE = "placement-warm-capacity"

/** Why a pending cloud session left a pool whose quota group is full for another compatible group with headroom. */
internal const val QUOTA_ALTERNATIVE = "placement-quota-alternative"

/** Why an unplaced cold cloud solve session was retired because already-running workers will finish soon. */
internal const val COLD_GROWTH_UNNEEDED = "placement-finishing-warm"

/** Cooldown between warm-cloud placement moves per job, preventing thrashing on cached node samples. */
internal const val WARM_CLOUD_COOLDOWN_MS = 60_000L

/** Minimum timed cases before a job's own mean case duration gates cold cloud VM growth. */
internal const val COLD_GROWTH_MIN_MEASURED = 4

/** Remaining wall time on already-running workers below which booting a new cold cloud VM does not pay back. */
internal const val COLD_NODE_PAYBACK_MS = 180_000L

/** Probe window while warm/native workers are already solving before bursting cold cloud VM launches for unmeasured jobs. */
internal const val COLD_FANOUT_PROBE_MS = 30_000L

/** Preparation ordering tier for native build cores when native solve cores are full. */
private const val SATURATED_NATIVE_TIER = 6

/** Max already-prepared jobs of equal or higher priority waiting for cloud solves on one node class before new equal/lower-priority preparations wait. */
private const val PREPARED_SOLVE_BACKLOG_LIMIT = 2

/** Admission is repeatable from accepted preparation and persisted sessions, without a second queue database. */
class NomadQueue(
    private val config: Config, private val store: Store, private val backend: NomadBackend,
    private val artifacts: ArtifactStore, private val settings: NomadQueueSettings,
    private val allowed: () -> Boolean,
    private val completed: (Job) -> Unit = Confirmations(config.local, config.paths, store)::queue,
    private val nativeAllowed: (Long) -> Boolean = { job -> !store.localBusy() && !Files.exists(config.nativeYield) },
    private val source: (Job, List<NomadQueueTarget>, NomadQueueSettings) -> Pair<List<PlannedArm>, List<WorkerBundle>>? =
        TrustedQueueSources(config, artifacts, store)::publish,
    private val selectionSources: (ExperimentSpec, List<PlannedArm>) -> Map<String, String> = { spec, arms ->
        committedSelectionSources(Repositories.mirror(config.paths, spec.repository), spec, arms, nonBlocking = true) },
    private val preparationPlan: (Long, () -> Unit) -> Boolean = { _, work -> work(); true },
    private val capacitySettings: CapacitySettings? = config.cluster?.capacity,
    private val clock: Clock = Clock.SYSTEM,
    /** The capacity pools whose provider cannot fill Spot requests just now ([CapacitySnapshot.spotShortages]). */
    private val spotShortages: () -> Set<String> = { emptySet() },
    /** Latest capacity snapshot, used for Spot shortages and quota-group headroom. */
    private val capacitySnapshot: () -> CapacitySnapshot? = { null },
    /** Monotonic counter bumped whenever async source publication or preparation planning completes. */
    private val asyncGeneration: () -> Long = { 0L },
) {
    private val publishedSources = QueueSourcePublications()
    private val acceptedBuilds = AcceptedBuilds(config.dataDir.resolve("nomad/accepted-builds"))
    /** Job preparations whose accepted builds are recorded, and when each job waiting for an identical build began to wait. */
    private val recordedBuilds = mutableSetOf<Pair<Long, String>>()
    private val waitingForBuild = mutableMapOf<Long, Long>()
    /** When each job first had active/warm solve capacity running, to probe fast jobs before bursting cold VMs. */
    private val firstRunningSolveAt = mutableMapOf<Long, Long>()
    /** Recently warm-admitted solve sessions (`sessionId -> admittedAt`) not yet observed bound/placed in Nomad. */
    private val warmAdmittedSolves = mutableMapOf<String, Long>()
    /** Per-job backoff for failing domain-completion hooks so a poison pill cannot wedge queue admission. */
    private val domainCompletionRetryAt = mutableMapOf<Long, Pair<Int, Long>>()
    /** Pass-scoped CloudPriority snapshot shared across jobs/targets within one [reconcile] pass and cleared on mutations. */
    private var passPriorityLoaded = false
    private var passPrioritySnapshot: CloudPriority.Snapshot? = null
    private var passActiveJobs: List<Job> = emptyList()
    private var passSchedules: List<Schedule> = emptyList()

    private fun invalidatePrioritySnapshot() {
        passPriorityLoaded = false
        passPrioritySnapshot = null
    }

    private fun cloudPriorityAllows(settings: NomadQueueSettings, jobId: Long, nodeClass: String?): Boolean {
        if (nodeClass == null) return true
        val priority = cloudPriority(settings)
        if (passActiveJobs.isEmpty()) return priority.allows(jobId, nodeClass)
        if (!passPriorityLoaded) {
            passPrioritySnapshot = priority.openSnapshot(passActiveJobs, passSchedules)
            passPriorityLoaded = true
        }
        return priority.allows(jobId, nodeClass, passPrioritySnapshot)
    }
    fun reconcile() {
        if (!allowed()) return
        val pendingCompletion = store.execution.pendingDomainCompletion()
        domainCompletionRetryAt.keys.retainAll(pendingCompletion.toSet())
        val completionNow = now()
        for (id in pendingCompletion) {
            val retry = domainCompletionRetryAt[id]
            if (retry != null && completionNow < retry.second) continue
            val job = store.job(id) ?: continue
            try {
                completed(job)
                store.execution.domainCompleted(id)
                domainCompletionRetryAt.remove(id)
            } catch (failure: Exception) {
                val failures = (retry?.first ?: 0) + 1
                val delayMs = minOf(15 * 60_000L, 5_000L shl minOf(failures - 1, 8))
                domainCompletionRetryAt[id] = failures to (completionNow + delayMs)
                System.err.println("nomad domain completion failed for job $id (attempt $failures, retrying in ${delayMs / 1000}s): ${describeFailure(failure)}")
            }
        }
        val schedules = store.schedules.all()
        val active = store.activeJobs()
        val activeJobs = active
        passActiveJobs = active
        passSchedules = schedules
        invalidatePrioritySnapshot()
        try {
        val backlog = active.filter { it.runsOnNomad && !it.paused && !it.cancelRequested }
        val boundJobs = store.execution.boundJobs()
        publishedSources.retain(active)
        val passNow = clock.now()
        active.map { it.id }.toSet().let { ids ->
            recordedBuilds.retainAll { it.first in ids }
            waitingForBuild.keys.retainAll(ids)
            firstRunningSolveAt.keys.retainAll(ids)
        }
        warmAdmittedSolves.entries.removeAll { (_, admittedAt) -> passNow - admittedAt !in 0 until COLD_FANOUT_PROBE_MS }
        val passGeneration = asyncGeneration()
        var deferredPriority: Int? = null
        for (listed in active.filter { it.runsOnNomad && !it.paused && !it.cancelRequested }
            .sortedWith(compareByDescending<Job> { it.priority }.thenBy { it.id })) {
            // If a higher-priority job waited on async source publication or planning and async work just finished,
            // stop scanning lower-priority backlog so the next pass (already woken) admits the higher-priority job first.
            if (deferredPriority != null && listed.priority < deferredPriority && asyncGeneration() != passGeneration) return
            var job = listed
            try {
                val queueRecipe = store.execution.queueRecipe(job.id, this.settings)
                // A tags edit may have won before the admission transaction; read the frozen input afterwards.
                job = store.jobHeader(job.id) ?: continue
                if (job.paused || job.cancelRequested || job.status.isTerminal) continue
                val spec = checkNotNull(job.experiment)
                // Persisted jobs predate submission validation; refuse retired recipes before publishing or allocating.
                Experiments.requireExecutable(spec)
                val acceptedPreparations = store.execution.acceptedPreparationSummaries(job.id)
                val acceptedPreparation = acceptedPreparations.firstOrNull { it.iteration == ExecutionStore.PREPARATION }
                var sessions = store.execution.sessions(job.id)
                val runtime = NomadWorkerRuntime(this.settings)
                if (acceptedPreparation == null && spec.host != Experiments.LAB_HOST) {
                    val pendingCloudPrepare = sessions.singleOrNull {
                        it.executionClass == ExecutionClass.PREPARE && it.desired == Desired.RUN &&
                            it.allocation == null && !store.execution.placement(it.id).native
                    }
                    if (pendingCloudPrepare != null) {
                        handoffPendingPreparation(job, spec, schedules, queueRecipe, runtime, pendingCloudPrepare, active, backlog, boundJobs)
                        sessions = store.execution.sessions(job.id)
                    }
                }
                val retry = if (sessions.isNotEmpty() && acceptedPreparation == null)
                    store.execution.pendingPreparationRetry(job.id) else null
                val frozen = retry?.let { store.execution.manifest(it.session) }
                val acceptedRecipeSummary = if (acceptedPreparation != null) store.execution.acceptedPreparationManifestSummary(job.id) else null
                val preparationQueue = (frozen?.release ?: acceptedRecipeSummary?.first?.release)?.let { runtime.preparationQueue(queueRecipe, it) }
                if (retry != null && preparationQueue == null) {
                    backend.retryPreparationOnPriorTarget(retry)
                    continue
                }
                val settings = preparationQueue ?: runtime.queue(queueRecipe)
                fun preparationForTarget(target: NomadQueueTarget): PreparationSummary? {
                    if (acceptedPreparations.isEmpty()) return null
                    val expectedIter = ExecutionStore.platformPreparation(target.os, target.arch)
                    fun matches(prep: PreparationSummary): Boolean =
                        prep.caseResources?.let { NodeTags.matches(NodeSelector(require = it.requiredTags), target.capabilities) } != false
                    return acceptedPreparations.firstOrNull { prep ->
                        (prep.iteration == expectedIter || prep.bundles.any { it.os == target.os && it.arch == target.arch }) && matches(prep)
                    } ?: acceptedPreparations.firstOrNull(::matches)
                }
                val preparedResources = acceptedPreparation?.caseResources
                // The native worker shares the local machine: its sessions run at most the cases its memory allows
                // ([Config.maxParallel]), and neither they nor its preparation hold more than its cores.
                fun solveBudget(target: NomadQueueTarget, of: Job, minMemoryMiB: Int = 0,
                                resources: com.eignex.lab.bench.BenchResources? = preparationForTarget(target)?.caseResources ?: preparedResources,
                                minCases: Int = 1) = if (target.native)
                    settings.solveBudgetForResources(target, of, resources, config.maxParallel, config.cores * 1000, minCases = minCases, minMemoryMiB = minMemoryMiB)
                else settings.solveBudgetForResources(target, of, resources, minCases = minCases, minMemoryMiB = minMemoryMiB)
                // Count still-pending reservations before growing a cloud preparation into idle capacity.
                val idle = mutableMapOf<String, List<Pair<Long, Long>>>()
                fun preparationBudget(target: NomadQueueTarget, minMemoryMiB: Int = 0,
                                      platformBundles: List<BundleDescriptor> = emptyList()): ResourceBudget =
                    preparationBudgetFor(settings, target, idle,
                        maxOf(minMemoryMiB, settings.cloudBuildMemoryFloorMiB(target, platformBundles)))
                val solveBacklogForPrep = pendingSolveBacklog(job, active)
                fun preparationAvailable(target: NomadQueueTarget, localCandidate: Boolean, minMemoryMiB: Int = 0,
                                         platformBundles: List<BundleDescriptor> = emptyList()): Boolean {
                    if (!target.native && (solveBacklogForPrep[target.template.nodeClass] ?: 0) >= PREPARED_SOLVE_BACKLOG_LIMIT) return false
                    val budget = preparationBudget(target, minMemoryMiB, platformBundles)
                    val canPrepare = backend.canPrepare(target.template, this.settings.maxConcurrentBuildsPerNode) ||
                        (!target.native && preemptibleCloudPreparation(job, active, target.template.nodeClass) != null)
                    return cloudMayRun(target, job, budget, settings, backlog, boundJobs, localCandidate) && canPrepare &&
                        (!target.native || nativePreparationFits(job.id, target, budget))
                }
                // Retain the configured targets until a prepared simultaneous row can diagnose a static mismatch.
                val preparedSimultaneous = acceptedPreparation != null && spec.simultaneousArms
                val specSolveTargets = settings.solveTargets(spec, job.origin, Placement.cloudSchedule(job.origin, schedules))
                    .filter { recordsAdapterResources(it, spec) }
                var targets = specSolveTargets
                if (!preparedSimultaneous) {
                    targets = targets.filter { solveBudget(it, job) != null }
                    require(targets.isNotEmpty()) { "no configured Nomad worker can run this experiment within its resource budget" }
                }
                if (sessions.isEmpty() || retry != null) {
                    // Discover committed host requirements without assuming the execution CPU can compile its outputs.
                    // No relaxed candidate can be admitted until an explicit source contract authorizes that host.
                    val candidates = settings.matching(spec, job.origin, Placement.cloudSchedule(job.origin, schedules),
                        WorkerPreparation.capabilities(spec.nodeTags))
                        .filter { if (it.native) spec.host != Experiments.AWS_HOST else spec.host != Experiments.LAB_HOST }
                    val fitting = candidates.filter { fitsPreparation(settings, it) }
                    require(fitting.isNotEmpty()) { "no target fits the preparation budget of ${settings.preparationCpuMillis} mCPU and ${settings.preparationBudget.memoryMiB} MiB" }
                    // Which machines suit the job is known only once its sources are read, so the wait for the local machine comes later.
                    val available = fitting.filter { preparationAvailable(it, localCandidate = false) }
                    if (available.isEmpty()) continue
                    val publication = if (frozen != null) {
                        frozen.arms to frozen.bundles
                    } else {
                        val sourceTargets = (targets + candidates).distinctBy { it.template.nodeClass }
                        val key = QueueSourceKey(job.id, spec, sourceTargets, settings)
                        val found = publishedSources.get(key) ?: source(job, sourceTargets, settings)?.also { publishedSources.put(key, it) }
                        if (found == null) {
                            deferredPriority = maxOf(deferredPriority ?: Int.MIN_VALUE, job.priority)
                            continue
                        }
                        found
                    }
                    val (arms, bundles) = publication
                    val contracts = bundles.map { it.build?.preparation }.distinct()
                    require(contracts.size <= 1) { "preparation contracts differ between source bundles" }
                    val contract = contracts.singleOrNull()
                    val selector = contract?.selector(spec.nodeTags) ?: spec.nodeTags
                    val required = bundles.flatMap { it.build?.let { build -> build.preparation?.requiredTags ?: build.requiredTags }.orEmpty() }.toSet()
                    contract?.let { declared ->
                        require(targets.any { it.os == declared.target.os && it.arch == declared.target.arch &&
                            bundles.all { bundle -> NodeTags.matches(NodeSelector(require = bundle.build?.requiredTags.orEmpty()), it.capabilities) } }) {
                            "no execution worker satisfies the declared preparation target and runtime requirements"
                        }
                    }
                    val compatible = fitting.filter { target -> NodeTags.matches(selector, target.capabilities) &&
                        NodeTags.matches(NodeSelector(require = required), target.capabilities) &&
                        arms.all { arm -> bundles.any { it.commit == arm.sha && it.os == target.os && it.arch == target.arch } } }
                    require(compatible.isNotEmpty()) { "no preparation worker satisfies the committed runtime requirements" }
                    val prepMemoryFloor = settings.preparationMemoryFloorMiB(bundles)
                    val sized = settings.sizedPreparationTargets(compatible, prepMemoryFloor, bundles)
                    require(sized.isNotEmpty()) { "no preparation worker satisfies the required $prepMemoryFloor MiB build memory floor" }
                    fun targetBundles(target: NomadQueueTarget) = bundles.filter { it.os == target.os && it.arch == target.arch }
                    val replay = if (frozen != null) frozen.benchReplay else spec.work.bench?.let { benchReplay(replaySources(store, spec, arms), it) }
                    val reuseEnabled = settings.reuseAcceptedBuilds && spec.isBench && replay == null &&
                        (frozen == null || frozen.schemaVersion >= 9)
                    val acceptedNow = clock.now()
                    val acceptedHits = if (!reuseEnabled) emptyMap() else sized.filterNot { it.native }
                        .map { it.os to it.arch }.distinct().associateWith { (os, arch) ->
                            arms.map { it.sha }.distinct().count { sha ->
                                val source = bundles.firstOrNull { it.commit == sha && it.os == os && it.arch == arch && it.build != null }
                                source != null && acceptedBuilds.find(buildRecipeKey(source), acceptedNow) != null
                            }
                        }
                    val nativeSolveReady = config.buildCores == 0 || sized.firstOrNull { it.native }?.let { nativeSolveAvailable(job, it, settings) } == true
                    val short = shortClasses()
                    val limited = quotaLimitedClasses()
                    val congested = congestedClasses()
                    val snapshot = freshSnapshot()
                    val pools = capacitySettings?.pools.orEmpty().associateBy { it.nodeClass }
                    val deferSaturatedNative = shouldDeferSaturatedNative(
                        job, sized, nativeSolveReady, settings, active, backlog, boundJobs,
                        short, limited, congested, solveBacklogForPrep, snapshot, pools, acceptedNow,
                    ) { preparationBudget(it, prepMemoryFloor, targetBundles(it)) }
                    val target = sized.any { it.native }.let { local ->
                        orderedForPreparation(sized, nativeSolveReady, { acceptedHits[it.os to it.arch] ?: 0 },
                            short, limited, congested, snapshot, pools, acceptedNow) {
                            preparationBudget(it, prepMemoryFloor, targetBundles(it))
                        }.firstOrNull { candidate ->
                            (!candidate.native || !deferSaturatedNative) &&
                                preparationAvailable(candidate, local, prepMemoryFloor, targetBundles(candidate))
                        }
                    } ?: continue
                    val reusable = if (reuseEnabled && !target.native)
                        reusableBuilds(job, active, arms, bundles, target) ?: continue else null
                    val committed = frozen?.selectionSources ?:
                        if (settings.committedSelectionKeys && replay == null) {
                            try { selectionSources(spec, arms) }
                            catch (_: MirrorBusyException) {
                                deferredPriority = maxOf(deferredPriority ?: Int.MIN_VALUE, job.priority)
                                continue
                            }
                        } else emptyMap()
                    if (committed.isNotEmpty()) admissionSelection(job.id, spec, arms, settings.release, committed)
                    val session = UUID.randomUUID().toString()
                    val budget = preparationBudget(target, prepMemoryFloor, targetBundles(target))
                    val prepSlots = preparationSlots(target, congested)
                    if (!target.native && !backend.canPrepare(target.template, this.settings.maxConcurrentBuildsPerNode)) {
                        val victim = preemptibleCloudPreparation(job, active, target.template.nodeClass) ?: continue
                        if (!store.execution.loseUnallocatedSession(victim.id, "priority") ||
                            !backend.canPrepare(target.template, this.settings.maxConcurrentBuildsPerNode)) {
                            invalidatePrioritySnapshot()
                            continue
                        }
                        invalidatePrioritySnapshot()
                    }
                    val manifest = frozen?.copy(session = session, release = settings.release, budget = budget, reusableBuilds = reusable)
                        ?: WorkManifest(session, settings.release, spec, arms, emptyList(), bundles, budget,
                            preparationTimeoutSec = settings.preparationTimeoutSec,
                            benchReplay = replay, reusableBuilds = reusable, selectionSources = committed)
                    backend.enqueue(job.id, manifest, target.template.copy(budget = manifest.budget, nativeCapacity = nativeCapacity(target, ExecutionClass.PREPARE),
                        nativeBuildsApart = target.native && config.buildCores > 0, targetOs = target.os, targetArch = target.arch,
                        environment = target.template.environment + ("LAB_WORKER_MAX_CONCURRENT_BUILDS" to prepSlots.toString())),
                        settings.workerApi, expectedPreparationRetry = retry?.event,
                        preparationAdmissionLimit = this.settings.maxConcurrentBuildsPerNode)
                    invalidatePrioritySnapshot()
                    publishedSources.forget(job.id)
                    waitingForBuild.remove(job.id)
                    continue
                }
                publishedSources.forget(job.id)
                val preparation = acceptedPreparation ?: continue
                val (recipeSummary, recipeBundles) = checkNotNull(acceptedRecipeSummary)
                val fullRecipeLazy = lazy { store.execution.acceptedPreparationManifest(job.id) }
                val fullPreparations = HashMap<String, PreparationResult>()
                fun fullPreparation(iteration: String): PreparationResult = fullPreparations.getOrPut(iteration) {
                    requireNotNull(store.execution.accepted(job.id, iteration)?.preparation) {
                        "missing committed preparation $iteration for job ${job.id}"
                    }
                }
                for (prepSummary in acceptedPreparations) {
                    val prepIter = prepSummary.iteration
                    if (prepSummary.builds.isNotEmpty() && recordedBuilds.add(job.id to prepIter)) try {
                        acceptedBuilds.remember(job.id, fullRecipeLazy.value, fullPreparation(prepIter), { artifacts.regional(job.id, it) }, clock.now())
                    } catch (failure: Exception) {
                        // Only a hint for later jobs: this job's admission does not depend on it.
                        System.err.println("nomad accepted builds of job ${job.id} ($prepIter) not recorded: ${describeFailure(failure)}")
                    }
                }
                val buildTarget = recipeBundles.firstOrNull()?.build?.preparation?.target
                if (buildTarget != null) {
                    targets = targets.filter { target -> recipeSummary.arms.all { arm ->
                        preparation.bundles.any { it.commit == arm.sha && it.os == target.os && it.arch == target.arch }
                    } }
                    if (!preparedSimultaneous) require(targets.isNotEmpty()) { "accepted cross build has no compatible execution worker" }
                }
                if (!job.setupDone && !preparationPlan(job.id) { plan(job, fullRecipeLazy.value, fullPreparation(ExecutionStore.PREPARATION)) }) {
                    deferredPriority = maxOf(deferredPriority ?: Int.MIN_VALUE, job.priority)
                    continue
                }
                val current = store.jobHeader(job.id) ?: continue
                if (!current.setupDone || current.cancelRequested || current.paused || current.status.isTerminal) continue
                if (store.unclaimed(job.id) == 0) continue
                val firstSolve = sessions.none { it.executionClass == ExecutionClass.SOLVE }
                val mayStartSolve = backend.mayStartSolve()
                if (!firstSolve && !mayStartSolve) continue
                // Built only when a session is created; indexed per preparation so an 800-case job is linear per pass.
                val casesByPrep = HashMap<String, List<WorkCase>>()
                fun casesFor(prepIter: String): List<WorkCase> = casesByPrep.computeIfAbsent(prepIter) {
                    val sourcePrep = fullPreparation(prepIter)
                    val fullRecipe = fullRecipeLazy.value
                    val arms = fullRecipe.arms.withIndex().associate { (index, arm) -> arm.arm.label to index }
                    val timeouts = store.commandTimeouts(job.id)
                    val executions = sourcePrep.armPlans.mapValues { (_, plan) -> plan.cases.groupBy { BenchCases.key(it) } }
                    val fallbackExecutions = if (sourcePrep.armPlans.isEmpty()) sourcePrep.benchPlan?.cases?.groupBy { BenchCases.key(it) } else null
                    store.plans.casePlan(job.id).map { row ->
                        val execution = (executions[row.arm] ?: fallbackExecutions)?.getValue(BenchCases.key(requireNotNull(row.problem.benchCase)))?.single()
                        WorkCase(row.index, arms[row.arm] ?: -1, row.problem, row.problem.benchCase?.attributes?.get("seed")?.toLongOrNull() ?: row.seed, row.repeat,
                            requireNotNull(timeouts[row.index]) { "case ${row.index} has no command" }, execution)
                    }
                }
                val pending = store.plans.pendingRowCount(job.id)
                val caseCpus = preparedResources?.cpus ?: recipeSummary.arms.maxOf { it.arm.cores }
                // Simultaneous arms: every session holds a slot per arm of the widest row, or waits for one that does.
                val rowWidth = if (!spec.simultaneousArms) 1 else store.plans.maxRowWidth(job.id) ?: 1
                val singleCaseCpu = sessionCpuMillis(1, caseCpus)
                val minimumCpu = sessionCpuMillis(rowWidth, caseCpus)
                // Solve sessions auto-pack up to maxSessionVcpus (overridden upward for wide cases or simultaneous rows)
                // and fan out across local cores and cloud nodes up to the live maxVcpusPerJob ceiling.
                val cpuLimit = maxOf(Math.multiplyExact(this.settings.maxVcpusPerJob, 1000), singleCaseCpu)
                val perHostParallel = this.settings.perHostParallel
                val preparedBundles = acceptedPreparations.flatMap { it.bundles }
                val summaryBundles: List<BundleDescriptor> = if (buildTarget != null) preparation.bundles else
                    recipeBundles.map { original -> preparedBundles.lastOrNull {
                        it.commit == original.commit && it.os == original.os && it.arch == original.arch
                    } ?: original }
                val fullBundlesLazy = lazy {
                    val fullRecipe = fullRecipeLazy.value
                    val primary = fullPreparation(ExecutionStore.PREPARATION)
                    if (buildTarget != null) primary.bundles else {
                        val allPrepared = acceptedPreparations.flatMap { fullPreparation(it.iteration).bundles }
                        fullRecipe.bundles.map { original ->
                            allPrepared.lastOrNull {
                                it.commit == original.commit && it.os == original.os && it.arch == original.arch
                            } ?: original
                        }
                    }
                }
                val sessionBuildCpu = maxOf(Math.multiplyExact(settings.maxSessionVcpus, 1000), minimumCpu)
                fun buildMemory(target: NomadQueueTarget): Int = settings.solveBuildMemoryMiB(
                    target, summaryBundles, sessionCpuMillis = sessionBuildCpu,
                    cpuCeiling = if (target.native) config.cores * 1000 else Int.MAX_VALUE)
                if (rowWidth > 1) {
                    val resources = preparedResources
                    requirePairedRowFits(config, settings, targets, resources,
                        resources?.cpus ?: Experiments.caseCpus(spec), rowWidth, cpuLimit, perHostParallel, buildTarget, prepared = true,
                        minMemoryMiB = ::buildMemory)
                }
                targets = targets.filter { solveBudget(it, current, buildMemory(it), minCases = rowWidth) != null }
                require(targets.isNotEmpty()) { "no configured Nomad worker can run this experiment within its resource budget" }
                if (!mayStartSolve) continue
                // Existing sessions may have shrunk to fit prior capacity. Admit by actual remaining resources below,
                // not an assumed ideal session width; every useful session still needs a whole pending paired row.
                val limit = minOf(this.settings.maxSessionsPerJob, pending)
                // [ceiling] is the most the native worker may hold in all with this session ([nativeCeiling]).
                fun fittingNative(target: NomadQueueTarget, ceiling: Long, remainingCpu: Int, reservedCpu: Long, reservedMemory: Long,
                                  jobNativeParallel: Int, maxSlots: Int): ResourceBudget? {
                    val maxNativeParallel = perHostParallel?.let { minOf(config.maxParallel, it) } ?: config.maxParallel
                    val remainingParallel = minOf((maxNativeParallel - jobNativeParallel).coerceAtLeast(0), maxSlots)
                    return settings.solveBudgetForResources(target, current, preparationForTarget(target)?.caseResources ?: preparedResources, remainingParallel,
                        cpuCeiling = minOf(remainingCpu.toLong(), ceiling - reservedCpu)
                            .coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
                        memoryCeiling = (target.template.budget.memoryMiB - reservedMemory).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
                        minCases = rowWidth, minMemoryMiB = buildMemory(target))
                }
                // Unbound cloud intent must not occupy the last slot while compatible native capacity is idle,
                // unless it is already placed on a warm prebuilt cloud target that outranks a source-building native worker.
                // Retirement races registration under the store lock: a bound/claimed attempt is never moved.
                val native = targets.asSequence().filter { it.native }.mapNotNull { target -> nativeCeiling(job.id, target)?.let { target to it } }.firstOrNull()
                if (native != null) {
                    val (nativeTarget, ceiling) = native
                    val nativePrebuilt = buildMemory(nativeTarget) == 0
                    val snapshot = freshSnapshot()
                    val pools = capacitySettings?.pools.orEmpty().associateBy { it.nodeClass }
                    val now = clock.now()
                    var (reservedCpu, reservedMemory) = store.execution.nativeReservation(nativeCpu(ExecutionClass.SOLVE))
                    val liveSolves = sessions.filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
                    val (nativeSolves, cloudSolves) = liveSolves.partition { store.execution.placement(it.id).native }
                    var jobCpu = liveSolves.sumOf { it.budget.cpuMillis }
                    var jobNativeParallel = nativeSolves.sumOf { it.budget.parallel }
                    var coveredRows = liveSolves.sumOf { (it.budget.parallel / rowWidth).coerceAtLeast(1) }
                    for (waiting in cloudSolves.filter { it.desired == Desired.RUN && it.allocation == null }) {
                        if (!nativePrebuilt) {
                            val placement = store.execution.placement(waiting.id)
                            val source = targets.firstOrNull { !it.native && it.template.nodeClass == placement.nodeClass }
                            val sourceExcluded = (placement.pool as? WorkerPool.Cloud)?.excludedNodes.orEmpty()
                            if (source != null && buildMemory(source) == 0 &&
                                (waiting.node != null || backend.isPlacedOnReadyNode(waiting.nomadJobId) ||
                                    warmBilling(source, waiting.budget, snapshot, pools, now, sourceExcluded) in setOf(WarmBilling.PAID_BLOCK, WarmBilling.STANDARD))) {
                                continue
                            }
                        }
                        val waitingRows = (waiting.budget.parallel / rowWidth).coerceAtLeast(1)
                        val replacementSlots = ((pending - (coveredRows - waitingRows)).coerceAtLeast(1)) * rowWidth
                        val budget = fittingNative(nativeTarget, ceiling, cpuLimit - jobCpu + waiting.budget.cpuMillis, reservedCpu, reservedMemory,
                            jobNativeParallel, replacementSlots) ?: continue
                        if (store.execution.loseUnallocatedSession(waiting.id, "placement-native-capacity")) {
                            invalidatePrioritySnapshot()
                            reservedCpu += budget.cpuMillis
                            reservedMemory += budget.memoryMiB
                            jobCpu += budget.cpuMillis - waiting.budget.cpuMillis
                            jobNativeParallel += budget.parallel
                            coveredRows += (budget.parallel / rowWidth).coerceAtLeast(1) - waitingRows
                        }
                    }
                    sessions = store.execution.sessions(job.id)
                }
                leaveShortage(current, targets, sessions, settings, backlog, boundJobs) { checkNotNull(solveBudget(it, current, buildMemory(it), minCases = rowWidth)) }?.let { sessions = it }
                leaveQuotaLimited(current, targets, sessions, settings, backlog, boundJobs, { buildMemory(it) == 0 }) { checkNotNull(solveBudget(it, current, buildMemory(it), minCases = rowWidth)) }?.let { sessions = it }
                val moveMaxCases = perHostParallel?.let { minOf(pending * rowWidth, it) } ?: (pending * rowWidth)
                moveToWarmCloud(current, targets, sessions, settings, { buildMemory(it) == 0 }) { target, nodes, cpuCeiling, cloudSolves ->
                    bestWarmCloudBudget(settings, target, current, preparationForTarget(target)?.caseResources ?: preparedResources,
                        nodes, moveMaxCases, cpuCeiling, rowWidth, buildMemory(target), cloudSolves)
                }?.let { sessions = it }
                val solveNow = clock.now()
                var active = sessions.filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
                fun isRunningOrPlaced(s: ExecutionSession): Boolean =
                    s.allocation != null || s.node != null || backend.isPlacedOnReadyNode(s.nomadJobId)
                fun isPendingWarm(s: ExecutionSession): Boolean =
                    !isRunningOrPlaced(s) && warmAdmittedSolves[s.id]?.let { solveNow - it in 0 until COLD_FANOUT_PROBE_MS } == true
                for (s in sessions) {
                    if (s.desired == Desired.STOP || isRunningOrPlaced(s)) warmAdmittedSolves.remove(s.id)
                }
                val runningSolvesNow = active.filter(::isRunningOrPlaced)
                val initialExecutingParallel = runningSolvesNow.sumOf { it.budget.parallel }
                val pendingWarmParallel = active.filter(::isPendingWarm).sumOf { it.budget.parallel }
                val summaryLazy = lazy { store.jobSummary(job.id) }
                if (capacitySettings != null && initialExecutingParallel > 0) {
                    val unclaimedNow = store.unclaimed(job.id)
                    if (measuredRemainingWithinPayback(summaryLazy.value, initialExecutingParallel, unclaimedNow)) {
                        var retiredCold = false
                        for (waiting in active.filter { it.desired == Desired.RUN && !isRunningOrPlaced(it) && !isPendingWarm(it) }) {
                            val placement = store.execution.placement(waiting.id)
                            if (placement.native) continue
                            val source = targets.firstOrNull { !it.native && it.template.nodeClass == placement.nodeClass }
                            val excluded = (placement.pool as? WorkerPool.Cloud)?.excludedNodes.orEmpty()
                            val hasWarm = source != null && backend.hasCapacity(source.template.copy(excludedNodes = source.template.excludedNodes + excluded), waiting.budget)
                            if (!hasWarm && store.execution.loseUnallocatedSession(waiting.id, COLD_GROWTH_UNNEEDED)) {
                                invalidatePrioritySnapshot()
                                retiredCold = true
                            }
                        }
                        if (retiredCold) {
                            sessions = store.execution.sessions(job.id)
                            active = sessions.filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
                        }
                    }
                }
                var keptCpu = 0
                var keptWorkers = 0
                for (session in active.filter { it.desired == Desired.RUN }) {
                    if (keptWorkers >= limit || keptCpu + session.budget.cpuMillis > cpuLimit) store.execution.drain(session.id)
                    else {
                        keptWorkers++
                        keptCpu += session.budget.cpuMillis
                    }
                }
                var admittedSolve = false
                var warmAdmittedParallel = 0
                var unplacedColdCpu = active.filter { solve ->
                    solve.desired == Desired.RUN && !isRunningOrPlaced(solve) && !isPendingWarm(solve) &&
                        !store.execution.placement(solve.id).native
                }.sumOf { it.budget.cpuMillis }
                var deferredCloudSolveToSupplement = false
                val canSupplement = spec.isBench && buildTarget == null && !recipeSummary.hasBenchReplay &&
                    spec.host != Experiments.LAB_HOST && !Placement.localOnly(spec, current.origin, Placement.cloudSchedule(current.origin, schedules))
                val rejectedSupplemental by lazy { store.execution.rejectedSupplementalPreparations(job.id) }
                if (active.size < limit) {
                    fun solving(enforcement: CpuEnforcement) = sessions.filter { session -> session.executionClass == ExecutionClass.SOLVE &&
                        session.desired != Desired.STOP && store.execution.placement(session.id).enforcement == enforcement }
                    fun cloudSessions() = solving(CpuEnforcement.HARD_QUOTA)
                    for (index in active.size until limit) {
                        if (!backend.mayStartSolve()) break
                        if (deferredPriority != null && current.priority < deferredPriority && asyncGeneration() != passGeneration) return
                        var livePending = pending
                        if (index > active.size) {
                            val refreshed = store.jobHeader(job.id) ?: break
                            if (!refreshed.setupDone || refreshed.cancelRequested || refreshed.paused || refreshed.status.isTerminal) break
                            if (store.unclaimed(job.id) == 0) break
                            livePending = store.plans.pendingRowCount(job.id)
                            val liveCount = sessions.count { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
                            if (liveCount >= minOf(this.settings.maxSessionsPerJob, livePending)) break
                        }
                        val liveSolves = sessions.filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
                        val coveredRows = liveSolves.sumOf { (it.budget.parallel / rowWidth).coerceAtLeast(1) }
                        val remainingRows = livePending - coveredRows
                        if (remainingRows <= 0) break
                        val remainingSlots = remainingRows * rowWidth
                        val remainingCpu = cpuLimit - liveSolves.sumOf { it.budget.cpuMillis }
                        val reserved = store.execution.nativeReservation(nativeCpu(ExecutionClass.SOLVE))
                        val nativeSessions = solving(CpuEnforcement.ADVISORY_NATIVE)
                        val jobNativeParallel = nativeSessions.sumOf { it.budget.parallel }
                        val ceilings = targets.filter { it.native }.associateWith { nativeCeiling(job.id, it) }
                        val cloudSolves = cloudSessions()
                        val cloudMaxCases = perHostParallel?.let { minOf(remainingSlots, it) } ?: remainingSlots
                        val shrunkCloud = HashSet<String>()
                        fun fitting(target: NomadQueueTarget): ResourceBudget? {
                            if (target.native) {
                                return ceilings[target]?.let { fittingNative(target, it, remainingCpu, reserved.first, reserved.second, jobNativeParallel, remainingSlots) }
                            }
                            val resources = preparationForTarget(target)?.caseResources ?: preparedResources
                            val minMem = buildMemory(target)
                            val full = settings.solveBudgetForResources(target, current, resources,
                                maxCases = cloudMaxCases, cpuCeiling = remainingCpu, minCases = rowWidth, minMemoryMiB = minMem)
                                ?: return null
                            val fullTemplate = target.template.copy(excludedNodes = target.template.excludedNodes + cloudExcludedNodes(target, full, cloudSolves))
                            if (backend.hasCapacity(fullTemplate, full)) return full
                            val warm = bestWarmCloudBudget(settings, target, current, resources, backend.idle(target.template),
                                cloudMaxCases, remainingCpu, rowWidth, minMem, cloudSolves)
                            if (warm != null && warm != full) shrunkCloud += target.template.nodeClass
                            return warm ?: full
                        }
                        val fitted = targets.mapNotNull { target ->
                            // A per-host cap needs the previous cloud placement bound before deciding which hosts still have
                            // parallel slots. Without one, the job's sessions place together, bounded by its CPU limit.
                            if (!target.native && this.settings.perHostParallel != null && cloudSolves.any { it.node == null }) return@mapNotNull null
                            if (target.native && ceilings[target] == null) return@mapNotNull null
                            fitting(target)?.takeIf { it.cpuMillis <= remainingCpu }?.let { target to it }
                        }.toMap()
                        val ordered = orderedForSolve(fitted.keys.toList(), { buildMemory(it) == 0 },
                            shrunk = { !it.native && it.template.nodeClass in shrunkCloud },
                            excludedNodes = { cloudExcludedNodes(it, fitted.getValue(it), cloudSolves) }) { fitted.getValue(it) }
                        val executingParallel = initialExecutingParallel + pendingWarmParallel + warmAdmittedParallel
                        val (target, budget) = ordered.map { it to fitted.getValue(it) }.firstOrNull { (target, budget) ->
                            if (!target.native) {
                                val excluded = cloudExcludedNodes(target, budget, cloudSolves)
                                val template = if (excluded.isEmpty()) target.template else target.template.copy(excludedNodes = target.template.excludedNodes + excluded)
                                val warm = backend.hasCapacity(template, budget)
                                (warm || allowsColdSolveGrowth(job.id, executingParallel, unplacedColdCpu + budget.cpuMillis,
                                    store.unclaimed(job.id), summaryLazy, solveNow)) &&
                                    cloudMayRun(target, current, budget, settings, backlog, boundJobs, targets.any { it.native },
                                        excludedNodes = excluded)
                            } else {
                                reserved.first + budget.cpuMillis <= checkNotNull(ceilings[target]) &&
                                    reserved.second + budget.memoryMiB <= target.template.budget.memoryMiB
                            }
                        } ?: break
                        // For bench jobs eligible for supplemental preparation, prepare a cloud architecture once (reusing
                        // AcceptedBuilds when cached) rather than launching multiple source-building solve sessions that each
                        // compile independently on different nodes and never publish reusable archives.
                        if (canSupplement && !target.native && buildMemory(target) > 0 &&
                            fitsPreparation(settings, target) &&
                            ExecutionStore.platformPreparation(target.os, target.arch) !in rejectedSupplemental &&
                            (sessions.any { it.executionClass == ExecutionClass.PREPARE && it.desired != Desired.STOP } ||
                                backend.hasCapacity(target.template.copy(excludedNodes = target.template.excludedNodes + cloudExcludedNodes(target, budget, cloudSolves)), budget) ||
                                (capacitySettings != null && (remainingRows > (budget.parallel / rowWidth).coerceAtLeast(1) || liveSolves.isEmpty())))) {
                            deferredCloudSolveToSupplement = true
                            break
                        }
                        val targetPrepSummary = preparationForTarget(target) ?: preparation
                        val targetPrep = fullPreparation(targetPrepSummary.iteration)
                        val targetCases = casesFor(targetPrepSummary.iteration)
                        val bundles = fullBundlesLazy.value
                        val needsSourceInputs = (targetPrep.sharedSourceInputs.isNotEmpty() || targetPrep.sourceInputs != null) &&
                            bundles.filter { it.os == target.os && it.arch == target.arch }.any { bundle ->
                                if (bundle.build != null) true else {
                                    val held = bundle.files.associate { it.path to it.sha256 }
                                    val required = targetPrep.sharedSourceInputs.map { it.file } + targetPrep.sourceInputs?.files.orEmpty()
                                    required.any { file -> held[file.path] != file.sha256 }
                                }
                            }
                        val manifest = WorkManifest(UUID.randomUUID().toString(), settings.release, spec, recipeSummary.arms, targetCases, bundles, budget,
                            inputCorpus = targetPrep.corpus, sharedInputs = targetPrep.sharedInputs,
                            sharedSourceInputs = if (needsSourceInputs) targetPrep.sharedSourceInputs else emptyList(),
                            sourceInputs = if (needsSourceInputs) targetPrep.sourceInputs else null)
                        val excluded = cloudExcludedNodes(target, budget, cloudSolves)
                        val placedOnWarm = target.native || backend.hasCapacity(
                            if (excluded.isEmpty()) target.template else target.template.copy(excludedNodes = target.template.excludedNodes + excluded),
                            budget,
                        )
                        backend.enqueue(job.id, manifest, target.template.copy(budget = budget, nativeCapacity = nativeCapacity(target, ExecutionClass.SOLVE),
                            nativeBuildsApart = target.native && config.buildCores > 0, excludedNodes = target.template.excludedNodes + excluded, perHostParallel = this.settings.perHostParallel, environment = target.template.environment + ("LAB_WORKER_MAX_CONCURRENT_BUILDS" to this.settings.maxConcurrentBuildsPerNode.toString())),
                            settings.workerApi)
                        invalidatePrioritySnapshot()
                        sessions = store.execution.sessions(job.id)
                        admittedSolve = true
                        if (placedOnWarm) {
                            warmAdmittedParallel += budget.parallel
                            warmAdmittedSolves[manifest.session] = solveNow
                        } else if (!target.native) unplacedColdCpu += budget.cpuMillis
                    }
                }
                // If this job's existing preparation(s) pinned it to a platform that currently lacks capacity (e.g. Mac
                // occupied by a higher-priority local run, or a cloud node closed/Spot-short/quota-limited leaving
                // unplaced solves waiting) while other compatible platforms exist in the spec, prepare another platform
                // so idle or eligible nodes can pick up remaining rows.
                val liveSolvesNow = sessions.filter { it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP }
                val hasUnplacedWaitingSolve = liveSolvesNow.any { solve ->
                    if (solve.allocation != null || solve.node != null || backend.isPlacedOnReadyNode(solve.nomadJobId)) return@any false
                    val placement = store.execution.placement(solve.id)
                    if (placement.native) true else {
                        val source = targets.firstOrNull { !it.native && it.template.nodeClass == placement.nodeClass }
                        source == null || !backend.hasCapacity(source.template, solve.budget)
                    }
                }
                if (((!admittedSolve && liveSolvesNow.size < limit) || hasUnplacedWaitingSolve || deferredCloudSolveToSupplement) && canSupplement) {
                    fun hasPrebuiltPlatform(target: NomadQueueTarget): Boolean = acceptedPreparations.any { prep ->
                        val expectedIter = ExecutionStore.platformPreparation(target.os, target.arch)
                        val matchesTags = prep.caseResources?.let { NodeTags.matches(NodeSelector(require = it.requiredTags), target.capabilities) } != false
                        matchesTags && (prep.iteration == expectedIter || recipeSummary.arms.all { arm ->
                            prep.bundles.any { it.commit == arm.sha && it.os == target.os && it.arch == target.arch && it.build == null }
                        })
                    }
                    admitSupplementalPreparation(current, spec, recipeSummary, recipeBundles, { fullRecipeLazy.value },
                        { fullPreparation(ExecutionStore.PREPARATION) }, settings, specSolveTargets, ::hasPrebuiltPlatform,
                        sessions, liveSolvesNow, targets, activeJobs, backlog, boundJobs, ::preparationBudget, ::preparationAvailable,
                        allowColdCloudGrowth = deferredCloudSolveToSupplement)
                }
            } catch (failure: Exception) {
                if (failure is InterruptedException) throw failure
                if (failure is IllegalArgumentException && failure.rejectsAdmission) {
                    store.execution.failIfActive(job.id, "Nomad preparation/admission: ${failure.message?.take(1024)}")
                } else System.err.println("nomad queue job ${job.id}: ${describeFailure(failure)}; will retry")
            }
        }
        } finally {
            passActiveJobs = emptyList()
            passSchedules = emptyList()
            invalidatePrioritySnapshot()
        }
    }

    /**
     * The accepted builds [job]'s preparation on [target] may reuse ([AcceptedBuilds]), one per commit that has one. Null
     * defers the preparation: a build of a commit without one is being prepared by another job, on [target]'s platform,
     * and its archive will be offered here once accepted. A job waits so at most [BUILD_WAIT_MS], then builds itself.
     */
    private fun reusableBuilds(job: Job, active: List<Job>, arms: List<PlannedArm>, bundles: List<WorkerBundle>, target: NomadQueueTarget,
                               at: Long = clock.now()): List<ReusableBuild>? {
        val sources = arms.map { it.sha }.distinct().mapNotNull { sha ->
            bundles.firstOrNull { it.commit == sha && it.os == target.os && it.arch == target.arch && it.build != null }
        }
        val keys = sources.associateWith(::buildRecipeKey)
        val found = keys.mapNotNull { (_, key) -> acceptedBuilds.find(key, at) }
        val missing = keys.filterKeys { source -> found.none { it.bundle.commit == source.commit } }.values.toSet()
        if (missing.isEmpty() || at - waitingForBuild.getOrPut(job.id) { at } >= BUILD_WAIT_MS) return found
        if (!buildInFlight(job, active, missing, target)) return found
        if (waitingForBuild[job.id] == at) println("nomad queue job ${job.id}: waiting for an identical build another job is preparing")
        return null
    }

    /** Whether another active job's cloud preparation, which reports its builds, is building one of [keys] for [target]'s platform. */
    private fun buildInFlight(job: Job, active: List<Job>, keys: Set<String>, target: NomadQueueTarget): Boolean =
        active.asSequence().filter { it.id != job.id && !it.setupDone && it.experiment.repository == job.experiment.repository }.take(32).any { other ->
            store.execution.sessions(other.id).any { session ->
                if (session.executionClass != ExecutionClass.PREPARE || session.desired != Desired.RUN) return@any false
                val placement = store.execution.placement(session.id)
                val platform = settings.targets.firstOrNull { it.template.nodeClass == placement.nodeClass }
                if (placement.native || platform != null && (platform.os != target.os || platform.arch != target.arch)) return@any false
                val manifest = runCatching { store.execution.manifest(session.id) }.getOrNull() ?: return@any false
                manifest.reusableBuilds != null && manifest.bundles.any {
                    it.build != null && it.os == target.os && it.arch == target.arch && buildRecipeKey(it) in keys
                }
            }
        }

    /**
     * Whether [job]'s plan is already known at admission: an accepted selection under each repository arm's key, as a
     * worker on this machine's shared input store would compute it from [sources]. Only reported: preparation still
     * looks the plan up and verifies it, and a worker on another store simply misses. One primary-key read per arm.
     */
    private fun admissionSelection(job: Long, spec: ExperimentSpec, arms: List<PlannedArm>, release: String, sources: Map<String, String>) {
        try {
            val bench = spec.work.bench ?: return
            val corpus = SharedInputs.environment()?.let { "shared:${it.identity}" } ?: "local"
            val repositoryArms = BenchRuns.planningArms(arms)
            val keys = repositoryArms.mapNotNull { arm -> sources[arm.sha]?.let {
                BenchSelections.key(release, spec.repository, bench, BenchRuns.request(bench, arm.arm), corpus, it) } }
            val cases = store.execution.acceptedSelectionCases(keys.distinct())
            println("nomad selection at admission: job=$job known=${keys.count { it in cases }}/${repositoryArms.size}" +
                (cases.values.maxOrNull()?.let { " cases=$it" } ?: ""))
        } catch (failure: Exception) { println("nomad selection at admission: job=$job not read: ${failure.message?.take(200)}") }
    }

    private fun cloudPriority(settings: NomadQueueSettings): CloudPriority =
        CloudPriority(store, settings.targets, capacitySettings?.pools?.mapTo(hashSetOf()) { it.nodeClass })

    private fun fitsPreparation(settings: NomadQueueSettings, target: NomadQueueTarget): Boolean {
        return settings.fitsPreparation(target, if (target.native) config.nativePreparationCores * 1000 else Int.MAX_VALUE)
    }

    private fun preparationBudgetFor(settings: NomadQueueSettings, target: NomadQueueTarget,
                                     idle: MutableMap<String, List<Pair<Long, Long>>>, minMemoryMiB: Int = 0): ResourceBudget {
        val floor = settings.preparationBudget(target, minMemoryMiB)
        if (target.native) return floor
        return settings.idlePreparationBudget(target, floor, idle.getOrPut(target.template.nodeClass) { idleCapacity(target) },
            this.settings.maxConcurrentBuildsPerNode)
    }

    private fun nativePreparationFits(jobId: Long, target: NomadQueueTarget, budget: ResourceBudget): Boolean =
        preparationCeiling(jobId, target)?.let { ceiling ->
            store.execution.nativeReservation(nativeCpu(ExecutionClass.PREPARE)).let { held ->
                held.first + budget.cpuMillis <= ceiling && held.second + budget.memoryMiB <= target.template.budget.memoryMiB
            }
        } == true

    /** Lowest-priority unbound cloud preparation holding a compiler slot on [nodeClass] that [job] may preempt. */
    private fun preemptibleCloudPreparation(job: Job, active: List<Job>, nodeClass: String): ExecutionStore.PendingCloudSession? {
        val byId = active.associateBy { it.id }
        return store.execution.pendingCloudSessions()
            .filter { it.executionClass != ExecutionClass.SOLVE && it.nodeClass == nodeClass && it.node == null }
            .mapNotNull { session -> byId[session.jobId]?.takeIf { it.id != job.id && it.priority < job.priority }?.let { session to it } }
            .minWithOrNull(compareBy<Pair<ExecutionStore.PendingCloudSession, Job>> { it.second.priority }.thenByDescending { it.second.id })
            ?.first
    }

    /**
     * Hand off an unallocated cloud preparation when the local machine has room, or move it off a full cloud pool to
     * another compatible cloud target that already has ready capacity. The frozen manifest is kept without re-running
     * source publication ([ExecutionStore.pendingPreparationRetry]).
     */
    private fun handoffPendingPreparation(job: Job, spec: ExperimentSpec, schedules: List<Schedule>,
                                          queueRecipe: NomadQueueSettings, runtime: NomadWorkerRuntime,
                                          pending: ExecutionSession, active: List<Job>,
                                          backlog: List<Job>, boundJobs: Set<Long>) {
        // Already assigned to a node by Nomad (e.g. pulling image before worker registration): keep it.
        if (pending.node != null || backend.isPlacedOnReadyNode(pending.nomadJobId)) return
        val frozen = store.execution.manifest(pending.id)
        val prepQueue = runtime.preparationQueue(queueRecipe, frozen.release) ?: return
        val candidates = prepQueue.matching(spec, job.origin, Placement.cloudSchedule(job.origin, schedules),
            WorkerPreparation.capabilities(spec.nodeTags))
            .filter { if (it.native) spec.host != Experiments.AWS_HOST else spec.host != Experiments.LAB_HOST }
            .filter { fitsPreparation(prepQueue, it) }
        val contract = frozen.bundles.map { it.build?.preparation }.distinct().singleOrNull()
        val selector = contract?.selector(spec.nodeTags) ?: spec.nodeTags
        val required = frozen.bundles.flatMap { it.build?.let { build -> build.preparation?.requiredTags ?: build.requiredTags }.orEmpty() }.toSet()
        val compatible = candidates.filter { target ->
            NodeTags.matches(selector, target.capabilities) &&
                NodeTags.matches(NodeSelector(require = required), target.capabilities) &&
                frozen.arms.all { arm -> frozen.bundles.any { it.commit == arm.sha && it.os == target.os && it.arch == target.arch } }
        }
        val prepMemoryFloor = prepQueue.preparationMemoryFloorMiB(frozen.bundles)
        val sized = prepQueue.sizedPreparationTargets(compatible, prepMemoryFloor, frozen.bundles)
        if (sized.isEmpty()) return
        val idle = mutableMapOf<String, List<Pair<Long, Long>>>()
        fun targetPrepBudget(target: NomadQueueTarget): ResourceBudget {
            val floor = maxOf(prepMemoryFloor, prepQueue.cloudBuildMemoryFloorMiB(target, frozen.bundles.filter { it.os == target.os && it.arch == target.arch }))
            return preparationBudgetFor(prepQueue, target, idle, floor)
        }
        val snapshot = freshSnapshot()
        val pools = capacitySettings?.pools.orEmpty().associateBy { it.nodeClass }
        val now = clock.now()
        val sourcePlacement = store.execution.placement(pending.id)
        val sourceClass = sourcePlacement.nodeClass
        val sourceExcluded = (sourcePlacement.pool as? WorkerPool.Cloud)?.excludedNodes.orEmpty()
        val source = sized.firstOrNull { !it.native && it.template.nodeClass == sourceClass }
        val sourceWarm = source?.let { warmBilling(it, pending.budget, snapshot, pools, now, sourceExcluded) } ?: WarmBilling.NONE
        if (sourceWarm == WarmBilling.PAID_BLOCK || sourceWarm == WarmBilling.STANDARD) return
        val congested = congestedClasses()
        val solveBacklog = pendingSolveBacklog(job, active)
        fun warmAlternative(states: Set<WarmBilling>, allowCongested: Boolean = false): Boolean = sized.any { target ->
            !target.native && target.template.nodeClass != sourceClass &&
                (allowCongested || target.template.nodeClass !in congested) &&
                (solveBacklog[target.template.nodeClass] ?: 0) < PREPARED_SOLVE_BACKLOG_LIMIT &&
                cloudPriorityAllows(prepQueue, job.id, target.template.nodeClass) &&
                warmBilling(target, targetPrepBudget(target), snapshot, pools, now) in states &&
                (backend.canPrepare(target.template, this.settings.maxConcurrentBuildsPerNode) ||
                    preemptibleCloudPreparation(job, active, target.template.nodeClass) != null)
        }
        if (warmAlternative(setOf(WarmBilling.PAID_BLOCK, WarmBilling.STANDARD))) {
            if (store.execution.moveUnallocatedPreparation(job.id, pending.id, WARM_CLOUD_ALTERNATIVE, WARM_CLOUD_COOLDOWN_MS, now)) invalidatePrioritySnapshot()
            return
        }
        val nativeTarget = sized.firstOrNull { it.native }
        val nativeSolveReady = config.buildCores == 0 || nativeTarget?.let { nativeSolveAvailable(job, it, prepQueue) } == true
        val limited = quotaLimitedClasses()
        val short = shortClasses()
        if (nativeTarget != null && nativeSolveReady) {
            val budget = targetPrepBudget(nativeTarget)
            if (backend.canPrepare(nativeTarget.template, this.settings.maxConcurrentBuildsPerNode) &&
                nativePreparationFits(job.id, nativeTarget, budget)) {
                if (store.execution.moveUnallocatedPreparation(job.id, pending.id, "placement-native-capacity", 0L, now)) invalidatePrioritySnapshot()
                return
            }
        }
        if (sourceWarm == WarmBilling.NEAR_ROLLOVER) return
        if (warmAlternative(setOf(WarmBilling.NEAR_ROLLOVER))) {
            if (store.execution.moveUnallocatedPreparation(job.id, pending.id, WARM_CLOUD_ALTERNATIVE, WARM_CLOUD_COOLDOWN_MS, now)) invalidatePrioritySnapshot()
            return
        }
        fun hasColdCloudAlternative(): Boolean = sized.any { target ->
            !target.native && target.template.nodeClass != sourceClass &&
                target.template.nodeClass !in short && target.template.nodeClass !in limited &&
                (solveBacklog[target.template.nodeClass] ?: 0) < PREPARED_SOLVE_BACKLOG_LIMIT &&
                cloudMayRun(target, job, targetPrepBudget(target),
                    prepQueue, backlog, boundJobs, localCandidate = false) &&
                (backend.canPrepare(target.template, this.settings.maxConcurrentBuildsPerNode) ||
                    preemptibleCloudPreparation(job, active, target.template.nodeClass) != null)
        }
        if (sourceClass in short && hasColdCloudAlternative()) {
            if (store.execution.moveUnallocatedPreparation(job.id, pending.id, SPOT_ALTERNATIVE, SpotFallback.RETRY_SPOT_MS, now)) invalidatePrioritySnapshot()
            return
        }
        val sourceQuotaBlocked = sourceClass in limited && run {
            val sourcePool = capacitySettings?.pools?.singleOrNull { it.nodeClass == sourceClass }
            val staticallyUnlaunchable = sourcePool != null && capacitySettings.maxNodesFor(sourcePool) == 0
            staticallyUnlaunchable || pending.id in quotaWaitingSessions()
        }
        if (sourceQuotaBlocked && hasColdCloudAlternative()) {
            if (store.execution.moveUnallocatedPreparation(job.id, pending.id, QUOTA_ALTERNATIVE, WARM_CLOUD_COOLDOWN_MS, now)) invalidatePrioritySnapshot()
            return
        }
        if ((sourceClass in short || sourceQuotaBlocked) &&
            warmAlternative(setOf(WarmBilling.PAID_BLOCK, WarmBilling.STANDARD), allowCongested = true)) {
            if (store.execution.moveUnallocatedPreparation(job.id, pending.id, WARM_CLOUD_ALTERNATIVE, WARM_CLOUD_COOLDOWN_MS, now)) invalidatePrioritySnapshot()
            return
        }
        if (nativeTarget != null && (sourceClass in short || sourceQuotaBlocked) &&
            !shouldDeferSaturatedNative(job, sized, nativeSolveReady, prepQueue, active, backlog, boundJobs,
                short, limited, congested, solveBacklog, snapshot, pools, now, ::targetPrepBudget)) {
            val budget = targetPrepBudget(nativeTarget)
            if (backend.canPrepare(nativeTarget.template, this.settings.maxConcurrentBuildsPerNode) &&
                nativePreparationFits(job.id, nativeTarget, budget)) {
                if (store.execution.moveUnallocatedPreparation(job.id, pending.id, "placement-native-capacity", 0L, now)) invalidatePrioritySnapshot()
            }
        }
    }

    /**
     * Prepare an additional platform `(os, arch)` for an already-prepared bench job whose primary preparation emitted
     * platform-specific `requiredTags` (such as a staged native MiniZinc compiler) when its currently prepared platform(s)
     * cannot take more work and another compatible platform is ready or eligible.
     */
    private fun admitSupplementalPreparation(
        job: Job, spec: ExperimentSpec, recipeSummary: ManifestSummary, recipeBundles: List<BundleSummary>,
        fullRecipe: () -> WorkManifest, fullPrimary: () -> PreparationResult, settings: NomadQueueSettings,
        specSolveTargets: List<NomadQueueTarget>, hasPrebuiltPlatform: (NomadQueueTarget) -> Boolean,
        sessions: List<ExecutionSession>, liveSolves: List<ExecutionSession>, readyTargets: List<NomadQueueTarget>,
        active: List<Job>, backlog: List<Job>, boundJobs: Set<Long>,
        preparationBudget: (NomadQueueTarget, Int, List<BundleDescriptor>) -> ResourceBudget,
        preparationAvailable: (NomadQueueTarget, Boolean, Int, List<BundleDescriptor>) -> Boolean,
        allowColdCloudGrowth: Boolean = false,
    ) {
        if (sessions.any { it.executionClass == ExecutionClass.PREPARE && it.desired != Desired.STOP }) return
        val rejected = store.execution.rejectedSupplementalPreparations(job.id)
        val committedRequired = recipeBundles.flatMap { it.build?.requiredTags.orEmpty() }.toSet()
        val unprepared = specSolveTargets.filter { target ->
            !hasPrebuiltPlatform(target) &&
                fitsPreparation(settings, target) &&
                NodeTags.matches(spec.nodeTags, target.capabilities) &&
                (committedRequired.isEmpty() || NodeTags.matches(NodeSelector(require = committedRequired), target.capabilities)) &&
                ExecutionStore.platformPreparation(target.os, target.arch) !in rejected &&
                recipeSummary.arms.all { arm ->
                    recipeBundles.any { it.commit == arm.sha && it.os == target.os && it.arch == target.arch && it.build != null }
                }
        }
        if (unprepared.isEmpty()) return
        val prepMemoryFloor = settings.preparationMemoryFloorMiB(recipeBundles)
        val sized = settings.sizedPreparationTargets(unprepared, prepMemoryFloor, recipeBundles)
        if (sized.isEmpty()) return
        val short = shortClasses()
        val limited = quotaLimitedClasses()
        val congested = congestedClasses()
        val snapshot = freshSnapshot()
        val pools = capacitySettings?.pools.orEmpty().associateBy { it.nodeClass }
        val now = clock.now()
        // If an active solve is already making progress (bound, or pending on an unblocked cloud pool), only spill to
        // warm idle capacity on another platform rather than spinning up cold nodes of a second architecture.
        val hasProgressingSolve = liveSolves.any { solve ->
            if (solve.allocation != null) true else {
                val placement = store.execution.placement(solve.id)
                placement.native || (placement.nodeClass !in short && placement.nodeClass !in limited)
            }
        }
        fun targetBundles(target: NomadQueueTarget) = recipeBundles.filter { it.os == target.os && it.arch == target.arch }
        val reuseEnabled = settings.reuseAcceptedBuilds && spec.isBench && recipeSummary.schemaVersion >= 9
        val recipe by lazy(fullRecipe)
        val acceptedHits = if (!reuseEnabled) emptyMap() else sized.filterNot { it.native }
            .map { it.os to it.arch }.distinct().associateWith { (os, arch) ->
                recipe.arms.map { it.sha }.distinct().count { sha ->
                    val source = recipe.bundles.firstOrNull { it.commit == sha && it.os == os && it.arch == arch && it.build != null }
                    source != null && acceptedBuilds.find(buildRecipeKey(source), now) != null
                }
            }
        val nativeSolveReady = config.buildCores == 0 || sized.firstOrNull { it.native }?.let { nativeSolveAvailable(job, it, settings) } == true
        val localCandidate = readyTargets.any { it.native } || sized.any { it.native }
        val target = orderedForPreparation(sized, nativeSolveReady, { acceptedHits[it.os to it.arch] ?: 0 }) {
            preparationBudget(it, prepMemoryFloor, targetBundles(it))
        }.firstOrNull { candidate ->
            val budget = preparationBudget(candidate, prepMemoryFloor, targetBundles(candidate))
            if (candidate.native && !nativeSolveReady) return@firstOrNull false
            if (hasProgressingSolve && !allowColdCloudGrowth && !candidate.native &&
                warmBilling(candidate, budget, snapshot, pools, now) !in setOf(WarmBilling.PAID_BLOCK, WarmBilling.STANDARD)) {
                return@firstOrNull false
            }
            preparationAvailable(candidate, localCandidate, prepMemoryFloor, targetBundles(candidate))
        } ?: return
        val reusable = if (reuseEnabled && !target.native)
            reusableBuilds(job, active, recipe.arms, recipe.bundles, target) ?: return else null
        val budget = preparationBudget(target, prepMemoryFloor, targetBundles(target))
        val prepSlots = preparationSlots(target, congested)
        if (!target.native && !backend.canPrepare(target.template, this.settings.maxConcurrentBuildsPerNode)) {
            val victim = preemptibleCloudPreparation(job, active, target.template.nodeClass) ?: return
            if (!store.execution.loseUnallocatedSession(victim.id, "priority") ||
                !backend.canPrepare(target.template, this.settings.maxConcurrentBuildsPerNode)) {
                invalidatePrioritySnapshot()
                return
            }
            invalidatePrioritySnapshot()
        }
        val primary = fullPrimary()
        val session = UUID.randomUUID().toString()
        val prepIter = ExecutionStore.platformPreparation(target.os, target.arch)
        val manifest = WorkManifest(session, settings.release, spec, recipe.arms, emptyList(), recipe.bundles, budget,
            preparationTimeoutSec = settings.preparationTimeoutSec,
            inputCorpus = primary.corpus, sharedInputs = primary.sharedInputs,
            reusableBuilds = reusable, selectionSources = recipe.selectionSources)
        backend.enqueue(job.id, manifest, target.template.copy(budget = manifest.budget, nativeCapacity = nativeCapacity(target, ExecutionClass.PREPARE),
            nativeBuildsApart = target.native && config.buildCores > 0, targetOs = target.os, targetArch = target.arch,
            environment = target.template.environment + ("LAB_WORKER_MAX_CONCURRENT_BUILDS" to prepSlots.toString())),
            settings.workerApi, preparationIteration = prepIter,
            preparationAdmissionLimit = this.settings.maxConcurrentBuildsPerNode)
        invalidatePrioritySnapshot()
        waitingForBuild.remove(job.id)
    }

    /**
     * Match priority and the pool's growth eligibility; lower-priority local work may still reuse compatible warm nodes
     * once no higher-priority job has an unallocated cloud session competing for them. A job the local machine is among
     * the candidates for ([localCandidate]) waits for that machine first: no cloud node is started for it until it (or
     * an equal-or-lower-priority waiting local-eligible job in the backlog) is [NomadQueueSettings.localFirstMs] old,
     * so the cloud works through a piled-up queue in priority order.
     */
    private fun cloudMayRun(target: NomadQueueTarget, job: Job, budget: ResourceBudget,
                            settings: NomadQueueSettings = this.settings,
                            active: List<Job> = emptyList(), boundJobs: Set<Long> = emptySet(),
                            localCandidate: Boolean = false,
                            excludedNodes: Set<String> = emptySet()): Boolean {
        if (target.native) return true
        if (!cloudPriorityAllows(settings, job.id, target.template.nodeClass)) return false
        val template = if (excludedNodes.isEmpty()) target.template
            else target.template.copy(excludedNodes = target.template.excludedNodes + excludedNodes)
        if (backend.hasCapacity(template, budget)) return true
        val pool = capacitySettings?.pools?.singleOrNull { it.nodeClass == target.template.nodeClass }
        if (pool == null && capacitySettings != null) return false
        val eligible = pool == null || job.priority >= pool.minPriority || !Placement.localEligible(job.experiment, config.localNodeTags)
        if (!eligible) return false
        // A job the clock places in the future has waited for nothing yet.
        if (localCandidate && !localFirstElapsed(job, target, pool, active, boundJobs)) return false
        return true
    }

    private fun measuredRemainingWithinPayback(job: Job?, executingParallel: Int, unclaimedCases: Int): Boolean {
        if (job == null || executingParallel <= 0 || job.timed < COLD_GROWTH_MIN_MEASURED) return false
        val meanCaseMs = job.timedMs.toDouble() / job.timed
        val remainingWallMs = unclaimedCases.toDouble() * meanCaseMs / executingParallel.toDouble()
        return remainingWallMs <= COLD_NODE_PAYBACK_MS
    }

    /**
     * Whether [jobId] justifies opening a cold (unplaced) cloud solve session that triggers launching a new VM.
     * Warm ready nodes and native cores bypass this gate. A job with no running/warm-admitted solve capacity yet is
     * never held back. Once workers are already running on warm/native capacity:
     * - If at least [COLD_GROWTH_MIN_MEASURED] cases have timed and already-running workers will finish the remaining
     *   unclaimed cases within [COLD_NODE_PAYBACK_MS], cold VM growth is blocked.
     * - Before [COLD_GROWTH_MIN_MEASURED] cases finish and within [COLD_FANOUT_PROBE_MS], cap unplaced cold demand to
     *   one node's worth (`2 * maxSessionVcpus`, at least 8 vCPUs) so fast jobs already running on warm capacity do
     *   not burst-launch multiple cold nodes before their first cases measure themselves.
     */
    private fun allowsColdSolveGrowth(jobId: Long, executingParallel: Int, projectedColdCpuMillis: Int,
                                      unclaimedCases: Int, summary: Lazy<Job?>, now: Long): Boolean {
        if (capacitySettings == null || executingParallel <= 0) {
            if (executingParallel <= 0) firstRunningSolveAt.remove(jobId)
            return true
        }
        val started = firstRunningSolveAt.getOrPut(jobId) { now }
        val job = summary.value
        if (job != null && job.timed >= COLD_GROWTH_MIN_MEASURED) {
            return !measuredRemainingWithinPayback(job, executingParallel, unclaimedCases)
        }
        if (now - started >= COLD_FANOUT_PROBE_MS) return true
        val probeColdCapMillis = maxOf(8000, Math.multiplyExact(this.settings.maxSessionVcpus, 2000))
        return projectedColdCpuMillis <= probeColdCapMillis
    }

    private fun localFirstElapsed(job: Job, target: NomadQueueTarget, pool: CapacityPool?,
                                  active: List<Job>, boundJobs: Set<Long>): Boolean {
        val now = clock.now()
        if ((now - job.createdAt).coerceAtLeast(0) >= this.settings.localFirstMs) return true
        return active.any { other ->
            other.id != job.id && other.priority <= job.priority && other.id !in boundJobs &&
                other.experiment.host == HostPlacement.AUTO &&
                Placement.localEligible(other.experiment, config.localNodeTags) &&
                (now - other.createdAt).coerceAtLeast(0) >= this.settings.localFirstMs &&
                (pool == null || other.priority >= pool.minPriority) &&
                NodeTags.market(other.experiment.nodeTags) == target.market &&
                NodeTags.matches(other.experiment.nodeTags, target.capabilities) &&
                (!other.setupDone || store.unclaimed(other.id) > 0)
        }
    }

    /**
     * What each running node of cloud [target] has free for a new preparation: its sampled free CPU and memory less all
     * that live sessions of its class whose worker has not registered ask for, as if they would all land on it. Solves
     * already placed keep their reservations, and work waiting to be placed is never outgrown by a preparation. One
     * placed since the last sample counts twice for a few seconds, which only keeps a preparation smaller.
     */
    private fun idleCapacity(target: NomadQueueTarget): List<Pair<Long, Long>> {
        val nodes = backend.idle(target.template)
        if (nodes.isEmpty()) return nodes
        val waiting = store.execution.liveSessions().filter { it.allocation == null }
            .map { it to store.execution.placement(it.id) }
            .filter { (_, placement) -> !placement.native && placement.nodeClass == target.template.nodeClass }
        val cpu = waiting.sumOf { (session, _) -> session.budget.cpuMillis.toLong() }
        val memory = waiting.sumOf { (session, _) -> session.budget.memoryMiB.toLong() }
        return nodes.map { (free, freeMemory) -> (free - cpu).coerceAtLeast(0) to (freeMemory - memory).coerceAtLeast(0) }
    }

    private fun nativeCpu(executionClass: ExecutionClass): NativeCpu = NativeCpu.of(executionClass, config.buildCores > 0)

    private fun nativeCapacity(target: NomadQueueTarget, executionClass: ExecutionClass): ResourceBudget? {
        if (!target.native) return null
        val cores = if (nativeCpu(executionClass) == NativeCpu.BUILDS) config.buildCores else config.cores
        return ResourceBudget(cores * 1000, target.template.budget.memoryMiB)
    }

    /** [nativeCeiling] for job [id]'s preparation: on cores of its own it leaves solves no headroom, though it still
     *  waits while higher-ranked work needs the machine. */
    private fun preparationCeiling(id: Long, target: NomadQueueTarget): Long? =
        nativeCeiling(id, target)?.let { if (config.buildCores > 0) config.buildCores * 1000L else it }

    /**
     * The most native CPU, in thousandths of a core, the native worker may hold in all once job [id] takes a share of
     * [target]: the local cores, less the headroom it leaves a measured run ranked above it
     * ([NomadQueueSettings.nativeHeadroomCores], [NomadQueueSettings.confirmationHeadroomCores], [NativePriority.headroom]).
     * Null when it may not use [target] now.
     */
    private fun nativeCeiling(id: Long, target: NomadQueueTarget): Long? =
        if (!nativeAllowed(id)) null
        else NativePriority(store, settings.nativeHeadroomCores, settings.confirmationHeadroomCores,
            config.nativePreparationCores * 1000, config.maxParallel, settings.maxVcpusPerJob,
            settings.perHostParallel, settings.maxSessionsPerJob,
            config.cores * 1000L, target.template.budget.memoryMiB.toLong(),
            settings.caseMemoryMiB, settings.sessionMemoryMiB, settings, config.buildCores > 0)
            .headroom(id, target.capabilities)?.let { config.cores * 1000L - it }

    private fun freshSnapshot(): CapacitySnapshot? =
        capacitySnapshot()?.takeIf { it.healthy && it.ageMs in 0..CapacityCollector.FRESH_MS }

    /** The node classes of the pools in [spotShortages] or the fresh capacity snapshot's Spot shortages. */
    private fun shortClasses(): Set<String> {
        val short = spotShortages() + freshSnapshot()?.spotShortages.orEmpty()
        if (short.isEmpty()) return emptySet()
        return capacitySettings?.pools.orEmpty().filter { it.id in short }.mapTo(hashSetOf()) { it.nodeClass }
    }

    /** Node classes whose pool cannot launch another node within its quotaGroup (statically or in the fresh snapshot). */
    private fun quotaLimitedClasses(): Set<String> {
        val settings = capacitySettings ?: return emptySet()
        val limited = freshSnapshot()?.quotaLimitedPools.orEmpty()
        return settings.pools.filter { pool ->
            pool.id in limited || settings.maxNodesFor(pool) == 0
        }.mapTo(hashSetOf()) { it.nodeClass }
    }

    /** Session IDs explicitly waiting on capacity or vCPU quota in the fresh capacity decision. */
    private fun quotaWaitingSessions(): Set<String> =
        freshSnapshot()?.decision?.waiting.orEmpty()
            .filter { it.reason == "capacity or vCPU limit" }
            .mapTo(hashSetOf()) { it.request }

    /**
     * Solves of [job] waiting on a pool whose quota group cannot launch another node are given up when another
     * compatible cloud target can grow, so admission places them on the alternative group ([ordered]). Only sessions
     * reported as waiting on quota in the fresh decision or pinned to a statically unlaunchable pool are moved, so
     * sessions already covered by a booting node are never churned.
     */
    private fun leaveQuotaLimited(job: Job, targets: List<NomadQueueTarget>, sessions: List<ExecutionSession>,
                                  settings: NomadQueueSettings, active: List<Job>, boundJobs: Set<Long>,
                                  prebuilt: (NomadQueueTarget) -> Boolean = { true },
                                  budget: (NomadQueueTarget) -> ResourceBudget): List<ExecutionSession>? {
        val limited = quotaLimitedClasses().ifEmpty { return null }
        val short = shortClasses()
        val poolsByClass = capacitySettings?.pools.orEmpty().associateBy { it.nodeClass }
        val waitingOnQuota = quotaWaitingSessions()
        val unblocked = targets.filter { !it.native && it.template.nodeClass !in short && it.template.nodeClass !in limited &&
            cloudMayRun(it, job, budget(it), settings, active, boundJobs) }
        if (unblocked.isEmpty()) return null
        val waitingSolves = sessions.filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN && it.allocation == null }
        val moves = waitingSolves.mapNotNull { waiting ->
            val placement = store.execution.placement(waiting.id)
            if (placement.native || placement.nodeClass !in limited) return@mapNotNull null
            val sourcePool = poolsByClass[placement.nodeClass]
            val staticallyUnlaunchable = sourcePool != null && capacitySettings?.maxNodesFor(sourcePool) == 0
            if (!staticallyUnlaunchable && waiting.id !in waitingOnQuota) return@mapNotNull null
            val source = targets.firstOrNull { !it.native && it.template.nodeClass == placement.nodeClass } ?: return@mapNotNull null
            if (!staticallyUnlaunchable && prebuilt(source) && unblocked.none(prebuilt)) return@mapNotNull null
            val sourceExcluded = (placement.pool as? WorkerPool.Cloud)?.excludedNodes.orEmpty()
            waiting.id.takeUnless {
                backend.hasCapacity(source.template.copy(excludedNodes = source.template.excludedNodes + sourceExcluded), waiting.budget)
            }
        }
        if (moves.isEmpty() || !store.execution.moveUnallocatedSolves(job.id, moves, QUOTA_ALTERNATIVE, WARM_CLOUD_COOLDOWN_MS, clock.now())) return null
        invalidatePrioritySnapshot()
        return store.execution.sessions(job.id)
    }

    /**
     * Solves of [job] still waiting for a node of a Spot pool its provider cannot fill are given up when another of the
     * job's cloud [targets] can be filled, so admission places them there ([ordered]) instead of waiting or buying
     * on-demand. A ready node of their own class with room keeps them. Returns the job's sessions when any left, at
     * most once per job in [SpotFallback.RETRY_SPOT_MS], so two short pools never trade a session back and forth.
     */
    private fun leaveShortage(job: Job, targets: List<NomadQueueTarget>, sessions: List<ExecutionSession>,
                              settings: NomadQueueSettings, active: List<Job>, boundJobs: Set<Long>,
                              budget: (NomadQueueTarget) -> ResourceBudget): List<ExecutionSession>? {
        val short = shortClasses().ifEmpty { return null }
        if (targets.none { !it.native && it.template.nodeClass !in short && cloudMayRun(it, job, budget(it), settings, active, boundJobs) }) return null
        val waitingSolves = sessions.filter { it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN && it.allocation == null }
        val moves = waitingSolves.mapNotNull { waiting ->
            val placement = store.execution.placement(waiting.id)
            if (placement.native || placement.nodeClass !in short) return@mapNotNull null
            val source = targets.firstOrNull { !it.native && it.template.nodeClass == placement.nodeClass } ?: return@mapNotNull null
            waiting.id.takeUnless { backend.hasCapacity(source.template, waiting.budget) }
        }
        if (moves.isEmpty() || !store.execution.moveUnallocatedSolves(job.id, moves, SPOT_ALTERNATIVE, SpotFallback.RETRY_SPOT_MS, clock.now())) return null
        invalidatePrioritySnapshot()
        return store.execution.sessions(job.id)
    }

    private fun cloudExcludedNodes(target: NomadQueueTarget, budget: ResourceBudget, cloudSolves: List<ExecutionSession>): Set<String> =
        if (target.native || this.settings.perHostParallel == null) emptySet()
        else cloudSolves.filter { it.node != null }
            .groupBy { checkNotNull(it.node) }.filterValues { hosted ->
                hosted.sumOf { it.budget.parallel.toLong() } + budget.parallel > this.settings.perHostParallel
            }.keys

    /**
     * Largest solve budget for [job] on cloud [target] that fits inside one of [nodes]'s free `(cpuMillis, memoryMiB)`
     * pairs (and passes [NomadBackend.hasCapacity] after [cloudExcludedNodes]), or null if no warm node fits.
     */
    private fun bestWarmCloudBudget(
        settings: NomadQueueSettings, target: NomadQueueTarget, job: Job,
        resources: com.eignex.lab.bench.BenchResources?, nodes: List<Pair<Long, Long>>,
        maxCases: Int, cpuCeiling: Int, rowWidth: Int, minMemoryMiB: Int,
        cloudSolves: List<ExecutionSession>,
    ): ResourceBudget? = nodes.asSequence().mapNotNull { (freeCpu, freeMem) ->
        val cpuCap = minOf(cpuCeiling.toLong(), freeCpu).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val memCap = freeMem.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        settings.solveBudgetForResources(target, job, resources, maxCases = maxCases,
            cpuCeiling = cpuCap, memoryCeiling = memCap, minCases = rowWidth, minMemoryMiB = minMemoryMiB)
    }.filter { cand ->
        cand.cpuMillis <= cpuCeiling &&
            backend.hasCapacity(target.template.copy(excludedNodes = target.template.excludedNodes + cloudExcludedNodes(target, cand, cloudSolves)), cand)
    }.maxWithOrNull(compareBy<ResourceBudget> { it.parallel }.thenBy { it.cpuMillis })

    /**
     * Solves of [job] still waiting unplaced on a cloud pool with no free room for their budget move to a compatible
     * cloud target (including a smaller warm gap on the same or another pool) that already has ready capacity and
     * allows [job]'s priority, at most once per [WARM_CLOUD_COOLDOWN_MS]. Never downgrades a prebuilt solve onto a
     * source-building pool.
     */
    private fun moveToWarmCloud(
        job: Job, targets: List<NomadQueueTarget>, sessions: List<ExecutionSession>,
        settings: NomadQueueSettings, prebuilt: (NomadQueueTarget) -> Boolean = { true },
        warmBudget: (NomadQueueTarget, List<Pair<Long, Long>>, Int, List<ExecutionSession>) -> ResourceBudget?,
    ): List<ExecutionSession>? {
        val waitingSolves = sessions.filter {
            it.executionClass == ExecutionClass.SOLVE && it.desired == Desired.RUN &&
                it.allocation == null && it.node == null && !backend.isPlacedOnReadyNode(it.nomadJobId)
        }
        if (waitingSolves.isEmpty()) return null
        val cloudSolves = sessions.filter {
            it.executionClass == ExecutionClass.SOLVE && it.desired != Desired.STOP &&
                store.execution.placement(it.id).enforcement == CpuEnforcement.HARD_QUOTA
        }
        val eligibleTargets = targets.filter { !it.native && cloudPriorityAllows(settings, job.id, it.template.nodeClass) }
        if (eligibleTargets.isEmpty()) return null
        val idleByClass = eligibleTargets.associate { target ->
            val excluded = if (this.settings.perHostParallel == null) emptySet() else cloudSolves.filter { it.node != null }
                .groupBy { checkNotNull(it.node) }.filterValues { hosted ->
                    hosted.sumOf { it.budget.parallel.toLong() } >= this.settings.perHostParallel
                }.keys
            target.template.nodeClass to backend.idle(target.template.copy(excludedNodes = target.template.excludedNodes + excluded)).toMutableList()
        }
        val moves = mutableListOf<String>()
        for (waiting in waitingSolves) {
            val placement = store.execution.placement(waiting.id)
            if (placement.native) continue
            val source = targets.firstOrNull { !it.native && it.template.nodeClass == placement.nodeClass }
            val sourcePrebuilt = source != null && prebuilt(source)
            val sourceExcluded = (placement.pool as? WorkerPool.Cloud)?.excludedNodes.orEmpty()
            if (source != null && backend.hasCapacity(source.template.copy(excludedNodes = source.template.excludedNodes + sourceExcluded), waiting.budget)) {
                continue
            }
            val candidate = eligibleTargets
                // Never downgrade a prebuilt waiting solve to a warm pool of another architecture that would recompile from source.
                .filter { !sourcePrebuilt || prebuilt(it) }
                .sortedWith(compareBy<NomadQueueTarget> { !prebuilt(it) }.thenBy { it.template.nodeClass == placement.nodeClass })
                .firstNotNullOfOrNull { target ->
                    val nodes = idleByClass[target.template.nodeClass].orEmpty()
                    val fit = warmBudget(target, nodes, waiting.budget.cpuMillis, cloudSolves) ?: return@firstNotNullOfOrNull null
                    val bestIndex = nodes.withIndex()
                        .filter { (_, cap) -> cap.first >= fit.cpuMillis && cap.second >= fit.memoryMiB }
                        .minByOrNull { (_, cap) -> cap.first - fit.cpuMillis }
                        ?.index ?: return@firstNotNullOfOrNull null
                    Triple(target.template.nodeClass, bestIndex, fit)
                } ?: continue
            val (cls, idx, fit) = candidate
            val nodes = idleByClass.getValue(cls)
            val (freeCpu, freeMem) = nodes[idx]
            nodes[idx] = (freeCpu - fit.cpuMillis).coerceAtLeast(0L) to (freeMem - fit.memoryMiB).coerceAtLeast(0L)
            moves += waiting.id
        }
        if (moves.isEmpty() || !store.execution.moveUnallocatedSolves(job.id, moves, WARM_CLOUD_ALTERNATIVE, WARM_CLOUD_COOLDOWN_MS, clock.now())) return null
        invalidatePrioritySnapshot()
        return store.execution.sessions(job.id)
    }

    private enum class WarmBilling { PAID_BLOCK, STANDARD, NEAR_ROLLOVER, NONE }

    /**
     * Billing-increment state of ready nodes with room for [budget] on [target]:
     * [WarmBilling.PAID_BLOCK] when an hourly-billed node outside its retirement window fits (sunk cost, zero marginal cost),
     * [WarmBilling.NEAR_ROLLOVER] when every fitting node is inside its retirement window (placing work risks a new hour),
     * [WarmBilling.STANDARD] for per-second warm nodes or without fresh launch metadata, [WarmBilling.NONE] when cold.
     */
    private fun warmBilling(target: NomadQueueTarget, budget: ResourceBudget, snapshot: CapacitySnapshot?,
                            pools: Map<String, CapacityPool>, now: Long,
                            excludedNodes: Set<String> = emptySet()): WarmBilling {
        if (target.native) return WarmBilling.NONE
        val template = if (excludedNodes.isEmpty()) target.template
            else target.template.copy(excludedNodes = target.template.excludedNodes + excludedNodes)
        val fitting = backend.fittingCapacityIds(template, budget)
        if (fitting.isEmpty()) return WarmBilling.NONE
        val pool = pools[target.template.nodeClass]
        if (pool?.billingIncrementMs == null || snapshot == null) return WarmBilling.STANDARD
        val prefix = "${pool.id}:"
        val launchedByCapId = snapshot.nodes.asSequence()
            .filter { it.pool == pool.id && it.state == CapacityNodeState.READY && it.id.startsWith(prefix) && it.launchedAt != null }
            .associate { it.id.removePrefix(prefix) to it.launchedAt!! }
        val matched = fitting.map { it?.let(launchedByCapId::get) }
        return when {
            matched.any { it != null && !pool.inBillingRetirementWindow(it, now) } -> WarmBilling.PAID_BLOCK
            matched.all { it != null && pool.inBillingRetirementWindow(it, now) } -> WarmBilling.NEAR_ROLLOVER
            else -> WarmBilling.STANDARD
        }
    }

    /** Cloud node classes that already have unallocated solve sessions waiting for capacity. */
    private fun congestedClasses(): Set<String> =
        store.execution.pendingCloudSessions()
            .filter { it.executionClass == ExecutionClass.SOLVE && it.node == null }
            .mapNotNullTo(hashSetOf()) { it.nodeClass }

    /** Distinct already-prepared jobs of priority >= [job] waiting with unallocated cloud solves per node class. */
    private fun pendingSolveBacklog(job: Job, active: List<Job>): Map<String, Int> {
        val priorities = active.associate { it.id to it.priority }
        return store.execution.pendingCloudSessions()
            .asSequence()
            .filter { it.executionClass == ExecutionClass.SOLVE && it.node == null && it.jobId != job.id }
            .filter { (priorities[it.jobId] ?: Int.MIN_VALUE) >= job.priority }
            .mapNotNull { session -> session.nodeClass?.let { it to session.jobId } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, ids) -> ids.distinct().size }
    }

    /**
     * Per-node build slots for [target]: cap congested cloud pools to 1 concurrent build per node so two 3-vCPU builds
     * never strand 2 vCPUs on an 8-vCPU node while 4-vCPU auto-packed solve sessions wait.
     */
    private fun preparationSlots(target: NomadQueueTarget, congested: Set<String>): Int =
        if (!target.native && target.template.nodeClass in congested) 1 else this.settings.maxConcurrentBuildsPerNode

    /**
     * Whether the native worker's solve budget currently has room for a solve session of [job] on [target], after
     * reserving expected solve capacity for any other job already preparing natively (so concurrent auto jobs do not
     * pile onto Mac build cores and lock platform-bound plans to macOS).
     */
    private fun nativeSolveAvailable(job: Job, target: NomadQueueTarget, settings: NomadQueueSettings): Boolean {
        val ceiling = nativeCeiling(job.id, target) ?: return false
        val (reservedCpu, reservedMemory) = store.execution.nativeReservation(nativeCpu(ExecutionClass.SOLVE))
        val inFlightNativePreps = store.execution.liveSessions().count {
            it.jobId != job.id && it.executionClass == ExecutionClass.PREPARE && store.execution.placement(it.id).native
        }
        val expectedPerPrep = settings.solveBudget(target, job, maxCases = config.maxParallel,
            cpuCeiling = ceiling.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())?.cpuMillis?.toLong() ?: MIN_SOLVE_CPU_MILLIS.toLong()
        val expectedPrepSolveCpu = inFlightNativePreps.toLong() * expectedPerPrep
        return settings.solveBudget(target, job, maxCases = config.maxParallel,
            cpuCeiling = (ceiling - reservedCpu - expectedPrepSolveCpu).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
            memoryCeiling = (target.template.budget.memoryMiB - reservedMemory).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()) != null
    }

    private fun preparationTier(
        target: NomadQueueTarget, budget: ResourceBudget, nativeSolveReady: Boolean,
        short: Set<String>, quotaLimited: Set<String>, congested: Set<String>,
        snapshot: CapacitySnapshot?, pools: Map<String, CapacityPool>, now: Long,
    ): Int = if (target.native) {
        if (nativeSolveReady) 2 else SATURATED_NATIVE_TIER
    } else {
        val cls = target.template.nodeClass
        val warmCongested = cls in congested
        // Spot shortages and quota limits only block launching new nodes, never reusing already-ready warm capacity.
        when (warmBilling(target, budget, snapshot, pools, now)) {
            WarmBilling.PAID_BLOCK -> if (!warmCongested) 0 else 5
            WarmBilling.STANDARD -> if (!warmCongested) 1 else 5
            WarmBilling.NEAR_ROLLOVER -> if (!warmCongested) 3 else 7
            WarmBilling.NONE -> when {
                cls !in short && cls !in quotaLimited && !warmCongested -> 4
                cls !in short && cls !in quotaLimited -> 5
                cls !in short -> 7
                else -> 8
            }
        }
    }

    /**
     * When Mac solve cores are full (with separate build cores) and a compatible cloud pool outranks saturated Mac
     * build cores (ready warm capacity, or an unblocked cold pool eligible once [NomadQueueSettings.localFirstMs]
     * elapses), wait for cloud rather than falling through to Mac build cores and locking the job to macOS.
     */
    private fun shouldDeferSaturatedNative(
        job: Job, sized: List<NomadQueueTarget>, nativeSolveReady: Boolean, settings: NomadQueueSettings,
        active: List<Job>, backlog: List<Job>, boundJobs: Set<Long>,
        short: Set<String>, quotaLimited: Set<String>, congested: Set<String>,
        solveBacklog: Map<String, Int>,
        snapshot: CapacitySnapshot?, pools: Map<String, CapacityPool>, now: Long,
        budget: (NomadQueueTarget) -> ResourceBudget,
    ): Boolean = !nativeSolveReady && sized.any { candidate ->
        if (candidate.native) return@any false
        val cls = candidate.template.nodeClass
        val pool = pools[cls]
        val poolEligible = pool == null || job.priority >= pool.minPriority || !Placement.localEligible(job.experiment, config.localNodeTags)
        val backpressured = poolEligible && (solveBacklog[cls] ?: 0) >= PREPARED_SOLVE_BACKLOG_LIMIT && cls !in short
        if (backpressured) return@any true
        val candidateBudget = budget(candidate)
        preparationTier(candidate, candidateBudget, nativeSolveReady, short, quotaLimited, congested, snapshot, pools, now) < SATURATED_NATIVE_TIER &&
            cloudMayRun(candidate, job, candidateBudget, settings, backlog, boundJobs, localCandidate = false) &&
            (backend.canPrepare(candidate.template, this.settings.maxConcurrentBuildsPerNode) ||
                preemptibleCloudPreparation(job, active, cls) != null)
    }

    /**
     * Order preparation targets: prefer non-retiring, uncongested warm cloud nodes (already-paid hourly blocks first,
     * then per-second warm nodes) so auto jobs reuse idle cloud capacity, produce Linux builds and avoid pinning
     * platform-bound bench plans to the Mac or piling onto a saturated architecture pool; fall back to native when Mac
     * solve cores are free (or before launching cold cloud), then near-rollover hourly nodes, then uncongested cold
     * pools with headroom, then congested/saturated targets, quota-limited and Spot-short pools. Within each tier,
     * prefer cloud architectures that already have accepted builds cached before ranking by lowest cost per case.
     */
    private fun orderedForPreparation(
        targets: List<NomadQueueTarget>, nativeSolveReady: Boolean,
        acceptedBuildHits: (NomadQueueTarget) -> Int = { 0 },
        short: Set<String> = shortClasses(),
        quotaLimited: Set<String> = quotaLimitedClasses(),
        congested: Set<String> = congestedClasses(),
        snapshot: CapacitySnapshot? = freshSnapshot(),
        pools: Map<String, CapacityPool> = capacitySettings?.pools.orEmpty().associateBy { it.nodeClass },
        now: Long = clock.now(),
        budget: (NomadQueueTarget) -> ResourceBudget,
    ): List<NomadQueueTarget> {
        val budgets = targets.associateWith(budget)
        return targets.sortedWith(compareBy<NomadQueueTarget> { target ->
            preparationTier(target, budgets.getValue(target), nativeSolveReady, short, quotaLimited, congested, snapshot, pools, now)
        }.thenByDescending { target -> if (target.native) 0 else acceptedBuildHits(target) }
            .thenBy(nullsLast<Double>()) { pools[it.template.nodeClass]?.hourlyCostPerCase(budgets.getValue(it)) }
            .thenByDescending { it.template.cpuCapacity.logicalCpus }.thenByDescending { it.template.budget.memoryMiB }.thenBy { it.template.nodeClass })
    }

    /**
     * Order solve targets: always prefer prebuilt local or cloud targets over source-building targets (except when the
     * prebuilt pool is in a Spot shortage), ranking already-paid warm hourly blocks ahead of per-second warm nodes,
     * near-rollover hourly nodes, cold pools with quota headroom, and quota-limited pools; within each tier pick lowest
     * cost per case.
     */
    private fun orderedForSolve(
        targets: List<NomadQueueTarget>, prebuilt: (NomadQueueTarget) -> Boolean,
        shrunk: (NomadQueueTarget) -> Boolean = { false },
        excludedNodes: (NomadQueueTarget) -> Set<String> = { emptySet() },
        budget: (NomadQueueTarget) -> ResourceBudget,
    ): List<NomadQueueTarget> {
        val short = shortClasses()
        val quotaLimited = quotaLimitedClasses()
        val snapshot = freshSnapshot()
        val pools = capacitySettings?.pools.orEmpty().associateBy { it.nodeClass }
        val now = clock.now()
        val budgets = targets.associateWith(budget)
        return targets.sortedWith(compareBy<NomadQueueTarget> { target ->
            val ready = prebuilt(target)
            val cls = target.template.nodeClass
            val billing = if (target.native) null else warmBilling(target, budgets.getValue(target), snapshot, pools, now, excludedNodes(target))
            val staticallyUnlaunchable = !target.native && billing == WarmBilling.NONE &&
                pools[cls]?.let { capacitySettings?.maxNodesFor(it) == 0 } == true
            when {
                !target.native && billing == WarmBilling.NONE && (cls in short || staticallyUnlaunchable) -> if (ready) 12 else 13
                ready -> when {
                    target.native -> 0
                    billing == WarmBilling.PAID_BLOCK -> 1
                    billing == WarmBilling.STANDARD -> 2
                    billing == WarmBilling.NEAR_ROLLOVER -> 3
                    cls !in quotaLimited -> 4
                    else -> 5
                }
                else -> when {
                    target.native -> 6
                    billing == WarmBilling.PAID_BLOCK -> 7
                    billing == WarmBilling.STANDARD -> 8
                    billing == WarmBilling.NEAR_ROLLOVER -> 9
                    cls !in quotaLimited -> 10
                    else -> 11
                }
            }
        }.thenBy { shrunk(it) }
            .thenBy(nullsLast<Double>()) { pools[it.template.nodeClass]?.hourlyCostPerCase(budgets.getValue(it)) }
            .thenByDescending { it.template.cpuCapacity.logicalCpus }.thenByDescending { it.template.budget.memoryMiB }.thenBy { it.template.nodeClass })
    }

    private fun plan(job: Job, recipe: WorkManifest, preparation: PreparationResult) {
        config.createJobDir(job.id)
        val spec = recipe.experiment
        // The selection was filtered and approved before the worker resolved/downloaded its files.
        val selections = preparation.selections
        val problems = interleave(selections).distinctBy { it.suite to it.problem }
        require(problems.isNotEmpty()) { "the selection matched no problems the reference filter keeps" }
        val cases = Experiments.cases(problems.size, recipe.arms.size, spec.seeds, spec.repeats, spec.repeatOrder).map { case ->
            case.copy(seed = problems[case.problem].benchCase?.attributes?.get("seed")?.toLongOrNull() ?: case.seed)
        }
        preparation.corpus?.let { bundle ->
            // Key by the extracted file inventory rather than bundle metadata/ZIP hash so distinct commits with an
            // identical corpus share one directory instead of extracting another full copy per run.
            val root = VerifiedCache(config.dataDir.resolve("nomad/check-inputs")).stageSelected(bundle, { true }) { artifacts.open(job.id, bundle.sha256) }
            val link = config.jobDir(job.id).resolve("nomad/prepared-corpus")
            Files.createDirectories(link.parent)
            if (!Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(link, root.toAbsolutePath())
            require(Files.isSymbolicLink(link) && Files.readSymbolicLink(link) == root.toAbsolutePath())
        }
        if (preparation.sharedInputs.isNotEmpty()) {
            val root = requireNotNull(SharedInputs.environment()) { "shared input transport is not configured" }.view(preparation.sharedInputs)
            val link = config.jobDir(job.id).resolve("nomad/prepared-corpus")
            Files.createDirectories(link.parent)
            if (!Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(link, root.toAbsolutePath())
            require(Files.isSymbolicLink(link) && Files.readSymbolicLink(link) == root.toAbsolutePath())
        }
        val checked = if (spec.work.bench?.sourceValidation == true)
            checkedSourcePaths(problems + preparation.armPlans.values.flatMap { plan -> plan.cases.map(BenchRuns::problem) }) else null
        if (checked != null) for (arm in recipe.arms.distinctBy { it.sha }) {
            val built = preparation.bundles.first { it.commit == arm.sha }
            val bundle = checkSource(built, recipe.bundles, checked) { artifacts.regional(job.id, it) }
            val root = VerifiedCache(config.dataDir.resolve("nomad/check-sources")).stageSelected(bundle, checked) { artifacts.open(job.id, bundle.sha256) }
            val link = config.jobDir(job.id).resolve("nomad/prepared-source/${arm.sha}")
            Files.createDirectories(link.parent)
            // A plan from before selected staging links the whole tree; the selected one holds the same checked files.
            if (Files.isSymbolicLink(link) && Files.readSymbolicLink(link) != root.toAbsolutePath()) Files.delete(link)
            if (!Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(link, root.toAbsolutePath())
            require(Files.isSymbolicLink(link) && Files.readSymbolicLink(link) == root.toAbsolutePath())
        }
        val commands = cases.mapIndexed { index, case ->
            val arm = recipe.arms[case.arm].arm
            val problem = problems[case.problem]
            val execution = preparation.armPlans[arm.label]?.cases?.get(case.problem) ?: problem.benchCase
            val command = if (arm.values["backend"] == REFERENCE_BACKEND) Experiments.referenceCommand(config.launcher, problem, arm, case.seed, index)
                else when (val work = spec.work) {
                    is Work.Bench -> "bench ${spec.repository}: ${requireNotNull(execution).id}"
                    is Work.Profile -> ProfileRuns.command("lab-source", spec.repository, work.main, index, "lab-corpus", arm.debug)
                    is Work.Analysis, is Work.Script, Work.Recipe -> error("execution requires a bench manifest or explicit profile")
                }
            CaseCommand(command, execution?.resources?.timeoutSeconds ?: Experiments.profileTimeoutSec(arm), execution?.resources?.cpus ?: arm.cores)
        }
        store.prepareNomad(job.id, recipe.arms, problems, cases, commands)
        recordScheduledFeatures(store, job, problems)
    }
}

/**
 * Persists source classifications declared on a scheduled run's planned problems. Freshness is tracked globally per
 * problem by producing job id, so newer scheduled runs update changed classifications across schedules while older
 * delayed or retried runs never revert newer classifications.
 */
internal fun recordScheduledFeatures(store: Store, job: Job, problems: List<Problem>) {
    if (job.origin !is JobOrigin.Scheduled) return
    val features = problems.mapNotNull(ProblemFeatures::from).distinctBy { it.collection to it.problem }
    store.references.putScheduledFeatures(features, job.id)
}

/**
 * The archive to stage [built]'s [checked] files from. A build archive kept only in the regional store is replaced by
 * this machine's own source archive of the same commit when that holds every checked file with the same content, so
 * checking a cloud job never fetches its whole build; the staged files, and so their cache, are identical.
 */
internal fun checkSource(built: WorkerBundle, sources: List<WorkerBundle>, checked: (String) -> Boolean, regional: (String) -> Boolean): WorkerBundle {
    if (!regional(built.sha256)) return built
    val wanted = built.files.filter { checked(it.path) }.toSet()
    return sources.firstOrNull { source -> source.commit == built.commit && !regional(source.sha256) &&
        source.files.filter { checked(it.path) }.toSet() == wanted } ?: built
}

/**
 * The repository files a check reads from a job's source: each problem's model, data and include directories, and
 * every file of a collection the repository itself ships, which a check may list. Null when checks read none.
 */
internal fun checkedSourcePaths(problems: List<Problem>): ((String) -> Boolean)? {
    fun source(value: String) = value.takeIf { it.startsWith("lab-source/") }?.removePrefix("lab-source/")?.trimEnd('/')
    val files = problems.flatMap { listOfNotNull(it.model, it.data) }.mapNotNull(::source).toSet()
    val dirs = (problems.flatMap { it.includeDirs }.mapNotNull(::source) +
        problems.map { it.collection.trimEnd('/') }.filter { it.startsWith(RepositoryFixtures.REPOSITORY_PREFIX) }).toSet()
    if (files.isEmpty() && dirs.isEmpty()) return null
    return { path -> path in files || dirs.any { path == it || path.startsWith("$it/") } }
}

/** Resolves and verifies source on the coordinator; all builds and selection run in preparation allocations. */
internal class TrustedQueueSources(private val config: Config, private val artifacts: ArtifactStore, private val store: Store) {
    private val sourceCache = SourceBundleCache(config.dataDir.resolve("nomad/source-inputs"), artifacts)
    fun publish(job: Job, targets: List<NomadQueueTarget>, settings: NomadQueueSettings): Pair<List<PlannedArm>, List<WorkerBundle>> {
        val spec = checkNotNull(job.experiment); val mirror = Repositories.mirror(config.paths, spec.repository)
        val directory = config.createJobDir(job.id).resolve("nomad/source"); Files.createDirectories(directory)
        fun git(at: Path, vararg args: String): Pair<Int, String> {
            val log = directory.resolve("git-output.log"); Files.deleteIfExists(log)
            val (code, _) = runProcess(Background.prefix + listOf("git", "-C", at.toString()) + args, timeout = Duration.ofSeconds(120),
                env = mapOf("GIT_TERMINAL_PROMPT" to "0"), log = log.toFile())
            check(code != TIMED_OUT_EXIT) { "source operation timed out" }
            return code to Files.readString(log).take(1024 * 1024).trim()
        }
        fun checked(at: Path, vararg args: String): String = git(at, *args).let { (code, output) -> check(code == 0) { "source operation failed" }; output }
        val url = Repositories.source(spec.repository)
        val trust = Trust.withPages(config.trustedUsers, url, { args -> git(mirror, *args.toTypedArray()) },
            Trust.githubApiPage(config.githubTokenFile.takeIf(Files::isRegularFile)?.let(Files::readString)?.trim()))
        trust.requireRepository(refresh = true)
        if (spec.work.bench?.replayJobs?.isNotEmpty() == true) {
            val arms = Experiments.arms(spec).map { arm ->
                require(CommitSha.isValid(arm.ref)) { "replay refs must be pinned commits" }
                PlannedArm(arm, arm.ref)
            }
            return publishReplay(job, spec, arms)
        }
        Files.createDirectories(mirror.parent)
        withMirrorLock(mirror) {
            if (!Files.exists(mirror)) checked(mirror.parent, "clone", "--mirror", url, mirror.toString())
            checked(mirror, "remote", "set-url", "origin", url)
            checked(mirror, "fetch", "--prune", "origin", "+refs/heads/*:refs/heads/*", "+refs/tags/*:refs/tags/*")
        }
        val arms = Experiments.arms(spec).map { arm ->
            val (exit, sha) = git(mirror, "rev-parse", "--verify", "${arm.ref}^{commit}")
            require(exit == 0) { "source ref '${arm.ref}' was not found in ${spec.repository} after a successful fetch" }
            require(CommitSha.isValid(sha))
            trust.requireCommit(sha, arm.ref)
            PlannedArm(arm, sha)
        }
        val approved = arms.map { it.sha }.toSet()
        val inputs = SourceInputs({ repository, sha -> require(repository == spec.repository && sha in approved); trust.requireRepository() })
        data class BenchDeclaration(val requiredTags: Set<String>, val preparation: WorkerPreparation?,
                                    val sourceHistory: Boolean, val buildTasks: List<String>)
        val declarations = spec.work.bench?.let { bench -> arms.map { it.sha }.distinct().associateWith { sha ->
            val text = committedManifest({ args -> git(mirror, *args) }, sha, bench.manifest)
            val parsed = com.eignex.lab.bench.BenchProtocol.json.parseToJsonElement(text).jsonObject
            val value = parsed["runtime"]
            val runtime = value?.let { com.eignex.lab.bench.BenchProtocol.json.decodeFromJsonElement(BenchRuns.Runtime.serializer(), it) } ?: BenchRuns.Runtime()
            runtime.validate()
            BenchDeclaration(runtime.requiredTags, BenchRuns.preparation(text)?.also { it.target.validateRequirements(runtime.requiredTags) },
                BenchRuns.sourceHistory(text), committedBuildTasks(parsed))
        } }.orEmpty()
        val requirements = declarations.values.flatMap { it.requiredTags }.toSet()
        val contracts = declarations.values.map { it.preparation }.distinct()
        require(contracts.size <= 1) { "preparation contracts differ between comparison arms" }
        val profileTasks = spec.work.profile?.let { ProfileRuns.buildTasks(spec.repository, it) } ?: emptyList()
        val baseBuild = WorkerBuild(profileTasks, settings.preparationTimeoutSec,
            benchManifest = spec.work.bench?.manifest, requiredTags = requirements, preparation = contracts.singleOrNull())
        val platforms = targets.distinctBy { it.os to it.arch }
        val bundles = arms.map { it.sha }.distinct().flatMap { sha ->
            val first = platforms.first()
            val declaration = declarations[sha]
            val includeHistory = declaration?.sourceHistory ?: true
            val build = declaration?.let { baseBuild.copy(tasks = it.buildTasks) } ?: baseBuild
            val sourceBuild = if (!includeHistory && settings.packedSourceSnapshots) build.copy(gitBundle = PackedGitSource.MARKER) else build
            val reused = sourceCache.reuse(job.id, spec.repository, sha, first.os, first.arch, "jdk25", sourceBuild,
                authorize = { require(sha in approved); trust.requireRepository() }, includeHistory = includeHistory) {
                store.activeJobs().asSequence().filter { it.id != job.id && it.experiment.repository == spec.repository }.take(32).flatMap { other ->
                    store.execution.sessions(other.id).asSequence().filter { it.executionClass == ExecutionClass.PREPARE }.mapNotNull { session ->
                        runCatching { other.id to store.execution.manifest(session.id) }.getOrNull()
                    }.flatMap { (owner, manifest) -> manifest.bundles.asSequence().map { owner to it } }
                }
            }
            if (reused != null) {
                println("nomad source reuse: job=${job.id} commit=${sha.take(9)}")
                return@flatMap platforms.map { reused.copy(os = it.os, arch = it.arch) }
            }
            val output = Files.createTempFile(directory, ".source-", ".zip"); Files.delete(output)
            try {
                val bundle = inputs.publish(mirror, spec.repository, sha, first.os, first.arch, "jdk25", sourceBuild, output, includeHistory = includeHistory)
                if (artifacts.reuse(job.id, bundle.sha256) == null) {
                    val offset = artifacts.offset(job.id, bundle.sha256)
                    Files.newInputStream(output).use { stream -> stream.skipNBytes(offset); artifacts.put(job.id, bundle.sha256, Files.size(output), offset, stream) }
                }
                sourceCache.remember(job.id, bundle, Files.size(output))
                platforms.map { bundle.copy(os = it.os, arch = it.arch) }
            } finally { Files.deleteIfExists(output) }
        }
        return arms to bundles
    }
    private fun publishReplay(job: Job, spec: ExperimentSpec, arms: List<PlannedArm>): Pair<List<PlannedArm>, List<WorkerBundle>> {
        val replay = replaySources(store, spec, arms)
        require(replay.isNotEmpty())
        run {
            val sources = replay.values.flatMap { source -> source.preparation.bundles.map { source.job to it } + listOfNotNull(source.preparation.corpus?.let { source.job to it }) }
            for ((jobId, bundle) in sources.distinctBy { it.second.sha256 }) {
                // Workers read a regional build archive by its hash whichever job it came from; nothing to copy.
                if (artifacts.regional(jobId, bundle.sha256)) continue
                // An artifact that is gone refuses the replay; one the store cannot read just now is retried.
                val bytes = try { artifacts.size(jobId, bundle.sha256) }
                catch (failure: java.io.IOException) { throw failure }
                catch (failure: Exception) { throw AdmissionRejected("replay build artifacts are unavailable", failure) }
                val offset = artifacts.offset(job.id, bundle.sha256)
                artifacts.open(jobId, bundle.sha256).use { input ->
                    input.skipNBytes(offset); artifacts.put(job.id, bundle.sha256, bytes, offset, input)
                }
            }
            return arms to replay.values.flatMap { it.preparation.bundles }.filter { bundle -> arms.any { it.sha == bundle.commit } }
                .map { bundle ->
                    if (bundle.tree == null) bundle else {
                        val hold = store.holds.take(bundle.tree.job, JobTrim.HOLD_MS)
                        try { requireNotNull(NativePreparedTrees.environment()).retain(bundle, job.id) }
                        finally { store.holds.release(hold.job, hold.id) }
                    }
                }
                .distinctBy { Triple(it.commit, it.os, it.arch) }
        }
        error("unreachable replay")
    }

}

/** Filter in small database reads so a large catalogue cannot hold the lease/renewal write lock. */
internal fun preparationSelection(store: Store, spec: ExperimentSpec, requested: List<List<Problem>>, active: () -> Unit): List<List<Problem>> {
    when (val work = spec.work) {
        is Work.Bench -> {
            val bench = work.spec
            require(requested.size == 1 && requested.single().isNotEmpty())
            require(requested.single().all { problem -> problem.benchCase?.let { problem == BenchRuns.problem(it) } == true })
            require(requested.single().map { it.benchCase!!.id }.distinct().size == requested.single().size)
            val mode = bench.referenceFilter
            if (mode == ReferenceFilterMode.ANY && bench.referenceFilters.isEmpty() || bench.frozenCases.isNotEmpty()) return requested
            val solver = Experiments.arms(spec).map { it.values["solver"] }.distinct().singleOrNull()
            return requested.map { group ->
                val references = group.map { it.referenceKey }.distinct().chunked(256).flatMap { keys ->
                    active(); store.references.matching(keys, solver, requireBound = true).entries.map { it.key to it.value }
                }.toMap()
                group.filter { problem ->
                    val selectedMode = bench.referenceFilters[problem.suite] ?: mode
                    val budget = problem.benchCase?.attributes?.get("budgetMs")?.toLongOrNull()
                        ?: Experiments.arms(spec).maxOf { it.timeoutMs }
                    selectedMode.keeps(references[problem.referenceKey], budget)
                }
            }
        }
        is Work.Profile -> {
            require(requested == listOf(listOf(Experiments.profileProblem(spec))))
            return requested
        }
        is Work.Analysis, is Work.Script, Work.Recipe ->
            throw IllegalArgumentException("preparation requires a repository bench manifest or explicit profile; legacy solver recipes must be migrated")
    }
}

/**
 * Whether [target]'s workers can record [spec]'s adapter resources. Cloud workers carry GNU time; the native worker
 * is this machine, which records them only with GNU time installed ([AdapterResources.timer], asked through [timer]).
 */
internal fun recordsAdapterResources(target: NomadQueueTarget, spec: ExperimentSpec,
                                     timer: (String) -> Boolean = { AdapterResources.timer(it) != null }): Boolean =
    !target.native || spec.work.bench?.adapterResources != true || timer(target.os)

/**
 * The text of bench [manifest] at commit [sha], read with [git] from the mirror the coordinator just fetched. A commit
 * that lacks the file refuses the job for good ([AdmissionRejected]): no retry makes a path appear in a commit, as when
 * a comparison's arms straddle the manifest's rename. Any other failure stays the lab's own and is retried.
 */
internal fun committedManifest(git: (Array<String>) -> Pair<Int, String>, sha: String, manifest: String): String {
    val (shown, text) = git(arrayOf("show", "$sha:$manifest"))
    if (shown == 0) return text
    val (listed, entry) = git(arrayOf("ls-tree", "--name-only", sha, "--", manifest))
    if (listed == 0 && entry.isEmpty()) throw AdmissionRejected("bench manifest $manifest does not exist at commit ${sha.take(9)}; " +
        "every arm's commit must have the manifest at the submitted path")
    error("source operation failed")
}

/** Committed Gradle build tasks declared by a bench manifest, validated against [WorkerBuild]'s task pattern. */
internal fun committedBuildTasks(manifest: kotlinx.serialization.json.JsonObject): List<String> {
    val tasks = manifest["buildTasks"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
    return tasks.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        .filter { it.matches(Regex(":?[A-Za-z0-9_][A-Za-z0-9_-]*(?::[A-Za-z0-9_][A-Za-z0-9_-]*)*")) && !it.startsWith("-") }
}

/** A job admission refuses for good, saying why: what [rejectsAdmission] reads as deliberate. */
internal class AdmissionRejected(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Whether this failure refuses a job for good: a deliberate validation ([require], [AdmissionRejected]), not a stored
 * submission that failed to parse or a number that failed to read, which are the lab's own faults and are retried.
 */
internal val IllegalArgumentException.rejectsAdmission: Boolean
    get() = this !is kotlinx.serialization.SerializationException && this !is NumberFormatException

/**
 * Per commit of [arms], the bench selection source identity of [spec]'s manifest read from the Git [mirror] the
 * coordinator just fetched ([BenchSelections.committedSource]): local reads only, so admission stays fast and offline.
 * Commits whose manifest does not opt in, and any read failure, are left out; their workers key the built tree.
 */
internal class MirrorBusyException : RuntimeException("git mirror busy")

internal fun committedSelectionSources(mirror: Path, spec: ExperimentSpec, arms: List<PlannedArm>, nonBlocking: Boolean = false): Map<String, String> {
    val bench = spec.work.bench?.takeIf { it.replayJobs.isEmpty() } ?: return emptyMap()
    val read: () -> Map<String, String> = {
        fun git(vararg args: String): String = runGit(mirror.toFile(), args.toList(), Duration.ofSeconds(30))
            .let { (code, output) -> check(code == 0) { "source read failed" }; output }
        arms.map { it.sha }.distinct().mapNotNull { sha ->
            try {
                BenchSelections.committedSource(bench.manifest, git("show", "$sha:${bench.manifest}")) { paths ->
                    git("ls-tree", "--full-tree", sha, "--", *paths.toTypedArray())
                }?.let { sha to it }
            } catch (failure: Exception) {
                println("nomad selection source: commit=${sha.take(9)} not read: ${failure.message?.take(200)}"); null
            }
        }.toMap()
    }
    return if (nonBlocking) tryWithMirrorLock(mirror, read) ?: throw MirrorBusyException()
    else withMirrorLock(mirror, read)
}
