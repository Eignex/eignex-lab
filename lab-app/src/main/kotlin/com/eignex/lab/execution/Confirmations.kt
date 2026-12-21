package com.eignex.lab.execution

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

/** Queues a confirmation when a scheduled run's results flip against the schedule's previous run of the same experiment. */
internal class Confirmations(private val local: LocalNode, private val paths: DataPaths, private val store: Store) {
    fun queue(job: Job) {
        val spec = job.experiment
        val series = (job.origin as? JobOrigin.Scheduled)?.schedule ?: return
        if (!spec.isBench || Experiments.arms(spec).any { it.values["backend"] == REFERENCE_BACKEND }) return
        val schedule = store.schedules.all().singleOrNull { it.name == series } ?: return
        val currentCases = firstArmCases(job.id)
        val benchmarks = BenchTransitions.enabled(currentCases)
        if (job.status != Status.DONE && !(benchmarks && job.status == Status.FAILED)) return
        val fingerprint = Experiments.sweepFingerprint(spec)
        val history = store.jobs(limit = PREVIOUS_RUNS, name = series)
            .filter { it.id < job.id && (it.status == Status.DONE || benchmarks && it.status == Status.FAILED) &&
                it.experiment.let(Experiments::sweepFingerprint) == fingerprint }
            .sortedByDescending { it.id }
        val previous = history.firstOrNull() ?: return
        val previousCases = firstArmCases(previous.id)
        var reference = previous
        var flips = Confirm.flips(previousCases, currentCases, candidate = true)
        history.getOrNull(1)?.let { baseline ->
            val baselineCases = firstArmCases(baseline.id)
            val anchored = Confirm.persistent(baselineCases, previousCases, currentCases)
            if (anchored.persistentObjectiveLost.isNotEmpty()) {
                reference = baseline
                flips = anchored
            }
        }
        val before = reference.sha ?: return
        val after = job.sha ?: return
        if (before == after) return
        if (flips.confirmable.isEmpty()) return
        val confirmation = Confirm.spec(series, spec.copy(priority = schedule.priority), before, after, flips, job.id, reference.id,
            sourceCases = currentCases)
        val origin = JobOrigin.Confirmation(series)
        // The name filter selects the stored confirmation series, including its ~confirm suffix.
        if (store.jobs(limit = 100, name = origin.series).any { it.name == confirmation.name && it.experiment == confirmation }) return
        val id = store.create(confirmation.name, after, emptyList(), Experiments.defaultSessionVcpus(confirmation, local.defaultParallel), confirmation.priority, confirmation,
            origin)
        logJob(paths, job.id, "${flips.lost.size} feasibility lost, ${flips.gained.size} gained; " +
            "${flips.benchmarkFailed.size} benchmark failures, ${flips.benchmarkRecovered.size} recoveries; " +
            "${flips.metricLost.size} metric regressions, ${flips.metricGained.size} improvements; " +
            "${flips.proofLost.size} proof lost, ${flips.proofGained.size} gained; " +
            "${flips.objectiveLost.size} objective worse, ${flips.objectiveGained.size} better against job ${reference.id}: queued confirmation job $id")
    }

    private fun firstArmCases(jobId: Long): List<CaseResult> {
        val label = store.plans.arms(jobId).firstOrNull()?.arm?.label ?: return emptyList()
        return OptimumClaims.qualify(store, store.plans.cases(jobId)).filter { it.arm == label }
    }

    private companion object {
        const val PREVIOUS_RUNS = 50
    }
}
