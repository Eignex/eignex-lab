package com.eignex.lab.capacity

import com.eignex.lab.analysis.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class LocalWork(
    val id: Long,
    val name: String,
    val priority: Int,
    val phase: String,
    val step: String? = null,
    val stepSince: Long? = null,
    val done: Int = 0,
    val total: Int = 0,
    val running: Int = 0,
    val doing: String,
)

/** A job's remaining work as the queue page estimates it ([WorkEstimate]): its cases left, their core-hours, the
 *  local machine's wall time for them, and where the time a case came from. */
@Serializable
data class PlacementEstimate(val cases: Int, val coreHours: Double, val localHours: Double, val note: String)

/**
 * Where an active job may run and why it waits. [placement] is `local only`, `local or cloud` or `cloud`
 * ([Placement.where]), [host] the same as `local`, `auto` or `cloud`; [queuePosition] its place in the whole queue as
 * the queue page shows it and [localPosition] in the local machine's ([Store.queueOrder]). A queued job's [waiting]
 * says in plain words what it waits for; a running one's [doing] says where it runs and what it is doing.
 */
@Serializable
data class JobPlacement(
    val id: Long,
    val name: String,
    val status: Status,
    val placement: String,
    val host: String,
    val priority: Int,
    val paused: Boolean = false,
    val cancelRequested: Boolean = false,
    val queuePosition: Int? = null,
    val localPosition: Int? = null,
    val estimate: PlacementEstimate? = null,
    val waiting: String? = null,
    val doing: String? = null,
    /** Each host's part of a running job, wherever its cases ran ([HostProgress]): a shared job may run on several. */
    val hosts: List<HostProgress> = emptyList(),
    /** The job's session vCPUs ([Job.sessionVcpus]); [requestedParallel] is the cases a session of them runs at once. */
    val sessionVcpus: Int = 1,
    val requestedParallel: Int = 1,
    val executingParallel: Int = 0,
    val pendingParallel: Int = 0,
    val parallelismReason: String? = null,
    /** Effective target binding imposed by committed preparations (e.g. native worker when an auto job prepared on macOS). */
    val preparedBinding: String? = null,
    /** Active job IDs currently blocking or holding the native worker ahead of this job. */
    val blockedBy: List<Long> = emptyList(),
)

/** Nomad placement diagnostics plus the maintenance runner's local analysis. */
@Serializable
data class PlacementReport(val at: Long, val nodesUp: Boolean, val cloud: String? = null,
    val local: LocalWork? = null, val jobs: List<JobPlacement>, val held: String? = null,
    val nativeUpdatePending: Boolean = false)

data class QueueView(val localQueue: List<Long>, val localNext: Long?, val local: LocalWork?, val cores: Int,
    val schedules: List<Schedule> = emptyList(), val diskHeld: String? = null, val now: Long = now(),
    /** Why new solve claims wait for the coordinator's result journal to drain, when they do. */
    val journalHeld: String? = null,
    /** Whether the local host is draining native workers for a pending lab self-update ([DataPaths.nativeYield]). */
    val nativeUpdatePending: Boolean = false)

object Waiting {
    const val SETUP = "setup"
    fun localWork(job: Job, dir: Path?): LocalWork = LocalWork(job.id, job.name, job.priority, "analysis",
        done = job.done, total = job.total, running = job.running, doing = "analysing retained results")

    data class NomadWaitDiagnosis(
        val reason: String,
        val preparedBinding: String? = null,
        val blockedBy: List<Long> = emptyList(),
    )

    fun waiting(job: Job, view: QueueView, nomad: NomadWaitDiagnosis? = null): String = when {
        job.cancelRequested -> "cancel requested: it ends without running"
        job.preparedAdmissionHold != null -> job.error ?: "waiting for a prepared admission decision"
        job.paused -> "paused: no worker takes it until resumed (lab resume ${job.id})"
        view.diskHeld != null -> "queue held: ${view.diskHeld}"
        view.journalHeld != null && job.experiment.isAnalysis != true -> "solve held: ${view.journalHeld}"
        job.experiment.isAnalysis == true -> "waiting for native execution to finish before local analysis"
        view.nativeUpdatePending && Placement.restrictedToLocal(job.experiment, job.origin, Placement.cloudSchedule(job.origin, view.schedules)) ->
            "local host draining for a lab update; resumes once running local cases finish"
        nomad != null -> nomad.reason
        else -> "Nomad: waiting for session admission or compatible capacity; lab execution ${job.id} shows allocations"
    }

