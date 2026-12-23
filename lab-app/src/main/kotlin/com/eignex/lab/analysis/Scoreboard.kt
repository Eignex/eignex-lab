package com.eignex.lab.analysis

import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The MiniZinc Challenge's two scoring classes. [COMPLETE] (its free, fixed, parallel and open classes) ranks a proof
 * above an unproven result and splits an equal one by time; [INCOMPLETE] (its local-search class) ignores proofs,
 * compares solutions and objectives alone, and splits an equal result evenly.
 */
enum class Scoring { COMPLETE, INCOMPLETE }

/** A way to split problems into groups on the scoreboard, and to filter them. */
enum class Dimension(val label: String) {
    /** Klause's own profile of the model it built ([Scoreboard.Profile]): its problem class. */
    CLASS("class"),
    /** The profile's cross-cutting traits: resource or placement constraints, values past 32 bits. */
    TRAIT("trait"),
    /** The source-text classifier's themes, which match the named sets. */
    THEME("theme"),
    FORMAT("format"),
    KIND("kind"),
    SUITE("suite"),
    DIFFICULTY("difficulty"),
}

/**
 * One arm's Borda points against one reference over a group's problems, and the reference's points against it, with
 * the arm's budget and how many of the problems the reference decided under each of its budgets.
 */
@Serializable
data class ScoreCell(
    val candidate: Double,
    val reference: Double,
    val problems: Int,
    val budgetMs: Long? = null,
    val referenceBudgets: Map<Long, Int> = emptyMap(),
) {
    /** Candidate's share of the points awarded; null when neither side scored. */
    val share: Double? get() = (candidate + reference).takeIf { it > 0 }?.let { candidate / it }

    /**
     * Whether any of the reference's verdicts had another budget than the arm. Time splits none of those problems'
     * equal results, so the cell compares quality alone, and a longer reference budget gave its proofs and objectives
     * more time.
     */
    val budgetsDiffer: Boolean get() = referenceBudgets.keys.any { it != budgetMs }
}

/** One group's row: a cell per reference solver, [Scoreboard.BEST] the strongest trusted verdict of any. */
@Serializable
data class ScoreRow(val group: String, val problems: Int, val cells: Map<String, ScoreCell>)

/** One side's summary verdict on a problem, for the per-problem drill-down. */
@Serializable
data class VerdictSummary(
    val feasible: Boolean? = null,
    val objective: Double? = null,
    val proven: Boolean = false,
    val timeMs: Long? = null,
    val error: Boolean = false,
    val unsupported: String? = null,
    val loadError: String? = null,
    val invalid: Boolean = false,
    val runs: Int = 1,
    val solvedRuns: Int = 0,
)

/** One problem against one reference, for a cell's drill-down. */
@Serializable
data class ScoreProblem(
    val problem: Problem,
    val solver: String,
    val candidate: Double,
    val reference: Double,
    /** Whether time split an equal result: the run had the reference's budget on one core. */
    val timed: Boolean,
    /** The arm's budget. */
    val budgetMs: Long = 0,
    /** The budget the reference's verdict had. */
    val referenceBudgetMs: Long = 0,
    /** Why time did not split an equal result: the budgets differ, the run had several cores, or local-search scoring. */
    val untimed: String? = null,
    /** The reference solver whose verdict was compared (useful when [solver] is [Scoreboard.BEST]). */
    val referenceSolver: String = solver,
    val candidateVerdict: VerdictSummary? = null,
    val referenceVerdict: VerdictSummary? = null,
)

@Serializable
data class Board(val solvers: List<String>, val rows: List<ScoreRow>, val total: ScoreRow)

/**
 * An arm against every reference solver by the MiniZinc Challenge's pairwise Borda rule ([Compare.points]), one row per
 * group of problems. A run whose budget and single core match a reference's has equal results split by time; any other
 * run is compared on quality alone, an equal result splitting the point, since its times measure something else.
 * Proofs another solver contradicts are set aside first ([References.trusted]), and only reference rows on the source
 * files the arm's runs used count ([References.matching]).
 */
object Scoreboard {
    const val BEST = "best"

    /**
     * Klause's profile of a model, as its `profile` statistic reports it: `<class> optimizing=… wide=… scheduling=…`,
     * the class one of Sat, PseudoBoolean, FiniteCp, MixedInteger, Continuous and Open. A [derived] profile is the lab's
     * guess for a run that reported none, from how Klause solved it or the source's logic; its traits are unknown.
     */
    data class Profile(val problemClass: String, val wide: Boolean, val scheduling: Boolean, val derived: Boolean = false) {
        companion object {
            fun of(text: String?): Profile? {
                val words = text?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: return null
                val flags = words.drop(1).associate { it.substringBefore('=') to it.substringAfter('=') }
                return words.firstOrNull()?.let { Profile(it, flags["wide"] == "true", flags["scheduling"] == "true") }
            }
        }
    }

