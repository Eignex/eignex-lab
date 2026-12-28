package com.eignex.lab.web

import com.eignex.lab.analysis.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import kotlinx.html.*

/**
 * A remark when source validation was requested for formats no lab checker covers. It changes nothing a reader must
 * act on, so it goes with the notes on reading the results, where the job shows results.
 */
private fun validationNotes(model: JobPageModel): List<String> {
    val spec = model.spec
    val requestedArms = model.arms.filter {
        it.arm.values["backend"] != REFERENCE_BACKEND && ValidationRequest.requested(spec, it.arm.values)
    }.map { it.arm.label }.toSet()
    val uncheckedFormats = model.cases.filter { it.arm in requestedArms && !Checkers.covers(it.problem.format) }
        .map { it.problem.format.uppercase().ifBlank { "an unspecified format" } }.distinct().sorted()
    if (uncheckedFormats.isEmpty()) return emptyList()
    return listOf(
        "Source validation was requested, but no lab checker is available for ${uncheckedFormats.joinToString()}. " +
            "Checker availability is optional; native solver results still count.",
    )
}

/** What the job's kind of work produced: its bench results, analysis, profile or problems. */
internal fun FlowContent.workSection(model: JobPageModel) {
    val job = model.job
    val spec = model.spec
    val notes = validationNotes(model)
    val results = spec.work == Work.Recipe || (spec.work is Work.Bench && model.solverRecords)
    if (!results) for (note in notes) p(classes = "note") { text(note) }
    when (spec.work) {
        is Work.Analysis -> emit(analysisSection(job, spec, model.files))
        is Work.Bench -> {
            confirmedTransitions(model)
            if (model.solverRecords)
                emit(experimentSection(model.status.repoUrl, job.id, model.arms, model.cases, model.references, notes))
            emit(benchSection(job, model.cases, model.arms))
        }
        is Work.Profile,
        is Work.Script -> emit(singleCaseSection(job, spec, model.files))
        Work.Recipe -> emit(experimentSection(model.status.repoUrl, job.id, model.arms, model.cases, model.references, notes))
    }
}