    internal fun diagnoseNomadWait(
        status: StatusSettings,
        store: Store,
        job: Job,
        view: QueueView,
        activePreps: List<ExecutionSession>,
        pendingCloud: List<ExecutionStore.PendingCloudSession>,
        snapshot: CapacitySnapshot?,
        readyCloudNodes: Int,
        nativeSnapshot: NativePriority.Snapshot? = null,
        priorityByPolicy: MutableMap<NomadQueueSettings?, NativePriority> = HashMap(),
    ): NomadWaitDiagnosis {
        if (job.backend != Backend.NOMAD || job.experiment.isAnalysis == true) {
            return NomadWaitDiagnosis("Nomad: waiting for session admission or compatible capacity; lab execution ${job.id} shows allocations")
        }
        val policy = status.queueSettings ?: nativeSnapshot?.recipe(job.id) ?: store.execution.storedQueueRecipe(job.id)
        val acceptedPreps = if (job.setupDone) (nativeSnapshot?.acceptedPreps(job.id) ?: store.execution.acceptedPreparationSummaries(job.id)) else emptyList()
        val prepManifest = if (acceptedPreps.isNotEmpty()) runCatching {
            nativeSnapshot?.prepManifest(job.id) ?: store.execution.acceptedPreparationManifestSummary(job.id)
        }.getOrNull() else null
        val buildTarget = prepManifest?.second?.firstOrNull()?.build?.preparation?.target

        fun requiredTagsOf(prep: PreparationSummary): Set<String> =
            prep.caseResources?.requiredTags.orEmpty()

        fun prepMatchesTarget(prep: PreparationSummary, target: NomadQueueTarget): Boolean {
            val req = requiredTagsOf(prep)
            if (req.isNotEmpty() && !NodeTags.matches(NodeSelector(require = req), target.capabilities)) {
                return false
            }
            if (buildTarget != null &&
                !prepManifest.first.arms.all { arm -> prep.bundles.any { b -> b.commit == arm.sha && b.os == target.os && b.arch == target.arch } }) {
                return false
            }
            return true
        }

        val preparedNativeOnly = when {
            acceptedPreps.isEmpty() || job.experiment.host != HostPlacement.AUTO -> false
            policy != null -> {
                val eligibleTargets = policy.targets.filter { NodeTags.matches(job.experiment.nodeTags, it.capabilities) }
                val matchedTargets = eligibleTargets.filter { target -> acceptedPreps.any { prep -> prepMatchesTarget(prep, target) } }
                matchedTargets.isNotEmpty() && matchedTargets.all { it.native }
            }
            else -> {
                val nativeOnlyTags = acceptedPreps.all { prep ->
                    val req = requiredTagsOf(prep)
                    req.isNotEmpty() && ("platform:mac" in req || "local" in req)
                }
                val nativeOnlyBundles = buildTarget != null && acceptedPreps.all { prep ->
                    prep.bundles.isNotEmpty() && prep.bundles.all { it.os == "mac" }
                }
                nativeOnlyTags || nativeOnlyBundles
            }
        }
        val preparedBinding = if (preparedNativeOnly) {
            val detail = acceptedPreps.flatMap { prep -> requiredTagsOf(prep) }.distinct().sorted().joinToString(", ")
                .ifEmpty { acceptedPreps.flatMap { prep -> prep.bundles.map { "${it.os}/${it.arch}" } }.distinct().sorted().joinToString(", ") }
            if (detail.isNotEmpty()) "native worker ($detail)" else "native worker"
        } else null

        val localOnly = Placement.localOnly(job.experiment, job.origin, Placement.cloudSchedule(job.origin, view.schedules))
        val nativeBound = localOnly || preparedNativeOnly

        val nativeTarget = policy?.targets?.firstOrNull { it.native }
        val nativeTags = nativeTarget?.capabilities ?: status.local.tags.let { t ->
            if ("local" in t && t.none { it.startsWith("platform:") }) t + "platform:mac" else t
        }
        val nativePrepCores = if (status.buildCores > 0) status.buildCores else status.local.cores
        val nativePriority = priorityByPolicy.getOrPut(policy) {
            NativePriority(
                store = store,
                headroomCores = policy?.nativeHeadroomCores ?: 0,
                confirmationHeadroomCores = policy?.confirmationHeadroomCores ?: 0,
                preparationCpuCeiling = nativePrepCores * 1000,
                nativeMaxParallel = status.local.maxParallel,
                maxVcpusPerJob = policy?.maxVcpusPerJob,
                perHostParallel = policy?.perHostParallel,
                maxSessionsPerJob = policy?.maxSessionsPerJob,
                nativeSolveCpuCapacity = status.local.cores * 1000L,
                nativeMemoryCapacityMiB = nativeTarget?.template?.budget?.memoryMiB?.toLong(),
                defaultCaseMemoryMiB = policy?.caseMemoryMiB,
                defaultSessionMemoryMiB = policy?.sessionMemoryMiB,
                queueSettings = policy,
                nativeBuildsApart = status.buildCores > 0,
            )
        }
        val assessment = nativePriority.assess(job.id, nativeTags, nativeSnapshot)

        fun formatJob(other: Job): String {
            val otherLocalOnly = Placement.localOnly(other.experiment, other.origin, Placement.cloudSchedule(other.origin, view.schedules))
            val suffix = if (otherLocalOnly) ", local only" else ""
            return "#${other.id} (p${other.priority}$suffix)"
        }

        if (nativeBound) {
            val parts = ArrayList<String>()
            if (preparedBinding != null) parts += "bound to $preparedBinding by preparation"
            val blockedBy = when {
                assessment.blockers.isNotEmpty() -> {
                    parts += "blocked on native worker by ${assessment.blockers.joinToString(", ", transform = ::formatJob)}"
                    assessment.blockers.map { it.id }
                }
                assessment.nativeHolders.isNotEmpty() -> {
                    parts += "native worker held by ${assessment.nativeHolders.joinToString(", ", transform = ::formatJob)}"
                    assessment.nativeHolders.map { it.id }
                }
                else -> emptyList()
            }
            if (preparedNativeOnly) {
                val liveSupplemental = activePreps.any {
                    it.jobId == job.id && store.execution.placement(it.id).preparationIteration != ExecutionStore.PREPARATION
                }
                val rejectedSupplemental = store.execution.rejectedSupplementalPreparations(job.id)
                when {
                    liveSupplemental -> parts += "supplemental cloud preparation running"
                    rejectedSupplemental.isNotEmpty() -> parts += "supplemental cloud preparation rejected (${rejectedSupplemental.sorted().joinToString(", ") { it.removePrefix("preparation:") }})"
                }
            }
            if (parts.isEmpty()) parts += "waiting for native session admission"
            return NomadWaitDiagnosis(
                reason = "Nomad: ${parts.joinToString("; ")}; lab execution ${job.id} shows allocations",
                preparedBinding = preparedBinding,
                blockedBy = blockedBy,
            )
        }

        val jobPending = pendingCloud.filter { it.jobId == job.id }
        if (jobPending.isNotEmpty()) {
            val fresh = snapshot?.takeIf { it.ageMs in 0..CapacityCollector.FRESH_MS }
            val waitingBySession = fresh?.decision?.waiting.orEmpty().associateBy { it.request }
            val poolByClass = fresh?.pools.orEmpty().associateBy { it.nodeClass }
            val detail = jobPending.map { pending ->
                val pool = pending.nodeClass?.let(poolByClass::get)
                val poolName = pool?.id ?: pending.nodeClass ?: "cloud"
                val waitReason = waitingBySession[pending.id]?.reason
                    ?: when {
                        pool != null && fresh != null && pool.id in fresh.spotShortages -> "spot capacity shortage"
                        pool != null && fresh != null && pool.id in fresh.quotaLimitedPools -> "pool vCPU quota limit"
                        else -> "awaiting allocation"
                    }
                "${pending.executionClass.stored} on $poolName ($waitReason)"
            }.distinct().joinToString("; ")
            return NomadWaitDiagnosis("Nomad: pending $detail; lab execution ${job.id} shows allocations")
        }

        if (assessment.blockers.isNotEmpty() && job.experiment.host == HostPlacement.AUTO && readyCloudNodes == 0) {
            return NomadWaitDiagnosis(
                reason = "Nomad: waiting for cloud capacity; native worker blocked by ${assessment.blockers.joinToString(", ", transform = ::formatJob)}; lab execution ${job.id} shows allocations",
                blockedBy = assessment.blockers.map { it.id },
            )
        }

        return NomadWaitDiagnosis("Nomad: waiting for session admission or compatible capacity; lab execution ${job.id} shows allocations")
    }

