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
import java.util.Locale
import kotlinx.html.*

/**
 * An experiment's results: what cannot be right first, then each arm's totals and score, and every problem across
 * the arms. [notes] are the job's own remarks on reading them, kept with the reading notes.
 */
internal fun experimentSection(
    repoUrl: String,
    job: Long?,
    arms: List<PlannedArm>,
    cases: List<CaseResult>,
    referenceRows: Map<ProblemKey, List<Reference>> = emptyMap(),
    notes: List<String> = emptyList(),
): Html = buildHtml {
    if (arms.isEmpty()) {
        p(classes = "muted") {
            text(
                "Not planned yet: the runner selects the problems and writes the cases when it sets the job up.",
            )
        }
        return@buildHtml
    }
    val labels = arms.map { it.arm.label }
    val comparison = Compare.compare(labels, cases)
    val stats = Stats.of(labels, cases)
    val seeds = cases.map { it.seed }.distinct().sortedBy { it ?: Long.MIN_VALUE }
    val repeats = (cases.maxOfOrNull { it.repeat } ?: 0) + 1
    val total = cases.groupBy { it.arm }
    // One arm has nothing to compare against, and a reference run is the reference, so neither
    // shows the comparison.
    val compared = arms.size > 1
    val referenceRun = arms.all { it.arm.values["backend"] == REFERENCE_BACKEND }
    if (referenceRun) {
        p(classes = "note") {
            text(
                "A reference run: each problem solved by its format's reference solver, every verdict added ",
            )
            text("to the ")
            a(href = "/references") {
                text("reference results")
            }
            text(" as it lands, where a stronger one already there stays.")
        }
    }
    if (mixesInstrumented(comparison.arms)) {
        p(classes = "error") { text("Some arms include instrumentation overhead. Use uninstrumented cases for timing comparisons.") }
    } else if (comparison.arms.any { it.instrumented > 0 }) {
        p(classes = "note") {
            text(
                "Instrumented runs (compilation measurement): every compilation was recorded, so times here include ",
            )
            text(
                "that overhead and are no runtime measurement. Each case's compilation report is among its files.",
            )
        }
    }
    if (mixesValidation(comparison.arms)) {
        p(classes = "error") {
            text(
                "These arms ran under different validation policies (source-checked or unchecked, marked ",
            )
            text(
                "below): an unchecked solver report counts as a solution or proof just as a source-checked witness does, and a ",
            )
            text(
                "check that rejects a claim counts it as no solution; unavailable checks retain native claims. Solved, fully decided and score differences ",
            )
            text(
                "between them may measure the checking, not the solver; compare claims between arms of one policy.",
            )
        }
    }
    val references = referenceRows.mapNotNull { (key, rows) ->
        References.strongest(References.trusted(rows))?.let { key to it }
    }.toMap()
    val referenceComparison =
        if (referenceRows.isNotEmpty() && !referenceRun) References.compare(labels, cases, references) else null
    val allDisagreements = comparison.disagreements + referenceComparison?.disagreements.orEmpty()
    emit(disagreements(allDisagreements, job, cases))
    h2 {
        emit(if (compared) "Arms" else "Results")
        text(" ")
        small {
            emit(cases.map { it.problem }.distinct().size)
            text(" problems")
            if (seeds.size > 1) {
                text(" × ")
                emit(seeds.size)
                text(" seeds")
            }
            if (repeats > 1) {
                text(" × ")
                emit(repeats)
                text(" repeats")
            }
            if (job != null) {
                text(" · ")
                a(href = "/experiments/${job}/cases.csv") {
                    text("cases.csv")
                }
            }
        }
    }
    val commits = arms.map { it.sha }.distinct().size > 1
    val unsupported = comparison.arms.any { it.unsupported > 0 }
    // The validation warning above points at these marks; without it they are detail, kept with the checks below.
    val marked = mixesValidation(comparison.arms)
    val runs = (seeds.size * repeats).coerceAtLeast(1)
    div(classes = "scroll") {
        table(classes = "arms-table") {
            tr {
                th { text("arm") }
                if (commits) th { text("commit") }
                heading("done", "Cases finished, of those planned.")
                heading("solved", "Problems with a solution, or shown to have none. A problem's seeds and repeats are averaged.")
                heading(
                    "fully decided",
                    "Solved with nothing left open: a yes or no answer, or an optimum the solver proved. " +
                        "A solution that may still improve is solved, not decided.",
                )
                if (unsupported) heading("unsupported", "Problems the solver declined to run.")
                heading("errors", "Solver crashes and problems that failed to load.")
                heading(
                    "PAR-2 s",
                    "Mean seconds to the best solution, an unsolved run charged twice its time limit. Lower is better.",
                )
                if (compared) {
                    heading("score", "Points won head to head against the other arms, problem by problem. Higher is better.")
                    th {
                        text("vs ")
                        emit(labels.first())
                    }
                }
            }
            val paired = stats.paired.associateBy { it.label }
            for ((index, planned) in arms.withIndex()) {
                val summary = comparison.arms[index]
                val armStats = stats.arms[index]
                val versus =
                    paired[summary.label]?.let(::versus)
                        ?: buildHtml {
                            span(classes = "muted") {
                                text("baseline")
                            }
                        }
                val instrumented =
                    if (summary.instrumented > 0)
                        buildHtml {
                            text(" ")
                            span(classes = "PARTIAL") {
                                attributes["title"] =
                                    "compilation measurement: times are no runtime measurement"
                                text("instrumented")
                            }
                        }
                    else ""
                tr {
                    td {
                        b { emit(summary.label) }
                        emit(instrumented)
                        if (marked) emit(witnessLabel(summary))
                        if (compared) {
                            br {}
                            small(classes = "muted") {
                                emit(describe(planned.arm))
                            }
                        }
                    }
                    if (commits) td { code { emit(commitLink(repoUrl, planned.sha)) } }
                    td(classes = "num") {
                        emit(summary.cases)
                        text("/")
                        emit(total[summary.label]?.size ?: 0)
                    }
                    td(classes = "num") {
                        emit(estimate(armStats.solved, ::count))
                    }
                    td(classes = "num") {
                        emit(count(summary.proven.toDouble() / runs))
                    }
                    if (unsupported) {
                        td(classes = "num") {
                            emit(flagged(summary.unsupported, "PARTIAL"))
                        }
                    }
                    td(classes = "num") {
                        emit(flagged(summary.errors, "FAILED"))
                    }
                    td(classes = "num") {
                        emit(estimate(armStats.par2) { fixed(2, it) })
                    }
                    if (compared) {
                        td(classes = "num") {
                            emit(estimate(armStats.score) { fixed(1, it) })
                        }
                        td { emit(versus) }
                    }
                }
            }
        }
    }
    emit(armEvidence(job, arms, comparison.arms, seeds))
    emit(readingNotes(compared, notes))
    if (stats.noise.isNotEmpty()) emit(noiseTable(stats.noise))
    if (referenceComparison != null) {
        emit(referenceSection(labels, cases, references, referenceComparison, referenceRows - references.keys))
    }
    emit(
        problemGrid(
            labels,
            cases,
            if (referenceRun) emptyMap() else references,
            compared,
            allDisagreements.map { it.problem.referenceKey }.toSet(),
        ),
    )
}

