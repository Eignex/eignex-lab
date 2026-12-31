package com.eignex.lab.nomad

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.util.UUID
import com.eignex.lab.util.size

/** Durable outbox delivery and observation. Nomad success alone never completes an experiment. */
class NomadBackend(
    private val store: Store, private val nomad: NomadControl, private val artifacts: ArtifactStore,
    private val jobDirectory: (Long) -> Path, private val workAllowed: () -> Boolean = { true },
    private val checkCase: (Long, Int) -> String? = { _, _ -> "not-required" },
    private val nativeMayClaim: (Long) -> Boolean = { true },
    private val nativeCapacity: ResourceBudget? = null,
    /** Cores native preparations hold apart from [nativeCapacity]'s, which are then the solves' alone; 0 when they share. */
    private val nativeBuildCores: Int = 0,
    private val admit: (WorkManifest, NomadBatchJob) -> Unit = { _, _ -> },
    private val placementPolicy: (JsonObject) -> JsonObject = { it },
    private val workerRuntime: (JsonObject, WorkManifest) -> Pair<JsonObject, WorkManifest> = { job, manifest -> job to manifest },
    private val projectResult: (Long, String, () -> Unit) -> Boolean = { _, _, work -> work(); true },
    private val writeLog: (Long, () -> Unit) -> Boolean = { _, work -> work(); true },
    private val changed: () -> Unit = {},
    private val nativeNodeTags: Set<String>? = null,
    /** Cores work leaves free on the native worker while a measured run ranked above it runs there ([NativePriority]). */
    private val nativeHeadroomCores: Int = 0,
    /** [nativeHeadroomCores] while that run is a confirmation. */
    private val confirmationHeadroomCores: Int = 0,
    private val selectProblems: (Store, ExperimentSpec, List<List<Problem>>, () -> Unit) -> List<List<Problem>> = ::preparationSelection,
    private val solveAllowed: () -> Boolean = { true },
    private val pendingPlacement: (JsonObject, ResourceBudget) -> JsonObject = { job, _ -> job },
    private val cloudPriority: (Long, String?) -> Boolean = { id, nodeClass -> CloudPriority(store).allows(id, nodeClass) },
    private val cloudMayClaim: (Long, String?) -> Boolean = cloudPriority,
    private val onPlacedPending: (Set<String>) -> Unit = {},
    private val nativeMaxParallel: Int? = null,
    private val maxVcpusPerJob: Int? = null,
    private val perHostParallel: Int? = null,
    private val maxSessionsPerJob: Int? = null,
    private val nativeCaseMemoryMiB: Int? = null,
    private val nativeSessionMemoryMiB: Int? = null,
    private val queueSettings: NomadQueueSettings? = null,
    private val observeBudgetMs: Long = DEFAULT_OBSERVE_BUDGET_MS,
    private val nanoTime: () -> Long = System::nanoTime,
    private val wakeReconcile: () -> Unit = changed,
) {
    /**
     * Separate locks isolate queue admission ([enqueue] / [replace]) from long-running reconciliation passes
     * ([reconcile]). Lock order is strictly [reconcileLock] -> [admissionLock] when [reconcile] calls [replace];
     * [enqueue] acquires only [admissionLock] and never waits behind job observation or source checks.
     */
    private val admissionLock = Any()
    private val reconcileLock = Any()
    val logs = WorkerLogs(store, jobDirectory)
    internal val diagnostics = WorkerDiagnostics(store, jobDirectory)
    private val identities = NomadIdentity(nomad::jwks, nomad.namespace)
    private val cpuPlacement = NomadCpuPlacement(nomad)
    private val preparationAdmission = PreparationAdmission(store)
    private val nativePriority = NativePriority(store, nativeHeadroomCores, confirmationHeadroomCores,
        if (nativeBuildCores > 0) nativeBuildCores * 1000 else nativeCapacity?.cpuMillis ?: Int.MAX_VALUE,
        nativeMaxParallel, maxVcpusPerJob, perHostParallel, maxSessionsPerJob,
        nativeCapacity?.cpuMillis?.toLong(), nativeCapacity?.memoryMiB?.toLong(),
        nativeCaseMemoryMiB, nativeSessionMemoryMiB, queueSettings, nativeBuildCores > 0)
    private val reconciler = NomadReconciler(
        store, nomad, jobDirectory, workAllowed, checkCase, placementPolicy, projectResult, writeLog, { nativePriority.allows(it, nativeNodeTags) },
        ::mayStartSolve, ::placement, ::project, { replace(it) }, cloudPriority, onPlacedPending,
        observeBudgetMs = observeBudgetMs, nanoTime = nanoTime, onMoreWork = wakeReconcile,
    )

    /** Separate from volume/acceptance health: a hold never revokes already-owned work. */
    internal fun mayStartSolve(): Boolean = solveAllowed()

    internal fun hasCapacity(template: NomadBatchJob, budget: ResourceBudget): Boolean = cpuPlacement.hasCapacity(template, budget)

    internal fun fittingCapacityIds(template: NomadBatchJob, budget: ResourceBudget): List<String?> =
        cpuPlacement.fittingCapacityIds(template, budget)

    internal fun isPlacedOnReadyNode(nomadJobId: String): Boolean =
        cpuPlacement.isPlacedOnReadyNode(nomadJobId)

    /** Each ready node of [template]'s class and shape: its free thousandths of a vCPU and MiB ([NomadCpuPlacement.idle]). */
    internal fun idle(template: NomadBatchJob): List<Pair<Long, Long>> = cpuPlacement.idle(template)

    internal fun canPrepare(template: NomadBatchJob, limit: Int = template.environment["LAB_WORKER_MAX_CONCURRENT_BUILDS"]?.toIntOrNull() ?: 2): Boolean =
        preparationAdmission.allows(template.nodeClass, template.platform == NomadPlatform.MAC, limit)

    private fun placement(job: JsonObject, budget: ResourceBudget): JsonObject = cpuPlacement.calibrate(
        preparationAdmission.place(placementPolicy(pendingPlacement(PreparationAdmission.clear(job), budget))), budget)

    /** Admission is operator-only until source preparation and the canary gates are connected to normal submissions. */
    fun enqueue(jobId: Long, manifest: WorkManifest, template: NomadBatchJob, api: String,
                expectedPreparationRetry: Long? = null, preparationIteration: String? = null,
                preparationAdmissionLimit: Int = template.environment["LAB_WORKER_MAX_CONCURRENT_BUILDS"]?.toIntOrNull() ?: 2): ExecutionSession = synchronized(admissionLock) {
        check(workAllowed())
        if (manifest.preparationTimeoutSec != null && store.execution.session(manifest.session) == null)
            check(canPrepare(template, preparationAdmissionLimit)) { "waiting for preparation placement" }
        admit(manifest, template)
        require(if (template.platform == NomadPlatform.LINUX) template.command == listOf("worker") else template.command.size == 2 && template.command[1] == "worker")
        if (template.platform == NomadPlatform.MAC) require(Path.of(template.command.first()).isAbsolute && "current" !in Path.of(template.command.first()).map { it.toString() }) { "native workers require a pinned release launcher" }
        val job = store.jobHeader(jobId) ?: error("missing experiment")
        val timeouts = store.commandTimeouts(jobId)
        val jobPlanned = timeouts.isNotEmpty()
        if (manifest.preparationTimeoutSec != null) Experiments.requireExecutable(manifest.experiment)
        require(job.backend == Backend.NOMAD && job.experiment == manifest.experiment)
        Placement.refusal(template.platform, manifest.experiment, job.origin, Placement.cloudSchedule(job.origin, store.schedules.all()))
            ?.let { throw IllegalArgumentException(it) }
        if (manifest.preparationTimeoutSec == null) {
            require(preparationIteration == null)
            require(store.plans.arms(jobId) == manifest.arms && timeouts.keys == manifest.cases.map { it.index }.toSet())
        } else if (preparationIteration == null) {
            require(!job.setupDone && !jobPlanned && manifest.arms.map { it.arm } == Experiments.arms(manifest.experiment))
        } else {
            require(ExecutionStore.isSupplementalPreparation(preparationIteration)) { "invalid supplemental preparation iteration $preparationIteration" }
            require(job.setupDone && jobPlanned && store.plans.arms(jobId) == manifest.arms)
        }
        require(template.budget == manifest.budget)
        val planned = store.plans.casePlan(jobId).associateBy { it.index }
        for (case in manifest.cases) {
            val old = planned.getValue(case.index)
            require(old.problem == case.problem && old.seed == case.seed && old.repeat == case.repeat && old.arm == manifest.arms[case.arm].arm.label)
            require(case.index in timeouts && timeouts[case.index] == case.timeoutSec)
        }
        store.execution.session(manifest.session)?.let { existing ->
            require(existing.jobId == jobId && store.execution.manifest(existing.id) == manifest)
            return@synchronized existing
        }
        val token = ExecutionStore.token()
        val id = manifest.session
        val executionClass = if (manifest.preparationTimeoutSec == null) ExecutionClass.SOLVE else ExecutionClass.PREPARE
        val nomadId = "lab-$jobId-$executionClass-$id-1"
        val original = template.copy(id = nomadId, environment = template.environment + mapOf(
            "LAB_WORKER_EXPERIMENT" to jobId.toString(), "LAB_WORKER_SESSION" to id, "LAB_WORKER_TOKEN" to token,
            "LAB_WORKER_API" to (template.environment["LAB_WORKER_API"] ?: api),
            "LAB_WORKER_RELEASE" to manifest.release, "LAB_WORKER_IDENTITY_FILE" to "${'$'}{NOMAD_TASK_DIR}/lab-worker.jwt",
        )).render(job.priority)
        val withIteration = if (preparationIteration == null) original else {
            val meta = original.getValue("Meta").jsonObject + ("lab_preparation_iteration" to JsonPrimitive(preparationIteration))
            JsonObject(original + ("Meta" to JsonObject(meta)))
        }
        val preparation = if (manifest.preparationTimeoutSec == null) withIteration else PreparationAdmission.mark(withIteration,
            template.environment["LAB_WORKER_MAX_CONCURRENT_BUILDS"]?.toIntOrNull() ?: 2)
        val calibrated = placement(preparation, manifest.budget)
        val payload = authenticatedJob(JsonObject(calibrated + ("Namespace" to JsonPrimitive(nomad.namespace))), id, manifest.release)
        if (executionClass == ExecutionClass.SOLVE) check(mayStartSolve()) { "waiting for result journal drain" }
        store.execution.createSession(id, jobId, executionClass, manifest.release, manifest.budget, token, payload.toString(),
            manifest = Json.encodeToString(manifest),
            expectedPreparationRetry = expectedPreparationRetry).also {
            if (template.platform == NomadPlatform.LINUX) {
                cpuPlacement.recordPending(template.nodeClass, template.cpuCapacity.logicalCpus, template.excludedNodes, manifest.budget)
            }
            changed()
        }
    }

    fun register(id: String, token: String, allocation: String, jwt: String, release: String): WorkManifest {
        check(workAllowed()) { "coordinator volumes unavailable" }
        val session = store.execution.credential(id, token)
        identities.verify(jwt, session, allocation)
        val observed = nomad.allocation(allocation) ?: throw ExecutionFenced("allocation not found")
        if (observed.job != session.nomadJobId || !observed.retained) throw ExecutionFenced("allocation inactive")
        if (!observed.active) {
            store.execution.checkBinding(id, token, allocation, observed.node, release)
            error("allocation reconnecting")
        }
        store.execution.bind(id, token, allocation, observed.node, release)
        return store.execution.manifest(id)
    }

    fun authenticate(id: String, token: String, allocation: String, jwt: String): ExecutionSession {
        val session = store.execution.credential(id, token, allocation)
        identities.verify(jwt, session, allocation)
        if (session.allocation != allocation) throw ExecutionFenced("allocation is not bound")
        return session
    }

    fun claim(id: String, token: String, allocation: String, waitWhenHeld: Boolean = false, claimId: String? = null): IterationClaim? {
        val session = store.execution.session(id) ?: throw ExecutionFenced("unknown session")
        // A retried claim must retain its current iteration even if priorities changed meanwhile. A solve session that
        // must yield (native or bound cloud) takes no new row and drains atomically once its last attempt has ended.
        val placement = store.execution.placement(id)
        val nativeYielding = placement.native && !nativeMayClaimRow(session.jobId)
        val cloudYielding = !placement.native && session.executionClass == ExecutionClass.SOLVE &&
            !cloudMayClaim(session.jobId, placement.nodeClass)
        val yielding = nativeYielding || cloudYielding
        // Read the cached pressure bit at claim allocation, after replaying any existing owner.
        // Production's callback takes no journal monitor and performs no filesystem IO.
        return store.execution.claim(id, token, allocation, allowNewSolve = ::mayStartSolve, waitWhenHeld = waitWhenHeld,
            claimId = claimId, newRows = !yielding, drainWhenIdle = yielding,
            drainReason = if (cloudYielding) "priority" else null)
    }

    fun selectPreparation(owner: AttemptOwner, requested: List<List<Problem>>): List<List<Problem>> {
        check(workAllowed())
        val hash = ExecutionStore.digest(Json.encodeToString(requested))
        store.execution.preparationSelection(owner, hash)?.let { return it }
        val manifest = store.execution.manifest(owner.session)
        val spec = manifest.experiment
        val selected = try {
            if (ExecutionStore.isSupplementalPreparation(owner.iteration)) {
                val session = store.execution.session(owner.session) ?: throw ExecutionFenced("unknown session")
                val primary = store.execution.acceptedPreparation(session.jobId)
                    ?: throw ExecutionFenced("missing primary preparation")
                alignSupplementalSelection(requested, primary.selections)
            } else {
                selectProblems(store, spec, requested) { store.execution.authorize(owner) }.also { groups ->
                    require(groups.any { it.isNotEmpty() }) { "the selection matched no problems the reference filter keeps" }
                }
            }
        } catch (failure: RuntimeException) {
            if (failure is IllegalArgumentException && failure.rejectsAdmission) {
                store.execution.rejectBuild(owner, "problem selection: ${failure.message?.take(1024)}")
                throw ExecutionFenced("problem selection refused")
            }
            if (generateSequence<Throwable>(failure) { it.cause }.any {
                it is ExecutionFenced || it is java.io.IOException || it is java.io.UncheckedIOException ||
                    it is InterruptedException || it is java.util.concurrent.CancellationException || it is WorkerInfrastructureFailure
            }) throw failure
            val location = failure.stackTrace.firstOrNull { it.className.startsWith("com.eignex.lab.") }
            val fingerprint = ExecutionStore.digest("${manifest.release}:$hash:${failure.javaClass.name}:$location")
            val count = store.execution.preparationError(owner, fingerprint)
            if (count >= 3) {
                store.execution.rejectBuild(owner, "problem selection failed $count times with the same coordinator error: ${failure.javaClass.simpleName}: ${failure.message?.take(1024)} at $location; retry after fixing the recipe or coordinator")
                throw ExecutionFenced("repeated problem selection failure")
            }
            throw failure
        }
        check(workAllowed())
        return store.execution.approvePreparationSelection(owner, hash, selected)
    }

    fun commit(owner: AttemptOwner, offered: IterationResult): Boolean {
        check(workAllowed()) { "coordinator volumes unavailable" }
        val session = store.execution.session(owner.session) ?: throw ExecutionFenced("unknown session")
        // Fence before expensive transfer expansion, regional verification, or native prepared-tree scans, and return
        // idempotently when an identical commit is retried after network interruption.
        if (session.executionClass == ExecutionClass.SOLVE) {
            if (store.execution.checkCommitAuthorized(owner, offered)) return true
        } else {
            val alreadyCommitted = store.execution.checkPreparationCommitAuthorized(owner)
            if (alreadyCommitted) {
                val preparation = offered.preparation ?: throw ExecutionFenced("result differs from accepted manifest")
                val approvedKeys = runCatching { store.execution.acceptedPreparationSelection(owner) }.getOrNull()
                    ?.flatten()?.map { it.referenceKey }?.toSet()
                val normalized = offered.copy(preparation = preparation.copy(
                    features = if (approvedKeys != null) preparation.features.filter { ProblemKey(it.collection, it.problem) in approvedKeys } else preparation.features,
                    selectionCache = emptyList(),
                ))
                return store.execution.commit(owner, normalized, offered = normalized)
            }
        }
        val result = expandTransfer(session, offered)
        var accepted = result
        val reusableSelections = mutableListOf<BenchSelectionEntry>()
        require((session.executionClass == ExecutionClass.PREPARE) == (result.preparation != null))
        result.preparation?.let { preparation ->
            val manifest = store.execution.manifest(session.id)
            require(result.cases.isEmpty() && !result.runTimedOut)
            require(preparation.artifacts == result.artifacts.filterKeys { it.startsWith("preparation/") })
            require(preparation.bundles.map { it.commit }.toSet() == manifest.arms.map { it.sha }.toSet())
            require(preparation.bundles.map { Triple(it.commit, it.os, it.arch) }.distinct().size == preparation.bundles.size)
            // Build reports answer an offer of accepted builds, one per built source bundle.
            require(preparation.builds.isEmpty() || manifest.reusableBuilds != null)
            require(preparation.builds.map { it.commit }.distinct().size == preparation.builds.size && preparation.builds.all { built ->
                manifest.bundles.any { it.commit == built.commit && it.os == built.os && it.arch == built.arch && it.build != null }
            }) { "prepared builds differ from the source bundles" }
            val target = manifest.bundles.firstOrNull()?.build?.preparation?.target
            if (target != null) require(preparation.bundles.all(target::matches)) { "prepared output differs from the declared cross-build target" }
            for (bundle in preparation.bundles + listOfNotNull(preparation.corpus, preparation.sourceInputs)) {
                require(bundle.repository == manifest.experiment.repository && bundle.build == null)
                require(manifest.bundles.any { it.commit == bundle.commit && it.os == bundle.os && it.arch == bundle.arch })
                require(bundle.sha256 in preparation.artifacts.values)
                bundle.tree?.let {
                    require(store.execution.placement(session.id).native && it.job == session.jobId) { "prepared tree must belong to the native job" }
                    var nextOwnershipCheck = Long.MIN_VALUE
                    require(requireNotNull(NativePreparedTrees.environment()).valid(bundle) {
                        val at = System.nanoTime()
                        if (at >= nextOwnershipCheck) {
                            store.execution.authorize(owner)
                            nextOwnershipCheck = at + 1_000_000_000
                        }
                    })
                    store.execution.authorize(owner)
                }
            }
            require(manifest.experiment.isBench == (preparation.benchPlan != null))
            preparation.benchPlan?.let { plan ->
                require(preparation.benchDescriptor != null)
                require(preparation.armPlans.isEmpty() && manifest.arms.size == 1 || preparation.armPlans.keys == manifest.arms.map { it.arm.label }.toSet())
                for (armPlan in preparation.armPlans.values) {
                    target?.let { output -> armPlan.cases.forEach { output.validateRequirements(it.resources.requiredTags) } }
                    BenchCases.resources(armPlan)
                    require(BenchRuns.align(plan.cases, armPlan) == armPlan) { "arm plans changed the frozen workloads" }
                    if (manifest.benchReplay == null) BenchRuns.requirePairedControls(plan, armPlan)
                }
                target?.let { output -> plan.cases.forEach { output.validateRequirements(it.resources.requiredTags) } }
                BenchCases.resources(plan)
                require(preparation.selections == listOf(plan.cases.map(BenchRuns::problem)))
            }
            val selected = store.execution.acceptedPreparationSelection(owner)
            if (manifest.experiment.isBench) require(selected == preparation.selections) { "bench plan changed after approval" }
            fun identities(groups: List<List<Problem>>) = groups.map { group -> group.map { Triple(it.suite, it.problem, it.collection) } }
            require(identities(selected) == identities(preparation.selections)) { "prepared files differ from the approved selection" }
            val approvedKeys = selected.flatten().map { it.referenceKey }.toSet()
            // Consumer name filters may also classify substring matches; annotations never expand the approved work.
            accepted = result.copy(preparation = preparation.copy(features = preparation.features.filter {
                ProblemKey(it.collection, it.problem) in approvedKeys
            }, selectionCache = emptyList()))
            // An offered plan must be the one this job accepted, and its corpus inputs ones this job retained.
            require(preparation.selectionCache.map { it.arm }.distinct().size == preparation.selectionCache.size)
            val planningArms = BenchRuns.planningArms(manifest.arms).associateBy { it.arm.label }
            val retained = preparation.sharedInputs.toSet()
            for (entry in preparation.selectionCache) {
                val arm = requireNotNull(planningArms[entry.arm]) { "selection cache names a non-planning arm" }.arm
                val armPlan = requireNotNull(preparation.armPlans[entry.arm]) { "selection cache names an unplanned arm" }
                require(entry.descriptor.id == preparation.benchDescriptor?.id)
                BenchCases.resources(entry.plan)
                val aligned = BenchRuns.align(armPlan.cases, entry.plan)
                // The cache keeps the original planner output; a reference arm runs it with its own CPU and timeout.
                val executionPlan = if (arm.values["backend"] == REFERENCE_BACKEND) BenchRuns.referencePlan(aligned, arm) else aligned
                require(executionPlan == armPlan) { "selection cache differs from the accepted plan" }
                require(retained.containsAll(entry.sharedInputs))
                require(BenchSelections.covering(entry.sharedInputs, BenchSelections.corpusPaths(entry.plan)) != null)
                // A reference-only planner can run on a different platform under the same key as a repository arm.
                // Supplemental platform preparations also skip overwriting the shared selection cache.
                if (arm.values["backend"] != REFERENCE_BACKEND && owner.iteration == ExecutionStore.PREPARATION) reusableSelections += entry
            }
            require(preparation.corpus == null || preparation.sharedInputs.isEmpty())
            require(preparation.sharedInputs.map { it.file.path }.distinct().size == preparation.sharedInputs.size)
            require(preparation.sharedInputs.fold(0L) { total, input -> Math.addExact(total, input.file.bytes) } in 0..32L * 1024 * 1024 * 1024)
            require(preparation.sourceInputs == null || preparation.sharedSourceInputs.isEmpty())
            require(preparation.sharedSourceInputs.map { it.file.path }.distinct().size == preparation.sharedSourceInputs.size)
            require(preparation.sharedSourceInputs.fold(0L) { total, input -> Math.addExact(total, input.file.bytes) } in 0..32L * 1024 * 1024 * 1024)
            preparation.selections.flatten().forEach { p -> (listOfNotNull(p.model, p.data) + p.includeDirs).forEach(::safeRelative) }
            if (ExecutionStore.isSupplementalPreparation(owner.iteration)) {
                val primary = store.execution.acceptedPreparation(session.jobId)
                    ?: throw ExecutionFenced("missing primary preparation")
                validateSupplementalPreparation(primary, preparation, store.plans.casePlan(session.jobId))
            }
        }
        if (result.regionalBlobs.isNotEmpty()) {
            require(session.executionClass == ExecutionClass.SOLVE && result.preparation == null)
            val named = result.artifacts.values.toSet()
            require(result.regionalBlobs.all { (sha, bytes) -> SHA256.matches(sha) && sha in named && bytes in 0..ResultBlobs.MAX_BYTES }) {
                "regional outputs must be this result's own"
            }
        }
        for ((name, sha) in result.artifacts) {
            safeRelative(name)
            val indices = result.cases.map { it.index }
            val allowed = indices.any { index -> name in listOf("$index.out", "$index.err", "$index.exit", "$index.termination") || name.startsWith("cases/$index/") } ||
                name == "nomad/${owner.iteration.replace(':', '-')}-${owner.generation}-resources.json"
            require(allowed || result.preparation?.artifacts?.get(name) == sha && name.startsWith("preparation/")) { "artifact does not belong to this iteration" }
            if (sha !in result.regionalBlobs) artifacts.verify(session.jobId, sha)
        }
        // Only once the cheap checks pass: each costs the regional store a request.
        if (result.regionalBlobs.isNotEmpty()) verifyRegional(result.regionalBlobs)
        val projected = if (session.executionClass == ExecutionClass.SOLVE) {
            val receipt = result.artifacts["nomad/${owner.iteration.replace(':', '-')}-${owner.generation}-resources.json"]
            val observation = receipt?.let { sha -> runCatching {
                artifacts.open(session.jobId, sha).use { input ->
                    val bytes = input.readNBytes(65537)
                    require(bytes.size <= 65536)
                    Json.decodeFromString<ResourceObservation>(bytes.toString(Charsets.UTF_8)).takeIf { it.budget == session.budget }
                }
            }.getOrNull() }
            val measured = store.execution.adapterResources(session.id)
            fun capture(name: String, limit: Int): Pair<String?, String?> {
                val sha = accepted.artifacts[name] ?: return null to null
                val text = runCatching { artifacts.open(session.jobId, sha).use { input ->
                    val bytes = input.readNBytes(limit + 1)
                    require(bytes.size <= limit)
                    bytes.toString(Charsets.UTF_8)
                } }.getOrNull()
                return text to sha
            }
            accepted.cases.associate { case ->
                val (metadata, metadataSha) = if (measured) capture("cases/${case.index}/${AdapterResources.RECEIPT}", AdapterResources.LIMIT * 2) else null to null
                val (raw, rawSha) = if (measured) capture("cases/${case.index}/${AdapterResources.RAW}", AdapterResources.LIMIT) else null to null
                val physical = ComparisonExecution.record(case.record, observation, receipt, session.release, case.maxRssKiB)
                case.index to if (measured) AdapterResources.project(physical, true, metadata, metadataSha, raw, rawSha, case.command) else physical
            }
        } else emptyMap()
        return store.execution.commit(owner, accepted, projectRecord = { case ->
            if (case.index in projected) projected[case.index] else case.record
        }, benchSelections = reusableSelections, offered = if (result === offered) accepted else offered).also { changed() }
    }

    /**
     * [offered] as a worker that sends compact records ([RecordTransfer]) meant it: each compact record whole again, its
     * provenance one this coordinator keeps, and each derived `out/result.json` written from its record as that case's
     * artifact. Both marks are unset in what is returned, which is accepted as if the worker had sent it so.
     */
    private fun expandTransfer(session: ExecutionSession, offered: IterationResult): IterationResult {
        if (offered.cases.none { it.compactRecord || it.derivedResult }) return offered
        require(session.executionClass == ExecutionClass.SOLVE && offered.preparation == null) { "only solves send compact records" }
        val bench = offered.cases.any { it.derivedResult } && store.execution.isBenchSession(session.id)
        val named = offered.artifacts.toMutableMap()
        val cases = offered.cases.map { case ->
            val record = if (case.compactRecord) RecordTransfer.inflate(requireNotNull(case.record), store.plans::provenanceOf) else case.record
            if (case.derivedResult) {
                require(bench) { "only bench results are written from their records" }
                val name = RecordTransfer.resultName(case.index)
                require(name !in named) { "a derived result was also sent" }
                val bytes = requireNotNull(record?.let(RecordTransfer::resultFile)) { "the record holds no bench result" }
                require(bytes.size <= INLINE_BYTES) { "a derived result exceeds an inline output" }
                val sha = sha256Hex(bytes)
                artifacts.putAll(session.jobId, mapOf(sha to bytes))
                named[name] = sha
            }
            case.copy(record = record, compactRecord = false, derivedResult = false)
        }
        return offered.copy(cases = cases, artifacts = named)
    }

    /**
     * One pass over every session, intent and job. Passes never overlap: the source checks [checkCase] starts are keyed
     * by case and shared between passes (the coordinator's single check thread and its map of checks in flight), and a
     * second pass at once would only start a case's check again, never lose or mix one, but it would race the first on
     * every intent it delivers.
     */
    fun reconcile() = synchronized(reconcileLock) { reconciler.reconcile() }

    private fun nativeCpu(executionClass: ExecutionClass): NativeCpu = NativeCpu.of(executionClass, nativeBuildCores > 0)

    /** The native reservation's limits a session on [pool] holds to: its own, else the native worker's capacity. */
    private fun nativeLimits(pool: WorkerPool.Native, executionClass: ExecutionClass): Pair<Long, Long>? {
        val capacity = if (nativeCpu(executionClass) == NativeCpu.BUILDS) nativeBuildCores * 1000L else nativeCapacity?.cpuMillis?.toLong()
        val cpu = listOfNotNull(pool.cpuLimit, capacity).minOrNull() ?: return null
        val memory = listOfNotNull(pool.memoryLimit, nativeCapacity?.memoryMiB?.toLong()).minOrNull() ?: return null
        return cpu to memory
    }

    /**
     * Whether the native worker may take up job [jobId] now: the runner is idle, no update waits, and it comes first
     * ([NativePriority]). Then the CPU, in thousandths of a core, it must leave unreserved beside everything the native
     * worker holds ([NativePriority.headroom]); null when it may not.
     */
    private fun nativeHeadroom(jobId: Long): Long? =
        if (store.localBusy() || !nativeMayClaim(jobId)) null else nativePriority.headroom(jobId, nativeNodeTags)

    /**
     * Whether a native session of job [jobId] may take a new row: the native worker may take up the job, and all it holds
     * leaves the job's headroom free. Work admitted before a measured run ranked above it started then yields between
     * rows, and comes back within the headroom.
     */
    private fun nativeMayClaimRow(jobId: Long): Boolean {
        val headroom = nativeHeadroom(jobId) ?: return false
        val capacity = nativeCapacity?.cpuMillis?.toLong() ?: return true
        return headroom == 0L || store.execution.nativeReservation(nativeCpu(ExecutionClass.SOLVE)).first + headroom <= capacity
    }

    /** Keep the persisted runtime when no approved launchers are available for readmission across targets. */
    internal fun retryPreparationOnPriorTarget(retry: PreparationRetry) {
        val previous = checkNotNull(store.execution.session(retry.session))
        check(previous.executionClass == ExecutionClass.PREPARE)
        replace(previous, expectedPreparationRetry = retry.event)
    }

    private fun replace(previous: ExecutionSession, expectedPreparationRetry: Long? = null) = synchronized(admissionLock) {
        if (!workAllowed()) return@synchronized
        val replacingSolve = previous.id.takeIf { previous.executionClass == ExecutionClass.SOLVE }
        if (replacingSolve != null && !mayStartSolve()) return@synchronized
        // Admission and reconciliation run on separate loops: if admission already opened a live session
        // after our snapshot saw every previous session stopped, do not create a duplicate replacement.
        if ((replacingSolve != null || (previous.executionClass == ExecutionClass.PREPARE && expectedPreparationRetry == null)) &&
            store.execution.sessions(previous.jobId).any { it.executionClass == previous.executionClass && it.desired != Desired.STOP }) return@synchronized
        val previousPool = store.execution.placement(previous.id).pool
        if (previousPool is WorkerPool.Native) {
            val cpu = nativeCpu(previous.executionClass)
            // Headroom keeps solves' cores free; a preparation on cores of its own takes none of them.
            val headroom = (nativeHeadroom(previous.jobId) ?: return@synchronized).takeUnless { cpu == NativeCpu.BUILDS } ?: 0L
            val limit = nativeLimits(previousPool, previous.executionClass)
            if (limit == null) {
                if (store.execution.nativeOwnedByAnother(previous.jobId)) return@synchronized
            } else {
                val held = store.execution.nativeReservation(cpu)
                if (held.first + previous.budget.cpuMillis + headroom > limit.first || held.second + previous.budget.memoryMiB > limit.second) return@synchronized
            }
        }
        val submitted = Json.parseToJsonElement(store.execution.submission(previous.id)).jsonObject
        val priorPlacement = SessionPlacement.of(submitted)
        val limit = priorPlacement.preparationSlots ?: 2
        val id = UUID.randomUUID().toString(); val token = ExecutionStore.token()
        val (runtime, manifest) = workerRuntime(submitted,
            store.execution.manifest(previous.id).copy(session = id))
        val preparation = if (previous.executionClass == ExecutionClass.PREPARE) PreparationAdmission.mark(runtime, limit) else runtime
        val original = placement(preparation, previous.budget)
        // A Spot fallback uses the destination pool's compiler slots.
        val target = SessionPlacement.of(original)
        if (target.pool is WorkerPool.Cloud && !cloudPriority(previous.jobId, target.nodeClass)) return@synchronized
        if (previous.executionClass == ExecutionClass.PREPARE &&
            !preparationAdmission.allows(target.nodeClass, target.native, limit)) return@synchronized
        val groups = original.getValue("TaskGroups").jsonArray.map { group -> JsonObject(group.jsonObject + ("Tasks" to JsonArray(group.jsonObject.getValue("Tasks").jsonArray.map { task ->
            val t = task.jsonObject
            JsonObject(t + ("Env" to JsonObject(t.getValue("Env").jsonObject + mapOf("LAB_WORKER_SESSION" to JsonPrimitive(id), "LAB_WORKER_TOKEN" to JsonPrimitive(token)))))
        }))) }
        val originalMeta = (original.getValue("Meta").jsonObject - "lab_spec_hash").toMutableMap()
        val pool = target.pool
        if (pool is WorkerPool.Native) {
            nativeLimits(pool, previous.executionClass)?.let { (cpu, memory) ->
                // New intent carries the same limits into the atomic reservation check; history remains immutable.
                originalMeta["lab_native_cpu_limit"] = JsonPrimitive(cpu.toString())
                originalMeta["lab_native_memory_limit"] = JsonPrimitive(memory.toString())
                if (nativeBuildCores > 0) originalMeta["lab_native_builds_apart"] = JsonPrimitive("true")
                else originalMeta.remove("lab_native_builds_apart")
            }
        }
        val jobId = "lab-${previous.jobId}-${previous.executionClass}-$id-1"
        val priority = nomadPriority(store.jobHeader(previous.jobId)?.priority ?: 0)
        val job = authenticatedJob(JsonObject(original + mapOf("ID" to JsonPrimitive(jobId), "Name" to JsonPrimitive(jobId),
            "Priority" to JsonPrimitive(priority), "TaskGroups" to JsonArray(groups), "Meta" to JsonObject(originalMeta))), id, manifest.release)
        if (previous.executionClass == ExecutionClass.SOLVE && !mayStartSolve()) return@synchronized
        store.execution.createSession(id, previous.jobId, previous.executionClass, manifest.release, previous.budget, token, job.toString(),
            manifest = Json.encodeToString(manifest), replacingSolve = replacingSolve, expectedPreparationRetry = expectedPreparationRetry)
        if (pool is WorkerPool.Cloud) {
            val cls = target.nodeClass; val cap = target.cpuCapacity
            if (cls != null && cap != null) cpuPlacement.recordPending(cls, cap.logicalCpus, pool.excludedNodes, previous.budget)
        }
        Unit
    }

    /**
     * Accept outputs a cloud worker left in the regional result store only once that store answers for each one, by its
     * content hash, with its declared size. An unreachable store is transient (the worker retries); a missing or
     * different object, or no store at all, refuses them ([RegionalResultRefused]) and the worker sends them here.
     */
    private fun verifyRegional(blobs: Map<String, Long>) {
        for ((sha, bytes) in blobs) {
            val stored = try { artifacts.regionalResult(sha) }
                catch (failure: java.io.IOException) { throw failure }
                catch (failure: RegionalResultRefused) { throw failure }
                catch (failure: Exception) { throw RegionalResultRefused("regional result store refused $sha: ${failure.message}") }
            if (stored != bytes) throw RegionalResultRefused(
                if (stored == null) "regional result $sha is missing" else "regional result $sha holds $stored bytes, not $bytes")
        }
    }

    private fun alignSupplementalSelection(requested: List<List<Problem>>, primary: List<List<Problem>>): List<List<Problem>> {
        require(requested.size == primary.size) { "supplemental preparation selection group count differs from primary" }
        fun selectionKey(problem: Problem): String =
            problem.benchCase?.let(BenchCases::key) ?: "${problem.suite}\u0000${problem.problem}\u0000${problem.collection}"
        return requested.zip(primary).map { (offered, expected) ->
            val expectedKeys = expected.map(::selectionKey).toSet()
            require(expectedKeys.size == expected.size) { "primary preparation selection has ambiguous identities" }
            // Preserve offered planner order: PreparationExecutor filters its planned cases by key set without reordering.
            val selected = offered.filter { selectionKey(it) in expectedKeys }
            val selectedKeys = selected.map(::selectionKey)
            require(selected.size == expected.size && selectedKeys.toSet() == expectedKeys) {
                val missing = expectedKeys - selectedKeys.toSet()
                "supplemental preparation selection mismatch (missing=${missing.size}, matched=${selected.size}, expected=${expected.size})"
            }
            selected
        }
    }

    /**
     * Validate a supplemental platform preparation against the frozen primary preparation: every planned case and arm
     * must resolve the exact same workload inputs, seed/repeat controls, parameters, and resources; only staged native
     * compiler source inputs (`root == SOURCE`, `role == "compiler"`) and platform `requiredTags` may differ across OS/arch.
     */
    private fun validateSupplementalPreparation(primary: PreparationResult, supplemental: PreparationResult, rows: List<CaseResult>) {
        require(rows.isNotEmpty()) { "supplemental preparation requires a planned job" }
        val primaryPlans = primary.armPlans.ifEmpty { primary.benchPlan?.let { mapOf("" to it) }.orEmpty() }
        val suppPlans = supplemental.armPlans.ifEmpty { supplemental.benchPlan?.let { mapOf("" to it) }.orEmpty() }
        require(suppPlans.keys == primaryPlans.keys) { "supplemental preparation arms differ from primary" }
        fun corpusHashes(prep: PreparationResult): Map<String, String> =
            (prep.sharedInputs.map { it.file.path to it.file.sha256 } +
                prep.corpus?.files.orEmpty().map { it.path to it.sha256 }).toMap()
        fun sourceHashes(prep: PreparationResult): Map<String, String> =
            (prep.sharedSourceInputs.map { it.file.path to it.file.sha256 } +
                prep.sourceInputs?.files.orEmpty().map { it.path to it.sha256 }).toMap()
        fun entriesUnder(hashes: Map<String, String>, path: String): Map<String, String> =
            hashes.filterKeys { it == path || it.startsWith("$path/") }
        fun isPlatformCompiler(input: com.eignex.lab.bench.BenchInput): Boolean =
            input.root == com.eignex.lab.bench.BenchInputRoot.SOURCE && input.role == "compiler"
        val primaryCorpus = corpusHashes(primary)
        val suppCorpus = corpusHashes(supplemental)
        val primarySources = sourceHashes(primary)
        val suppSources = sourceHashes(supplemental)
        for ((arm, frozenPlan) in primaryPlans) {
            val candidatePlan = requireNotNull(suppPlans[arm])
            val byKey = candidatePlan.cases.groupBy(BenchCases::key)
            require(byKey.values.all { it.size == 1 }) { "supplemental preparation has ambiguous bench comparison identities" }
            require(candidatePlan.cases.size == frozenPlan.cases.size) { "supplemental preparation case count differs from primary" }
            for (frozen in frozenPlan.cases) {
                val key = BenchCases.key(frozen)
                val candidate = requireNotNull(byKey[key]?.singleOrNull()) { "supplemental preparation omitted workload $key" }
                require(candidate.inputs.size == frozen.inputs.size) {
                    "supplemental preparation resolved different inputs for $key: ${BenchRuns.inputDifference(frozen, candidate)}"
                }
                val hasPlatformCompiler = frozen.inputs.any(::isPlatformCompiler)
                for ((frozenInput, candidateInput) in frozen.inputs.zip(candidate.inputs)) {
                    if (isPlatformCompiler(frozenInput)) {
                        require(candidateInput.root == frozenInput.root &&
                            candidateInput.role == frozenInput.role &&
                            candidateInput.path == frozenInput.path) {
                            "supplemental preparation resolved different compiler input for $key: ${BenchRuns.inputDifference(frozen, candidate)}"
                        }
                    } else {
                        require(candidateInput == frozenInput) {
                            "supplemental preparation resolved different inputs for $key: ${BenchRuns.inputDifference(frozen, candidate)}"
                        }
                    }
                }
                val digestMatches = candidate.attributes["labInputDigest"] == frozen.attributes["labInputDigest"]
                if (!hasPlatformCompiler) {
                    require(digestMatches) {
                        "supplemental preparation resolved different input bytes for $key: ${BenchRuns.inputDifference(frozen, candidate)}"
                    }
                } else if (!digestMatches) {
                    for (input in frozen.inputs) {
                        if (isPlatformCompiler(input)) continue
                        when (input.root) {
                            com.eignex.lab.bench.BenchInputRoot.CORPUS -> {
                                val expected = entriesUnder(primaryCorpus, input.path)
                                val actual = entriesUnder(suppCorpus, input.path)
                                if (input.sha256 == null) {
                                    require(expected.isNotEmpty() && actual == expected) {
                                        "supplemental preparation resolved different corpus bytes for $key (${input.path})"
                                    }
                                } else if (expected.isNotEmpty() || actual.isNotEmpty()) {
                                    require(actual == expected) {
                                        "supplemental preparation resolved different corpus bytes for $key (${input.path})"
                                    }
                                }
                            }
                            com.eignex.lab.bench.BenchInputRoot.SOURCE -> {
                                val expected = entriesUnder(primarySources, input.path)
                                val actual = entriesUnder(suppSources, input.path)
                                require(actual == expected) {
                                    "supplemental preparation resolved different source bytes for $key (${input.path})"
                                }
                            }
                        }
                    }
                }
                require(candidate.attributes["seed"] == frozen.attributes["seed"] &&
                    candidate.attributes["repeat"] == frozen.attributes["repeat"]) {
                    "supplemental preparation changed seed or repeat for $key"
                }
                require(candidate.parameters == frozen.parameters) {
                    "supplemental preparation changed case parameters for $key"
                }
                require(candidate.resources.cpus == frozen.resources.cpus &&
                    candidate.resources.timeoutSeconds == frozen.resources.timeoutSeconds) {
                    "supplemental preparation changed case resources for $key"
                }
            }
        }
        val executions = supplemental.armPlans.mapValues { (_, plan) -> plan.cases.groupBy(BenchCases::key) }
        val fallback = if (supplemental.armPlans.isEmpty()) supplemental.benchPlan?.cases?.groupBy(BenchCases::key) else null
        for (row in rows) {
            val benchCase = requireNotNull(row.problem.benchCase) { "supplemental preparation requires bench cases" }
            val matched = (executions[row.arm] ?: fallback)?.get(BenchCases.key(benchCase))
            require(matched != null && matched.size == 1) { "supplemental preparation is missing planned case ${row.index}" }
        }
    }

    private fun project(job: Long, iteration: String, result: IterationResult) {
        val work = store.jobHeader(job)?.experiment?.work
        val needed = result.artifacts.entries.mapNotNull { (name, sha) ->
            // A build archive kept in the regional store stays there: copying it here is what it avoids.
            if (name.startsWith("preparation/") && name.endsWith(".zip") && artifacts.regional(job, sha)) return@mapNotNull null
            val projectedName = ExecutionStore.preparationArtifactName(iteration, name)
            if (!shouldProject(work, projectedName)) return@mapNotNull null
            Triple(name, projectedName, sha)
        }
        if (needed.isEmpty()) return
        val directory = jobDirectory(job).toAbsolutePath().normalize(); Files.createDirectories(directory)
        for ((name, projectedName, sha) in needed) {
            val target = directory.resolve(safeRelative(projectedName)); Files.createDirectories(target.parent)
            // Directory symlinks are never supplied by workers and cannot redirect ingestion.
            var parent = target.parent
            while (parent != directory) { require(!Files.isSymbolicLink(parent)); parent = parent.parent }
            if (Files.isRegularFile(target) && !Files.isSymbolicLink(target) && hashFile(target) == sha) continue
            // A regional output is fetched here only when projection actually needs a physical copy (such as profile
            // captures). One the store's lifecycle already expired stays listed but unavailable, rather than holding
            // the job's ingestion.
            val regional = result.regionalBlobs[sha]
            if (regional != null && artifacts.offset(job, sha) != regional &&
                (try { artifacts.regionalResult(sha) } catch (_: RegionalResultRefused) { null }) != regional) {
                store.execution.note(job, null, "regional-result-unavailable:$name:$sha")
                continue
            }
            val staging = target.parent.resolve(".ingest-${UUID.randomUUID()}.tmp")
            try {
                if (!artifacts.cloneVerified(job, sha, staging)) {
                    artifacts.open(job, sha).use { Files.copy(it, staging, REPLACE_EXISTING) }
                }
                Files.move(staging, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally { Files.deleteIfExists(staging) }
        }
    }

    companion object {
        private val SCRIPT_PROJECTED = setOf("0.exit", "0.out", "0.err")

        /**
         * Whether accepted artifact [projectedName] still needs a physical copy inside `jobs/<job>/`.
         *
         * Ordinary benchmark and recipe outputs live once in the artifact store (and in one sequential `archive.tar`
         * once archived) and are listed and served directly from there by [com.eignex.lab.web.AcceptedArtifactFiles];
         * large cloud outputs stay in the regional result store until first read. Only files that other host components
         * still read directly from the job directory are projected: per-case `.termination` markers, `Work.Profile`
         * captures (for compilation-report analyses), and `Work.Script` single-case outputs.
         */
        internal fun shouldProject(work: Work?, projectedName: String): Boolean {
            if (projectedName.endsWith(".termination") && '/' !in projectedName) return true
            return when (work) {
                is Work.Profile -> projectedName == "0.exit" ||
                    projectedName.startsWith("cases/0/out/") ||
                    isProfileCapture(projectedName)
                is Work.Script -> projectedName in SCRIPT_PROJECTED || projectedName.startsWith("cases/0/out/")
                else -> isProfileCapture(projectedName)
            }
        }

        private fun isProfileCapture(path: String): Boolean {
            val parts = path.split('/')
            return parts.size >= 4 && parts[0] == "cases" && parts[1].isNotEmpty() && parts[1].all(Char::isDigit) &&
                parts[2].startsWith("profile-")
        }

        /** How often projection scans every job rather than only active and recently ended ones. */
        internal const val FULL_PROJECTION_SCAN_MS = 3_600_000L
        /** Soft per-pass time budget on non-critical observation/checking so intent delivery stays responsive. */
        internal const val DEFAULT_OBSERVE_BUDGET_MS = 2_000L
        /** Delivery attempts after which an intent Nomad keeps refusing is recorded and given up on. */
        internal const val MAX_INTENT_ATTEMPTS = 20

        internal fun authenticatedJob(original: JsonObject, session: String, release: String): JsonObject {
            val groups = original.getValue("TaskGroups").jsonArray.map { group ->
                val g = group.jsonObject
                val tasks = g.getValue("Tasks").jsonArray
                val linux = tasks.any { it.jsonObject["Driver"]?.jsonPrimitive?.content == "docker" }
                // This applies to both new jobs and replacements rendered from older stored submissions.
                val disconnect = buildJsonObject {
                    put("LostAfter", if (linux) 60_000_000_000L else 0L)
                    put("Replace", !linux)
                    put("Reconcile", if (linux) "keep_original" else "keep_replacement")
                }
                JsonObject(g + ("Disconnect" to disconnect) +
                    ("Tasks" to JsonArray(tasks.map { task -> JsonObject(task.jsonObject + ("Identities" to buildJsonArray {
                        add(buildJsonObject { put("Name", "lab-worker"); putJsonArray("Audience") { add("eignex-lab-worker") }; put("File", true); put("Filepath", "local/lab-worker.jwt"); put("TTL", 600_000_000_000L); put("ChangeMode", "noop") })
                    })) })))
            }
            val meta = original.getValue("Meta").jsonObject + mapOf("lab_execution_session" to JsonPrimitive(session), "lab_worker_release" to JsonPrimitive(release))
            val job = JsonObject(original + ("TaskGroups" to JsonArray(groups)) + ("Meta" to JsonObject(meta)))
            return JsonObject(job + ("Meta" to JsonObject(meta + ("lab_spec_hash" to JsonPrimitive(ExecutionStore.digest(job.toString()))))))
        }
    }
}
