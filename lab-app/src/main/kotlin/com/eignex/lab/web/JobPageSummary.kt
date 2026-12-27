package com.eignex.lab.web

import com.eignex.lab.domain.*
import kotlinx.html.*

/** The job's id and name, and what its experiment says it tests. */
internal fun FlowContent.jobHeader(job: Job) {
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
}

/** Where the job stands at a glance: its status, case progress, running time, and what it builds. */
internal fun FlowContent.jobOverview(model: JobPageModel) {
    val job = model.job
    section(classes = "job-overview") {
        attributes["aria-label"] = "Job overview"
        div {
            span(classes = "eyebrow") {
                text("Status")
            }
            emit(statusCell(job, null, model.nodes, model.drainingForUpdate))
        }
        div {
            span(classes = "eyebrow") {
                text("Case progress")
            }
            emit(progress(job))
            workerSlots(model)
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
            emit(refText(model.status.repoUrl, job))
        }
    }
}

/** Links to the page's sections that this job has, to its files, and from a scheduled job to the run before it. */
internal fun FlowContent.sectionLinks(model: JobPageModel) {
    val job = model.job
    nav(classes = "section-links") {
        attributes["aria-label"] = "Job sections"
        a(href = "#results") {
            text("Results")
        }
        val referenceRun = model.arms.isNotEmpty() && model.arms.all { it.arm.values["backend"] == REFERENCE_BACKEND }
        if (model.references.isNotEmpty() && !referenceRun)
            a(href = "#reference") {
                text("Reference")
            }
        if (model.spec.work == Work.Recipe || model.solverRecords)
            a(href = "#problems") {
                text("Problems")
            }
        if (model.spec.work is Work.Bench)
            a(href = "#bench-results") {
                text("Case metrics")
            }
        a(href = "/jobs/${job.id}/files") {
            text("Files & logs")
        }
        a(href = "#job-details") {
            text("Execution details")
        }
        val schedule = when (val origin = job.origin) {
            is JobOrigin.Scheduled -> origin.schedule
            is JobOrigin.Confirmation -> origin.schedule
            is JobOrigin.Submitted -> null
        }
        if (schedule != null) a(href = "/trend${query("name" to schedule)}") { text("Regression history") }
    }
}

/** The folded details of how the job ran: preparation, placement, timing, configuration, logs and holds. */
internal fun FlowContent.executionDetails(model: JobPageModel) {
    val job = model.job
    details(classes = "panel job-details") {
        attributes["id"] = "job-details"
        attributes["data-open-on-hash"] = "job-details"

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
            for (report in model.preparation.filter { it.preparation != null }) {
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
            placement(model)
            dt { text("priority") }
            dd { emit(job.priority) }
            dt { text("files") }
            dd {
                a(href = "/jobs/${job.id}/files") {
                    text("all files")
                }
                for (log in listOf("setup.log", "job.log")) {
                    if (log in model.files.logs) {
                        text(" · ")
                        a(href = "/jobs/${job.id}/files/${log}") {
                            emit(log)
                        }
                    }
                }
            }
            model.holds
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
}

/** Where the job runs or ran: its host, the node tags it asked for, and each host's part of it. */
private fun DL.placement(model: JobPageModel) {
    val job = model.job
    val hosts = model.hosts
    dt { text("where") }
    dd { emit(hostCell(job, hosts, model.nodes, model.drainingForUpdate)) }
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
}

/** What the lab changed about the experiment, and instrumentation that makes its times no runtime measurement. */
internal fun FlowContent.jobNotices(spec: ExperimentSpec) {
    dl(classes = "meta job-notices") {
        spec.capped
            .takeIf { it.isNotEmpty() }
            ?.let { caps ->
                dt { text("capped") }
                dd { emit(caps.joinHtml(buildHtml { br {} }) { htmlText(it) }) }
            }
        if (spec.measurement == Measurement.NATIVE_STARTUP) {
            dt { text("instrumented") }
            dd { text("native startup sampling: times are no runtime measurement") }
        }
        spec.compilationRecording?.let { mode ->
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
}
