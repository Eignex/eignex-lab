package com.eignex.lab

import com.eignex.lab.web.pairedResults
import com.eignex.lab.domain.CaseOrigin
import com.eignex.lab.domain.CaseResult
import com.eignex.lab.domain.Problem
import com.eignex.lab.domain.RecordedHost
import com.eignex.lab.domain.Status
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PairedResultsTest {
    @Test
    fun `report shows both outcomes in arm order across rows and includes a case failure`() {
        val first = CaseOrigin(1, "attempt-first")
        val second = CaseOrigin(1, "attempt-second")
        val beta = RecordedHost.of("i-beta")
        val rows = pairedResults(listOf("before", "after"), listOf(
            result(0, "after", first, status = Status.FAILED),
            result(1, "before", first),
            result(2, "before", second, beta, repeat = 1),
            result(3, "after", second, beta, repeat = 1),
        ))

        assertTrue(rows.all { it.paired })
        assertEquals(listOf("local", beta.text), rows.map { it.host })
        assertEquals(listOf(0, 1), rows.map { it.repeat })
        assertEquals(7L, rows.first().seed)
        assertEquals("dimacs/php4", rows.first().workload)
        assertEquals("feasible best=12ms", rows.first().baseline)
        assertEquals("failed", rows.first().candidate)
    }

    @Test
    fun `the same host without a common accepted attempt does not form a pair`() {
        val first = CaseOrigin(1, "attempt-first")
        val baseline = result(0, "before", first)
        val candidate = result(1, "after", first.copy(attempt = "replacement"))
        for (row in listOf(listOf(baseline, candidate), listOf(baseline, candidate.copy(origin = null)), listOf(baseline))) {
            val reported = pairedResults(listOf("before", "after"), row).single()
            assertFalse(reported.paired)
            assertNull(reported.host)
        }
        assertEquals("missing", pairedResults(listOf("before", "after"), listOf(baseline)).single().candidate)
    }

    @Test
    fun `exact objective text survives and instrumented timing is marked on its own arm`() {
        val origin = CaseOrigin(1, "attempt-first")
        fun optimum(decimal: String) = Json.parseToJsonElement(
            """{"solver":"example","kind":"optimize","feasible":true,"proven":true,"objective":9007199254740992,"exactObjective":"$decimal","timeToBestMs":12}""",
        )
        val baseline = result(0, "before", origin).copy(record = optimum("9007199254740992"))
        val candidate = result(1, "after", origin).copy(record = optimum("9007199254740993"), instrumented = true)
        val row = pairedResults(listOf("before", "after"), listOf(baseline, candidate)).single()

        assertTrue(row.paired)
        assertEquals("optimum objective=9007199254740992 best=12ms", row.baseline)
        assertEquals("optimum objective=9007199254740993 instrumented", row.candidate)
    }

    @Test
    fun `a gap bound and the timing source are visible in each outcome`() {
        val origin = CaseOrigin(1, "attempt-first")
        val baseline = result(0, "before", origin).copy(record = Json.parseToJsonElement(
            """{"solver":"example","kind":"optimize","proven":true,"feasible":true,"objective":17,"optimalityBound":"16","stats":{"solveTime":"0.012"}}""",
        ))
        val candidate = result(1, "after", origin).copy(record = Json.parseToJsonElement(
            """{"solver":"example","kind":"optimize","proven":true,"feasible":true,"objective":16,"elapsedMs":22}""",
        ))
        val row = pairedResults(listOf("before", "after"), listOf(baseline, candidate)).single()

        assertEquals("gap-bounded objective=17.0 bound=16 solve=12ms", row.baseline)
        assertEquals("optimum objective=16.0 elapsed=22ms", row.candidate)
    }

    @Test
    fun `mapped bounds name their units and refuted bounds are omitted`() {
        val origin = CaseOrigin(1, "attempt-first")
        val point = """"solver":"example","kind":"optimize","proven":true,"feasible":true,"objective":4,"optimalityBound":"8",
            "objectiveMapping":{"scale":"2","offset":"1"},"elapsedMs":22,"timeToBestMs":8"""
        val baseline = result(0, "before", origin).copy(record = Json.parseToJsonElement("{$point}"))
        val candidate = result(1, "after", origin).copy(record = Json.parseToJsonElement(
            """{$point,"labOptimumClaim":{"state":"contradicted","reason":"checked counterexample"}}""",
        ))
        val row = pairedResults(listOf("before", "after"), listOf(baseline, candidate), setOf("before")).single()

        assertEquals("gap-bounded native-objective=4.0 source-bound=8 elapsed=22ms", row.baseline)
        assertEquals("feasible native-objective=4.0 optimality claim contradicted best=8ms", row.candidate)
    }

    private fun result(index: Int, arm: String, origin: CaseOrigin, host: RecordedHost = RecordedHost.Local,
                       repeat: Int = 0, status: Status = Status.DONE) =
        CaseResult(index, status, Problem("dimacs", "php4"), arm, 7,
            record = if (status == Status.DONE) Json.parseToJsonElement("""{"solver":"example","feasible":true,"timeToBestMs":12}""") else null,
            repeat = repeat, host = host, origin = origin)
}