    fun view(
        status: StatusSettings,
        store: Store,
        at: Long = now(),
        active: List<Job> = store.active(withCommands = false),
        schedules: List<Schedule> = store.schedules.all(),
    ): QueueView {
        val analysis = active.filter { it.experiment.isAnalysis == true && !it.paused && !it.cancelRequested }
            .sortedWith(compareByDescending<Job> { it.priority }.thenBy { it.id })
        val running = analysis.firstOrNull { it.status == Status.RUNNING }
        return QueueView(analysis.filter { it.status == Status.QUEUED }.map { it.id }, analysis.firstOrNull()?.id,
            running?.let { localWork(it, null) }, status.local.cores, schedules,
            runCatching { Volumes.hold(status.paths, status.minFreeBytes) }.getOrNull(), at,
            readResultJournalReport(status.paths.dataDir, at)?.let(::journalHold),
            nativeUpdatePending = Files.exists(status.paths.nativeYield))
    }

    /** Hold text from a fresh journal report; a stale one says nothing rather than guessing. */
    internal fun journalHold(report: ResultJournalReport): String? {
        val admission = report.status.solveAdmission ?: return null
        if (report.stale || !admission.held) return null
        val mib = { bytes: Long -> bytes / (1024 * 1024) }
        return "result journal ${mib(report.status.bytes)}/${mib(report.status.limit)} MiB, new solve claims resume below ${mib(admission.resumeAtBytes)} MiB"
    }