/** A column heading whose meaning shows on hover. */
private fun TR.heading(name: String, meaning: String) {
    th(classes = "num") {
        attributes["title"] = meaning
        text(name)
    }
}

/** A count that is a problem when it is not zero. */
private fun flagged(count: Int, cls: String): Html =
    if (count > 0) buildHtml { span(classes = cls) { emit(count) } } else htmlText("0")

/**
 * Results that cannot all be right, ahead of everything else: arms that contradict each other, a checked point
 * better than a claimed optimum, or an arm against the reference.
 */
private fun disagreements(
    all: List<Disagreement>,
    job: Long? = null,
    cases: List<CaseResult> = emptyList(),
): Html = buildHtml {
    if (all.isEmpty()) return@buildHtml
    val casesByKey = cases.groupBy { it.problem.referenceKey }
    section(classes = "disagreements") {
        attributes["id"] = "disagreements"
        h2(classes = "FAILED") {
            text("Disagreements ")
            small { emit(all.size) }
        }
        p {
            text("These answers cannot all be right, so one side has a bug: look at these first.")
        }
        ul(classes = "error") {
            for (d in all) li {
                val key = d.problem.referenceKey
                val label = buildHtml { code { emit(name(d.problem)) } }
                if (key.collection.isEmpty()) emit(label)
                else
                    a(classes = "plain", href = problemLink(key.collection, key.problem)) {
                        emit(label)
                    }
                text(": ")
                emit(d.reason)
                if (job != null) {
                    val matching = casesByKey[key].orEmpty()
                    if (matching.isNotEmpty()) {
                        val shown = matching.take(4)
                        val multi = matching.size > 1
                        text(" ")
                        small(classes = "muted") {
                            text("· ")
                            emit(
                                shown.joinHtml(buildHtml { text(" · ") }) { c ->
                                    buildHtml {
                                        if (multi) {
                                            emit(c.arm)
                                            c.seed?.let {
                                                text(" seed ")
                                                emit(it)
                                            }
                                            text(" ")
                                        }
                                        if (c.problem.benchCase != null) {
                                            a(href = "#case-${c.index}") {
                                                text("case #${c.index}")
                                            }
                                            text(" (")
                                            a(href = "/jobs/$job/files/${c.index}.out") { text("out") }
                                            text(" · ")
                                            a(href = "/jobs/$job/files/${c.index}.err") { text("err") }
                                            text(")")
                                        } else {
                                            a(href = "/jobs/$job/files/${c.index}.out") { text("out") }
                                            text(" · ")
                                            a(href = "/jobs/$job/files/${c.index}.err") { text("err") }
                                        }
                                    }
                                },
                            )
                            if (matching.size > shown.size) {
                                text(" · +${matching.size - shown.size} more")
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * What stands behind each arm's totals, folded away: its configuration, how far its solutions and proofs were
 * checked, the builds and check policies its records name, and its CSV.
 */
private fun armEvidence(job: Long?, arms: List<PlannedArm>, summaries: List<ArmSummary>, seeds: List<Long?>): Html =
    buildHtml {
        details(classes = "result-diagnostics") {
            attributes["id"] = "arm-evidence"
            summary {
                b { text("Checks, builds and downloads") }
                text(" ")
                small(classes = "muted") {
                    text("how far each arm's answers were independently checked, and what produced them")
                }
            }
            div(classes = "scroll") {
                table(classes = "evidence-table") {
                    tr {
                        th { text("arm") }
                        th { text("configuration") }
                        th {
                            attributes["title"] =
                                "Solutions verified against the original problem by an independent checker. " +
                                    "A checked solution is valid; that does not make it optimal."
                            text("solutions checked")
                        }
                        th {
                            attributes["title"] =
                                "Optima and infeasibility the solver says it proved. The lab cannot check a proof; " +
                                    "it can only contradict one with a checked better solution."
                            text("solver's proofs")
                        }
                        th { text("builds and check policies") }
                        if (job != null) th { text("results") }
                    }
                    for ((planned, summary) in arms.zip(summaries)) {
                        tr {
                            td { b { emit(summary.label) } }
                            td { small { code { emit(describe(planned.arm).ifEmpty { "–" }) } } }
                            td { emit(witnessCounts(summary)) }
                            td { emit(proofCounts(summary)) }
                            td { emit(provenance(summary)) }
                            if (job != null) {
                                td {
                                    emit(
                                        seeds.joinHtml(buildHtml { text(" ") }) { seed ->
                                            val name = if (seed == null) "bench.csv" else "seed ${seed}"
                                            buildHtml {
                                                a(
                                                    href =
                                                        "/experiments/${job}/bench.csv${query(
                                                            "arm" to summary.label,
                                                            "seed" to seed?.toString(),
                                                        )}",
                                                ) {
                                                    emit(name)
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

/** An arm's solution claims by how far each was checked, an invalid one in red. */
private fun witnessCounts(summary: ArmSummary): Html {
    val counts = WitnessCheck.entries.mapNotNull { check -> summary.witnesses[check]?.takeIf { it > 0 }?.let { check to it } }
    if (counts.isEmpty()) return buildHtml { span(classes = "muted") { text("–") } }
    return counts.joinHtml(buildHtml { br {} }) { (check, count) ->
        val words = "${count} ${check.word}"
        if (check == WitnessCheck.INVALID) buildHtml { span(classes = "FAILED") { emit(words) } } else htmlText(words)
    }
}

/** An arm's proofs of optimality and infeasibility: how many it claims, and how many a checked point contradicts. */
private fun proofCounts(summary: ArmSummary): Html = buildHtml {
    emit(summary.nativeProofClaims)
    text(" claimed")
    if (summary.unverifiedOptima > 0) {
        br {}
        span {
            attributes["title"] = "optima with no independent evidence for or against; they still count as decided"
            emit(summary.unverifiedOptima)
            text(" with nothing to check against")
        }
    }
    if (summary.contradictedOptima > 0) {
        br {}
        span(classes = "FAILED") {
            attributes["title"] = "a checked solution is better than the claimed optimum; listed under Disagreements"
            emit(summary.contradictedOptima)
            text(" contradicted")
        }
    }
}

/** How to read the results, folded away, with the job's own notes on them. */
private fun readingNotes(compared: Boolean, notes: List<String>): Html = buildHtml {
    details(classes = "scoring-notes") {
        attributes["id"] = "scoring-notes"

        summary { text("How to read these results") }
        dl {
            term("solved", "The solver found a solution, or showed there is none. A problem's seeds and repeats are averaged, so the count can be fractional.")
            term("fully decided", "Solved with nothing left open: a yes or no answer, or an optimum the solver proved. A solution that may still improve counts as solved, not decided.")
            term("errors", "Solver crashes and problems that failed to load. Unsupported problems, which the solver declined, get their own column when there are any.")
            term("PAR-2", "Mean seconds to the best solution, where an unsolved run is charged twice its time limit. Lower is better.")
            term("intervals", "Hover a number for its 95% interval, bootstrapped over problems.")
            if (compared) {
                term("score", "Each problem is a contest between arms: the better outcome takes the point, and equal outcomes split it by time. Higher is better.")
                term(
                    "vs the first arm",
                    "The time ratio is the geometric mean of an arm's PAR-2 time over the first arm's, on the problems either " +
                        "solved, below 1 being faster; its p is a Wilcoxon signed-rank test. Equal results whose times differ by " +
                        "less than 0.25 s or 10% are a tie. Better and worse count problems by the score, with a sign test. " +
                        "p below 0.05 is bold.",
                )
            }
            term(
                "checked ✓",
                "An independent checker verified the solution against the original problem. That makes the solution valid, " +
                    "not optimal: a proof of optimality or infeasibility is the solver's own claim, which the lab can only " +
                    "contradict, with a checked better solution. A contradicted claim is listed under Disagreements.",
            )
        }
        for (note in notes) p { emit(note) }
    }
}

private fun DL.term(name: String, meaning: String) {
    dt { text(name) }
    dd { text(meaning) }
}

/** A count that averaging over seeds and repeats may have made fractional. */
private fun count(value: Double): String =
    if (value == Math.rint(value)) value.toLong().toString() else fixed(1, value)

/** A number to [digits] decimals, the same whatever the server's locale. */
private fun fixed(digits: Int, value: Double): String = String.format(Locale.ROOT, "%.${digits}f", value)

/**
 * Each arm against the lab's reference results: who solved what, optima reached, and where its objective is
 * better or worse. Where they contradict is among the disagreements, above the totals.
 */
private fun referenceSection(
    labels: List<String>,
    cases: List<CaseResult>,
    references: Map<ProblemKey, Reference>,
    comparison: ReferenceComparison,
    unresolved: Map<ProblemKey, List<Reference>>,
): Html = buildHtml {
    val single = labels.size == 1
    section {
        attributes["id"] = "reference"
        h2 {
            text("Against the reference ")
            small {
                emit(references.size)
                text(" of ")
                emit(cases.map { it.problem.referenceKey }.distinct().size)
                text(" problems have a reference result · ")
                a(href = "/references") {
                    text("reference results")
                }
                if (comparison.disagreements.isNotEmpty()) {
                    text(" · ")
                    a(classes = "FAILED", href = "#disagreements") {
                        emit(comparison.disagreements.size)
                        text(if (comparison.disagreements.size == 1) " disagreement" else " disagreements")
                    }
                }
            }
        }
        if (unresolved.isNotEmpty()) {
            h3 { text("Unresolved reference conflicts") }
            p { text("These problems are excluded from reference comparisons and solver disagreement counts.") }
            ul {
                for ((key, rows) in unresolved) li {
                    a(href = problemLink(key.collection, key.problem)) {
                        code { emit(key.toString()) }
                    }
                    text(" · ")
                    emit(References.conflicts(rows).joinToString(" · "))
                }
            }
        }
        p(classes = "muted") {
            small {
                text("The reference is the best result on record from each format's reference solver, found under its own ")
                text("time limit: this compares answers, not speed.")
            }
        }
        div(classes = "scroll") {
            table {
                tr {
                    th { text("arm") }
                    heading("compared", "Problems the arm ran that have a reference result.")
                    heading("both solved", "Problems both the arm and the reference solved.")
                    heading(if (single) "only ${labels.single()}" else "only the arm", "Solved here, not by the reference.")
                    heading("only the reference", "Solved by the reference, not here.")
                    heading("known optima reached", "Of the problems whose optimum the reference proved, those where the arm found it.")
                    heading("better objective", "Problems where the arm's best solution beats the reference's unproven best.")
                    heading(
                        "worse objective",
                        "Problems where the arm's best solution is worse than the reference's, with the mean relative distance to it.",
                    )
                }
                for (r in comparison.summaries) {
                    tr {
                        td { b { emit(r.arm) } }
                        td(classes = "num") {
                            emit(r.covered)
                        }
                        td(classes = "num") {
                            emit(r.bothSolved)
                        }
                        td(classes = "num") {
                            emit(flagged(r.armOnly, "DONE"))
                        }
                        td(classes = "num") {
                            emit(flagged(r.referenceOnly, "FAILED"))
                        }
                        td(classes = "num") {
                            emit(r.optimaMatched)
                            text("/")
                            emit(r.provenOptima)
                        }
                        td(classes = "num") {
                            emit(flagged(r.better, "DONE"))
                        }
                        td(classes = "num") {
                            emit(flagged(r.worse, "PARTIAL"))
                            r.meanGap?.takeIf { r.worse > 0 }?.let {
                                text(" ")
                                small(classes = "muted") {
                                    text("mean gap ")
                                    emit(fixed(1, it * 100))
                                    text("%")
                                }
                            }
                        }
                    }
                }
            }
        }
        if (comparison.shortfalls.isNotEmpty()) {
            details(classes = "result-diagnostics") {
                attributes["id"] = "worse-objectives"
                attributes["data-open-on-hash"] = "worse-objectives"
                summary {
                    b { text("Worse objectives") }
                    text(" ")
                    small(classes = "muted") {
                        emit(comparison.shortfalls.size)
                        text(" problems, the largest gap first")
                    }
                }
                div(classes = "scroll") {
                    table {
                        tr {
                            th { text("arm") }
                            th { text("problem") }
                            th(classes = "num") {
                                text("objective")
                            }
                            th(classes = "num") {
                                text("reference")
                            }
                            th(classes = "num") {
                                text("gap")
                            }
                        }
                        for (f in comparison.shortfalls) {
                            val key = f.problem.referenceKey
                            tr {
                                td { emit(f.arm) }
                                td {
                                    val label = buildHtml { code { emit(name(f.problem)) } }
                                    if (key.collection.isEmpty()) emit(label)
                                    else
                                        a(classes = "plain", href = problemLink(key.collection, key.problem)) {
                                            emit(label)
                                        }
                                }
                                td(classes = "num") {
                                    emit(number(f.objective))
                                }
                                td(classes = "num") {
                                    emit(number(f.reference))
                                    emit(
                                        if (f.referenceProven)
                                            buildHtml {
                                                text(" ")
                                                small(classes = "muted") {
                                                    text("proven")
                                                }
                                            }
                                        else "",
                                    )
                                }
                                td(classes = "num") {
                                    emit(fixed(1, f.gap * 100))
                                    text("%")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The builds and check policies an arm's records name. A bench writes a build identity per case and each format has
 * its own check policy, so several of either is ordinary; a record naming neither is not.
 */
private fun provenance(summary: ArmSummary): Html = buildHtml {
    if (
        summary.buildFingerprints.isEmpty() &&
            summary.validationPolicies.isEmpty() &&
            summary.missingProvenance == 0
    ) {
        span(classes = "muted") {
            text("pending")
        }
        return@buildHtml
    }
    details(classes = "provenance") {
        attributes["id"] = "provenance-${URLEncoder.encode(summary.label, Charsets.UTF_8)}"
        summary {
            emit(summary.buildFingerprints.size)
            text(if (summary.buildFingerprints.size == 1) " build · " else " builds · ")
            emit(summary.validationPolicies.size)
            text(if (summary.validationPolicies.size == 1) " policy" else " policies")
        }
        div {
            emit(
                summary.buildFingerprints.joinHtml(buildHtml { br {} }) {
                    buildHtml { code { emit(it) } }
                },
            )
            if (summary.validationPolicies.isNotEmpty()) {
                p {
                    emit(
                        summary.validationPolicies.joinHtml(buildHtml { br {} }) {
                            htmlText(it)
                        },
                    )
                }
            }
        }
    }
    if (summary.missingProvenance > 0) {
        br {}
        span(classes = "PARTIAL") {
            text("records missing provenance: ")
            emit(summary.missingProvenance)
        }
    }
}

/**
 * An arm against the baseline: the time ratio with its interval and test, then better and worse
 * with theirs.
 */
private fun versus(p: Paired): Html {
    val ratio =
        if (p.problems == 0)
            buildHtml {
                span(classes = "muted") {
                    text("no problem solved by either")
                }
            }
        else
            buildHtml {
                emit(fixed(2, p.timeRatio.value))
                text("× ")
                small(classes = "muted") {
                    emit(fixed(2, p.timeRatio.low))
                    text("–")
                    emit(fixed(2, p.timeRatio.high))
                }
                text(" ")
                emit(pValue(p.wilcoxonP))
                text(" ")
                small(classes = "muted") {
                    text("n=")
                    emit(p.problems)
                }
            }
    return buildHtml {
        emit(ratio)
        br {}
        span(classes = "DONE") {
            emit(p.better)
            text(" better")
        }
        text(" · ")
        span(classes = "FAILED") {
            emit(p.worse)
            text(" worse")
        }
        text(" ")
        emit(pValue(p.signP))
    }
}

/** An estimate's value, its 95% interval on hover. */
internal fun estimate(e: Estimate, format: (Double) -> String): Html = buildHtml {
    span {
        attributes["title"] = "95% interval ${format(e.low)}–${format(e.high)}"
        emit(format(e.value))
    }
}

private fun pValue(p: Double): Html {
    val text = if (p < 0.001) buildHtml { text("p<0.001") } else "p=${fixed(3, p)}"
    return if (p < SIGNIFICANT) buildHtml { b { emit(text) } }
    else buildHtml { small { emit(text) } }
}

/** Problems whose runs of one arm disagree, the most unsettled first. */
private fun noiseTable(noise: List<Noise>): Html = buildHtml {
    details(classes = "result-diagnostics") {
        attributes["id"] = "noisy-problems"

        summary {
            b { text("Noisy problems") }
            text(" · ")
            emit(noise.size)
        }
        p(classes = "muted") {
            text(
                "Runs that disagree on the verdict, or whose time to best spreads over 25% of its mean.",
            )
        }
        div(classes = "scroll") {
            table {
                tr {
                    th { text("problem") }
                    th { text("arm") }
                    th(classes = "num") {
                        text("runs")
                    }
                    th(classes = "num") {
                        text("verdicts")
                    }
                    th(classes = "num") {
                        text("time spread")
                    }
                }
                for (n in noise.take(NOISE_ROWS)) {
                    tr {
                        td { code { emit(name(n.problem)) } }
                        td { emit(n.arm) }
                        td(classes = "num") {
                            emit(n.runs)
                        }
                        td(classes = "num") {
                            emit(
                                if (n.verdicts > 1)
                                    buildHtml {
                                        span(classes = "FAILED") {
                                            emit(n.verdicts)
                                        }
                                    }
                                else "1",
                            )
                        }
                        td(classes = "num") {
                            emit(fixed(0, n.spread * 100))
                            text("%")
                        }
                    }
                }
            }
        }
        if (noise.size > NOISE_ROWS)
            p(classes = "muted") {
                emit(noise.size - NOISE_ROWS)
                text(" more in cases.csv")
            }
    }
}

private const val SIGNIFICANT = 0.05

private const val NOISE_ROWS = 50

/**
 * One row per problem, one cell per arm with its outcome on each seed; the arm that scores best on
 * a row is marked.
 */
private fun problemGrid(
    labels: List<String>,
    cases: List<CaseResult>,
    references: Map<ProblemKey, Reference> = emptyMap(),
    compared: Boolean = true,
    disagreeingKeys: Set<ProblemKey> = emptySet(),
): Html = buildHtml {
    val byProblem = cases.groupBy { it.problem }
    section {
        attributes["id"] = "problems"
        attributes["data-result-list"] = ""
        h2 {
            text("Problems ")
            small {
                emit(byProblem.size)
                text(" total")
            }
            if (compared) {
                text(" ")
                small {
                    label {
                        input {
                            attributes["type"] = "checkbox"
                            attributes["id"] = "differ"
                        }
                        text(" only where arms differ")
                    }
                }
            }
            if (disagreeingKeys.isNotEmpty()) {
                text(" ")
                small {
                    label {
                        input {
                            attributes["type"] = "checkbox"
                            attributes["id"] = "disagreements-only"
                        }
                        text(" only disagreements (${disagreeingKeys.size})")
                    }
                }
            }
        }
        emit(resultFilters("problem"))
        div(classes = "scroll problem-scroll") {
            attributes["tabindex"] = "0"
            attributes["aria-label"] = "Problem results"
            table(classes = "grid") {
                tr {
                    th { text("problem") }
                    for (label in labels) th { emit(label) }
                    if (references.isNotEmpty())
                        th(classes = "ref") {
                            text("reference")
                        }
                }
                for ((problem, ofProblem) in byProblem) {
                    val outcomeByCase = java.util.IdentityHashMap<CaseResult, Outcome?>(ofProblem.size).apply {
                        for (c in ofProblem) put(c, Outcome.of(c.record))
                    }
                    val outcomes =
                        ofProblem
                            .groupBy { it.arm }
                            .mapValues { (_, cs) -> cs.sortedBy { it.seed ?: Long.MIN_VALUE } }
                    val verdicts = labels.map { label ->
                        outcomes[label].orEmpty().map { verdict(outcomeByCase[it], it.status) }
                    }
                    val bySeedRepeat = ofProblem.groupBy { it.seed to it.repeat }
                    val points = labels.associateWith { label ->
                        outcomes[label].orEmpty().sumOf { mine ->
                            val a = outcomeByCase[mine] ?: return@sumOf 0.0
                            bySeedRepeat[mine.seed to mine.repeat].orEmpty().sumOf { other ->
                                if (other.arm == label) 0.0
                                else outcomeByCase[other]?.let { Compare.points(a, it) } ?: 0.0
                            }
                        }
                    }
                    val best =
                        points.values.maxOrNull()?.takeIf { top -> points.values.any { it < top } }
                    val key = problem.referenceKey
                    val disagrees = key in disagreeingKeys
                    val label = buildHtml { code { emit(name(problem)) } }
                    val cell =
                        if (key.collection.isEmpty()) label
                        else
                            buildHtml {
                                a(
                                    classes = "plain",
                                    href = problemLink(key.collection, key.problem),
                                ) {
                                    emit(label)
                                }
                            }
                    tr {
                        if (disagrees) classes = setOf("disagreement")
                        attributes["data-result-row"] = ""
                        attributes["data-search"] = (name(problem))
                        attributes["data-differ"] = (verdicts.distinct().size > 1).toString()
                        attributes["data-disagreement"] = disagrees.toString()
                        td { emit(cell) }
                        for (label in labels) {
                            td {
                                if (best != null && points[label] == best) classes = setOf("best")
                                emit(
                                    outcomes[label].orEmpty().joinHtml(buildHtml { br {} }) { case
                                        ->
                                        val outcome = outcomeByCase[case]
                                        val time =
                                            outcome
                                                ?.takeIf { it.rank > 0 }
                                                ?.let {
                                                    buildHtml {
                                                        text(" ")
                                                        small(classes = "muted") {
                                                            emit(
                                                                fixed(2, it.timeMs / 1000.0),
                                                            )
                                                            text("s")
                                                        }
                                                    }
                                                }
                                                .orEmpty()
                                        verdict(outcome, case.status, compact = true) + time
                                    },
                                )
                            }
                        }
                        if (references.isNotEmpty())
                            td(classes = "ref") {
                                emit(referenceVerdict(references[key]))
                            }
                    }
                }
            }
        }
        p(classes = "muted") {
            attributes["data-result-count"] = ""
            attributes["aria-live"] = "polite"
        }
        p(classes = "muted") {
            small {
                text("✓ solution verified by an independent checker · ? the check could not decide · * optimum proven by the solver")
                if (compared) text(" · shaded: the best arm on the row")
            }
        }
        p {
            attributes["data-result-empty"] = ""
            attributes["hidden"] = ""
            text("No matching problems.")
        }
    }
}

/**
 * A reference verdict in a word, the solver beside it and its time against its own budget on hover.
 */
internal fun referenceVerdict(r: Reference?): Html {
    if (r == null)
        return buildHtml {
            span(classes = "muted") {
                text("–")
            }
        }
    val word =
        when {
            r.transcript != null -> r.transcript.label()
            r.feasible == false -> "infeasible"
            r.feasible == null -> "unknown"
            r.objective != null -> number(r.objective) + if (r.proven) "*" else ""
            else -> "sat"
        }
    val detail = r.transcript?.let { "; ${it.detail()}" }.orEmpty()
    val title =
        "${r.solver}: ${fixed(2, r.elapsedMs / 1000.0)}s of a ${r.budgetMs / 1000}s budget$detail"
    return buildHtml {
        span {
            attributes["title"] = (title)
            emit(word)
        }
        text(" ")
        small(classes = "muted") {
            emit(r.solver)
        }
    }
}

/**
 * One outcome in a word: the objective (starred when proven), sat, infeasible, unknown,
 * unsupported, a load error, or the case's status when it left no record; a reason shows on hover.
 * A Solver solution claim carries how far its witness was checked ([witnessMark]).
 */
internal fun verdict(outcome: Outcome?, status: Status, compact: Boolean = false): Html =
    outcomeWord(outcome, status) + witnessMark(outcome, compact)

private fun outcomeWord(outcome: Outcome?, status: Status): Html =
    when {
        outcome == null ->
            buildHtml {
                span(classes = (status.name)) {
                    emit(status.name.lowercase())
                }
            }
        outcome.error ->
            buildHtml {
                span(classes = "FAILED") {
                    text("error")
                }
            }
        outcome.unsupported != null ->
            buildHtml {
                span(classes = "PARTIAL") {
                    attributes["title"] = (outcome.unsupported)
                    text("unsupported")
                }
            }
        outcome.loadError != null ->
            buildHtml {
                span(classes = "FAILED") {
                    attributes["title"] = (outcome.loadError)
                    text("load error")
                }
            }
        SourceValidation.rejects(outcome.sourceValidation) ->
            buildHtml {
                span(classes = "FAILED") {
                    attributes["title"] = (outcome.sourceValidationReason.orEmpty())
                    text("invalid solution")
                }
            }
        outcome.transcript != null ->
            buildHtml {
                span(classes = if (outcome.transcript.solvedQueries == 0) "muted" else null) {
                    attributes["title"] = outcome.transcript.detail()
                    emit(outcome.transcript.label())
                }
            }
        outcome.feasible == false -> buildHtml { text("infeasible") }
        outcome.feasible == null ->
            buildHtml {
                span(classes = "muted") {
                    text("unknown")
                }
            }
        outcome.optimize && outcome.objective != null ->
            htmlText(number(outcome.objective) + if (outcome.proven) "*" else "")
        else -> buildHtml { text("sat") }
    }

/**
 * How far a Solver solution claim was checked against its original source, as a small word beside
 * its verdict: `checked` for a witness the source accepted, `unchecked` for the solver's own report
 * (with the reason when a check was asked for and its checker could not run), `check indeterminate`
 * for a check that could not decide, the reason and policy on hover. An accepted witness is a valid
 * solution; a proof of optimality beside it (the star) is still the solver's own claim. Nothing for
 * an outcome with no solution claim, for another solver's, or where the verdict already says it (an
 * invalid solution). A [compact] mark is a sign, for a table of many: a tick for checked, a question
 * mark for indeterminate, and nothing for the solver's own report, which is what an unmarked verdict is.
 */
internal fun witnessMark(outcome: Outcome?, compact: Boolean = false): Html {
    if (
        outcome == null || outcome.error || outcome.unsupported != null || outcome.loadError != null
    )
        return buildHtml {}
    if (!outcome.claimedSolution) return buildHtml {}
    val policy = outcome.validationPolicy?.let { " (policy ${it})" }.orEmpty()
    return when (outcome.witness) {
        WitnessCheck.ACCEPTED ->
            buildHtml {
                text(" ")
                small(classes = "DONE") {
                    attributes["title"] =
                        ("witness accepted against the original source${policy}: the solution is valid; a proof of optimality is the solver's own claim")

                    text(if (compact) "✓" else "checked")
                }
            }
        WitnessCheck.UNCHECKED -> {
            if (compact) return buildHtml {}
            val why =
                when (outcome.sourceValidation) {
                    SourceVerdict.UNKNOWN,
                    SourceVerdict.NOT_RUN ->
                        "the source checker could not run: ${outcome.sourceValidationReason}"
                    SourceVerdict.UNSUPPORTED ->
                        "no external checker covers it: ${outcome.sourceValidationReason}"
                    SourceVerdict.VALID,
                    SourceVerdict.INVALID,
                    null -> "no independent source check was asked for or performed"
                }
            buildHtml {
                text(" ")
                small(classes = "muted") {
                    attributes["title"] = ("the solver's own report${policy}: ${why}")
                    text("unchecked")
                }
            }
        }
        WitnessCheck.INDETERMINATE -> {
            val reported = buildList {
                add(
                    "reported ${(outcome.reportedObjective ?: outcome.objective?.let(::number))?.let { "objective ${it}" } ?: "a solution"}",
                )
                if (outcome.reportedProven || outcome.proven) add("proven")
            }
                .joinToString(", ")
            val reason = outcome.sourceValidationReason ?: "no result recorded"
            buildHtml {
                text(" ")
                small(classes = "PARTIAL") {
                    attributes["title"] =
                        ("the source check could not decide${policy}: ${reason}; ${reported}")

                    text(if (compact) "?" else "check indeterminate")
                }
            }
        }
        WitnessCheck.INVALID,
        null -> buildHtml {}
    }
}

/**
 * An arm's witness checks in a word beside its label, the counts on hover; nothing when it claimed
 * no solution.
 */
private fun witnessLabel(summary: ArmSummary): Html {
    val counts = summary.witnesses
    if (counts.isEmpty()) return buildHtml {}
    val title =
        (WitnessCheck.entries
            .filter { (counts[it] ?: 0) > 0 }
            .joinToString(", ") { "${counts[it]} ${it.word}" } +
            " Solver solutions; a checked witness is a valid solution, not a checked proof")
    return when {
        (counts[WitnessCheck.ACCEPTED] ?: 0) > 0 || (counts[WitnessCheck.INDETERMINATE] ?: 0) > 0 ->
            buildHtml {
                text(" ")
                span(classes = "DONE") {
                    attributes["title"] = (title)
                    text("source-checked")
                }
            }
        else ->
            buildHtml {
                text(" ")
                span(classes = "muted") {
                    attributes["title"] = (title)
                    text("unchecked")
                }
            }
    }
}

private fun describe(arm: Arm) =
    arm.values.toSortedMap().entries.joinToString(" ") { (k, v) -> "${k}=${v}" }
