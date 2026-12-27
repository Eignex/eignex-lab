package com.eignex.lab.web

import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import kotlinx.html.*

/**
 * One job: where it stands and its controls while it is unfinished, then its results, and last how it ran and every
 * command with its output.
 */
internal fun jobPage(
    status: StatusSettings,
    job: Job,
    failedOnly: Boolean,
    arms: List<PlannedArm> = emptyList(),
    cases: List<CaseResult> = emptyList(),
    showCommands: Boolean = true,
    references: Map<ProblemKey, List<Reference>> = emptyMap(),
    /** The downloads' holds on this job that have not lapsed ([Hold]). */
    holds: List<Hold> = emptyList(),
    /** Each host's part of the job ([Store.hostProgress]). */
    hosts: List<HostProgress> = emptyList(),
    nodes: List<JobNode> = emptyList(),
    preparation: List<ExecutionSessionReport> = emptyList(),
    /**
     * What the job's directory holds ([JobDirView.read]); the route reads it before rendering,
     * behind the volume probe.
     */
    files: JobDirView = JobDirView.read(status.paths, job, showCommands, failedOnly),
    parallelism: JobParallelism? = null,
    drainingForUpdate: Boolean =
        java.nio.file.Files.exists(status.paths.nativeYield) && Placement.restrictedToLocal(job.experiment, job.origin),
): Html {
    val model = JobPageModel(status, job, failedOnly, arms, cases, showCommands, references, holds, hosts,
        nodes, preparation, files, parallelism, drainingForUpdate)
    return page("${job.id} ${job.name} · eignex lab", live = model.active) {
        jobHeader(job)
        div {
            attributes["id"] = "job"
            attributes["data-live"] = ""
            jobOverview(model)
            job.error?.let {
                pre(classes = "error") {
                    emit(it)
                }
            }
            jobControls(job)
            jobNotices(job.experiment)
            sectionLinks(model)
            div {
                attributes["id"] = "results"
            }
            workSection(model)
            executionDetails(model)
            commandsSection(model)
        }
    }
}

/**
 * What the job page renders from: what the route read for it, and what several of its sections derive from that,
 * derived once.
 */
internal class JobPageModel(
    val status: StatusSettings,
    val job: Job,
    /** Whether only the failed commands are listed. */
    val failedOnly: Boolean,
    val arms: List<PlannedArm>,
    val cases: List<CaseResult>,
    /** Whether the commands are listed, or only linked. */
    val showCommands: Boolean,
    val references: Map<ProblemKey, List<Reference>>,
    val holds: List<Hold>,
    val hosts: List<HostProgress>,
    val nodes: List<JobNode>,
    val preparation: List<ExecutionSessionReport>,
    val files: JobDirView,
    /** Live solve concurrency, bound solve slots, and slots awaiting allocation for an active Nomad job. */
    val parallelism: JobParallelism?,
    /** Whether this local-only job is waiting because the local host is draining for a lab self-update. */
    val drainingForUpdate: Boolean = false,
) {
    val spec: ExperimentSpec get() = job.experiment

    /** Unfinished: the page refreshes itself and offers the job's controls. */
    val active: Boolean = job.status.isActive

    /** Whether any case wrote a solver record: the page then shows its problems, as a recipe's does. */
    val solverRecords: Boolean = cases.any { it.problem.benchCase?.attributes?.get("recordSchema") == "solver-v1" }

    /** The commands the page lists: only the failed ones when [failedOnly]. */
    val commands: List<Command> =
        if (failedOnly) job.commands.filter { it.status == Status.FAILED } else job.commands
}