    fun report(status: StatusSettings, store: Store, history: (Job) -> CaseHistory?, at: Long = now()): PlacementReport {
        val active = store.active(withCommands = false)
        val schedules = store.schedules.all()
        val view = view(status, store, at, active, schedules)
        val positions = store.queue().withIndex().associate { (index, id) -> id to index + 1 }
        val progress = store.hostProgress(active.map { it.id })
        val assignments = jobNodes(status, store, active.filter { it.backend == Backend.NOMAD }.map { it.id })
        val parallelism = store.execution.parallelism(active.map { it.id }, at)
        fun bucket(job: Job): Int {
            val jobNodes = assignments[job.id].orEmpty()
            return when {
                job.paused || job.cancelRequested -> 2
                job.status == Status.RUNNING && jobActivity(job, jobNodes) != "WAITING" -> 0
                else -> 1
            }
        }
        val snapshot = readCapacityReport(status.paths.capacityReport)
        val ready = snapshot?.takeIf { it.healthy && it.ageMs <= CapacityCollector.FRESH_MS }?.nodes.orEmpty().count { it.state == CapacityNodeState.READY }
        val activePreps by lazy { store.execution.activePreparations() }
        val pendingCloud by lazy { store.execution.pendingCloudSessions() }
        val nativeSnapshot by lazy { NativePriority.Snapshot(active, schedules, store, pendingCloud) }
        val priorityByPolicy = HashMap<NomadQueueSettings?, NativePriority>()
        val jobs = active.sortedWith(
            compareBy<Job> { bucket(it) == 2 }
                .thenByDescending { it.priority }
                .thenBy { bucket(it) }
                .thenBy { positions[it.id] ?: Int.MAX_VALUE }
                .thenBy { it.id },
        )
            .map { job ->
                val jobNodes = assignments[job.id].orEmpty()
                val activity = jobActivity(job, jobNodes)
                val needsDiagnosis = !job.paused && !job.cancelRequested && job.preparedAdmissionHold == null &&
                    (job.status == Status.QUEUED || activity == "WAITING")
                val nomad = if (needsDiagnosis) diagnoseNomadWait(status, store, job, view, activePreps, pendingCloud, snapshot, ready, nativeSnapshot, priorityByPolicy) else null
                placement(status, job, view, positions[job.id], history, progress[job.id].orEmpty(), jobNodes, parallelism[job.id] ?: JobParallelism(), nomad)
            }
        val failing = snapshot?.takeIf { it.ageMs <= CapacityCollector.FRESH_MS }?.failures.orEmpty().keys.sorted()
        val failures = if (failing.isEmpty()) "" else "; capacity failures on ${failing.joinToString()}"
        return PlacementReport(at, ready > 0, "Nomad: $ready ready cloud nodes$failures; see /nodes", view.local, jobs,
            view.diskHeld ?: view.journalHeld, view.nativeUpdatePending)
    }