    /** Combine stored problem features with any declared on the cases' bench workloads. */
    fun mergedFeatures(cases: List<CaseResult>, stored: Map<ProblemKey, ProblemFeatures>): Map<ProblemKey, ProblemFeatures> {
        val declared = cases.mapNotNull { ProblemFeatures.from(it.problem) }.associateBy { ProblemKey(it.collection, it.problem) }
        if (declared.isEmpty()) return stored
        return (stored.keys + declared.keys).associateWith { key ->
            val s = stored[key]
            val d = declared[key]
            when {
                s == null -> d!!
                d == null -> s
                else -> ProblemFeatures(
                    key.collection,
                    key.problem,
                    themes = s.themes.ifEmpty { d.themes },
                    structure = s.structure ?: d.structure,
                    logic = s.logic ?: d.logic,
                )
            }
        }
    }

    /**
     * Each problem's profile, from the first of its runs that reports one. Klause profiles the model only on its main
     * pipelines: a run on another (the polynomial theory solver for nonlinear reals, an early refutation) or one that
     * failed to load reports none, and gets a [Profile.derived] class from its pipeline or [features]' logic instead.
     */
    fun profiles(cases: List<CaseResult>, features: Map<ProblemKey, ProblemFeatures> = emptyMap()): Map<ProblemKey, Profile> {
        val allFeatures = mergedFeatures(cases, features)
        return cases.groupBy { it.problem.referenceKey }.mapNotNull { (key, runs) ->
            val stats = runs.map { ((it.record as? JsonObject)?.get("stats") as? JsonObject).orEmpty() }
            fun stat(name: String) = stats.firstNotNullOfOrNull { (it[name] as? JsonPrimitive)?.content }
            val profile = stat("profile")?.let(Profile::of)
                ?: derivedClass(stat("solvePipeline"), allFeatures[key]?.logic, stat("loadError") != null)
                    ?.let { Profile(it, wide = false, scheduling = false, derived = true) }
            profile?.let { key to it }
        }.toMap()
    }

    /** The class of a run Klause did not profile: by its logic, else that it did not load. */
    private fun derivedClass(pipeline: String?, logic: String?, loadFailed: Boolean): String? =
        LOGIC_CLASSES[logic?.uppercase()] ?: LOAD_FAILED.takeIf { loadFailed }

    private data class ScoredRun(val outcome: Outcome, val instrumented: Boolean)

    /** Each problem of [cases] (keyed by [Problem.referenceKey]) with its representative [Problem] and runs' outcomes. */
    private fun outcomes(cases: List<CaseResult>): List<Pair<Problem, List<ScoredRun>>> =
        OptimumClaims.local(cases)
            .mapNotNull { case -> Outcome.of(case.record)?.let { case.problem to ScoredRun(it, case.instrumented) } }
            .groupBy { it.first.referenceKey }
            .values
            .map { group -> group.first().first to group.map { it.second } }

    /** The values [problem] takes in [dimension]: several themes or traits at once, one value otherwise. */
    fun values(
        dimension: Dimension,
        problem: Problem,
        features: ProblemFeatures?,
        references: List<Reference>,
        profile: Profile? = null,
    ): List<String> = when (dimension) {
        Dimension.CLASS -> listOf(profile?.problemClass?.let { CLASS_LABELS[it] ?: it } ?: UNPROFILED)
        Dimension.TRAIT -> profile?.takeUnless { it.derived }?.let { p ->
            listOfNotNull("scheduling".takeIf { p.scheduling }, "wide domains".takeIf { p.wide }).ifEmpty { listOf("neither") }
        } ?: listOf(UNKNOWN)
        Dimension.THEME -> features?.themes?.takeIf { it.isNotEmpty() } ?: listOf(UNCLASSIFIED)
        Dimension.FORMAT -> listOf(problem.format.ifEmpty { UNKNOWN }.lowercase())
        Dimension.KIND -> listOf(problem.category.ifEmpty { UNKNOWN }.lowercase())
        Dimension.SUITE -> listOf(problem.suite.ifEmpty { problem.collection })
        Dimension.DIFFICULTY -> listOf(difficulty(references))
    }

