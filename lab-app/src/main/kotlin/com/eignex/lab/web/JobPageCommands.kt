package com.eignex.lab.web

import com.eignex.lab.domain.*
import com.eignex.lab.util.*
import kotlinx.html.*

/** Every case's command with its status, host, timing and output; only a link to them when they are not shown. */
internal fun FlowContent.commandsSection(model: JobPageModel) {
    if (!model.showCommands) {
        p {
            a(href = "/jobs/${model.job.id}?commands") {
                text("every case's command")
            }
        }
        return
    }
    commandsHeading(model)
    commandsTable(model)
}

/** The commands' heading, with a switch between all of them and only the failed ones. */
private fun FlowContent.commandsHeading(model: JobPageModel) {
    val job = model.job
    h2 {
        attributes["id"] = "commands"
        text("Commands")
        if (model.failedOnly) {
            text(" ")
            small {
                emit(model.commands.size)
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
}

private fun FlowContent.commandsTable(model: JobPageModel) {
    val job = model.job
    val files = model.files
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
            for (command in model.commands) {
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