    internal fun placement(status: StatusSettings, job: Job, view: QueueView, position: Int?, history: (Job) -> CaseHistory?,
                  hosts: List<HostProgress> = emptyList(), nodes: List<JobNode>? = null, parallelism: JobParallelism = JobParallelism(),
                  nomad: NomadWaitDiagnosis? = null): JobPlacement {
        val host = job.experiment.host
        val estimate = if (job.status.isActive) Estimates.estimate(job, history, status.local.cores, status.local.maxParallel) else null
        val activity = nodes?.let { jobActivity(job, it) }
        val awaitingAdmission = job.preparedAdmissionHold != null
        val requested = Experiments.caseConcurrency(job.sessionVcpus, Experiments.caseCpus(job.experiment))
        return JobPlacement(job.id, job.name, job.status, Placement.where(host), host.word, job.priority,
            job.paused, job.cancelRequested, position.takeIf { job.status == Status.QUEUED },
            view.localQueue.indexOf(job.id).takeIf { it >= 0 }?.plus(1),
            estimate?.let { PlacementEstimate(it.cases, it.coreHours, it.localHours, it.note) },
            if (awaitingAdmission || job.status == Status.QUEUED || activity == "WAITING") waiting(job, view, nomad) else null,
            if (job.status == Status.RUNNING) when {
                awaitingAdmission || activity == "WAITING" -> null
                activity == "CHECKING" -> "ingesting results and checking outputs"
                activity == "PREPARING" -> "preparing inputs"
                job.experiment.isAnalysis == true -> "analysing retained results"
                !nodes.isNullOrEmpty() -> "running on ${nodes.joinToString { it.name }}"
                else -> "Nomad sessions; accepted results and source checks determine completion"
            } else null,
            hosts, job.sessionVcpus, requested, parallelism.executing, parallelism.pending,
            if (!job.status.isActive || job.paused || job.cancelRequested || parallelism.executing >= requested) null else when {
                !job.setupDone -> "Worker slots await input preparation"
                parallelism.pending > 0 -> "${parallelism.pending} worker slots await a compatible allocation"
                else -> "Additional slots await worker admission, resource availability or priority"
            },
            preparedBinding = nomad?.preparedBinding,
            blockedBy = nomad?.blockedBy.orEmpty())
    }

    fun hostsText(local: Boolean, nodes: Int): String =
        listOfNotNull("local".takeIf { local }, nodes.takeIf { it > 0 }?.let { "$it ${if (it == 1) "node" else "nodes"}" })
            .joinToString(" + ").ifEmpty { "no host" }
}
