package com.eignex.lab.reference

import kotlin.test.Test
import kotlin.test.assertEquals

class ScipReferenceTest {
    @Test
    fun `an optimum summary and displayed solution should give its claim`() {
        val out = "SCIP Status        : problem is solved [optimal solution found]\n" +
            "Primal Bound       : +9.24000000000000e+02 (3 solutions)\n" +
            "Dual Bound         : +9.24000000000000e+02\nGap                : 0.00 %\n" +
            "objective value:                                  924\n" +
            "x243                                                1 \t(obj:9)\n" +
            "x282                                          1.5e-07 \t(obj:10)\n\nSCIP> quit\n"

        val claim = ScipReference.parseClaim(out)

        assertEquals(
            MpsReference.Claim(MpsReference.Status.OPTIMAL, 924.0, 924.0, 0.0, mapOf("x243" to 1.0, "x282" to 1.5e-7)),
            claim,
        )
    }

    @Test
    fun `infeasibility time limit and missing incumbent should each read as such`() {
        val infeasible = ScipReference.parseClaim("SCIP Status        : problem is solved [infeasible]\n")
        val limited = ScipReference.parseClaim(
            "SCIP Status        : solving was interrupted [time limit reached]\n" +
                "Primal Bound       : +1.00000000000000e+20\nDual Bound         : +4.00000000000000e+00\n" +
                "Gap                : infinite\nno solution available\n",
        )

        assertEquals(MpsReference.Claim(MpsReference.Status.INFEASIBLE, null, null, null, null), infeasible)
        assertEquals(MpsReference.Claim(MpsReference.Status.LIMIT, null, 4.0, null, null), limited)
    }

    @Test
    fun `native scip binary solves MPS on stdin and records pinned solver identity`() {
        val dir = com.eignex.lab.testDir("scip-native").toFile()
        val fake = java.io.File(dir, "scip").apply {
            writeText(
                """#!/bin/sh
                |if [ "${'$'}1" = "--version" ]; then
                |  printf 'SCIP version 10.1.0 [precision: 8 byte]\nCopyright\n'
                |  exit 0
                |fi
                |cat > /dev/null
                |printf 'SCIP Status        : problem is solved [optimal solution found]\n'
                |printf 'Primal Bound       : +5.00000000000000e+00 (1 solutions)\n'
                |printf 'Dual Bound         : +5.00000000000000e+00\nGap                : 0.00 %%\n'
                |printf 'objective value: 5\nx1 1 (obj:5)\n'
                |""".trimMargin(),
            )
            setExecutable(true)
        }
        val mps = java.io.File(dir, "m.mps").apply { writeText("NAME m\nROWS\n N obj\nENDATA\n") }
        val result = ScipReference.run(Instance("m", Format.MPS, mps), Budget(5_000), binary = fake.path)

        assertEquals(true, result.feasible)
        assertEquals(true, result.proven)
        assertEquals(5.0, result.objective)
        assertEquals("SCIP version 10.1.0 [precision: 8 byte]", result.stats["referenceSolverVersion"])
        kotlin.test.assertTrue(result.stats["referenceVersion"].orEmpty().startsWith("SCIP version 10.1.0 [precision: 8 byte]|sha256="))
        kotlin.test.assertTrue(result.stats["referenceVersion"].orEmpty().endsWith("|${ScipReference.OPTIONS}|${MpsReference.VERSION}"))
    }

    @Test
    fun `runOpb drops SCIP infeasibility proofs and rejects false SAT solutions in BigInteger`() {
        val dir = com.eignex.lab.testDir("scip-opb-checks").toFile()
        val fakeFalseSat = java.io.File(dir, "scip-false-sat").apply {
            writeText(
                """#!/bin/sh
                |if [ "${'$'}1" = "--version" ]; then echo "SCIP version 10.1.0"; exit 0; fi
                |printf 'SCIP Status        : problem is solved [optimal solution found]\n'
                |printf 'Primal Bound       : +0.00000000000000e+00 (1 solutions)\n'
                |printf 'Dual Bound         : +0.00000000000000e+00\nGap                : 0.00 %%\n'
                |printf 'objective value: 0\nx1 1 (obj:0)\nx2 0.999999999 (obj:0)\n'
                |""".trimMargin(),
            )
            setExecutable(true)
        }
        val fakeUnsat = java.io.File(dir, "scip-unsat").apply {
            writeText(
                """#!/bin/sh
                |if [ "${'$'}1" = "--version" ]; then echo "SCIP version 10.1.0"; exit 0; fi
                |printf 'SCIP Status        : problem is solved [infeasible]\n'
                |printf 'no solution available\n'
                |""".trimMargin(),
            )
            setExecutable(true)
        }
        val opb = java.io.File(dir, "bigint.opb").apply {
            writeText("* #variable= 2 #constraint= 1 intsize= 31\n+1073741824 x1 -1073741824 x2 = 1 ;\n")
        }

        val rejected = ScipReference.runOpb(Instance("bigint", Format.OPB, opb), Budget(5_000), binary = fakeFalseSat.path)
        assertEquals(null, rejected.feasible)
        assertEquals(false, rejected.proven)
        assertEquals(null, rejected.objective)
        assertEquals(null, rejected.exactObjective)
        assertEquals(null, rejected.stats["dualBound"])
        assertEquals("invalid", rejected.stats["validation"])
        assertEquals("opb-bigint", rejected.stats["validationMethod"])

        val droppedUnsat = ScipReference.runOpb(Instance("bigint", Format.OPB, opb), Budget(5_000), binary = fakeUnsat.path)
        assertEquals(null, droppedUnsat.feasible)
        assertEquals(false, droppedUnsat.proven)
        assertEquals(null, droppedUnsat.objective)
        assertEquals(null, droppedUnsat.stats["dualBound"])
        assertEquals(null, droppedUnsat.stats["validation"])
        kotlin.test.assertTrue(droppedUnsat.stats["proof"].orEmpty().contains("dropped"))
    }
}