    /** Whether [value] is one of the catch-all buckets used when metadata is missing. */
    fun isCatchAll(value: String): Boolean = value in CATCH_ALL

    /** How long the strongest trusted reference took: what the reference needed to decide it. */
    fun difficulty(references: List<Reference>): String {
        val best = strongest(References.trusted(references)) ?: return "no reference"
        return when {
            best.feasible == null -> "undecided by reference"
            best.elapsedMs < SECOND -> "under 1 s"
            best.elapsedMs < TEN_SECONDS -> "1-10 s"
            else -> "10 s or more"
        }
    }

    fun board(
        cases: List<CaseResult>,
        arm: Arm,
        references: Map<ProblemKey, List<Reference>>,
        features: Map<ProblemKey, ProblemFeatures>,
        groupBy: Dimension,
        filters: Map<Dimension, String> = emptyMap(),
        scoring: Scoring = Scoring.COMPLETE,
    ): Board {
        val allFeatures = mergedFeatures(cases, features)
        val matched = References.matching(references, cases)
        val scored = scoredProblems(cases, arm, matched, allFeatures, filters, scoring)
        val profiles = profiles(cases, allFeatures)
        val named = scored.flatMap { it.second.keys }.filter { it != BEST }.distinct().sorted()
        val solvers = listOfNotNull(BEST.takeIf { scored.any { BEST in it.second } }) + named
        fun row(group: String, members: List<Pair<Problem, Map<String, ScoreProblem>>>) = ScoreRow(
            group,
            members.size,
            solvers.associateWith { solver ->
                val points = members.mapNotNull { it.second[solver] }
                ScoreCell(
                    points.sumOf { it.candidate },
                    points.sumOf { it.reference },
                    points.size,
                    points.map { it.budgetMs }.distinct().singleOrNull(),
                    points.groupingBy { it.referenceBudgetMs }.eachCount().toSortedMap(),
                )
            },
        )
        val groups = scored.flatMap { entry ->
            val key = entry.first.referenceKey
            values(groupBy, entry.first, allFeatures[key], matched[key].orEmpty(), profiles[key]).map { it to entry }
        }.groupBy({ it.first }, { it.second })
        return Board(
            solvers,
            groups.map { (group, members) -> row(group, members) }
                .sortedWith(compareBy<ScoreRow> { it.group in CATCH_ALL }.thenByDescending { it.problems }),
            row("all", scored),
        )
    }

    /** The problems of a cell: [solver] against the arm over the problems in [group] of [groupBy], worst for Klause first. */
    fun problems(
        cases: List<CaseResult>,
        arm: Arm,
        references: Map<ProblemKey, List<Reference>>,
        features: Map<ProblemKey, ProblemFeatures>,
        groupBy: Dimension,
        group: String?,
        solver: String,
        filters: Map<Dimension, String> = emptyMap(),
        scoring: Scoring = Scoring.COMPLETE,
    ): List<ScoreProblem> {
        val allFeatures = mergedFeatures(cases, features)
        val profiles = profiles(cases, allFeatures)
        val matched = References.matching(references, cases)
        return scoredProblems(cases, arm, matched, allFeatures, filters, scoring)
            .filter { (problem, _) ->
                val key = problem.referenceKey
                group == null || group == "all" || group in values(groupBy, problem, allFeatures[key], matched[key].orEmpty(), profiles[key])
            }
            .mapNotNull { it.second[solver] }
            .sortedWith(compareBy<ScoreProblem> { it.candidate - it.reference }.thenBy { it.problem.referenceKey.collection }.thenBy { it.problem.referenceKey.problem })
    }

    /** Each problem that passes [filters] and has a reference, with its points against each solver and the best. */
    private fun scoredProblems(
        cases: List<CaseResult>,
        arm: Arm,
        references: Map<ProblemKey, List<Reference>>,
        features: Map<ProblemKey, ProblemFeatures>,
        filters: Map<Dimension, String>,
        scoring: Scoring,
    ): List<Pair<Problem, Map<String, ScoreProblem>>> {
        val profiles = profiles(cases, features)
        return outcomes(cases).mapNotNull { (problem, runs) ->
            val key = problem.referenceKey
            val rows = References.trusted(references[key].orEmpty())
            if (rows.isEmpty()) return@mapNotNull null
            val passes = filters.all { (dimension, value) ->
                value in values(dimension, problem, features[key], references[key].orEmpty(), profiles[key])
            }
            if (!passes) return@mapNotNull null
            val bySolver = rows.associateBy { it.solver }.mapValues { (solver, row) -> score(problem, solver, runs, row, arm, scoring) }
            val best = strongest(rows)?.let { score(problem, BEST, runs, it, arm, scoring) }
            problem to (bySolver + listOfNotNull(best?.let { BEST to it }))
        }
    }

