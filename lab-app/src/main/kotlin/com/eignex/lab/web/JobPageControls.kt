package com.eignex.lab.web

import com.eignex.lab.domain.*
import kotlinx.html.*

/** An active Nomad job's case slots: how many execute of those it asked for, and how many await allocation. */
internal fun FlowContent.workerSlots(model: JobPageModel) {
    val (executing, pending) = model.parallelism?.takeIf { model.active } ?: return
    val job = model.job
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

/** What can be done to the job: retry a failed or cancelled Nomad job; pause, reprioritise, resize or cancel an active one. */
internal fun FlowContent.jobControls(job: Job) {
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
    if (job.status.isActive) activeControls(job)
}

private fun FlowContent.activeControls(job: Job) {
    val id = job.id
    div(classes = "actions job-actions") {
        if (job.paused) {
            button {
                attributes["onclick"] = "act('/jobs/${id}/resume')"
                text("resume")
            }
        } else {
            button {
                attributes["onclick"] = "act('/jobs/${id}/pause')"
                text("pause")
            }
        }
        label {
            text("priority ")
            input {
                attributes["aria-label"] = "Job priority"
                attributes["id"] = "priority"
                attributes["type"] = "number"
                attributes["value"] = job.priority.toString()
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
                attributes["value"] = job.vcpus.toString()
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

/** A scheduled job's previous run, with links to compare with it and to the schedule's trend. */
internal fun FlowContent.previousRun(model: JobPageModel) {
    val previous = model.previous ?: return
    val job = model.job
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
