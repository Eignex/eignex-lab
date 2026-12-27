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
import java.util.Locale
import kotlinx.html.*

/** The reference tab: Klause vs reference solvers, filtered search over reference rows, and coverage. */
internal fun referencesPage(
    coverage: List<ReferenceCoverage>,
    filter: ReferenceFilter,
    found: List<Pair<ProblemKey, Reference>>,
    total: Int,
    /** Problems two reference solvers contradict each other on. */
    conflicts: List<Disagreement> = emptyList(),
    /** A Klause run compared against the reference solvers, which the tab leads with. */
    scoreboard: ScoreboardView? = null,
): Html =
    page("reference · eignex lab", tab = Tab.REFERENCE, script = PageScripts.reference) {
        val visible = coverage
        val context = scoreboard?.let(::scoreboardParameters).orEmpty()
        val contextQuery = query(*context.toList().toTypedArray())
        val coveragePrefix = "/references${if (contextQuery.isEmpty()) "?" else "$contextQuery&"}"
        header {
            h1 { text("Reference") }
            p(classes = "muted") {
                emit(visible.sumOf { it.rows })
                text(" results from ")
                emit(visible.map { it.solver }.distinct().size)
                text(" solvers over ")
                emit(visible.map { it.collection }.distinct().size)
                text(" collections")
            }
        }
        if (scoreboard != null || conflicts.isNotEmpty()) {
            nav(classes = "queue-sections") {
                attributes["aria-label"] = "Reference sections"
                if (scoreboard != null)
                    a(href = "#reference-comparison") {
                        text("Klause vs references")
                    }
                a(href = "#reference-search") {
                    text("Search")
                }
                a(href = "#reference-coverage") {
                    text("Coverage")
                }
                if (conflicts.isNotEmpty())
                    a(classes = "FAILED", href = "#reference-conflicts") {
                        text("Conflicts (")
                        emit(conflicts.size)
                        text(")")
                    }
            }
        }
        if (conflicts.isNotEmpty())
            p(classes = "reference-warning") {
                b {
                    emit(conflicts.size)
                    text(" problems have conflicting reference verdicts.")
                }
                text(" ")
                a(href = "#reference-conflicts") {
                    text("Inspect solver disagreements")
                }
            }
        scoreboard?.let {
            section {
                attributes["id"] = "reference-comparison"
                emit(scoreboardSection(it, filter))
            }
        }
        section {
            attributes["id"] = "reference-search"
            if (scoreboard != null) h2 { text("Search") }
            form(classes = "reference-form reference-search") {
                attributes["method"] = "get"
                attributes["action"] = if (scoreboard != null) "/references#reference-search" else "/references"

                attributes["aria-label"] = "Filter reference results"
                emit(hiddenParameters(context))
                label(classes = "problem-search") {
                    span { text("Problem or collection") }
                    input {
                        attributes["name"] = "q"
                        attributes["type"] = "search"
                        attributes["placeholder"] = "Search by name…"
                        attributes["value"] = (filter.text.orEmpty())
                    }
                }
                emit(
                    referenceSelect(
                        "Solver",
                        "solver",
                        "All solvers",
                        coverage.map { it.solver }.distinct().sorted().map { it to it },
                        filter.solver,
                    ),
                )
                emit(
                    referenceSelect(
                        "Collection",
                        "collection",
                        "All collections",
                        visible.map { it.collection }.distinct().sorted().map { it to it },
                        filter.collection,
                    ),
                )
                emit(
                    referenceSelect(
                        "Verdict",
                        "verdict",
                        "All verdicts",
                        ReferenceVerdict.entries.map { it.name.lowercase() to it.label },
                        filter.verdict?.name?.lowercase(),
                    ),
                )
                button {
                    attributes["type"] = "submit"
                    text("Search")
                }
                if (!filter.isEmpty)
                    a(
                        classes = "chip",
                        href =
                            if (contextQuery.isEmpty()) "/references"
                            else "/references$contextQuery#reference-search",
                    ) {
                        text("Clear")
                    }
            }
            if (!filter.isEmpty) {
                h2 {
                    text("Results ")
                    small {
                        emit(
                            if (total > found.size) "${found.size} of ${total}" else "${total}",
                        )
                    }
                }
                if (found.isEmpty())
                    p(classes = "empty-state") {
                        text("No reference results match these filters.")
                    }
                else {
                    if (total > found.size)
                        p(classes = "muted small") {
                            text("Showing the first ")
                            emit(found.size)
                            text(" of ")
                            emit(total)
                            text(" matches. Narrow the filters to see more.")
                        }
                    div(classes = "scroll") {
                        attributes["role"] = "region"
                        attributes["aria-label"] = "Reference search results"
                        attributes["tabindex"] = "0"
                        table(classes = "reference-results") {
                            thead {
                                tr {
                                    th {
                                        attributes["scope"] = "col"
                                        text("Collection")
                                    }
                                    th {
                                        attributes["scope"] = "col"
                                        text("Problem")
                                    }
                                    th {
                                        attributes["scope"] = "col"
                                        text("Solver")
                                    }
                                    th {
                                        attributes["scope"] = "col"
                                        text("Verdict")
                                    }
                                    th(classes = "num") {
                                        attributes["scope"] = "col"

                                        text("Time")
                                    }
                                    th(classes = "num") {
                                        attributes["scope"] = "col"

                                        text("Budget")
                                    }
                                }
                            }
                            tbody {
                                for ((key, r) in found) {
                                    tr {
                                        td { emit(key.collection) }
                                        td {
                                            a(
                                                classes = "plain",
                                                href = (problemLink(key.collection, key.problem)),
                                            ) {
                                                code { emit(key.problem) }
                                            }
                                        }
                                        td { emit(r.solver) }
                                        td { emit(referenceVerdict(r)) }
                                        td(classes = "num") {
                                            emit("%.2f".format(Locale.ROOT, r.elapsedMs / 1000.0))
                                            text("s")
                                        }
                                        td(classes = "num") {
                                            emit(r.budgetMs / 1000)
                                            text("s")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (conflicts.isNotEmpty()) {
            section {
                attributes["id"] = "reference-conflicts"
                details(classes = "reference-conflicts") {
                    attributes["data-open-on-hash"] = "reference-conflicts"
                    summary {
                        b { text("Conflicting reference verdicts") }
                        text(" · ")
                        emit(conflicts.size)
                        text(" problems")
                    }
                    p(classes = "muted small") {
                        text(
                            "These solvers report contradictory results. Open a problem to inspect the evidence.",
                        )
                    }
                    ul(classes = "error") {
                        for (d in conflicts) {
                            li {
                                a(
                                    classes = "plain",
                                    href =
                                        (problemLink(d.problem.collection, d.problem.problem)),
                                ) {
                                    code {
                                        emit(d.problem.collection)
                                        text("/")
                                        emit(d.problem.problem)
                                    }
                                }
                                text(": ")
                                emit(d.reason)
                            }
                        }
                    }
                }
            }
        }
        val shown = visible.filter { c ->
            (filter.solver == null || c.solver == filter.solver) &&
                (filter.collection == null || c.collection == filter.collection)
        }
        section {
            attributes["id"] = "reference-coverage"
            h2 {
                text("Coverage")
                emit(
                    if (shown.size < visible.size)
                        buildHtml {
                            text(" ")
                            small {
                                emit(shown.size)
                                text(" of ")
                                emit(visible.size)
                                text(" rows")
                            }
                        }
                    else "",
                )
            }
            if (coverage.isEmpty())
                p(classes = "muted") {
                    text("No reference results yet.")
                }
            else
                p(classes = "muted small") {
                    text("Click a collection to browse its individual results.")
                }
            div(classes = "scroll") {
                attributes["role"] = "region"
                attributes["aria-label"] = "Reference coverage"
                attributes["tabindex"] = "0"
                table(classes = "coverage-table") {
                    thead {
                        tr {
                            th {
                                attributes["scope"] = "col"
                                text("Collection")
                            }
                            th {
                                attributes["scope"] = "col"
                                text("Solver")
                            }
                            th(classes = "num") {
                                attributes["scope"] = "col"

                                text("Results")
                            }
                            th(classes = "num") {
                                attributes["scope"] = "col"

                                text("Decided")
                            }
                            th(classes = "num") {
                                attributes["scope"] = "col"

                                text("Proven")
                            }
                            th(classes = "num") {
                                attributes["scope"] = "col"

                                text("Infeasible")
                            }
                            th {
                                attributes["scope"] = "col"
                                text("Updated")
                            }
                        }
                    }
                    tbody {
                        // A family of collections reads as one row until it is opened; each family
                        // renders as a block where its first
                        // member sorts, with its members right under it.
                        val families = shown.groupBy { c ->
                            FAMILIES.firstOrNull { (_, member) -> member(c.collection) }?.first
                        }
                        val drawn = HashSet<String>()
                        for (c in shown) {
                            val family =
                                FAMILIES.firstOrNull { (_, member) -> member(c.collection) }?.first
                            val members = families[family].orEmpty()
                            if (family == null || members.size < 2) {
                                tr { emit(coverageCells(c, coveragePrefix)) }
                                continue
                            }
                            if (!drawn.add(family)) continue
                            tr(classes = "family") {
                                td {
                                    button(classes = "coverage-toggle") {
                                        attributes["type"] = "button"

                                        attributes["data-family"] = (family)
                                        attributes["aria-expanded"] = "false"
                                        span {
                                            attributes["data-family-icon"] = ""
                                            attributes["aria-hidden"] = "true"
                                            text("▸")
                                        }
                                        text(" ")
                                        emit(family)
                                        text(" ")
                                        small(classes = "muted") {
                                            emit(members.map { it.collection }.distinct().size)
                                            text(" collections · ")
                                            emit(members.size)
                                            text(" solver rows")
                                        }
                                    }
                                }
                                td { emit(members.map { it.solver }.distinct().joinToString()) }
                                td(classes = "num") {
                                    emit(members.sumOf { it.rows })
                                }
                                td(classes = "num") {
                                    emit(members.sumOf { it.decided })
                                }
                                td(classes = "num") {
                                    emit(members.sumOf { it.proven })
                                }
                                td(classes = "num") {
                                    emit(members.sumOf { it.infeasible })
                                }
                                td { emit(ago(members.maxOf { it.updatedAt })) }
                            }
                            for (member in members) tr {
                                attributes["data-in"] = (family)
                                attributes["hidden"] = ""
                                emit(coverageCells(member, coveragePrefix))
                            }
                        }
                    }
                }
            }
        }
    }

/**
 * A Klause run against every reference solver: a row per group, a cell per solver, each cell
 * Klause's Borda point share, with a per-problem drill-down showing both verdicts side by side.
 */
private fun scoreboardSection(view: ScoreboardView, search: ReferenceFilter): Html = buildHtml {
    val job = view.job
    h2 {
        text("Klause vs references")
        if (job != null) {
            text(" ")
            small {
                a(href = "/jobs/${job.id}") {
                    text("#${job.id} ")
                    emit(job.name)
                }
                job.sha?.take(7)?.let { short ->
                    if (short !in job.name) {
                        text(" · ")
                        code { emit(short) }
                    }
                }
                text(" · ")
                emit(ago(job.finishedAt ?: job.createdAt))
            }
        }
    }
    if (job == null) {
        p(classes = "muted") {
            text("No finished Klause runs to compare yet.")
        }
        return@buildHtml
    }
    val linkContext = scoreboardParameters(view) + searchParameters(search)
    fun link(vararg changes: Pair<String, String?>): String {
        val current = linkContext.toMutableMap()
        for ((k, v) in changes) current[k] = v
        return "/references${query(*current.entries.map { it.key to it.value }.toTypedArray())}"
    }
    form(classes = "reference-form comparison-form") {
        attributes["method"] = "get"
        attributes["action"] = "/references#reference-comparison"
        attributes["aria-label"] = "Compare Klause run with references"
        emit(hiddenParameters(searchParameters(search)))
        emit(runPicker(view, job))
        if (view.arms.size > 1) {
            emit(
                referenceSelect(
                    "Arm",
                    "arm",
                    "Default arm",
                    view.arms.map { it to it },
                    view.arm,
                ),
            )
        } else {
            emit(hiddenParameters(mapOf("arm" to view.arm)))
        }
        label {
            span { text("Group by") }
            select {
                name = "by"
                for (d in Dimension.entries) {
                    option {
                        value = d.name.lowercase()
                        selected = d == view.by
                        +d.label.replaceFirstChar { it.uppercase() }
                    }
                }
            }
        }
        label {
            span { text("Scoring") }
            select {
                name = "scoring"
                option {
                    value = ""
                    selected = view.scoring == Scoring.COMPLETE
                    +"Proofs first"
                }
                option {
                    value = "incomplete"
                    selected = view.scoring == Scoring.INCOMPLETE
                    +"Solutions only"
                }
            }
        }
        button {
            attributes["type"] = "submit"
            text("Compare")
        }
        val dimensions =
            Dimension.entries.filter { view.options[it].orEmpty().size > 1 || it in view.filters }
        if (dimensions.isNotEmpty()) {
            details(classes = "comparison-filters") {
                if (view.filters.isNotEmpty()) attributes["open"] = ""
                summary {
                    +"Filter problems"
                    if (view.filters.isNotEmpty()) +" (${view.filters.size} active)"
                }
                div(classes = "reference-filter-fields") {
                    for (d in dimensions) {
                        val values =
                            (view.options[d].orEmpty() + listOfNotNull(view.filters[d])).distinct()
                        emit(
                            referenceSelect(
                                d.label.replaceFirstChar { c -> c.uppercase() },
                                d.name.lowercase(),
                                "All ${d.label}s",
                                values.map { it to it },
                                view.filters[d],
                            ),
                        )
                    }
                }
            }
        }
        if (view.filters.isNotEmpty())
            a(
                classes = "chip",
                href =
                    link(
                        "group" to null,
                        "against" to null,
                        *Dimension.entries.map { it.name.lowercase() to null }.toTypedArray(),
                    ) + "#reference-comparison",
            ) {
                text("Clear filters")
            }
    }
    val board = view.board ?: return@buildHtml
    if (board.total.problems == 0) {
        p(classes = "empty-state") {
            text("None of this run's problems have a matching reference verdict")
            if (view.filters.isNotEmpty()) text(" under these filters")
            text(".")
        }
        return@buildHtml
    }
    val allRows = listOf(board.total) + board.rows
    if (allRows.any { row -> row.cells.values.any { it.budgetsDiffer } }) {
        p(classes = "reference-budget-note") {
            b { text("Some time budgets differ.") }
            text(" Marked cells compare solution quality only, not speed.")
        }
    }
    div(classes = "score-legend") {
        attributes["aria-label"] = "How to read point shares"
        span(classes = "FAILED") { text("Below 50%: reference ahead") }
        span { text("50%: even") }
        span(classes = "DONE") { text("Above 50%: Klause ahead") }
        span(classes = "muted") { text("Click a cell to inspect problems.") }
    }
    div(classes = "scroll") {
        attributes["role"] = "region"
        attributes["aria-label"] = "Klause point shares against reference solvers"
        attributes["tabindex"] = "0"
        table(classes = "board reference-board") {
            thead {
                tr {
                    th {
                        attributes["scope"] = "col"
                        emit(view.by.label.replaceFirstChar { it.uppercase() })
                    }
                    th(classes = "num") {
                        attributes["scope"] = "col"
                        text("Problems")
                    }
                    for (solver in board.solvers) th(classes = "num") {
                        attributes["scope"] = "col"
                        emit(if (solver == Scoreboard.BEST) "Best reference" else solver)
                    }
                }
            }
            tbody {
                for (row in allRows) {
                    tr {
                        if (row === board.total) classes = setOf("total")
                        td { emit(if (row === board.total) "All compared problems" else row.group) }
                        td(classes = "num") { emit(row.problems) }
                        for (solver in board.solvers) {
                            val selected = view.cell == (row.group to solver)
                            emit(
                                scoreCell(
                                    row.cells[solver],
                                    link("group" to row.group, "against" to solver) + "#comparison-details",
                                    selected = selected,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
    if (view.witnesses.isNotEmpty()) {
        val counts =
            WitnessCheck.entries
                .filter { (view.witnesses[it] ?: 0) > 0 }
                .joinToString(", ") { "${view.witnesses[it]} ${it.word}" }
        p(classes = "muted small") {
            text("Klause solutions in this run: ")
            emit(counts)
            text(".")
            if ((view.witnesses[WitnessCheck.UNCHECKED] ?: 0) > 0) {
                text(" Unchecked solutions are self-reported.")
            }
        }
    }
    details(classes = "reference-help") {
        summary { text("How scoring works") }
        p {
            text("Pairwise Borda scoring follows the MiniZinc Challenge rule: ")
            emit(
                if (view.scoring == Scoring.INCOMPLETE)
                    "solutions only — proofs are ignored and equal results split evenly."
                else
                    "proofs first — equal results split by time only when budgets match on one core.",
            )
            text(" ")
            b { text("Best reference") }
            text(
                " uses the strongest trusted reference verdict per problem. For relative speed, run a lab a/b experiment at the same budget.",
            )
        }
    }
    val (group, against) = view.cell ?: return@buildHtml
    section {
        attributes["id"] = "comparison-details"
        val groupLabel = if (group == "all") "All compared problems" else group
        val solverLabel = if (against == Scoreboard.BEST) "Best reference" else against
        h3 {
            emit(groupLabel)
            text(" vs ")
            emit(solverLabel)
            text(" ")
            small {
                emit(view.problems.size)
                text(if (view.problems.size == 1) " problem · Klause losses first · " else " problems · Klause losses first · ")
                a(href = link("group" to null, "against" to null) + "#reference-comparison") {
                    text("Close")
                }
            }
        }
        if (view.problems.isEmpty()) {
            p(classes = "empty-state") { text("No shared problems in this cell.") }
            return@section
        }
        div(classes = "scroll") {
            attributes["role"] = "region"
            attributes["aria-label"] = "Comparison problem details"
            attributes["tabindex"] = "0"
            table(classes = "score-details") {
                thead {
                    tr {
                        th {
                            attributes["scope"] = "col"
                            text("Problem")
                        }
                        th {
                            attributes["scope"] = "col"
                            text("Klause")
                        }
                        th {
                            attributes["scope"] = "col"
                            emit(solverLabel)
                        }
                        th(classes = "num") {
                            attributes["scope"] = "col"
                            text("Score")
                        }
                        th(classes = "num") {
                            attributes["scope"] = "col"
                            text("Budgets")
                        }
                        th {
                            attributes["scope"] = "col"
                            text("Tie-break")
                        }
                    }
                }
                tbody {
                    for (p in view.problems) {
                        val key = p.problem.referenceKey
                        val cls =
                            when {
                                p.candidate > p.reference -> "DONE"
                                p.candidate < p.reference -> "FAILED"
                                else -> "muted"
                            }
                        tr {
                            td {
                                a(
                                    classes = "plain",
                                    href = problemLink(key.collection, key.problem),
                                ) {
                                    code {
                                        if (key.collection.isNotEmpty()) {
                                            emit(key.collection)
                                            text("/")
                                        }
                                        emit(key.problem)
                                    }
                                }
                            }
                            td {
                                emit(verdictSummary(p.candidateVerdict))
                            }
                            td {
                                emit(
                                    verdictSummary(
                                        p.referenceVerdict,
                                        solver = p.referenceSolver.takeIf { against == Scoreboard.BEST },
                                    ),
                                )
                            }
                            td(classes = "num") {
                                span(classes = cls) {
                                    emit("%.2f".format(Locale.ROOT, p.candidate))
                                }
                                span(classes = "muted") {
                                    text(" – ")
                                    emit("%.2f".format(Locale.ROOT, p.reference))
                                }
                            }
                            td(classes = "num") {
                                emit(Scoreboard.seconds(p.budgetMs))
                                text(" vs ")
                                emit(Scoreboard.seconds(p.referenceBudgetMs))
                            }
                            val differ = p.budgetMs != p.referenceBudgetMs
                            td(classes = if (differ) "PARTIAL" else "muted") {
                                emit(if (p.timed) "timed" else "quality only (${p.untimed.orEmpty()})")
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Run dropdown grouping latest scheduled Klause runs separately from recent finished Klause jobs. */
private fun runPicker(view: ScoreboardView, current: Job): Html = buildHtml {
    fun runLabel(r: Job): String {
        val short = r.sha?.take(7)
        val shaNote = if (short != null && short !in r.name) " ($short)" else ""
        return "#${r.id} ${r.name}$shaNote"
    }
    val inLists = view.runs.any { it.id == current.id }
    val grouped = view.scheduledRuns.isNotEmpty() && view.recentRuns.isNotEmpty()
    label {
        span { text("Klause run") }
        select {
            name = "job"
            if (!inLists) {
                option {
                    value = current.id.toString()
                    selected = true
                    +runLabel(current)
                }
            }
            if (grouped) {
                optGroup("Latest scheduled") {
                    for (r in view.scheduledRuns) option {
                        value = r.id.toString()
                        selected = r.id == current.id
                        +runLabel(r)
                    }
                }
                optGroup("Recent runs") {
                    for (r in view.recentRuns) option {
                        value = r.id.toString()
                        selected = r.id == current.id
                        +runLabel(r)
                    }
                }
            } else {
                for (r in view.runs) option {
                    value = r.id.toString()
                    selected = r.id == current.id
                    +runLabel(r)
                }
            }
        }
    }
}

/** Compact verdict cell for the per-problem drill-down: outcome, solve time, and optional solver/run count. */
private fun verdictSummary(v: VerdictSummary?, solver: String? = null): Html = buildHtml {
    if (v == null) {
        span(classes = "muted") { text("–") }
        return@buildHtml
    }
    when {
        v.error -> span(classes = "FAILED") { text("error") }
        v.loadError != null -> span(classes = "FAILED") {
            attributes["title"] = v.loadError
            text("load error")
        }
        v.unsupported != null -> span(classes = "PARTIAL") {
            attributes["title"] = v.unsupported
            text("unsupported")
        }
        v.invalid -> span(classes = "FAILED") { text("invalid solution") }
        v.solvedQueries != null -> {
            val label = if (v.totalQueries != null) "${v.solvedQueries}/${v.totalQueries} queries" else "${v.solvedQueries} queries"
            if (v.solvedQueries == 0) span(classes = "muted") { text(label) }
            else text(if (v.proven) "$label*" else label)
        }
        v.feasible == false -> text(if (v.proven) "infeasible*" else "infeasible")
        v.feasible == null -> span(classes = "muted") { text("unknown") }
        v.objective != null -> text(number(v.objective) + if (v.proven) "*" else "")
        else -> text("sat")
    }
    v.timeMs?.let { ms ->
        text(" ")
        small(classes = "muted") {
            emit("%.2f".format(Locale.ROOT, ms / 1000.0))
            text("s")
        }
    }
    if (v.runs > 1) {
        text(" ")
        small(classes = "muted") {
            text("(${v.solvedRuns}/${v.runs})")
        }
    }
    if (solver != null) {
        text(" ")
        small(classes = "muted") { emit(solver) }
    }
}

/**
 * One scoreboard cell: Klause's share, tinted green above one half and red below, the stronger
 * the further off, then problem count, Klause's budget against the reference's, and a quality-only
 * mark when they differ.
 */
private fun scoreCell(cell: ScoreCell?, href: String, selected: Boolean = false): Html {
    val share =
        cell?.share
            ?: return buildHtml {
                td(classes = if (selected) "num muted no-score selected" else "num muted no-score") {
                    small {
                        emit(
                            if (cell == null || cell.problems == 0) "–"
                            else "No points",
                        )
                    }
                }
            }
    val strength = (kotlin.math.abs(share - HALF_SHARE) * 2 * MAX_TINT).toInt()
    val tint =
        "background:color-mix(in srgb, var(--${if (share >= HALF_SHARE) "ok" else "bad"}) ${strength}%, transparent)"
    val perBudget =
        cell.referenceBudgets.entries.joinToString(", ") { (ms, n) ->
            "${Scoreboard.seconds(ms)} on $n"
        }
    return buildHtml {
        td(classes = if (selected) "num selected" else "num") {
            style = tint
            a(href = href, classes = "plain") {
                val problemWord = if (cell.problems == 1) "problem" else "problems"
                val queryNote = if (cell.candidateQueries > 0 || cell.referenceQueries > 0 || cell.totalQueries > 0) {
                    val totalPart = if (cell.totalQueries > 0) " / ${cell.totalQueries}" else ""
                    "; queries solved: ${cell.candidateQueries} vs ${cell.referenceQueries}$totalPart"
                } else ""
                title =
                    "Klause ${"%.1f".format(Locale.ROOT, cell.candidate)} vs ${"%.1f".format(Locale.ROOT, cell.reference)} over ${cell.problems} $problemWord$queryNote" +
                        if (cell.referenceBudgets.size > 1) "; reference budgets: $perBudget" else ""
                strong(classes = "score-value") { +"${"%.1f".format(Locale.ROOT, share * 100)}%" }
                small(classes = "score-count muted") { +"${cell.problems} $problemWord" }
                budgets(cell)?.let {
                    small(classes = "score-budget muted") {
                        attributes["title"] = "Klause budget vs reference budget"
                        emit(it)
                    }
                }
            }
            if (cell.budgetsDiffer)
                small(classes = "budget-flag PARTIAL") {
                    attributes["title"] = qualityOnly(cell)
                    text("Budgets differ")
                }
        }
    }
}

/**
 * A cell's budgets: Klause's against the reference's, or the range of the reference's when they
 * vary.
 */
internal fun budgets(cell: ScoreCell): String? {
    val mine = cell.budgetMs ?: return null
    val theirs = cell.referenceBudgets.keys.takeIf { it.isNotEmpty() } ?: return null
    val range =
        if (theirs.size == 1) Scoreboard.seconds(theirs.first())
        else
            "${Scoreboard.seconds(theirs.min()).removeSuffix(" s")}–${Scoreboard.seconds(theirs.max())}"
    return "${Scoreboard.seconds(mine)} vs $range"
}

/**
 * Why a cell whose budgets differ compares quality alone, and which way the reference's budget
 * leans.
 */
private fun qualityOnly(cell: ScoreCell): String {
    val mine = cell.budgetMs ?: 0
    val other = cell.referenceBudgets.filterKeys { it != mine }
    val lean =
        when {
            other.keys.all { it > mine } ->
                "the reference had a longer budget, so its proofs and objectives had more time"
            other.keys.all { it < mine } ->
                "the reference had a shorter budget, so Klause's proofs and objectives had more time"
            else -> "the reference had longer budgets on some and shorter on others"
        }
    return "Time splits no equal result on the ${other.values.sum()} of ${cell.problems} problems whose reference verdict had another budget than Klause's ${Scoreboard.seconds(mine)}, and $lean. The score compares quality, not speed."
}

private const val HALF_SHARE = 0.5
private const val MAX_TINT = 18

/**
 * Families of collections that coverage folds into one expandable row: a name and which collections
 * it holds.
 */
private val FAMILIES: List<Pair<String, (String) -> Boolean>> =
    listOf(
        "satlib" to { it.startsWith("satlib-") },
        "qfnra" to { collection -> collection == "smtlib-qf_nra" },
        "smtlib" to { it.startsWith("smtlib-") },
        "pb" to { it.startsWith("pb-") || it.startsWith("pb07-") },
        "orlib" to { it == "orlib" || it.startsWith("orlib-") },
        "miplib" to { it.startsWith("miplib") },
        "meszaros" to { it.startsWith("meszaros-") },
        "netlib" to { it.startsWith("netlib-") },
        "klause-bench/smoke-corpus" to {
            it == "klause-bench/smoke-corpus" || it.startsWith("klause-bench/smoke-corpus/")
        },
    )

/** One collection's coverage cells: the collection (linked to its results), solver, and counts. */
private fun coverageCells(c: ReferenceCoverage, prefix: String): Html = buildHtml {
    td {
        a(
            href =
                prefix +
                    query("collection" to c.collection, "solver" to c.solver).removePrefix("?") +
                    "#reference-search",
            classes = "plain",
        ) {
            +c.collection
        }
    }
    td { +c.solver }
    td(classes = "num") { +c.rows.toString() }
    td(classes = "num") { +c.decided.toString() }
    td(classes = "num") { +c.proven.toString() }
    td(classes = "num") { +c.infeasible.toString() }
    td { emit(ago(c.updatedAt)) }
}

/** Explicit submission lets an operator choose several filters before reloading. */
private fun referenceSelect(
    label: String,
    name: String,
    any: String,
    options: List<Pair<String, String>>,
    chosen: String?,
): Html = buildHtml {
    label {
        span { emit(label) }
        emit(select(name, any, options, chosen, submitOnChange = false))
    }
}

private fun searchParameters(filter: ReferenceFilter): Map<String, String?> =
    linkedMapOf(
        "q" to filter.text,
        "solver" to filter.solver,
        "collection" to filter.collection,
        "verdict" to filter.verdict?.name?.lowercase(),
    )

private fun scoreboardParameters(view: ScoreboardView): Map<String, String?> =
    linkedMapOf(
        "job" to view.job?.id?.toString(),
        "arm" to view.arm,
        "by" to view.by.name.lowercase(),
        "scoring" to "incomplete".takeIf { view.scoring == Scoring.INCOMPLETE },
        "group" to view.cell?.first,
        "against" to view.cell?.second,
    ).apply {
        for ((dimension, value) in view.filters) put(dimension.name.lowercase(), value)
    }

private fun hiddenParameters(params: Map<String, String?>): Html =
    params.entries
        .filter { it.value != null }
        .joinHtml {
            buildHtml {
                input {
                    attributes["type"] = "hidden"
                    attributes["name"] = it.key
                    attributes["value"] = it.value.orEmpty()
                }
            }
        }
