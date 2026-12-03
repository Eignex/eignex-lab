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
import kotlinx.html.*

/** The reference tab: what the lab's reference results cover, and a filtered search over them. */
internal fun referencesPage(
    coverage: List<ReferenceCoverage>,
    filter: ReferenceFilter,
    found: List<Pair<ProblemKey, Reference>>,
    total: Int,
    /** Problems two reference solvers contradict each other on. */
    conflicts: List<Disagreement> = emptyList(),
): Html =
    page("reference · eignex lab", tab = Tab.REFERENCE, script = PageScripts.reference) {
        val visible = coverage
        val coveragePrefix = "/references?"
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
        nav(classes = "queue-sections") {
            attributes["aria-label"] = "Reference sections"
            a(href = "#reference-search") {
                text("Search results")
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
        section {
            attributes["id"] = "reference-search"
            h2 { text("Search reference results") }
            p(classes = "muted small") {
                text(
                    "Find stored verdicts by problem, collection, solver, or verdict.",
                )
            }
            form(classes = "reference-form reference-search") {
                attributes["method"] = "get"
                attributes["action"] = "/references#reference-search"

                attributes["aria-label"] = "Search reference results"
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
                        "Every solver",
                        coverage.map { it.solver }.distinct().sorted().map { it to it },
                        filter.solver,
                    ),
                )
                emit(
                    referenceSelect(
                        "Collection",
                        "collection",
                        "Every collection",
                        visible.map { it.collection }.distinct().sorted().map { it to it },
                        filter.collection,
                    ),
                )
                emit(
                    referenceSelect(
                        "Verdict",
                        "verdict",
                        "Any verdict",
                        ReferenceVerdict.entries.map { it.name.lowercase() to it.label },
                        filter.verdict?.name?.lowercase(),
                    ),
                )
                button {
                    attributes["type"] = "submit"
                    text("Search results")
                }
                if (!filter.isEmpty)
                    a(
                        classes = "chip",
                        href =
                            "/references#reference-search",
                    ) {
                        text("Clear search")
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
                        text(
                            "No reference results match these filters. Try another search or clear the search filters.",
                        )
                    }
                if (total > found.size)
                    p(classes = "muted small") {
                        text("Showing the first ")
                        emit(found.size)
                        text(" results. Refine the search to see a smaller set.")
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
                                            href =
                                                (problemLink(key.collection, key.problem))
                                                    ,
                                        ) {
                                            code { emit(key.problem) }
                                        }
                                    }
                                    td { emit(r.solver) }
                                    td { emit(referenceVerdict(r)) }
                                    td(classes = "num") {
                                        emit("%.2f".format(r.elapsedMs / 1000.0))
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
                                        (problemLink(d.problem.collection, d.problem.problem))
                                            ,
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
                text("Reference coverage")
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
            p(classes = "muted small") {
                text(
                    "One row per collection and solver; counts may include the same problem for different solvers. Coverage follows the solver and collection filters, regardless of search text or verdict.",
                )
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
 * Families of collections that coverage folds into one expandable row: a name and which collections
 * it holds.
 */
private val FAMILIES: List<Pair<String, (String) -> Boolean>> =
    listOf(
        "satlib" to { it.startsWith("satlib-") },
        "qfnra" to { collection -> collection == "smtlib-qf_nra" },
        "smtlib" to { it.startsWith("smtlib-") },
        "pb" to { it.startsWith("pb-") || it.startsWith("pb07-") },
        "orlib" to { it.startsWith("orlib-") },
        "miplib" to { it.startsWith("miplib") },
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