    /** The arm's [runs] of [problem] against [reference]: each side's points averaged over the runs. */
    private fun score(problem: Problem, solver: String, runs: List<ScoredRun>, reference: Reference, arm: Arm, scoring: Scoring): ScoreProblem {
        val outcomes = runs.map { it.outcome }
        val budgets = outcomes.map { it.budgetMs }.distinct()
        val budget = budgets.singleOrNull() ?: 0L
        val armCores = arm.values["param.cpus"]?.toIntOrNull()?.coerceAtLeast(1) ?: arm.cores
        val cores = outcomes.map { it.processors ?: armCores }.distinct().singleOrNull() ?: 0
        val instrumented = runs.any { it.instrumented }
        val runUntimed = when {
            budget != reference.budgetMs -> "budgets differ: ${seconds(budget)} vs ${seconds(reference.budgetMs)}"
            scoring == Scoring.INCOMPLETE -> "local-search scoring"
            instrumented -> "instrumented run"
            cores != 1 -> "run on $cores cores"
            else -> null
        }
        var tieUntimed: String? = null
        val scoredPairs = outcomes.map { mine ->
            val ref = Outcome(
                optimize = mine.optimize,
                maximize = reference.maximize,
                feasible = reference.feasible,
                objective = reference.objective,
                proven = reference.proven,
                timeToBestMs = reference.elapsedMs,
                budgetMs = reference.budgetMs,
                error = false,
            )
            val candidateTime = if (runUntimed == null) comparableTimeMs(mine, reference) else null
            val pairTimed = runUntimed == null && candidateTime != null
            if (runUntimed == null && candidateTime == null && tiesOnQuality(mine, ref, scoring) && tieUntimed == null) {
                tieUntimed = if (mine.optimize && !mine.proven) "reference lacks time to best" else "proof time unavailable"
            }
            val mineComparable = if (candidateTime != null) mine.copy(timeToBestMs = candidateTime) else mine
            points(mineComparable, ref, pairTimed, scoring) to points(ref, mineComparable, pairTimed, scoring)
        }
        val untimed = runUntimed ?: tieUntimed
        val timed = untimed == null
        return ScoreProblem(
            problem = problem,
            solver = solver,
            candidate = scoredPairs.map { it.first }.average(),
            reference = scoredPairs.map { it.second }.average(),
            timed = timed,
            budgetMs = budget,
            referenceBudgetMs = reference.budgetMs,
            untimed = untimed,
            referenceSolver = reference.solver,
            candidateVerdict = summarizeCandidate(outcomes, reference.maximize),
            referenceVerdict = VerdictSummary(
                feasible = reference.feasible,
                objective = reference.objective,
                proven = reference.proven,
                timeMs = reference.elapsedMs.takeIf { reference.feasible != null },
                runs = 1,
                solvedRuns = if (reference.feasible != null) 1 else 0,
            ),
        )
    }

    /**
     * Candidate's time on the same timing event [Reference.elapsedMs] records, or null when no comparable time exists.
     * [References.of] stores solve/proof time for proven verdicts and time-to-first-feasible for unproven ones, so:
     * - satisfaction and infeasibility stop at the decision (solve time matches on both sides),
     * - proven optimization compares proof/solve time (`solveTimeMs ?: elapsedMs`), never incumbent `timeToBestMs`,
     * - unproven optimization cannot be timed against a reference row that lacks time-to-best.
     */
    private fun comparableTimeMs(mine: Outcome, reference: Reference): Long? = when {
        !mine.optimize || mine.feasible == false -> mine.solveTimeMs ?: mine.elapsedMs ?: mine.timeToBestMs
        mine.proven && reference.proven -> mine.solveTimeMs ?: mine.elapsedMs
        else -> null
    }

    private fun tiesOnQuality(a: Outcome, b: Outcome, scoring: Scoring): Boolean {
        if (a.rank == 0 || b.rank == 0) return false
        if (scoring == Scoring.COMPLETE && a.rank != b.rank) return false
        val (oa, ob) = a.objective to b.objective
        return !(a.optimize && oa != null && ob != null && !References.same(oa, ob))
    }

