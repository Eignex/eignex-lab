package com.eignex.lab

import com.eignex.lab.analysis.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.web.*

import kotlinx.serialization.json.Json
import kotlin.test.*

class IncrementalSmtTest {
    private val z3Version = "Z3 version 5.5.0 - 64 bit|sha256=${"a".repeat(64)}|memoryMb=2048|sat.threads=1|smt-incremental-v1"
    private val cvc5Version = "cvc5 version 1.2.1|sha256=${"b".repeat(64)}|--lang=smt2,--incremental|cvc5-incremental-v1"
    private val sourceHash = "c".repeat(64)

    private fun smtRecord(
        solver: String,
        responses: String,
        totalQueries: Int,
        solveSec: Double = 1.0,
        budgetMs: Long = 10_000L,
        status: String = "complete",
        version: String? = null,
    ) = Json.parseToJsonElement(
        buildString {
            append("""{"solver":"$solver","kind":"satisfy","maximize":false,"feasible":${responses.any { it == 's' || it == 'u' }},""")
            append(""""proven":${responses.length == totalQueries && '?' !in responses},"budgetMs":$budgetMs,"elapsedMs":${(solveSec * 1000).toLong()},""")
            append(""""command":"run","sourceHashes":{"model":"$sourceHash"},"stats":{""")
            append(""""solveTime":"$solveSec","referenceStatus":"$status","smtIncremental":"true",""")
            append(""""smtIncrementalResponses":"$responses","smtIncrementalTotalQueries":"$totalQueries"""")
            if (version != null) append(""","referenceVersion":"$version"""")
            append("}}")
        },
    )

    @Test
    fun `transcript parses compact, delimited, and json forms and detects per-query disagreements`() {
        assertEquals("su?s", IncrementalTranscript.parseResponses("su?s"))
        assertEquals("su?s", IncrementalTranscript.parseResponses("sat, unsat, unknown, sat"))
        assertEquals("su?s", IncrementalTranscript.parseResponses("""["sat","unsat","unknown","sat"]"""))
        assertNull(IncrementalTranscript.parseResponses("sat,invalid"))

        val a = IncrementalTranscript("su?su", totalQueries = 5)
        val b = IncrementalTranscript("s?ssu", totalQueries = 5)
        assertEquals(emptyList(), a.disagreements(b))
        assertEquals(emptyList(), a.disagreements(IncrementalTranscript("su?su", 5)))
        val c = IncrementalTranscript("ss?uu", totalQueries = 5)
        assertEquals(
            listOf(QueryDisagreement(2, "unsat", "sat"), QueryDisagreement(4, "sat", "unsat")),
            a.disagreements(c),
        )
        assertEquals("s????", a.maskDisputed(setOf(1, 3, 4)).responses)
    }

    @Test
    fun `incremental reference rows persist, merge by solved queries, filter, and detect per-query conflicts`() {
        val store = Store(testDir("inc-ref").resolve("lab.db"))
        val key = ProblemKey("smtlib-inc-qf_lia", "bench/multi")

        val z3Partial = requireNotNull(References.of(smtRecord("z3", "su", totalQueries = 4, solveSec = 10.0, status = "timeout", version = z3Version)))
        val z3Complete = requireNotNull(References.of(smtRecord("z3", "susu", totalQueries = 4, solveSec = 2.0, status = "complete", version = z3Version)))
        val z3Weaker = requireNotNull(References.of(smtRecord("z3", "s", totalQueries = 4, solveSec = 10.0, status = "timeout", version = z3Version)))

        assertEquals(IncrementalTranscript("su", 4), z3Partial.transcript)
        assertEquals(true, z3Partial.feasible)
        assertFalse(z3Partial.proven)
        assertEquals(10_000L, z3Partial.elapsedMs)

        assertEquals(1, store.references.put(listOf(key to z3Partial), "lab:1"))
        // Stronger complete transcript replaces partial.
        assertEquals(1, store.references.put(listOf(key to z3Complete), "lab:2"))
        // Weaker rerun does not overwrite stronger transcript.
        assertEquals(0, store.references.put(listOf(key to z3Weaker), "lab:3"))

        val stored = store.references.rows(key.collection, key.problem).single()
        assertEquals(IncrementalTranscript("susu", 4), stored.transcript)
        assertTrue(stored.proven)

        // Filter by INCREMENTAL returns incremental rows; SATISFIED does not.
        val (incFound, incTotal) = store.references.search(ReferenceFilter(verdict = ReferenceVerdict.INCREMENTAL), limit = 10)
        assertEquals(1, incTotal)
        assertEquals(key, incFound.single().first)
        val (_, satTotal) = store.references.search(ReferenceFilter(verdict = ReferenceVerdict.SATISFIED), limit = 10)
        assertEquals(0, satTotal)

        // Conflicting cvc5 transcript on query #3 surfaces in conflicts and is masked by trusted().
        val cvc5Conflict = requireNotNull(References.of(smtRecord("cvc5", "suuu", totalQueries = 4, solveSec = 1.5, status = "complete", version = cvc5Version)))
        store.references.put(listOf(key to cvc5Conflict), "lab:4")

        val conflicts = store.references.conflicts()
        assertEquals(1, conflicts.size)
        assertContains(conflicts.single().reason, "query #3")
        assertContains(conflicts.single().reason, "cvc5")
        assertContains(conflicts.single().reason, "z3")

        val trusted = References.trusted(store.references.rows(key.collection, key.problem))
        assertEquals(setOf("su?u"), trusted.map { it.transcript!!.responses }.toSet())
        assertTrue(trusted.all { !it.proven && it.transcript!!.solvedQueries == 3 })
    }

    @Test
    fun `compare, references compare, scoreboard, scoringCases, and web views score incremental queries`() {
        val store = Store(testDir("inc-score").resolve("lab.db"))
        val problem = Problem("smtlib-inc-qf_lia", "bench/multi", collection = "smtlib-inc-qf_lia", format = "SMTLIB")
        val key = problem.referenceKey

        val z3Row = requireNotNull(References.of(smtRecord("z3", "susu", totalQueries = 4, solveSec = 2.0, status = "complete", version = z3Version)))
        store.references.put(listOf(key to z3Row), "lab:10")

        // Plan a two-arm job and persist records through SQLite so SCORING_STATS projection is exercised too.
        val jobId = store.create("inc-ab", "main", emptyList(), experiment = ExperimentSpec("inc-ab", listOf(mapOf("suite" to "smtlib-inc-qf_lia"))))
        val arms = listOf(PlannedArm(Arm("fast", emptyMap()), "sha1"), PlannedArm(Arm("buggy", emptyMap()), "sha2"))
        val plan = Experiments.cases(1, 2, emptyList())
        store.plan(jobId, arms, listOf(problem), plan, listOf("true" to 10L, "true" to 10L))
        store.caseRecord(jobId, 0, smtRecord("klause", "susu", totalQueries = 4, solveSec = 1.0, status = "complete").toString())
        store.caseRecord(jobId, 1, smtRecord("klause", "ss", totalQueries = 4, solveSec = 10.0, status = "timeout").toString())

        val cases = store.plans.scoringCases(jobId)
        assertEquals(2, cases.size)
        assertEquals("susu", Outcome.of(cases[0].record)!!.transcript!!.responses)
        assertEquals("ss", Outcome.of(cases[1].record)!!.transcript!!.responses)

        // Arm-vs-arm comparison: fast (4/4) beats buggy (2/4), and query #2 disagreement is flagged.
        val armComp = Compare.compare(listOf("fast", "buggy"), cases)
        assertEquals(1.0, armComp.arms[0].score, 1e-6)
        assertEquals(0.0, armComp.arms[1].score, 1e-6)
        assertEquals(1, armComp.disagreements.size)
        assertContains(armComp.disagreements.single().reason, "query #2")

        // Reference comparison: fast agrees with Z3; buggy disagrees on query #2.
        val refComp = References.compare(listOf("fast", "buggy"), cases, mapOf(key to z3Row))
        assertEquals(1, refComp.disagreements.size)
        assertContains(refComp.disagreements.single().reason, "query #2")
        assertContains(refComp.disagreements.single().reason, "buggy")

        // Scoreboard: fast beats Z3 on speed (1s vs 2s on 4/4 queries); buggy loses on solved queries (2/4 vs 4/4).
        val allRefs = mapOf(key to listOf(z3Row))
        val fastBoard = Scoreboard.board(cases.filter { it.arm == "fast" }, arms[0].arm, allRefs, emptyMap(), Dimension.FORMAT)
        val fastCell = fastBoard.total.cells.getValue("z3")
        assertTrue(fastCell.candidate > fastCell.reference, "faster complete incremental solve should win time tie-break")
        assertEquals(4, fastCell.candidateQueries)
        assertEquals(4, fastCell.referenceQueries)
        assertEquals(4, fastCell.totalQueries)

        val buggyProblems = Scoreboard.problems(cases.filter { it.arm == "buggy" }, arms[1].arm, allRefs, emptyMap(), Dimension.FORMAT, "all", "z3")
        val bp = buggyProblems.single()
        assertEquals(0.0, bp.candidate, 1e-6)
        assertEquals(1.0, bp.reference, 1e-6)
        assertEquals(2, bp.candidateVerdict!!.solvedQueries)
        assertEquals(4, bp.candidateVerdict.totalQueries)
        assertEquals(4, bp.referenceVerdict!!.solvedQueries)

        // Web pages render incremental verdicts cleanly.
        val probHtml = problemPage(ProblemReport(key.collection, key.problem, listOf(z3Row), emptyList()), "https://example.invalid").markup
        assertContains(probHtml, "4/4 queries")
        val expHtml = experimentSection("https://example.invalid", jobId, arms, cases).markup
        assertContains(expHtml, "4/4 queries")
        assertContains(expHtml, "2/4 queries")
    }

    @Test
    fun `rejected labCheck preserves claimedSolution and invalid witness counts without reportedFeasible`() {
        val problem = Problem("smtlib-qf_lia", "p1", collection = "smtlib-qf_lia", format = "SMTLIB")
        val rejected = Json.parseToJsonElement(
            """{"solver":"klause","kind":"satisfy","maximize":false,"feasible":true,"proven":true,"budgetMs":10000,"elapsedMs":50,"labCheck":{"policy":"lab-smtlib-dolmen-0.10-v1","state":"invalid","reason":"E:bad-model","checker":"dolmen"}}""",
        )
        val outcome = requireNotNull(Outcome.of(rejected))
        assertNull(outcome.feasible)
        assertTrue(outcome.claimedSolution)
        assertEquals(WitnessCheck.INVALID, outcome.witness)

        val comp = Compare.compare(listOf("cand"), listOf(CaseResult(index = 0, status = Status.DONE, arm = "cand", problem = problem, record = rejected)))
        assertEquals(mapOf(WitnessCheck.INVALID to 1), comp.arms.single().witnesses)
    }
}
