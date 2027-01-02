package com.eignex.lab.nomad

import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*
import com.eignex.lab.nomad.NomadBackend.Companion.FULL_PROJECTION_SCAN_MS
import com.eignex.lab.nomad.NomadBackend.Companion.MAX_INTENT_ATTEMPTS

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path

/** The reconcile/observe loop of [NomadBackend]: intent delivery, job observation and job.log projection. */
internal class NomadReconciler(
    private val store: Store, private val nomad: NomadControl,
    private val jobDirectory: (Long) -> Path, private val workAllowed: () -> Boolean,
    private val checkCase: (Long, Int) -> String?,
    private val placementPolicy: (JsonObject) -> JsonObject,
    private val projectResult: (Long, String, () -> Unit) -> Boolean,
    private val writeLog: (Long, () -> Unit) -> Boolean,
    private val nativePriorityAllows: (Long) -> Boolean,
    private val mayStartSolve: () -> Boolean,
    private val placement: (JsonObject, ResourceBudget) -> JsonObject,
    private val project: (Long, String, IterationResult) -> Unit,
    private val replace: (ExecutionSession) -> Unit,
    private val cloudPriority: (Long, String?) -> Boolean = { _, _ -> true },
    private val onPlacedPending: (Set<String>) -> Unit = {},
    private val observeBudgetMs: Long = NomadBackend.DEFAULT_OBSERVE_BUDGET_MS,
    private val nanoTime: () -> Long = System::nanoTime,
    private val onMoreWork: () -> Unit = {},
) {
    private val pendingLogs = mutableSetOf<Long>()
    /** What each job.log last projected: its newest event, status and error. Unchanged jobs skip the event read and
     * the file comparison; the job files live on the archive volume, so this saves a read per active job per pass. */
    private val projectedLogs = java.util.concurrent.ConcurrentHashMap<Long, Triple<Long?, Status, String?>>()
    /** Consecutive refusals of each unacknowledged intent, until [MAX_INTENT_ATTEMPTS] abandons it. */
    private val intentFailures = mutableMapOf<String, Int>()
    private var fullProjectionScanAt = 0L
    /** Older jobs discovered by a full projection scan; retained across budgeted passes until completely observed. */
    private val pendingFullScanJobs = mutableSetOf<Long>()
    /** Jobs that already received an observation slice in the current cycle when [observeBudgetMs] split the scan. */
    private val observedInCycle = mutableSetOf<Long>()
    /** Last observed placed-pending sessions per job, preserved across partial budgeted passes. */
    private val placedPendingByJob = mutableMapOf<Long, Set<String>>()

    /** One pass of [NomadBackend.reconcile], which serializes passes. */
    fun reconcile() {
        // Stops remain deliverable during holds; growth and acceptance do not.
        val logJobs = store.activeJobs().filter { it.runsOnNomad }.map { it.id }.toMutableSet()
        store.execution.expireRunDeadlines()
        store.execution.expire()
        // Each intent and each job is isolated: one that keeps failing must not hold back delivery or observation of the rest.
        for (intent in store.execution.intents()) {
            logJobs += intent.jobId
            try {
                deliver(intent)
                intentFailures.remove(intent.id)
            } catch (failure: Exception) {
                val reason = describeFailure(failure)
                // Keep the durable request across outages. A lost submit leaves an unbound session
                // waiting forever, and a lost stop can leave a worker running after cancellation.
                if (NomadClient.unavailable(failure)) {
                    intentFailures.remove(intent.id)
                    println("nomad intent ${intent.id} (${intent.operation}) deferred: $reason")
                    continue
                }
                val attempts = intentFailures.merge(intent.id, 1, Int::plus)!!
                println("nomad intent ${intent.id} (${intent.operation}) failed, attempt $attempts: $reason")
                if (attempts >= MAX_INTENT_ATTEMPTS) {
                    store.execution.abandon(intent, reason)
                    intentFailures.remove(intent.id)
                }
            }
        }
        if (!workAllowed()) return
        // Recently ended and active jobs each pass; every job at startup and hourly, which covers the rest.
        // Older jobs from a full scan stay queued across budgeted passes until their observation finishes without yielding.
        val at = System.currentTimeMillis()
        val full = at - fullProjectionScanAt >= FULL_PROJECTION_SCAN_MS
        if (full) {
            pendingFullScanJobs += store.execution.pendingProjectionJobs(null)
            fullProjectionScanAt = at
        } else {
            logJobs += store.execution.pendingProjectionJobs(at - FULL_PROJECTION_SCAN_MS)
        }
        logJobs += pendingFullScanJobs
        val jobs = store.jobsByIds(logJobs.toList()).filter { it.runsOnNomad }
            .sortedWith(compareByDescending<Job> { it.priority }.thenBy { it.id })
        val activeIds = jobs.mapTo(HashSet()) { it.id }
        pendingFullScanJobs.retainAll(activeIds)
        placedPendingByJob.keys.retainAll(activeIds)
        observedInCycle.retainAll(activeIds)
        val remaining = jobs.filter { it.id !in observedInCycle }
        val toObserve = if (remaining.isNotEmpty()) remaining else {
            observedInCycle.clear()
            jobs
        }
        val deadlineNs = if (observeBudgetMs <= 0L || observeBudgetMs == Long.MAX_VALUE) Long.MAX_VALUE
            else nanoTime() + observeBudgetMs * 1_000_000L
        var moreWork = false
        var observedCount = 0
        for (job in toObserve) {
            if (observedCount > 0 && deadlineNs != Long.MAX_VALUE && nanoTime() >= deadlineNs) {
                moreWork = true
                break
            }
            val jobPlacedPending = HashSet<String>()
            try {
                val yielded = observe(job, jobPlacedPending, deadlineNs)
                if (yielded) moreWork = true else pendingFullScanJobs.remove(job.id)
                placedPendingByJob[job.id] = jobPlacedPending
            } catch (failure: Exception) {
                println("nomad job ${job.id} observation failed: ${describeFailure(failure)}")
            }
            observedInCycle += job.id
            observedCount += 1
        }
        if (!moreWork && observedCount == toObserve.size) observedInCycle.clear()
        onPlacedPending(placedPendingByJob.values.flatten().toSet())
        pendingLogs += logJobs
        pendingLogs.removeAll { job -> writeLog(job) { projectLog(job) } }
        if (moreWork) onMoreWork()
    }

    /** Deliver [intent] to Nomad and acknowledge it; returns without acknowledging while work is held. */
    private fun deliver(intent: ExecutionIntent) {
        val session = store.execution.session(intent.session)
        if (session == null) {
            if (intent.operation == IntentOp.STOP && intent.payload.isNotBlank()) nomad.stop(intent.payload)
            store.execution.acknowledge(intent.id)
            return
        }
        when (intent.operation) {
            IntentOp.SUBMIT -> {
                if (session.desired == Desired.STOP) { store.execution.acknowledge(intent.id); return }
                if (session.desired == Desired.DRAIN && store.execution.loseUnallocatedSession(session.id, "drained")) {
                    store.execution.acknowledge(intent.id)
                    return
                }
                if (!workAllowed()) return
                if (session.executionClass == ExecutionClass.SOLVE && !mayStartSolve()) {
                    // Registration and retirement serialize in the store. If bind won, its idle claim drains;
                    // otherwise STOP releases the reservation and removes this demand from autoscaling.
                    if (store.execution.loseUnallocatedSession(session.id, "journal-pressure")) store.execution.acknowledge(intent.id)
                    return
                }
                val planned = Json.parseToJsonElement(intent.payload).jsonObject
                val existing = nomad.job(session.nomadJobId)
                if (existing == null) nomad.submit(planned)
                else require(existing["Meta"]?.jsonObject?.get("lab_spec_hash") == planned["Meta"]?.jsonObject?.get("lab_spec_hash")) { "Nomad job identity collision" }
            }
            IntentOp.STOP -> nomad.stop(intent.payload)
        }
        store.execution.acknowledge(intent.id)
    }

    /** Returns true if non-critical projection/check work yielded on [deadlineNs] and needs another pass. */
    private fun observe(job: Job, placedPending: MutableSet<String>, deadlineNs: Long): Boolean {
        val checked = store.execution.checksComplete(job.id).toMutableSet()
        val ingested = store.execution.ingested(job.id)
        val acceptedIndices = store.execution.acceptedIndices(job.id)
        val prepared = acceptedIndices.any { it.first == ExecutionStore.PREPARATION }
        val completedChecks = mutableListOf<Pair<Int, String>>()
        var yielded = false
        var workItems = 0
        // Results are large: read them only inside background projection work when ingestion is still pending;
        // already-ingested iterations already carry their exact committed case indices here.
        try {
            outer@ for ((iteration, indices) in acceptedIndices) {
                if (iteration in ingested && indices.all { it in checked }) continue
                if (workItems > 0 && deadlineNs != Long.MAX_VALUE && nanoTime() >= deadlineNs) {
                    yielded = true
                    break@outer
                }
                if (iteration !in ingested) {
                    workItems += 1
                    if (!projectResult(job.id, iteration) {
                        val result = store.execution.accepted(job.id, iteration) ?: return@projectResult
                        project(job.id, iteration, result)
                    }) continue
                    store.execution.markIngested(job.id, iteration)
                }
                for (index in indices) if (index !in checked) {
                    if (workItems > 0 && deadlineNs != Long.MAX_VALUE && nanoTime() >= deadlineNs) {
                        yielded = true
                        break@outer
                    }
                    workItems += 1
                    val detail = checkCase(job.id, index) ?: continue
                    completedChecks += index to detail
                    checked += index
                }
            }
        } finally {
            if (completedChecks.isNotEmpty()) store.execution.checkCompleteBatch(job.id, completedChecks)
        }
        val current = store.jobSummary(job.id) ?: return yielded
        if (current.status.isTerminal) return yielded
        if (current.planned && current.done == current.total && checked.size >= current.total) {
            // finishIfComplete atomically marks the job DONE and stops all remaining live sessions under one write lock.
            store.execution.finishIfComplete(job.id)
            return yielded
        }
        for (s in store.execution.sessions(job.id).filter { it.desired != Desired.STOP }) {
            if (s.executionClass == ExecutionClass.PREPARE) {
                val prepIter = store.execution.placement(s.id).preparationIteration ?: ExecutionStore.PREPARATION
                if (store.execution.isPreparationCommitted(job.id, prepIter)) {
                    store.execution.loseSession(s.id, "prepared")
                    continue
                }
                if (prepIter != ExecutionStore.PREPARATION && s.allocation == null && store.unclaimed(job.id) == 0) {
                    store.execution.loseUnallocatedSession(s.id, "no-unclaimed-work")
                    continue
                }
            }
            if (s.executionClass == ExecutionClass.SOLVE && s.allocation == null && store.unclaimed(job.id) == 0) {
                // This worker may itself have bound and claimed the last row since the session snapshot.
                store.execution.loseUnallocatedSession(s.id, "no-unclaimed-work")
                continue
            }
            // An unregistered worker cannot drain at a claim boundary and may never find capacity.
            // Retirement serializes with registration, so a worker that already bound keeps its row.
            if ((current.paused || s.desired == Desired.DRAIN) && store.execution.loseUnallocatedSession(s.id, "drained")) continue
            if (s.executionClass == ExecutionClass.SOLVE && !mayStartSolve() &&
                store.execution.loseUnallocatedSession(s.id, "journal-pressure")) continue
            // Pending allocations cannot reach the claim boundary themselves. Release their reservation
            // so higher-priority work can be admitted; bound native workers yield on their next claim.
            val sessionPlacement = store.execution.placement(s.id)
            if (s.allocation == null && sessionPlacement.native &&
                !nativePriorityAllows(job.id) &&
                store.execution.loseUnallocatedSession(s.id, "priority")) continue
            if (s.allocation == null && !sessionPlacement.native &&
                !cloudPriority(job.id, sessionPlacement.nodeClass) &&
                store.execution.loseUnallocatedSession(s.id, "priority")) continue
            if (current.paused) store.execution.drain(s.id)
            if (!current.paused && s.desired == Desired.RUN && s.allocation != null) {
                val submitted = Json.parseToJsonElement(store.execution.submission(s.id)).jsonObject
                // A sharing-policy change retires the worker after its accepted iteration, preserving compilation.
                if (placementPolicy(submitted) != submitted) store.execution.drain(s.id)
            }
            val allocations = nomad.allocations(s.nomadJobId)
            store.execution.observed(s.id, allocations.joinToString { "${it.id}:${it.client}:${it.node}" })
            if (s.allocation == null && s.executionClass == ExecutionClass.PREPARE) {
                store.execution.preparationNode(s.id, allocations.filter { it.retained }.singleOrNull()?.node?.takeIf { it.isNotBlank() })
            }
            if (!current.paused && s.allocation == null && allocations.isEmpty()) {
                val submission = Json.parseToJsonElement(store.execution.submission(s.id)).jsonObject
                val next = placement(submission, s.budget)
                val reason = when {
                    SessionPlacement.of(next).nodeClass != SessionPlacement.of(submission).nodeClass ->
                        if (next["Meta"]?.jsonObject?.get("lab_spot_fallback_reason")?.jsonPrimitive?.content == "repeated-preparation-interruption")
                            "placement-preparation-interrupted" else "placement-spot-unavailable"
                    next["Affinities"] != submission["Affinities"] -> "placement-billing-affinity"
                    else -> "placement-cpu-capacity"
                }
                if (next != submission && store.execution.loseUnallocatedSession(s.id, reason)) continue
            }
            val bound = allocations.firstOrNull { it.id == s.allocation }
            if ((s.allocation != null && (bound == null || !bound.retained)) ||
                (s.allocation == null && allocations.isNotEmpty() && allocations.none { it.retained })) {
                // A different allocation's exit must never be attributed to this bound worker.
                val exited = if (s.allocation != null) bound else allocations.maxByOrNull { it.createdAt }
                // Persist a bounded, credential-free receipt before retiring the attempt, including old worker releases.
                val evidence = (s.allocation ?: exited?.id)?.let { runCatching { nomad.allocation(it) }.getOrNull() } ?: exited
                // A list stub can lag the full allocation or omit a still-running bound worker.
                if (evidence?.retained == true) {
                    if (s.allocation == null && evidence.node.isNotBlank()) placedPending += s.id
                    continue
                }
                if (s.executionClass == ExecutionClass.PREPARE) {
                    val detail = evidence?.termination?.let { Json.encodeToString(it) } ?: "unavailable"
                    store.execution.note(job.id, s.id, "preparation-termination:$detail")
                }
                if (!current.paused && s.desired == Desired.RUN && s.allocation == null && evidence != null &&
                    startupFailure(s, evidence) >= 3) continue
                if (!current.paused && s.desired == Desired.RUN && s.executionClass == ExecutionClass.PREPARE && exited?.client == "failed") {
                    // List stubs can omit task events. Fetch full evidence before classifying a worker crash.
                    val exit = exited.workerExit ?: evidence?.workerExit
                    if (exit?.code == WORKER_SOFTWARE_EXIT && store.execution.preparationExited(s.id, exit.code)?.count?.let { it >= 3 } == true) continue
                }
                val reason = when {
                    current.paused -> "drained"
                    s.desired == Desired.DRAIN -> if (store.execution.yieldedForPriority(job.id, s.id)) "priority" else "drained"
                    evidence?.client == "complete" && !store.execution.hasActiveAttempt(s.id) -> "idle"
                    evidence?.desired == "stop" && evidence.client in setOf("pending", "running", "lost") -> "retired:allocation-stopped"
                    else -> "infrastructure:${evidence?.client ?: "failed"}"
                }
                val receipt = AllocationTerminationReceipt(s.allocation ?: evidence?.id, s.node ?: evidence?.node,
                    System.currentTimeMillis(), evidence?.termination)
                // If our snapshot saw an unbound session, retire conditionally under the store lock so a worker that
                // concurrently registered and bound a fresh allocation is never killed by stale observation state.
                if (s.allocation == null) store.execution.loseUnallocatedSession(s.id, reason, termination = receipt)
                else store.execution.loseSession(s.id, reason, termination = receipt)
            } else if (s.allocation == null && allocations.any { it.retained && it.node.isNotBlank() }) {
                placedPending += s.id
            }
        }
        if (store.jobStatus(job.id)?.isActive != true) return yielded
        val sessions = store.execution.sessions(job.id)
        val stopped = sessions.isNotEmpty() && sessions.all { it.desired == Desired.STOP }
        // Every real worker must have retired first. Retain elapsed allowance, then stop charging idle
        // queue/projection time; a later bind starts the same clock again, without refunding any costs.
        if (stopped) store.execution.pauseClock(job.id)
        if (current.paused && stopped) return yielded
        if (!current.paused && (store.unclaimed(job.id) > 0 || !current.setupDone && !prepared && sessions.any { it.executionClass == ExecutionClass.PREPARE }) && stopped) {
            // Once preparation is accepted, only admission may create the first solve session. Replacing a
            // stopped preparation here races plan publication and recreates already accepted preparation.
            val phase = if (!prepared && !current.setupDone && sessions.any { it.executionClass == ExecutionClass.PREPARE })
                ExecutionClass.PREPARE else ExecutionClass.SOLVE
            val previous = store.execution.latestSession(job.id, phase)?.takeIf { it.desired == Desired.STOP } ?: return yielded
            if (previous.executionClass == ExecutionClass.PREPARE) {
                if (store.execution.pendingPreparationRetry(job.id) != null) return yielded
                try { Experiments.requireExecutable(store.execution.manifestSummary(previous.id).experiment) }
                catch (failure: IllegalArgumentException) {
                    store.execution.failIfActive(job.id, "Nomad preparation/admission: ${failure.message}")
                    return yielded
                }
            }
            // Queue admission owns intentional handoffs (native, warm cloud, Spot alternative) and priority-retired
            // solves; do not recreate the original cloud intent in between.
            val observation = store.execution.reports(job.id).firstOrNull { it.session.id == previous.id }?.observation
            if (previous.executionClass == ExecutionClass.SOLVE &&
                observation in setOf("placement-native-capacity", SPOT_ALTERNATIVE, WARM_CLOUD_ALTERNATIVE, QUOTA_ALTERNATIVE, COLD_GROWTH_UNNEEDED, "priority")) return yielded
            // Queue admission owns cloud priority-retired preparations (pendingPreparationRetry matches HARD_QUOTA
            // only); native preparations retired for priority must still be replaced here once the local host is free.
            if (previous.executionClass == ExecutionClass.PREPARE &&
                (observation in setOf("placement-native-capacity", SPOT_ALTERNATIVE, WARM_CLOUD_ALTERNATIVE, QUOTA_ALTERNATIVE) ||
                    observation == "priority" && !store.execution.placement(previous.id).native)) return yielded
            // pauseClock above has retained all accrued allowance once every real session stopped.
            if (previous.executionClass == ExecutionClass.SOLVE && !mayStartSolve()) return yielded
            // Worker/node loss revokes ownership, never the experiment. Keep its frozen inputs and
            // accepted results, and let a fresh session wait for any compatible replacement node.
            replace(previous)
        }
        return yielded
    }

    private fun projectLog(job: Long) {
        val current = store.jobHeader(job) ?: return
        val marker = Triple(store.execution.lastEventId(job), current.status, current.error)
        if (projectedLogs[job] == marker) return
        val events = store.execution.events(job)
        val text = events.joinToString("\n", postfix = "\n") { event ->
            "${java.time.Instant.ofEpochMilli(event.at)} ${event.session ?: "experiment"} ${event.detail}"
        } + "status: ${current.status}\n" + (current.error?.let { "error: $it\n" } ?: "")
        val path = jobDirectory(job).resolve("job.log")
        Files.createDirectories(path.parent)
        if (!Files.isRegularFile(path) || Files.readString(path) != text) path.writeAtomically(text)
        projectedLogs[job] = marker
    }

    private fun startupFailure(session: ExecutionSession, evidence: NomadAllocation): Int {
        val submission = Json.parseToJsonElement(store.execution.submission(session.id)).jsonObject
        val task = submission.getValue("TaskGroups").jsonArray.single().jsonObject.getValue("Tasks").jsonArray
            .map { it.jsonObject }.single { it["Name"]?.jsonPrimitive?.content == "worker" }
        val config = task.getValue("Config").jsonObject
        val image = config["image"]?.jsonPrimitive?.contentOrNull
        val executable = if (image != null) "/opt/lab/worker-entrypoint.sh" else config["command"]?.jsonPrimitive?.contentOrNull ?: "unknown"
        // Do not retain arbitrary environment dumps in ordinary logs. Known credentials and JWTs are redacted.
        val secrets = task["Env"]?.jsonObject.orEmpty().filterKeys {
            Regex("(?i)token|password|secret|credential|key").containsMatchIn(it)
        }.values.mapNotNull { it.jsonPrimitive.contentOrNull }.filter { it.isNotEmpty() }
        fun clean(value: String): String {
            var text = value
            for (secret in secrets) text = text.replace(secret, "[redacted]")
            return text.replace(Regex("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"), "[redacted-jwt]")
                .map { if (it.isISOControl()) ' ' else it }.joinToString("")
        }
        val exit = evidence.workerExit?.code
        val kind = when {
            evidence.client != "failed" || evidence.desired != "run" -> null
            exit in setOf(126, 127) -> "exit-$exit"
            evidence.launchError != null -> when {
                evidence.launchError.contains("permission denied", ignoreCase = true) -> "exec-permission"
                evidence.launchError.contains("exec format error", ignoreCase = true) -> "exec-format"
                else -> "exec-missing"
            }
            else -> null
        }
        val stderr = runCatching { nomad.startupStderr(evidence.id) }.getOrNull()
        val diagnostic = clean("allocation=${evidence.id}, executable=$executable, image=${image ?: "native"}, release=${session.release}, " +
            "exit=${exit ?: evidence.termination?.exitCode ?: "unknown"}; " +
            "launch=${evidence.launchError?.let(::clean)?.take(2048) ?: "unavailable"}; stderr=${stderr?.let(::clean)?.takeLast(4096) ?: "unavailable"}").take(8192)
        val fingerprint = kind?.let { ExecutionStore.digest("${session.release}:$config:$it") }
        return store.execution.workerStartupFailed(session.id, fingerprint, diagnostic)
    }
}
