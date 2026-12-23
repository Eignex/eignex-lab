package com.eignex.lab.checker

import com.eignex.lab.testDir
import com.eignex.lab.testFile
import com.eignex.lab.domain.*

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Dolmen checks supplied SMT-LIB models; unsupported models never fall back to a solver. */
class SmtCheckerTest {
    private val corpus = testDir("corpus").toFile()
    private val work = testDir("checks").toFile()
    private val required = System.getenv("LAB_REQUIRE_CHECKERS") == "1"

    private fun <T> tool(get: () -> T): T {
        val got = runCatching(get)
        if (required) return got.getOrThrow()
        assumeTrue(got.isSuccess, "not available here: ${got.exceptionOrNull()?.message}")
        return got.getOrThrow()
    }

    private fun file(path: String, text: String) = File(corpus, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun record(witness: String, objective: String?, hashes: Map<String, File>, maximize: Boolean = false,
                       extra: Map<String, String> = emptyMap()): JsonObject = buildJsonObject {
        put("solver", "klause")
        put("kind", if (objective == null) "satisfy" else "optimize")
        put("maximize", maximize)
        put("feasible", true)
        objective?.let { put("objective", it.toDouble()); put("exactObjective", it) }
        put("finalWitness", witness)
        put("sourceHashes", buildJsonObject { hashes.forEach { (k, f) -> put(k, sha256(f)) } })
        put("stats", buildJsonObject { extra.forEach { (k, v) -> put(k, v) } })
    }

    // SMT-LIB

    private val smt = Problem("smt-test", "QF_LIA/p", collection = "smt-test", format = "SMTLIB")
    private val source = "(set-logic QF_LIA)\n(declare-fun x () Int)\n(declare-fun y () Int)\n(assert (> (+ x y) 4))\n(assert (< x 3))\n(check-sat)\n(exit)\n"

    private fun smtChecker(dolmen: () -> File, timeoutMs: Long = SmtChecker.TIMEOUT_MS) =
        SourceChecker(listOf(SmtChecker(dolmen, timeoutMs)), SourceLocator(corpus, hash = ::sha256), work)

    private fun model(x: Int, y: Int) = "(\n(define-fun x () Int $x)\n(define-fun y () Int $y)\n)"

    @Test
    fun `Dolmen accepts a satisfying model and rejects a bad one`() {
        val dolmen = Dolmen(testDir("checkers").toFile())
        tool { dolmen.binary() }
        val problem = file("smt-test/QF_LIA/p.smt2", source)
        val valid = smtChecker(dolmen::binary).check(smt, record(model(1, 4), null, mapOf("model" to problem)))!!
        assertEquals(LabCheck.VALID, valid.state, valid.reason)
        assertEquals(Policies.SMTLIB, valid.policy)
        assertEquals(Dolmen.LINUX_SHA256.takeIf { System.getProperty("os.name") == "Linux" } ?: Dolmen.MAC_SHA256, valid.checkerSha256)
        val invalid = smtChecker(dolmen::binary).check(smt, record(model(3, 4), null, mapOf("model" to problem)))!!
        assertEquals(LabCheck.INVALID, invalid.state, invalid.reason)
    }

    @Test
    fun `Dolmen's exit decides, an optimisation claim is unsupported, and a hang is not-run`() {
        val problem = file("smt-test/QF_LIA/p.smt2", source)
        fun fake(script: String) = testFile("dolmen", "").toFile().apply { writeText("#!/bin/sh\n$script\n"); setExecutable(true) }
        fun check(script: String, timeoutMs: Long = SmtChecker.TIMEOUT_MS) =
            smtChecker({ fake(script) }, timeoutMs).check(smt, record(model(1, 4), null, mapOf("model" to problem)))!!

        assertEquals(LabCheck.VALID, check("cat > /dev/null; exit 0").state)
        assertEquals(LabCheck.INVALID, check("echo E:bad-model >&2; exit 6").state)
        assertEquals(LabCheck.UNKNOWN, check("echo E:limit >&2; exit 6").state)
        assertEquals(LabCheck.NOT_RUN, check("sleep 5", timeoutMs = 300).state)
        val optimisation = smtChecker({ fake("exit 0") }).check(smt, record(model(1, 4), "5", mapOf("model" to problem)))!!
        assertEquals(LabCheck.UNSUPPORTED, optimisation.state)
        assertContains(optimisation.reason, "UNSAT claims are compared with stored reference verdicts")
        assertEquals(null, Dolmen(work, os = "Windows 11", arch = "amd64").artifact)
    }

    @Test
    fun `incremental SMT-LIB cases are marked unsupported for Dolmen both without and with a witness`() {
        val incSource = "(set-logic QF_LIA)\n(declare-fun x () Int)\n(assert (> x 0))\n(check-sat)\n(assert (< x 0))\n(check-sat)\n(exit)\n"
        val problemFile = file("smt-test/QF_LIA/inc.smt2", incSource)
        val incProblem = Problem("smt-test", "QF_LIA/inc", collection = "smt-test", format = "SMTLIB")
        val failDolmen = testFile("dolmen-unused", "").toFile().apply {
            writeText("#!/bin/sh\necho should-not-run >&2; exit 99\n")
            setExecutable(true)
        }
        val checker = smtChecker({ failDolmen })

        // Normal incremental record: no finalWitness, incremental stats present -> UNSUPPORTED (not NOT_RUN).
        val noWitnessRecord = buildJsonObject {
            put("solver", "klause")
            put("kind", "satisfy")
            put("maximize", false)
            put("feasible", true)
            put("sourceHashes", buildJsonObject { put("model", sha256(problemFile)) })
            put("stats", buildJsonObject {
                put("smtIncremental", "true")
                put("smtIncrementalResponses", "su")
                put("smtIncrementalTotalQueries", "2")
            })
        }
        val withoutWitness = checker.check(incProblem, noWitnessRecord)!!
        assertEquals(LabCheck.UNSUPPORTED, withoutWitness.state)
        assertContains(withoutWitness.reason, "verdict-compared")

        // Multi-query source file even if a witness was attached without incremental stats -> still UNSUPPORTED without running Dolmen.
        val withWitness = checker.check(incProblem, record(model(1, 4), null, mapOf("model" to problemFile)))!!
        assertEquals(LabCheck.UNSUPPORTED, withWitness.state)
        assertContains(withWitness.reason, "verdict-compared")
    }
}
