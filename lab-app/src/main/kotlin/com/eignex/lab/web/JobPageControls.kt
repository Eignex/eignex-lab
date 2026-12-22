package com.eignex.lab.web

import com.eignex.lab.domain.*
import kotlinx.html.*

/**
 * An active Nomad job's case slots, under its progress: how many execute in parallel out of the slots bound on workers,
 * and how many await allocation.
 */
internal fun FlowContent.workerSlots(model: JobPageModel) {
    val (executing, allocated, pending) = model.parallelism?.takeIf { model.active } ?: return
    val job = model.job
    br {}
    small {
        emit(executing)
        if (allocated > 0) {
            text(" of ")
            emit(allocated)
            text(if (allocated == 1) " slot running" else " slots running")
        } else {
            text(" slots running")
        }
        if (pending > 0) {
            text(" · ")
            emit(pending)
            text(" awaiting allocation")
        }
        text(" · ")
        a(href = "/jobs/${job.id}/execution") {
            text("workers")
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
        if (job.preparedAdmissionHold == PreparedAdmissionHold.Hours) {
            button {
                attributes["onclick"] =
                    "act('/jobs/$id/resume?confirm=true', null, 'Confirm the estimated experiment hours and resume job $id?')"
                text("confirm hours and resume")
            }
        } else if (job.paused) {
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
            text("session vCPUs ")
            input {
                attributes["aria-label"] = "Job session vCPUs"
                attributes["id"] = "session-vcpus"
                attributes["type"] = "number"
                attributes["min"] = "1"
                attributes["value"] = job.sessionVcpus.toString()
            }
        }
        button {
            attributes["onclick"] =
                "act('/jobs/${id}/session-vcpus', {sessionVcpus: +document.getElementById('session-vcpus').value})"
            attributes["aria-label"] = "Set session vCPUs"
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