    private fun summarizeCandidate(runs: List<Outcome>, maximize: Boolean): VerdictSummary {
        val best = runs.reduce { a, b -> if (betterOutcome(b, a, maximize)) b else a }
        val displayTimeMs = when {
            best.rank == 0 -> null
            best.optimize && best.proven -> best.solveTimeMs ?: best.elapsedMs ?: best.timeToBestMs
            else -> best.timeMs
        }
        return VerdictSummary(
            feasible = best.feasible,
            objective = best.objective,
            proven = best.proven,
            timeMs = displayTimeMs,
            error = best.error,
            unsupported = best.unsupported,
            loadError = best.loadError,
            invalid = SourceValidation.rejects(best.sourceValidation),
            runs = runs.size,
            solvedRuns = runs.count { it.rank > 0 },
        )
    }

    private fun betterOutcome(a: Outcome, b: Outcome, maximize: Boolean): Boolean {
        if (a.rank != b.rank) return a.rank > b.rank
        if (a.rank > 0) {
            val (oa, ob) = a.objective to b.objective
            if (a.optimize && oa != null && ob != null && !References.same(oa, ob)) {
                return if (maximize) oa > ob else oa < ob
            }
            return a.timeMs < b.timeMs
        }
        return false
    }

    /** A budget in seconds as the scoreboard shows it: `10 s`, `1.5 s`. */
    fun seconds(ms: Long): String =
        if (ms % SECOND == 0L) "${ms / SECOND} s" else "${"%.1f".format(java.util.Locale.ROOT, ms / SECOND.toDouble())} s"

    /**
     * Points [a] earns against [b] by the MiniZinc Challenge rule of [scoring], which ranks the two results in
     * order: solved (a solution or an infeasibility) over unsolved; under [Scoring.COMPLETE] a proof (an optimum,
     * an infeasibility, a solved satisfaction problem) over none; then the better objective, within [References.same]
     * since a reference prints its objective with noise. An equal result splits by time when the two were [timed] alike
     * under [Scoring.COMPLETE], evenly otherwise; two unsolved score nothing.
     */
    internal fun points(a: Outcome, b: Outcome, timed: Boolean, scoring: Scoring = Scoring.COMPLETE): Double {
        val solvedA = a.rank > 0
        val solvedB = b.rank > 0
        if (solvedA != solvedB) return if (solvedA) 1.0 else 0.0
        if (!solvedA) return 0.0
        if (scoring == Scoring.COMPLETE && a.rank != b.rank) return if (a.rank > b.rank) 1.0 else 0.0
        val (oa, ob) = a.objective to b.objective
        if (a.optimize && oa != null && ob != null && !References.same(oa, ob)) return if ((oa > ob) == a.maximize) 1.0 else 0.0
        if (!timed || scoring == Scoring.INCOMPLETE) return HALF
        val close = kotlin.math.abs(a.timeMs - b.timeMs) <= maxOf(Compare.TIE_MS, (Compare.TIE_SHARE * maxOf(a.timeMs, b.timeMs)).toLong())
        return if (close) HALF else b.timeMs.toDouble() / (a.timeMs + b.timeMs)
    }

    private fun strongest(rows: List<Reference>): Reference? = rows.reduceOrNull { a, b -> if (References.stronger(b, a)) b else a }

    private const val UNCLASSIFIED = "unclassified"
    private const val UNPROFILED = "unknown class"
    private const val UNKNOWN = "unknown"
    private const val LOAD_FAILED = "did not load"

    /** Klause's class names as the scoreboard shows them. */
    private val CLASS_LABELS = mapOf(
        "Sat" to "SAT", "PseudoBoolean" to "pseudo-Boolean", "FiniteCp" to "finite-domain CP", "MixedInteger" to "mixed integer",
        "Continuous" to "continuous", "Open" to "open-domain integer", "Nonlinear" to "nonlinear real",
    )

    /** The class a logic's problems take when Klause did not profile them. */
    private val LOGIC_CLASSES = mapOf(
        "QF_NRA" to "Nonlinear", "QF_LRA" to "Continuous", "QF_RDL" to "Continuous",
        "QF_LIA" to "Open", "QF_IDL" to "Open", "QF_LIRA" to "Open",
        "LP" to "Continuous", "MIP" to "MixedInteger",
        "QP" to "Nonlinear", "MIQP" to "Nonlinear", "NLP" to "Nonlinear", "MINLP" to "Nonlinear",
    )

    /** Groups that hold what could not be placed: listed after the real ones. */
    private val CATCH_ALL = setOf(UNPROFILED, UNCLASSIFIED, UNKNOWN, LOAD_FAILED, "no reference", "undecided by reference")
    private const val SECOND = 1_000L
    private const val TEN_SECONDS = 10_000L
    private const val HALF = 0.5
}
