package com.eignex.lab.reference

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Z3ReferenceTest {
    private val cmd = listOf("z3", "-T:10", "problem.smt2")

    @Test
    fun `sat should be a proven feasible witness with no objective`() {
        val r = Z3Reference.parse("sat\n", elapsedMs = 121, cmd = cmd)
        assertEquals(true, r.feasible)
        assertTrue(r.proven)
        assertNull(r.objective)
    }

    @Test
    fun `unsat should be a proof of infeasibility`() {
        val r = Z3Reference.parse("unsat\n", elapsedMs = 50, cmd = cmd)
        assertEquals(false, r.feasible)
        assertTrue(r.proven)
    }

    @Test
    fun `unknown should be undecided`() {
        val r = Z3Reference.parse("unknown\n", elapsedMs = 10_000, cmd = cmd)
        assertNull(r.feasible)
        assertFalse(r.proven)
    }

    @Test
    fun `the last verdict line should win over surrounding noise`() {
        val r = Z3Reference.parse("; a comment\nsat\n", elapsedMs = 7, cmd = cmd)
        assertEquals(true, r.feasible)
        assertTrue(r.proven)
    }

    @Test
    fun `a missing verdict line should be undecided`() {
        val r = Z3Reference.parse("(error \"boom\")\n", elapsedMs = 3, cmd = cmd)
        assertNull(r.feasible)
        assertFalse(r.proven)
    }

    @Test
    fun `a parse error followed by sat should not earn proof credit`() {
        val r = Z3Reference.parse("(error \"unsupported assertion\")\nsat\n", 7, cmd)

        assertNull(r.feasible)
        assertFalse(r.proven)
        assertEquals("error", r.stats["referenceStatus"])
    }

    @Test
    fun `failed exits should retain stderr and not earn proof credit`() {
        val r = Z3Reference.parse("sat\n", 7, cmd, stderr = "out of memory", exitCode = 1)

        assertNull(r.feasible)
        assertEquals("out of memory", r.stats["referenceStderr"])
        assertEquals("1", r.stats["referenceExitCode"])
    }

    @Test
    fun `watchdog termination should retain its outcome`() {
        val r = Z3Reference.parse("", 30_000, cmd, exitCode = 137, killed = true)

        assertNull(r.feasible)
        assertEquals("timeout", r.stats["referenceStatus"])
        assertEquals("true", r.stats["referenceWatchdogKilled"])
    }

    @Test
    fun `incomplete resources should not establish either reference verdict`() {
        for (answer in listOf("sat", "unsat")) {
            val result = Z3Reference.parse("$answer\n", 7, cmd, resourcesQualified = false)

            assertNull(result.feasible)
            assertFalse(result.proven)
            assertEquals("resource-rejected", result.stats["referenceStatus"])
            assertEquals("$answer\n", result.rawOutput)
        }
    }

    @Test
    fun `stderr beside a reference verdict should leave it undecided`() {
        for (answer in listOf("sat", "unsat")) {
            val result = Z3Reference.parse("$answer\n", 7, cmd, stderr = "diagnostic")

            assertNull(result.feasible)
            assertFalse(result.proven)
            assertEquals("error", result.stats["referenceStatus"])
        }
    }

    @Test
    fun `native timeout should be distinct from an unknown verdict`() {
        val r = Z3Reference.parse("timeout\n", 10_000, cmd)

        assertNull(r.feasible)
        assertEquals("timeout", r.stats["referenceStatus"])
    }

    @Test
    fun `algebraic model bytes should survive reference parsing`() {
        val model = "(\n  (define-fun x () Real (root-obj (+ (^ x 2) (- 2)) 2))\n)"
        val stdout = "sat\n$model\n"

        val r = Z3Reference.parse(stdout, 7, cmd)

        assertEquals(stdout, r.rawOutput)
        assertEquals(model, Witness.final(Format.SMTLIB, r.rawOutput))
    }

    @Test
    fun `script scanner counts top-level check-sat and check-sat-assuming ignoring comments and literals`() {
        val script = """
            ; (check-sat) in comment
            (set-logic QF_LIA)
            (set-info :description "(check-sat) ""quoted"" (check-sat-assuming (a))")
            (declare-fun |check-sat| () Bool)
            (declare-fun x () Int)
            (assert (> x 0))
            (check-sat)
            (push 1)
            (assert (< x 0))
            (check-sat-assuming (|check-sat|))
            (pop 1)
            (check-sat)
            (exit)
        """.trimIndent()

        assertEquals(3, SmtLibScript.countCheckSats(script))
    }

    @Test
    fun `incremental complete transcript records all per-query responses and solved counts`() {
        val r = Z3Reference.parse("sat\nunsat\nsat\n", elapsedMs = 450, cmd = cmd, expectedQueries = 3)

        assertEquals(true, r.feasible)
        assertTrue(r.proven)
        assertEquals("complete", r.stats["referenceStatus"])
        assertEquals("true", r.stats["smtIncremental"])
        assertEquals("sus", r.stats["smtIncrementalResponses"])
        assertEquals("3", r.stats["smtIncrementalTotalQueries"])
        assertEquals("3", r.stats["smtIncrementalSolvedQueries"])
        assertEquals("2", r.stats["smtIncrementalSatQueries"])
        assertEquals("1", r.stats["smtIncrementalUnsatQueries"])
        assertEquals("0", r.stats["smtIncrementalUnknownQueries"])
    }

    @Test
    fun `incremental timeout retains valid prefix transcript and marks incomplete`() {
        val r = Z3Reference.parse("sat\nunsat\nunknown\n", elapsedMs = 10_000, cmd = cmd, exitCode = 137, killed = true, expectedQueries = 5)

        assertEquals(true, r.feasible)
        assertFalse(r.proven)
        assertEquals("timeout", r.stats["referenceStatus"])
        assertEquals("su?", r.stats["smtIncrementalResponses"])
        assertEquals("2", r.stats["smtIncrementalSolvedQueries"])
        assertEquals("5", r.stats["smtIncrementalTotalQueries"])
        assertNull(r.stats["referenceError"])
    }

    @Test
    fun `incremental timeout with zero answered queries stays undecided with empty transcript`() {
        val r = Z3Reference.parse("", elapsedMs = 10_000, cmd = cmd, stderr = "cvc5 interrupted by timeout.", exitCode = 1, expectedQueries = 4)

        assertNull(r.feasible)
        assertFalse(r.proven)
        assertEquals("timeout", r.stats["referenceStatus"])
        assertEquals("", r.stats["smtIncrementalResponses"])
        assertEquals("0", r.stats["smtIncrementalSolvedQueries"])
        assertEquals("4", r.stats["smtIncrementalTotalQueries"])
        assertNull(r.stats["referenceError"])
    }

    @Test
    fun `incremental error invalidates transcript and skips nested model symbols`() {
        val err = Z3Reference.parse("sat\n(error \"unsupported\")\nunsat\n", elapsedMs = 100, cmd = cmd, expectedQueries = 2)
        assertNull(err.feasible)
        assertFalse(err.proven)
        assertEquals("error", err.stats["referenceStatus"])
        assertEquals("solver output or exit did not establish a valid incremental transcript", err.stats["referenceError"])

        val withModel = Z3Reference.parse("sat\n(\n  (define-fun sat () Bool true)\n  (define-fun unsat () Bool false)\n)\nunsat\n",
            elapsedMs = 200, cmd = cmd, expectedQueries = 2)
        assertEquals("su", withModel.stats["smtIncrementalResponses"])
        assertEquals("2", withModel.stats["smtIncrementalSolvedQueries"])
        assertTrue(withModel.proven)
    }

    @Test
    fun `incremental watchdog timeout qualifies prefix receipt while rejecting exceeded memory or bad cleanup`() {
        val work = java.nio.file.Files.createTempDirectory("z3-inc-prefix").toFile()
        try {
            val script = java.io.File(work, "slow-inc.sh").apply {
                writeText("#!/bin/sh\necho sat\necho unsat\nexec sleep 10\n")
                setExecutable(true)
            }
            val run = com.eignex.lab.checker.BoundedToolProcess.run(
                listOf(script.absolutePath), work, com.eignex.lab.checker.ToolLimits(cpuSeconds = 2, timeoutMs = 300),
            )
            val receipt = requireNotNull(run.resources)
            assertTrue(run.timedOut)
            assertFalse(receipt.qualified(), "completed-run qualified() must still reject timed-out runs")
            assertTrue(receipt.qualifiedPrefix(), "qualifiedPrefix() must permit watchdog timeout with clean envelope")
            assertFalse(receipt.copy(cleanupComplete = false).qualifiedPrefix())
            assertFalse(receipt.copy(memory = receipt.memory.copy(exceeded = true)).qualifiedPrefix())

            val parsed = Z3Reference.parse(
                run.stdout, run.elapsedMs, receipt.command, run.stderr, run.exit ?: 137, run.timedOut,
                resourcesQualified = receipt.qualifiedPrefix(), expectedQueries = 4,
            )
            assertEquals("timeout", parsed.stats["referenceStatus"])
            assertEquals("su", parsed.stats["smtIncrementalResponses"])
            assertEquals("2", parsed.stats["smtIncrementalSolvedQueries"])
            assertNull(parsed.stats["referenceError"])
        } finally {
            work.deleteRecursively()
        }
    }
}
