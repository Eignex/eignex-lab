package com.eignex.lab.web

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*
import java.net.URLEncoder
import java.time.Instant
import kotlinx.html.*

/** One job: its settings, controls while it is unfinished, and every command with its output. */
internal fun jobPage(
    status: StatusSettings,
    job: Job,
    failedOnly: Boolean,
    arms: List<PlannedArm> = emptyList(),
    cases: List<CaseResult> = emptyList(),
    showCommands: Boolean = true,
    previous: Long? = null,
    references: Map<ProblemKey, Reference> = emptyMap(),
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
    parallelism: Pair<Int, Int>? = null,
): Html =
    page("${job.id} ${job.name} · eignex lab", live = job.status.isActive) {
        val active = job.status.isActive
        header {
            h1 {
                emit(job.id)
                text(" ")
                emit(job.name)
            }
            job.experiment.description
                .takeIf { it.isNotBlank() }
                ?.let {
                    p(classes = "description") {
                        emit(it)
                    }
                }
        }
        div {
            attributes["id"] = "job"
            attributes["data-live"] = ""
            section(classes = "job-overview") {
                attributes["aria-label"] = "Job overview"
                div {
                    span(classes = "eyebrow") {
                        text("Status")
                    }
                    emit(statusCell(job, null, nodes))
                }
                div {
                    span(classes = "eyebrow") {
                        text("Case progress")
                    }
                    emit(progress(job))
                }
                div {
                    span(classes = "eyebrow") {
                        text("Elapsed")
                    }
                    strong { emit(elapsed(job)) }
                }
                div {
                    span(classes = "eyebrow") {
                        text("Repository / ref")
                    }
                    emit(job.experiment.repository)
                    br {}
                    emit(refText(status.repoUrl, job))
                }
            }
            nav(classes = "section-links") {
                attributes["aria-label"] = "Job sections"
                a(href = "#results") {
                    text("Results")
                }
                a(href = "#job-details") {
                    text("Execution details")
                }
                if (
                    job.experiment.work == Work.Recipe ||
                        cases.any {
                            it.problem.benchCase?.attributes?.get("recordSchema") == "solver-v1"
                        }
                )
                    a(href = "#problems") {
                        text("Problems")
                    }
                if (job.experiment.work is Work.Bench)
                    a(href = "#bench-results") {
                        text("Case metrics")
                    }
                a(href = "/jobs/${job.id}/files") {
                    text("Files & logs")
                }
            }
            details(classes = "panel job-details") {
                attributes["id"] = "job-details"

                summary {
                    text("Execution details ")
                    span(classes = "muted") {
                        text("· preparation, placement and configuration")
                    }
                }
                dl(classes = "meta") {
                    if (job.backend == Backend.NOMAD) {
                        dt { text("execution") }
                        dd {
                            text("Nomad · ")
                            a(href = "/jobs/${job.id}/execution") {
                                text("sessions and generations")
                            }
                            text(" · ")
                            a(href = "/nodes") {
                                text("nodes")
                            }
                        }
                    }
                    for (report in preparation.filter { it.preparation != null }) {
                        dt { text("preparation") }
                        dd { emit(preparationDetails(report)) }
                    }
                    dt { text("created") }
                    dd { emit(ago(job.createdAt)) }
                    if (job.startedAt != null) {
                        dt { text("started") }
                        dd { emit(ago(job.startedAt)) }
                    }
                    if (job.finishedAt != null) {
                        dt { text("finished") }
                        dd { emit(ago(job.finishedAt)) }
                    }
                    dt { text("where") }
                    dd { emit(hostCell(job, hosts, nodes)) }
                    job.experiment.nodeTags?.let { selector ->
                        dt { text("node tags") }
                        dd {
                            if (selector.require.isNotEmpty()) {
                                text("require ")
                                emit(selector.require.sorted().joinToString())
                            }
                            if (selector.exclude.isNotEmpty()) {
                                text("; exclude ")
                                emit(selector.exclude.sorted().joinToString())
                            }
                        }
                    }
                    if (hosts.size > 1 || hosts.any { it.host != RecordedHost.Local }) {
                        // One job's iterations may run on different machines, every arm of one
                        // iteration on the same one.
                        dt { text("hosts") }
                        dd {
                            emit(hosts.joinHtml(buildHtml { br {} }) { htmlText(it.text()) })
                            br {}
                            small(classes = "muted") {
                                text(
                                    "each iteration's arms ran on one machine; timing across iterations mixes machines",
                                )
                            }
                        }
                    }
                    dt { text("vcpus") }
                    dd { emit(job.vcpus) }
                    dt { text("priority") }
                    dd { emit(job.priority) }
                    dt { text("files") }
                    dd {
                        a(href = "/jobs/${job.id}/files") {
                            text("all files")
                        }
                        for (log in listOf("setup.log", "job.log")) {
                            if (log in files.logs) {
                                text(" · ")
                                a(href = "/jobs/${job.id}/files/${log}") {
                                    emit(log)
                                }
                            }
                        }
                    }
                    holds
                        .maxOfOrNull { it.expiresAt }
                        ?.let { end ->
                            dt { text("held") }
                            dd {
                                text("held for download until ")
                                emit(clockTime(end))
                                text(": the disk's trim leaves its files alone")
                            }
                        }
                }
            }
            dl(classes = "meta job-notices") {
                job.experiment.capped
                    .takeIf { it.isNotEmpty() }
                    ?.let { caps ->
                        dt { text("capped") }
                        dd { emit(caps.joinHtml(buildHtml { br {} }) { htmlText(it) }) }
                    }
                if (job.experiment.measurement == Measurement.NATIVE_STARTUP) {
                    dt { text("instrumented") }
                    dd { text("native startup sampling: times are no runtime measurement") }
                }
                job.experiment.compilationRecording?.let { mode ->
                    val recording =
                        if (mode == Experiments.COMPILATION_JFR_LOG) "compilation and HotSpot log"
                        else "compilation recording"
                    dt { text("instrumented") }
                    dd {
                        span(classes = "PARTIAL") {
                            emit(recording)
                        }
                        text(": every compilation of each ")
                        text("case's CLI is recorded, so its times are no runtime measurement")
                    }
                }
            }
            parallelism
                ?.takeIf { active }
                ?.let { (executing, pending) ->
                    p {
                        emit(executing)
                        text(" executing / ")
                        emit(
                            Experiments.caseConcurrency(
                                job.vcpus,
                                Experiments.caseCpus(job.experiment),
                            ),
                        )
                        text(" requested slots")
                        if (pending > 0) {
                            text(" · ")
                            emit(pending)
                            text(" awaiting allocation")
                        }
                        text(" · ")
                        a(href = "/jobs/${job.id}/execution") {
                            text("worker details")
                        }
                    }
                }
            job.error?.let {
                pre(classes = "error") {
                    emit(it)
                }
            }
            if (
                job.backend == Backend.NOMAD &&
                    (job.status == Status.FAILED || job.status == Status.CANCELLED)
            ) {
                div(classes = "actions job-actions") {
                    button {
                        attributes["onclick"] =
                            "act('/jobs/${job.id}/retry', null, 'Queue job ${job.id} again?')"
                        text("retry")
                    }
                    span(classes = "muted") {
                        text("queues its unfinished cases again; finished ones are kept")
                    }
                }
            }
            if (active) {
                val id = job.id
                div(classes = "actions job-actions") {
                    emit(
                        if (job.paused) {
                            buildHtml {
                                button {
                                    attributes["onclick"] = "act('/jobs/${id}/resume')"
                                    text("resume")
                                }
                            }
                        } else {
                            buildHtml {
                                button {
                                    attributes["onclick"] = "act('/jobs/${id}/pause')"
                                    text("pause")
                                }
                            }
                        },
                    )
                    label {
                        text("priority ")
                        input {
                            attributes["aria-label"] = "Job priority"
                            attributes["id"] = "priority"
                            attributes["type"] = "number"
                            attributes["value"] = (job.priority).toString()
                        }
                    }
                    button {
                        attributes["onclick"] =
                            "act('/jobs/${id}/priority', {priority: +document.getElementById('priority').value})"
                        attributes["aria-label"] = "Set priority"
                        text("set")
                    }
                    label {
                        text("vcpus ")
                        input {
                            attributes["aria-label"] = "Job vCPUs"
                            attributes["id"] = "vcpus"
                            attributes["type"] = "number"
                            attributes["min"] = "1"
                            attributes["value"] = (job.vcpus).toString()
                        }
                    }
                    button {
                        attributes["onclick"] =
                            "act('/jobs/${id}/vcpus', {vcpus: +document.getElementById('vcpus').value})"
                        attributes["aria-label"] = "Set vCPUs"
                        text("set")
                    }
                    if (!job.cancelRequested) {
                        button(classes = "danger") {
                            attributes["onclick"] =
                                "act('/jobs/${id}/cancel', null, 'Cancel job ${id}?')"
                            text("cancel")
                        }
                    }
                }
            }
            if (previous != null) {
                p {
                    text("Previous run of this schedule: ")
                    a(href = "/jobs/${previous}") {
                        emit(previous)
                    }
                    text(" · ")
                    a(href = "/compare?jobs=${previous},${job.id}") {
                        text("compare with it")
                    }
                    text(" · ")
                    a(href = "/trend${query("name" to job.origin.series)}") {
                        text("trend")
                    }
                }
            }
            div {
                attributes["id"] = "results"
            }
            val spec = job.experiment
            val requestedArms = arms.filter {
                it.arm.values["backend"] != REFERENCE_BACKEND && ValidationRequest.requested(spec, it.arm.values)
            }.map { it.arm.label }.toSet()
            val uncheckedFormats = cases.filter { it.arm in requestedArms && !Checkers.covers(it.problem.format) }
                .map { it.problem.format.uppercase().ifBlank { "an unspecified format" } }.distinct().sorted()
            if (uncheckedFormats.isNotEmpty()) {
                p(classes = "note") {
                    text("Source validation was requested, but no lab checker is available for ${uncheckedFormats.joinToString()}. ")
                    text("Checker availability is optional; native solver results still count.")
                }
            }
            when (spec.work) {
                is Work.Analysis -> run { emit(analysisSection(job, spec, files)) }
                is Work.Bench -> {
                    if (
                        job.origin is JobOrigin.Confirmation &&
                            job.status.isTerminal &&
                            BenchTransitions.enabled(cases)
                    ) {
                        val transitions = Confirm.confirmed(cases)
                        p {
                            text("Confirmed benchmark transitions: ")
                            emit(transitions.benchmarkFailed.size)
                            text(" failures, ")
                            emit(transitions.benchmarkRecovered.size)
                            text(" recoveries; ")
                            emit(transitions.metricLost.size)
                            text(" metric regressions, ")
                            emit(transitions.metricGained.size)
                            text(" improvements.")
                        }
                    }
                    if (
                        cases.any {
                            it.problem.benchCase?.attributes?.get("recordSchema") == "solver-v1"
                        }
                    )
                        emit(experimentSection(status.repoUrl, job.id, arms, cases, references))
                    emit(benchSection(job, cases, arms))
                }
                is Work.Profile,
                is Work.Script -> run { emit(singleCaseSection(job, spec, files)) }
                Work.Recipe ->
                    run { emit(experimentSection(status.repoUrl, job.id, arms, cases, references)) }
            }
            if (!showCommands) {
                p {
                    a(href = "/jobs/${job.id}?commands") {
                        text("every case's command")
                    }
                }
                return@div
            }
            val commands =
                if (failedOnly) job.commands.filter { it.status == Status.FAILED } else job.commands
            h2 {
                attributes["id"] = "commands"
                text("Commands")
                if (failedOnly) {
                    text(" ")
                    small {
                        emit(commands.size)
                        text(" failed of ")
                        emit(job.commands.size)
                        text(" · ")
                        a(href = "/jobs/${job.id}") {
                            text("show all")
                        }
                    }
                } else if (job.failed > 0) {
                    text(" ")
                    small {
                        a(href = "/jobs/${job.id}?failed") {
                            text("show the ")
                            emit(job.failed)
                            text(" failed")
                        }
                    }
                }
            }
            div(classes = "scroll") {
                table {
                    tr {
                        th { text("#") }
                        th { text("command") }
                        th { text("status") }
                        th { text("host") }
                        th { text("started") }
                        th { text("elapsed") }
                        th { text("output") }
                    }
                    val legacyHost =
                        if (job.experiment.host == Experiments.AWS_HOST) RecordedHost.UnknownCloud
                        else RecordedHost.Local
                    for (command in commands) {
                        val exit =
                            command.exitCode
                                ?.takeIf { it != 0 }
                                ?.let {
                                    buildHtml {
                                        br {}
                                        small {
                                            text("exit ")
                                            emit(it)
                                        }
                                    }
                                } ?: ""
                        tr {
                            td { emit(command.index) }
                            td { code { emit(command.cmd) } }
                            td(classes = (command.status).toString()) {
                                emit(command.status)
                                emit(exit)
                                emit(terminations(files, command.index))
                            }
                            // Where it ran; a case started before the lab recorded that ran on its
                            // job's host.
                            val host =
                                command.host
                                    ?: legacyHost.takeIf {
                                        command.status != Status.QUEUED &&
                                            command.status != Status.CANCELLED
                                    }
                            td {
                                emit(
                                    host?.let { buildHtml { code { emit(it.text) } } }.orEmpty(),
                                )
                            }
                            td { emit(ago(command.startedAt)) }
                            td { emit(duration(command.startedAt, command.finishedAt)) }
                            td {
                                if (command.status != Status.QUEUED) {
                                    emit(
                                        output(
                                            job.id,
                                            files,
                                            "${command.index}.out",
                                            command.status == Status.RUNNING,
                                        ),
                                    )
                                    br {}
                                    emit(
                                        output(
                                            job.id,
                                            files,
                                            "${command.index}.err",
                                            command.status == Status.RUNNING,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

/**
 * Why case [index]'s processes were ended ([Termination]), a line each, with when it happened on
 * hover.
 */
internal fun terminations(files: JobDirView, index: Int): Html =
    files.terminations[index].orEmpty().joinHtml { line ->
        val at = line.substringBefore(' ').toLongOrNull()
        buildHtml {
            br {}
            small(classes = "muted") {
                at?.let { title = java.time.Instant.ofEpochMilli(it).toString() }
                +(if (at == null) line else line.substringAfter(' '))
            }
        }
    }

private fun duration(from: Long?, to: Long?): String {
    if (from == null) return ""
    return clock(((to ?: now()) - from) / 1000)
}