/** An ended confirmation job's confirmed benchmark transitions, when its bench opted into them. */
private fun FlowContent.confirmedTransitions(model: JobPageModel) {
    val job = model.job
    if (job.origin !is JobOrigin.Confirmation || !job.status.isTerminal || !BenchTransitions.enabled(model.cases)) return
    val transitions = Confirm.confirmed(model.cases)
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

/**
 * A profile job, or a retired script job: what it ran, its exit, and what it left in `$OUT`, each
 * readable with the job's files.
 */
private fun singleCaseSection(job: Job, spec: ExperimentSpec, files: JobDirView): Html = buildHtml {
    val profile = spec.work.profile
    if (profile != null) {
        h2 { text("Profile") }
        p {
            text("Runs ")
            code { emit(profile.script ?: profile.main) }
            if (profile.args.isNotEmpty()) {
                text(" with ")
                code { emit(profile.args.joinToString(" ")) }
            }
            text(" from ")
            code { emit(spec.repository) }
            text(" at the job's commit")
            if (profile.script == null) {
                text(", recording JFR to ")
                code { text("profile.jfr") }
                text(" in ")
                code {
                    emit("$")
                    text("OUT")
                }
            } else {
                text("; its output files are kept in ")
                code {
                    emit("$")
                    text("OUT")
                }
            }
            text(".")
        }
        p {
            text("Time limit: ")
            emit(Experiments.profileLimitText(spec))
            text(" (")
            emit(Experiments.duration(Experiments.PROFILE_TIMEOUT_MS))
            text(" unless the spec's ")
            code { text("timeout") }
            text(" says, at most ")
            emit(Experiments.duration(Experiments.PROFILE_MAX_TIMEOUT_MS))
            text("); at it the main gets SIGTERM, and SIGKILL ")
            emit(Experiments.STOP_GRACE_SEC)
            text(" s later if still running.")
        }
        Experiments.profileRunTimeoutSec(profile)?.let {
            p {
                text("Whole-job active-time limit: ")
                emit(it)
                text(" seconds, including setup and cleanup.")
            }
        }
        Experiments.profileCaps(spec).forEach {
            p(classes = "muted") {
                text("Capped: ")
                emit(it)
                text(".")
            }
        }
    } else {
        h2 { text("Script") }
        p(classes = "muted") {
            text("A retired script job: the lab no longer runs these.")
        }
    }
    (spec.work as? Work.Script)?.let { script ->
        script.file?.let {
            p {
                text("Runs ")
                code { emit(it) }
                text(" from the repository at the job's commit.")
            }
        }
        script.script?.let {
            pre(classes = "script") {
                emit(it)
            }
        }
    }
    val exit = files.exit
    p {
        emit(
            if (exit == null)
                buildHtml {
                    span(classes = "muted") {
                        text("not finished")
                    }
                }
            else
                buildHtml {
                    text("exit ")
                    b { emit(exit) }
                },
        )
        val limited =
            exit == "timeout" ||
                files.terminations[0].orEmpty().any { line ->
                    line.substringAfter(' ').let {
                        it.startsWith("timeout:") || it.startsWith("deadline:")
                    }
                }
        if (limited) {
            text(" · ")
            b { text("stopped at its time limit") }
            text("; what it wrote before then is kept")
        }
        emit(terminations(files, 0))
        text(" · ")
        a(href = "/jobs/${job.id}/files/0.out") {
            text("stdout")
        }
        text(" · ")
        a(href = "/jobs/${job.id}/files/0.err") {
            text("stderr")
        }
        val out = files.produced
        if (out.isNotEmpty()) {
            text(" · ")
            b {
                emit("$")
                text("OUT")
            }
            text(": ")
            emit(
                out.joinHtml(buildHtml { text(", ") }) {
                    buildHtml {
                        a(href = "/jobs/${job.id}/files/${pathUrl(it)}") {
                            code { emit(it.removePrefix("cases/0/out/")) }
                        }
                    }
                },
            )
        }
    }
}

/** An analysis job: the job whose captures it analysed, and the reports it wrote, once it has. */
private fun analysisSection(job: Job, spec: ExperimentSpec, files: JobDirView): Html = buildHtml {
    val analyze = spec.work.analysis ?: return@buildHtml
    if (analyze.kind == AnalyzeSpec.CHECK) {
        h2 { text("Recheck") }
        p {
            text("The lab's source checkers, run again over the stored records of job ")
            a(href = "/jobs/${analyze.job}") {
                emit(analyze.job)
            }
            text(": available source checkers check supported solution claims and retain a ")
            text(
                "fresh verdict, which its case results then show. MiniZinc checks may use Gecode to complete fixed outputs.",
            )
            text(" A checker is optional: unsupported formats are reported explicitly. Attempts without a replacement receipt retain earlier verdicts.")
        }
        val result = files.recheck
        if (result == null) {
            p(classes = "muted") {
                emit(
                    if (job.status.isActive) "Not finished." else "No result written: see job.log.",
                )
            }
        } else {
            val states =
                result.states.entries
                    .joinToString(", ") { "${it.value} ${it.key}" }
                    .ifEmpty { "none" }
            p {
                emit(result.checked)
                text(" of ")
                emit(result.cases)
                text(" completed cases have replacement lab verdicts; recheck outcomes: ")
                emit(states)
                text("; policies ")
                emit(result.policies.joinToString())
                text(".")
            }
            if (result.outcomes.isNotEmpty()) {
                table {
                    thead {
                        tr { th { text("Case") }; th { text("Outcome") }; th { text("Replacement receipt") }; th { text("Reason") } }
                    }
                    tbody {
                        for (outcome in result.outcomes) tr {
                            td { emit(outcome.index) }
                            td { text(outcome.state) }
                            td { text(if (outcome.receiptWritten) "yes" else "no") }
                            td { text(outcome.reason) }
                        }
                    }
                }
            }
        }
        return@buildHtml
    }
    if (analyze.archive != null) {
        val link =
            if ("://" in analyze.archive)
                buildHtml {
                    a(href = (analyze.archive)) {
                        emit(analyze.archive.substringAfterLast('/'))
                    }
                }
            else buildHtml { code { emit(analyze.archive) } }
        h2 { text("Analysis") }
        p {
            text("The lab's ")
            emit(analyze.kind)
            text(" analyser, run over the captures in the pinned archive ")
            emit(link)
            text(" ")
            text("(sha256 ")
            code { emit(analyze.sha256.orEmpty()) }
            text("), checked against its pin and verified against its manifest, ")
            text("writing each case's ")
            emit(CompilationReports.REPORT)
            text(" into this job's files. Nothing was built and no solver ran.")
        }
    } else {
        h2 { text("Analysis") }
        p {
            text("The lab's ")
            emit(analyze.kind)
            text(" analyser, run again over the retained captures of job ")
            a(href = "/jobs/${analyze.job}") {
                emit(analyze.job)
            }
            text(", writing each case's ")
            emit(CompilationReports.REPORT)
            text(" afresh. Nothing ")
            text("was built and no solver ran.")
        }
    }
    // A schema 1 analysis.json, from before archives, reads too: it always names its job.
    val result = files.analysis
    if (result == null) {
        p(classes = "muted") {
            emit(
                if (job.status.isActive) "Not finished." else "No reports written: see job.log.",
            )
        }
        return@buildHtml
    }
    result.archive?.let { archive ->
        p {
            text("Archive ")
            code { emit(archive.name) }
            text(": ")
            emit(archive.bytes)
            text(" bytes, ")
            emit(archive.verifiedFiles)
            text(" files verified against manifest ")
            code { emit(archive.manifest.substringAfterLast('/')) }
            text(" (sha256 ")
            code { emit(archive.manifestSha256) }
            text(")")
            archive.campaign?.let {
                text(", campaign ")
                code { emit(it) }
            }
            text(".")
        }
    }
    val files = result.job ?: job.id
    div(classes = "scroll") {
        table {
            tr {
                th { text("case") }
                th(classes = "num") {
                    text("compilations")
                }
                th(classes = "num") {
                    text("compiler ms")
                }
                th { text("report") }
                th { text("missing or incomplete") }
            }
            for (entry in result.reports) {
                tr {
                    td { emit(entry.case) }
                    td(classes = "num") {
                        emit(entry.compilations)
                    }
                    td(classes = "num") {
                        emit("%.1f".format(entry.compilerMs))
                    }
                    td {
                        a(href = "/jobs/${files}/files/${entry.report}") {
                            emit(entry.report)
                        }
                        entry.tasks?.let {
                            text(" · ")
                            a(href = "/jobs/${files}/files/${it}") {
                                text("tasks")
                            }
                        }
                    }
                    td {
                        emit(
                            if (entry.complete)
                                buildHtml {
                                    span(classes = "muted") {
                                        text("none")
                                    }
                                }
                            else
                                buildHtml {
                                    span(classes = "PARTIAL") {
                                        emit(entry.markers.joinToString(", "))
                                    }
                                },
                        )
                    }
                }
            }
        }
    }
}

private fun benchSection(job: Job, cases: List<CaseResult>, arms: List<PlannedArm>): Html =
    buildHtml {
        h2 { text("Bench results") }
        p {
            text("Repository ")
            code { emit(job.experiment.repository) }
            text(" · ")
            a(href = "/experiments/${job.id}/metrics.csv") {
                text("metrics CSV")
            }
            text(" · ")
            a(href = "/experiments/${job.id}/cases") {
                text("case records")
            }
            text(" · ")
            a(href = "/jobs/${job.id}/files") {
                text("all files")
            }
        }
        section {
            attributes["id"] = "bench-results"
            attributes["data-result-list"] = ""
            attributes["data-result-limit"] = "25"
            val results = cases.map { it to it.record?.let(BenchRuns::result) }
            emit(
                resultFilters(
                    "bench",
                    cases.map { it.arm }.distinct(),
                    results
                        .map { (case, result) -> result?.status?.name ?: case.status.name }
                        .distinct(),
                ),
            )
            for ((case, result) in results) {
                val path = case.problem.problem
                val shortName =
                    if (path.substringAfterLast('/').toLongOrNull() != null)
                        path.split('/').takeLast(3).joinToString("/")
                    else path.substringAfterLast('/')
                details(classes = "case-result") {
                    attributes["id"] = "case-${case.index}"
                    attributes["data-result-row"] = ""
                    attributes["data-search"] =
                        ("${case.problem.problem} ${case.arm} ${case.seed ?: ""} ${case.repeat + 1}")

                    attributes["data-status"] =
                        (result?.status?.name ?: case.status.name)
                    attributes["data-arm"] = (case.arm)
                    summary {
                        span(classes = "case-name") {
                            attributes["title"] = (case.problem.problem)
                            emit(shortName)
                        }
                        span(classes = "badge") {
                            emit(case.arm)
                        }
                        span(classes = "muted") {
                            case.seed?.let {
                                text("seed ")
                                emit(it)
                                text(" · ")
                            }
                            text("repeat ")
                            emit(case.repeat + 1)
                        }
                        span(classes = (case.status.name)) {
                            emit(result?.status?.name ?: case.status.name)
                        }
                        small(classes = "muted") {
                            emit(result?.metrics?.size ?: 0)
                            text(" metrics · ")
                            emit(result?.artifacts?.size ?: 0)
                            text(" files")
                        }
                    }
                    div(classes = "case-body") {
                        h3 {
                            emit(case.problem.problem)
                            text(" · ")
                            emit(case.arm)
                        }
                        p {
                            emit(result?.status?.name ?: case.status.name)
                            arms
                                .firstOrNull { it.arm.label == case.arm }
                                ?.let {
                                    text(" · commit ")
                                    code { emit(it.sha.take(12)) }
                                }
                            case.seed?.let {
                                text(" · seed ")
                                emit(it)
                            }
                            text(" · repeat ")
                            emit(case.repeat + 1)
                        }
                        result?.message?.let { p { emit(it) } }
                        if (result != null && result.metrics.isNotEmpty()) {
                            div(classes = "scroll") {
                                table {
                                    tr {
                                        th { text("Metric") }
                                        th { text("Value") }
                                        th { text("Unit") }
                                        th { text("Direction") }
                                    }
                                    result.metrics.forEach { metric ->
                                        tr {
                                            td { emit(metric.name) }
                                            td { emit(metric.value) }
                                            td { emit(metric.unit) }
                                            td { emit(metric.direction.name.lowercase()) }
                                        }
                                    }
                                }
                            }
                        }
                        ul(classes = "artifact-links") {
                            result?.artifacts?.forEach { artifact ->
                                val path =
                                    artifact.path.split('/').joinToString("/") {
                                        java.net.URLEncoder.encode(it, Charsets.UTF_8)
                                            .replace("+", "%20")
                                    }
                                li {
                                    a(
                                        href =
                                            "/jobs/${job.id}/files/cases/${case.index}/out/${path}",
                                    ) {
                                        emit(artifact.path)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            p(classes = "muted") {
                attributes["data-result-count"] = ""
                attributes["aria-live"] = "polite"
            }
            button {
                attributes["type"] = "button"
                attributes["data-result-more"] = ""
                attributes["hidden"] = ""
                text("Show 25 more cases")
            }
            p {
                attributes["data-result-empty"] = ""
                attributes["hidden"] = ""
                text("No matching cases.")
            }
        }
    }
