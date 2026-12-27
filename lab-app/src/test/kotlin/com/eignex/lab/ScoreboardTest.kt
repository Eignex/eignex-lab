package com.eignex.lab

import com.eignex.lab.analysis.*
import com.eignex.lab.bench.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.BenchRuns
import com.eignex.lab.store.*
import com.eignex.lab.web.*

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScoreboardTest {
    private val arm = Arm("candidate", mapOf("timeout" to "60000"))
    private val host = HostReport("Test/Arm64", 4, "java")

    private fun case(problem: String, record: String, collection: String = "c", format: String = "MINIZINC") = CaseResult(
        0, Status.DONE, Problem("s", problem, collection = collection, format = format, category = "OPTIMIZATION"), "candidate",
        record = Json.parseToJsonElement(record),
    )

    private fun solved(objective: Double, timeMs: Long, proven: Boolean = false, solveTimeSec: Double? = null): String {
        val stats = solveTimeSec?.let { ""","stats":{"solveTime":"$it"}""" }.orEmpty()
        return """{"kind":"optimize","maximize":false,"feasible":true,"objective":$objective,"proven":$proven,"timeToBestMs":$timeMs,"budgetMs":60000$stats}"""
    }

    private fun ref(solver: String, objective: Double?, elapsedMs: Long, budgetMs: Long = 60_000, proven: Boolean = false) =
        Reference(solver, maximize = false, objective = objective, feasible = objective?.let { true }, proven = proven,
            elapsedMs = elapsedMs, budgetMs = budgetMs)

    @Test
    fun `an equal result is split by time only when the run had the reference's budget on one core`() {
        val mine = Outcome.of(Json.parseToJsonElement(solved(10.0, 1_000)))!!
        val theirs = mine.copy(timeToBestMs = 3_000)

        assertEquals(listOf(0.75, 0.5), listOf(Scoreboard.points(mine, theirs, timed = true), Scoreboard.points(mine, theirs, timed = false)))
    }

    @Test
    fun `objectives within the reference tolerance are equal, a better one takes the point`() {
        val mine = Outcome.of(Json.parseToJsonElement(solved(1480.0, 1_000)))!!

        assertEquals(0.5, Scoreboard.points(mine, mine.copy(objective = 1479.99999), timed = false))
        assertEquals(0.0, Scoreboard.points(mine, mine.copy(objective = 1400.0), timed = false))
    }

    @Test
    fun `a board scores each reference solver and the best of them per group, and a cell lists its problems worst first`() {
        val cases = listOf(case("p1", solved(10.0, 1_000)), case("p2", solved(20.0, 1_000), format = "XCSP3"))
        val references = mapOf(
            ProblemKey("c", "p1") to listOf(ref("cp-sat", 12.0, 500), ref("chuffed", 10.0, 500, proven = true)),
            ProblemKey("c", "p2") to listOf(ref("cp-sat", 15.0, 500, proven = true)),
        )

        val board = Scoreboard.board(cases, arm, references, emptyMap(), Dimension.FORMAT)
        val worst = Scoreboard.problems(cases, arm, references, emptyMap(), Dimension.FORMAT, null, "cp-sat")
        val bestDrill = Scoreboard.problems(cases, arm, references, emptyMap(), Dimension.FORMAT, null, Scoreboard.BEST)

        assertEquals(listOf("best", "chuffed", "cp-sat"), board.solvers)
        assertEquals(ScoreCell(1.0, 1.0, 2, 60_000, mapOf(60_000L to 2)), board.total.cells["cp-sat"])
        assertEquals(listOf("minizinc", "xcsp3"), board.rows.map { it.group }.sorted())
        assertEquals(listOf("p2", "p1"), worst.map { it.problem.problem })
        assertEquals(20.0, worst.first().candidateVerdict?.objective)
        assertEquals(15.0, worst.first().referenceVerdict?.objective)
        assertEquals(true, worst.first().referenceVerdict?.proven)
        assertEquals(mapOf("p1" to "chuffed", "p2" to "cp-sat"), bestDrill.associate { it.problem.problem to it.referenceSolver })
    }

    @Test
    fun `a board scores only the reference rows on the source files the run used`() {
        val record = solved(30.0, 1_000).dropLast(1) + ""","sourceHashes":{"model":"bacp-24"}}"""
        val identity = References.identity(Json.parseToJsonElement(record))
        val cases = listOf(case("p1", record), case("p2", solved(20.0, 1_000)))
        val references = mapOf(
            ProblemKey("c", "p1") to listOf(
                ref("chuffed", 38.0, 500, proven = true).copy(sourceIdentity = "bacp-9"),
                ref("cp-sat", 30.0, 1_000).copy(version = "cp-sat-fixture", sourceIdentity = identity),
            ),
            ProblemKey("c", "p2") to listOf(ref("cp-sat", 15.0, 500).copy(sourceIdentity = identity)),
        )

        val board = Scoreboard.board(cases, arm, references, emptyMap(), Dimension.FORMAT)

        assertEquals(listOf("best", "cp-sat"), board.solvers)
        assertEquals(ScoreCell(0.5, 1.5, 2, 60_000, mapOf(60_000L to 2)), board.total.cells["cp-sat"])
    }

    @Test
    fun `a filter keeps only the problems that take its value`() {
        val cases = listOf(case("p1", solved(10.0, 1_000)), case("p2", solved(20.0, 1_000), format = "XCSP3"))
        val references = mapOf(
            ProblemKey("c", "p1") to listOf(ref("cp-sat", 12.0, 500)),
            ProblemKey("c", "p2") to listOf(ref("cp-sat", 15.0, 500)),
        )

        val board = Scoreboard.board(cases, arm, references, emptyMap(), Dimension.KIND, mapOf(Dimension.FORMAT to "minizinc"))

        assertEquals(1, board.total.problems)
        assertEquals(ScoreCell(1.0, 0.0, 1, 60_000, mapOf(60_000L to 1)), board.total.cells["cp-sat"])
    }

    @Test
    fun `declared bench case attributes supply themes when stored problem features are absent`() {
        val benchProblem = BenchRuns.problem(
            BenchCase(
                "smt/nra-1",
                attributes = mapOf(
                    "recordSchema" to "solver-v1",
                    "collection" to "smtlib-qf_nra",
                    "problem" to "nra-1",
                    "themes" to "nonlinear-real, free-functions",
                    "logic" to "QF_UFNRA",
                    "format" to "SMTLIB",
                ),
            ),
        )
        val cases = listOf(
            CaseResult(
                0, Status.DONE, benchProblem, "candidate",
                record = Json.parseToJsonElement("""{"solver":"klause","kind":"satisfy","feasible":true,"proven":true,"timeToBestMs":200,"budgetMs":10000}"""),
            ),
        )
        val references = mapOf(
            ProblemKey("smtlib-qf_nra", "nra-1") to listOf(
                Reference("z3", false, null, true, true, 50, 10_000),
            ),
        )

        val byTheme = Scoreboard.board(cases, arm, references, emptyMap(), Dimension.THEME)

        assertEquals(listOf("free-functions", "nonlinear-real"), byTheme.rows.map { it.group }.sorted())
    }

    @Test
    fun `difficulty buckets split under 1 s, 1-10 s, 10-60 s, 60 s or more, and undecided in natural order`() {
        assertEquals("no reference", Scoreboard.difficulty(emptyList()))
        assertEquals("undecided by reference", Scoreboard.difficulty(listOf(ref("cp-sat", null, 60_000))))
        assertEquals("under 1 s", Scoreboard.difficulty(listOf(ref("cp-sat", 10.0, 999))))
        assertEquals("1-10 s", Scoreboard.difficulty(listOf(ref("cp-sat", 10.0, 1_000))))
        assertEquals("1-10 s", Scoreboard.difficulty(listOf(ref("cp-sat", 10.0, 9_999))))
        assertEquals("10-60 s", Scoreboard.difficulty(listOf(ref("cp-sat", 10.0, 10_000))))
        assertEquals("10-60 s", Scoreboard.difficulty(listOf(ref("cp-sat", 10.0, 59_999))))
        assertEquals("60 s or more", Scoreboard.difficulty(listOf(ref("cp-sat", 10.0, 60_000, budgetMs = 300_000))))
        assertEquals("60 s or more", Scoreboard.difficulty(listOf(ref("cp-sat", 10.0, 120_000, budgetMs = 300_000))))

        val cases = listOf(
            case("fast", solved(10.0, 100)),
            case("med1", solved(10.0, 100)),
            case("med2", solved(10.0, 100)),
            case("slow1", solved(10.0, 100)),
            case("slow2", solved(10.0, 100)),
            case("slow3", solved(10.0, 100)),
            case("hard", solved(10.0, 100)),
            case("open", solved(10.0, 100)),
        )
        val references = mapOf(
            ProblemKey("c", "fast") to listOf(ref("cp-sat", 10.0, 200)),
            ProblemKey("c", "med1") to listOf(ref("cp-sat", 10.0, 2_000)),
            ProblemKey("c", "med2") to listOf(ref("cp-sat", 10.0, 5_000)),
            ProblemKey("c", "slow1") to listOf(ref("cp-sat", 10.0, 15_000)),
            ProblemKey("c", "slow2") to listOf(ref("cp-sat", 10.0, 30_000)),
            ProblemKey("c", "slow3") to listOf(ref("cp-sat", 10.0, 45_000)),
            ProblemKey("c", "hard") to listOf(ref("cp-sat", 10.0, 90_000, budgetMs = 300_000)),
            ProblemKey("c", "open") to listOf(ref("cp-sat", null, 60_000)),
        )

        val board = Scoreboard.board(cases, arm, references, emptyMap(), Dimension.DIFFICULTY)

        assertEquals(
            listOf("under 1 s", "1-10 s", "10-60 s", "60 s or more", "undecided by reference"),
            board.rows.map { it.group },
        )
        assertEquals(
            listOf("under 1 s", "1-10 s", "10-60 s", "60 s or more", "undecided by reference"),
            Scoreboard.sortOptions(Dimension.DIFFICULTY, board.rows.map { it.group }.reversed()),
        )
    }

    private val shortArm = Arm("candidate", mapOf("timeout" to "10000"))
    private val mixedCases = listOf(
        case("p1", solved(10.0, 1_000)),
        case("p2", solved(20.0, 2_000, proven = true, solveTimeSec = 2.0)),
        case("p3", solved(30.0, 4_000, proven = true, solveTimeSec = 4.0)),
        case("p4", solved(40.0, 1_000)),
        case("p5", solved(50.0, 1_000)),
    ).map { it.copy(record = Json.parseToJsonElement(it.record.toString().replace("60000", "10000"))) }
    private val mixedReferences = mapOf(
        ProblemKey("c", "p1") to listOf(ref("cp-sat", 10.0, 30_000, proven = true)),
        ProblemKey("c", "p2") to listOf(ref("cp-sat", 20.0, 6_000, budgetMs = 10_000, proven = true)),
        ProblemKey("c", "p3") to listOf(ref("cp-sat", 30.0, 1_000, budgetMs = 10_000, proven = true)),
        ProblemKey("c", "p4") to listOf(ref("cp-sat", 40.0, 9_000)),
        ProblemKey("c", "p5") to listOf(ref("cp-sat", 45.0, 50_000)),
    )

    @Test
    fun `mixed budgets keep their quality scores and say which budgets each cell and problem compared`() {
        val complete = Scoreboard.board(mixedCases, shortArm, mixedReferences, emptyMap(), Dimension.FORMAT)
        val incomplete = Scoreboard.board(mixedCases, shortArm, mixedReferences, emptyMap(), Dimension.FORMAT, scoring = Scoring.INCOMPLETE)
        val problems = Scoreboard.problems(mixedCases, shortArm, mixedReferences, emptyMap(), Dimension.FORMAT, null, "cp-sat")

        assertEquals(ScoreCell(1.45, 3.55, 5, 10_000, mapOf(10_000L to 2, 60_000L to 3)), complete.total.cells["cp-sat"])
        assertEquals(ScoreCell(2.0, 3.0, 5, 10_000, mapOf(10_000L to 2, 60_000L to 3)), incomplete.total.cells["cp-sat"])
        assertEquals(
            listOf("p1" to (0.0 to 1.0), "p5" to (0.0 to 1.0), "p3" to (0.2 to 0.8), "p4" to (0.5 to 0.5), "p2" to (0.75 to 0.25)),
            problems.map { it.problem.problem to (it.candidate to it.reference) },
        )
        assertTrue(complete.total.cells.getValue("cp-sat").budgetsDiffer)
        assertEquals("budgets differ: 10 s vs 60 s", problems.first { it.problem.problem == "p1" }.untimed)
        assertEquals(listOf(true, null), problems.first { it.problem.problem == "p2" }.let { listOf(it.timed, it.untimed) })
    }

    @Test
    fun `proven optimization compares proof times rather than incumbent time, and unproven ties stay quality-only`() {
        val cases = listOf(
            // Found optimum at 1 s, proved at 50 s — identical to reference's 50 s proof time.
            case("same-proof", solved(10.0, 1_000, proven = true, solveTimeSec = 50.0)),
            // Proved faster (10 s vs 30 s) even though timeToBestMs was 1 s.
            case("faster-proof", solved(10.0, 1_000, proven = true, solveTimeSec = 10.0)),
            // Proven without solveTime or elapsedMs: cannot compare proof time against incumbent time.
            case("no-proof-time", solved(10.0, 1_000, proven = true)),
            // Unproven optimization tie: reference elapsedMs is time-to-first-feasible, not time-to-best.
            case("unproven-tie", solved(20.0, 1_000, proven = false)),
            // Satisfaction tie: solve time matches on both sides.
            case("sat-tie", """{"kind":"satisfy","maximize":false,"feasible":true,"proven":true,"timeToBestMs":1000,"budgetMs":60000}"""),
        )
        val references = mapOf(
            ProblemKey("c", "same-proof") to listOf(ref("cp-sat", 10.0, 50_000, proven = true)),
            ProblemKey("c", "faster-proof") to listOf(ref("cp-sat", 10.0, 30_000, proven = true)),
            ProblemKey("c", "no-proof-time") to listOf(ref("cp-sat", 10.0, 50_000, proven = true)),
            ProblemKey("c", "unproven-tie") to listOf(ref("cp-sat", 20.0, 50_000, proven = false)),
            ProblemKey("c", "sat-tie") to listOf(Reference("cp-sat", false, null, true, true, 3_000, 60_000)),
        )

        val problems = Scoreboard.problems(cases, arm, references, emptyMap(), Dimension.FORMAT, null, "cp-sat")
            .associateBy { it.problem.problem }

        assertEquals(0.5 to true, problems.getValue("same-proof").let { it.candidate to it.timed })
        assertEquals(50_000L, problems.getValue("same-proof").candidateVerdict?.timeMs)
        assertEquals(0.75 to true, problems.getValue("faster-proof").let { it.candidate to it.timed })
        assertEquals(0.5 to "proof time unavailable", problems.getValue("no-proof-time").let { it.candidate to it.untimed })
        assertEquals(0.5 to "reference lacks time to best", problems.getValue("unproven-tie").let { it.candidate to it.untimed })
        assertEquals(0.75 to true, problems.getValue("sat-tie").let { it.candidate to it.timed })
    }

    @Test
    fun `instrumented cases are scored on quality alone and excluded from the default run picker`() {
        val instrumentedCase = case("sat-inst", """{"kind":"satisfy","maximize":false,"feasible":true,"proven":true,"timeToBestMs":1000,"budgetMs":60000}""")
            .copy(instrumented = true)
        val references = mapOf(
            ProblemKey("c", "sat-inst") to listOf(Reference("cp-sat", false, null, true, true, 3_000, 60_000)),
        )

        val problem = Scoreboard.problems(listOf(instrumentedCase), arm, references, emptyMap(), Dimension.FORMAT, null, "cp-sat").single()

        assertEquals(0.5, problem.candidate)
        assertEquals(false, problem.timed)
        assertEquals("instrumented run", problem.untimed)

        val store = Store(testDir("ref-instrumented").resolve("lab.db"))
        val spec = ExperimentSpec("compile-capture", listOf(mapOf("suite" to "s")), measurement = Measurement.COMPILATION_LOG)
        val jobId = store.create("compile-capture", "main", emptyList(), experiment = spec)
        store.plan(jobId, listOf(PlannedArm(arm, "abc")), listOf(Problem("s", "p", collection = "c")),
            Experiments.cases(1, 1, emptyList()), listOf("true" to 10L))
        store.finish(jobId, Status.DONE)

        val (scheduled, recent) = candidateRuns(store)
        assertTrue(scheduled.isEmpty() && recent.isEmpty(), "instrumented job should not appear in default picker")
    }

    @Test
    fun `cached scoreboard is evicted when a failed job is retried and becomes active again`() {
        val store = Store(testDir("ref-cache-retry").resolve("lab.db"))
        val p1 = Problem("s", "p1", collection = "c", format = "MINIZINC")
        store.references.put(listOf(p1.referenceKey to Reference("cp-sat", false, null, true, true, 500, 10_000)), "test")
        val jobId = store.create("retry-me", "main", emptyList(), experiment = ExperimentSpec("retry-me", listOf(mapOf("suite" to "s"))))
        store.plan(jobId, listOf(PlannedArm(shortArm, "abc")), listOf(p1), Experiments.cases(1, 1, emptyList()), listOf("true" to 10L))
        // Initially failed with an unsolved case.
        store.caseRecord(jobId, 0, """{"kind":"satisfy","maximize":false,"feasible":null,"proven":false,"budgetMs":10000}""")
        store.commandFinished(jobId, 0, 1)
        store.finish(jobId, Status.FAILED, "worker crashed")

        ReferenceCache(store).use { cache ->
            val params = io.ktor.http.parametersOf("job", jobId.toString())
            val beforeRetry = cache.scoreboard(params)
            assertEquals(0.0, beforeRetry.board?.total?.cells?.get("cp-sat")?.candidate)

            // Retry the job; it becomes QUEUED/active and then records a solved case.
            assertTrue(store.retry(jobId))
            store.caseRecord(jobId, 0, """{"kind":"satisfy","maximize":false,"feasible":true,"proven":true,"timeToBestMs":100,"budgetMs":10000}""")

            val duringRetry = cache.scoreboard(params)
            assertEquals(Status.QUEUED, duringRetry.job?.status)
            assertTrue((duringRetry.board?.total?.cells?.get("cp-sat")?.candidate ?: 0.0) > 0.5)
        }
    }

    @Test
    fun `cached scoreboard refreshes themes when another store instance updates problem features`() {
        val db = testDir("ref-cache-features").resolve("lab.db")
        val apiStore = Store(db)
        val coordinatorStore = Store(db)
        val p1 = Problem("miplib2017", "beavma", collection = "miplib2017", format = "MPS")
        coordinatorStore.references.put(listOf(p1.referenceKey to Reference("cp-sat", false, null, true, true, 500, 10_000)), "test")
        coordinatorStore.references.putFeatures(listOf(ProblemFeatures("miplib2017", "beavma", listOf("linear-real", "mip"), "arithmetic", "MIP")))
        val jobId = coordinatorStore.create("sweep", "main", emptyList(), experiment = ExperimentSpec("sweep", listOf(mapOf("suite" to "miplib2017"))))
        coordinatorStore.plan(jobId, listOf(PlannedArm(shortArm, "abc")), listOf(p1), Experiments.cases(1, 1, emptyList()), listOf("true" to 10L))
        coordinatorStore.caseRecord(jobId, 0, """{"kind":"satisfy","maximize":false,"feasible":true,"proven":true,"timeToBestMs":100,"budgetMs":10000}""")
        coordinatorStore.commandFinished(jobId, 0, 0)
        coordinatorStore.finish(jobId, Status.DONE, null)

        ReferenceCache(apiStore).use { cache ->
            val params = io.ktor.http.parametersOf("job" to listOf(jobId.toString()), "by" to listOf("theme"))
            val before = cache.scoreboard(params)
            assertEquals(listOf("linear-real", "mip"), before.board?.rows?.map { it.group }?.sorted())

            coordinatorStore.references.putFeatures(listOf(ProblemFeatures("miplib2017", "beavma", listOf("mip"), "arithmetic", "MIP")))

            val deadline = System.currentTimeMillis() + 5_000
            var groups = cache.scoreboard(params).board?.rows?.map { it.group }.orEmpty()
            while (groups != listOf("mip") && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
                groups = cache.scoreboard(params).board?.rows?.map { it.group }.orEmpty()
            }
            assertEquals(listOf("mip"), groups)
        }
    }

    @Test
    fun `scoreboard defaults to theme when problems have themes and falls back to format otherwise`() {
        val store = Store(testDir("ref-default-dim").resolve("lab.db"))
        val p1 = Problem("smt", "p1", collection = "smtlib-qf_lra", format = "SMTLIB")
        store.references.put(
            listOf(p1.referenceKey to Reference("z3", false, null, true, true, 50, 10_000,
                version = "Z3 version 5.5.0 - 64 bit|sha256=${"a".repeat(64)}|smt-reference-v4")),
            "test",
        )
        val jobId = store.create("sweep", "main", emptyList(), experiment = ExperimentSpec("sweep", listOf(mapOf("suite" to "smt"))))
        store.plan(jobId, listOf(PlannedArm(shortArm, "abc")), listOf(p1), Experiments.cases(1, 1, emptyList()), listOf("true" to 10L))
        store.caseRecord(
            jobId,
            0,
            """{"kind":"satisfy","maximize":false,"feasible":true,"proven":true,"timeToBestMs":10,"budgetMs":10000}""",
        )
        store.finish(jobId, Status.DONE)

        val withoutThemes = scoreboardView(store, io.ktor.http.parametersOf("job", jobId.toString()))
        assertEquals(Dimension.FORMAT, withoutThemes.by)

        store.references.putFeatures(listOf(ProblemFeatures("smtlib-qf_lra", "p1", listOf("linear-real"), "arithmetic", "QF_LRA")))
        val withThemes = scoreboardView(store, io.ktor.http.parametersOf("job", jobId.toString()))
        assertEquals(Dimension.THEME, withThemes.by)
        assertEquals(listOf("linear-real"), withThemes.board?.rows?.map { it.group })
    }

    @Test
    fun `the page shows budgets, verdicts, and quality-only markers in cells and problem details`() {
        val job = Job(
            7388, "klause-sweep@abc", "main", sha = "abc1234567890", status = Status.DONE,
            cancelRequested = false, setupDone = true, createdAt = 0, finishedAt = 1000,
            experiment = ExperimentSpec("klause-sweep"),
        )
        fun page(arm: Arm, references: Map<ProblemKey, List<Reference>>): String {
            val board = Scoreboard.board(mixedCases, arm, references, emptyMap(), Dimension.FORMAT)
            val problems = Scoreboard.problems(mixedCases, arm, references, emptyMap(), Dimension.FORMAT, "all", "cp-sat")
            val view = ScoreboardView(
                listOf(job), emptyList(), job, listOf("candidate"), "candidate", Dimension.FORMAT, emptyMap(),
                Scoring.COMPLETE, emptyMap(), board, "all" to "cp-sat", problems,
            )
            return referencesPage(emptyList(), ReferenceFilter(), emptyList(), 0, scoreboard = view).markup
        }
        val equal = mixedReferences.mapValues { (_, rows) -> rows.map { it.copy(budgetMs = 10_000) } }

        val mixed = page(shortArm, mixedReferences)
        val same = page(shortArm, equal)

        assertContains(mixed, "Klause vs references")
        assertContains(mixed, "10 s vs 10–60 s")
        assertContains(mixed, "Budgets differ</small>")
        assertContains(mixed, "reference had a longer budget")
        assertContains(mixed, "10* <small class=\"muted\">30.00s</small>")
        assertContains(mixed, "quality only (budgets differ: 10 s vs 60 s)")
        assertContains(same, "10 s vs 10 s</small>")
        assertFalse(same.contains("Budgets differ</small>"))
        assertContains(same, "<td class=\"muted\">timed</td>")
        assertContains(same, "lab a/b experiment")
    }

    @Test
    fun `reference page lists scheduled and recent Klause runs, excludes non-solver benches, and supports drill-down`() = testApplication {
        val config = Config(dataDir = testDir("ref-compare"), auth = Auth.Disabled)
        val store = Store(config.database)
        val p1 = Problem("mzn", "p1", collection = "minizinc-2024", format = "MINIZINC", category = "OPTIMIZATION")
        val p2 = Problem("mzn", "p2", collection = "minizinc-2024", format = "XCSP3", category = "OPTIMIZATION")

        // Reference rows for both problems.
        store.references.put(
            listOf(
                p1.referenceKey to ref("cp-sat", 10.0, 200, budgetMs = 10_000, proven = true),
                p2.referenceKey to ref("chuffed", 20.0, 400, budgetMs = 10_000, proven = false),
            ),
            "test",
        )

        // 1. Scheduled Klause run.
        val sweepSpec = ExperimentSpec("klause-sweep", listOf(mapOf("suite" to "mzn")), base = mapOf("timeout" to "10000"))
        store.schedules.create("klause-sweep", "main", sweepSpec, 3600)
        val scheduledJob = store.create("klause-sweep@1111111", "main", emptyList(), experiment = sweepSpec, origin = JobOrigin.Scheduled("klause-sweep"))
        store.plan(scheduledJob, listOf(PlannedArm(Arm("klause", mapOf("timeout" to "10000")), "1111111")), listOf(p1, p2),
            Experiments.cases(2, 1, emptyList()), listOf("true" to 10L, "true" to 10L))
        store.caseRecord(scheduledJob, 0, """{"solver":"klause","kind":"optimize","maximize":false,"feasible":true,"objective":12,"proven":false,"timeToBestMs":500,"budgetMs":10000}""")
        store.caseRecord(scheduledJob, 1, """{"solver":"klause","kind":"optimize","maximize":false,"feasible":true,"objective":18,"proven":true,"timeToBestMs":300,"budgetMs":10000}""")
        store.finish(scheduledJob, Status.DONE)

        // 2. Recent submitted Klause job (with two arms: baseline + candidate).
        val abSpec = ExperimentSpec("manual-ab", listOf(mapOf("suite" to "mzn")),
            configs = listOf(mapOf("label" to "baseline"), mapOf("label" to "tuned")))
        val submittedJob = store.create("manual-ab", "main", emptyList(), experiment = abSpec)
        store.plan(
            submittedJob,
            listOf(PlannedArm(Arm("baseline", mapOf("timeout" to "10000")), "2222222"), PlannedArm(Arm("tuned", mapOf("timeout" to "10000")), "3333333")),
            listOf(p1, p2),
            Experiments.cases(2, 2, emptyList()),
            List(4) { "true" to 10L },
        )
        for (c in store.plans.casePlan(submittedJob)) {
            val record = when (c.problem.problem to c.arm) {
                "p1" to "baseline" -> """{"solver":"klause","kind":"optimize","maximize":false,"feasible":true,"objective":15,"proven":false,"timeToBestMs":500,"budgetMs":10000}"""
                "p1" to "tuned" -> """{"solver":"klause","kind":"optimize","maximize":false,"feasible":true,"objective":10,"proven":true,"timeToBestMs":100,"budgetMs":10000}"""
                "p2" to "baseline" -> """{"solver":"klause","kind":"optimize","maximize":false,"feasible":true,"objective":25,"proven":false,"timeToBestMs":500,"budgetMs":10000}"""
                else -> """{"solver":"klause","kind":"optimize","maximize":false,"feasible":true,"objective":15,"proven":true,"timeToBestMs":100,"budgetMs":10000}"""
            }
            store.caseRecord(submittedJob, c.index, record)
        }
        store.finish(submittedJob, Status.DONE)

        // 3. Non-solver benchmark job (e.g., koblas) should be excluded from the Klause run picker.
        val nonSolverSpec = ExperimentSpec("koblas-bench", repository = "Eignex/koblas", bench = BenchSpec("bench.json"))
        val nonSolverJob = store.create("koblas-bench", "main", emptyList(), experiment = nonSolverSpec)
        val benchProblem = BenchRuns.problem(BenchCase("gemm/1024"))
        store.plan(nonSolverJob, listOf(PlannedArm(Arm("default", emptyMap()), "4444444")), listOf(benchProblem),
            Experiments.cases(1, 1, emptyList()), listOf("true" to 10L))
        store.finish(nonSolverJob, Status.DONE)

        // 4. Reference-only job should also be excluded from the Klause run picker.
        val refSpec = ExperimentSpec("ref-backfill", configs = listOf(mapOf("label" to "cp-sat", "backend" to REFERENCE_BACKEND)))
        val refJob = store.create("ref-backfill", "main", emptyList(), experiment = refSpec)
        store.plan(refJob, listOf(PlannedArm(Arm("cp-sat", mapOf("backend" to REFERENCE_BACKEND)), "5555555")), listOf(p1),
            Experiments.cases(1, 1, emptyList()), listOf("true" to 10L))
        store.finish(refJob, Status.DONE)

        application { api(config, store, host) }

        val landing = client.get("/references") { header(HttpHeaders.Accept, "text/html") }
        assertEquals(HttpStatusCode.OK, landing.status)
        val html = landing.bodyAsText()
        assertContains(html, "Klause vs references")
        assertContains(html, "optgroup label=\"Latest scheduled\"")
        assertContains(html, "optgroup label=\"Recent runs\"")
        assertContains(html, "#$scheduledJob klause-sweep@1111111")
        assertContains(html, "#$submittedJob manual-ab")
        assertFalse(html.contains("koblas-bench"), "non-solver benchmark should not appear in Klause run picker")
        assertFalse(html.contains("ref-backfill"), "reference-only job should not appear in Klause run picker")
        assertContains(html, "Best reference")
        assertContains(html, "cp-sat")
        assertContains(html, "chuffed")

        // Drill into Best reference on the submitted job's tuned arm.
        val drill = client.get("/references?job=$submittedJob&arm=tuned&by=format&group=all&against=best") {
            header(HttpHeaders.Accept, "text/html")
        }.bodyAsText()
        assertContains(drill, "id=\"comparison-details\"")
        assertContains(drill, "All compared problems vs Best reference")
        assertContains(drill, "minizinc-2024/p1")
        assertContains(drill, "minizinc-2024/p2")
        assertContains(drill, "cp-sat")
        assertContains(drill, "chuffed")
        // Tuned arm beat cp-sat on time (100ms vs 200ms) and beat chuffed on objective (15* vs 20).
        assertContains(drill, "100.0%") // vs chuffed (1.0 / 1.0)
    }
}
