package com.eignex.lab.reference

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScipSourceReferenceTest {
    @Test
    fun `LP preserves native names and objective direction`() {
        val run = report(OPTIMUM + "left_column 2 (obj:1)\nright_column 0 (obj:1)\n")

        assertTrue(run.optimize)
        assertTrue(run.maximize)
        assertTrue(run.result.proven)
        assertEquals(2.0, run.result.objective)
        assertEquals("left_column 2.0\nright_column 0.0\n", run.result.assignment)
    }

    @Test
    fun `NL uses ordinals across variable types and ignores solver-generated coordinates`() {
        val header = ScipSourceReference.nlHeader("b3 2 1 0\n 3 1 1 0 0 # counts\n".toByteArray() + 0xff.toByte())
        assertEquals(ScipSourceReference.NlHeader(3, 1), header)
        val run = report(OPTIMUM + "b2 0 (obj:1)\ni0 2 (obj:1)\nx1 0 (obj:1)\nobjconstant 1 (obj:1)\n",
            nlVariables = header!!.variables)

        assertEquals("x0 2.0\nx1 0.0\nx2 0.0\n", run.result.assignment)
    }

    @Test
    fun `reader rejection is separate from failure and has no solve verdict`() {
        val run = report("error reading file </tmp/model.nl>\n", nlVariables = 2,
            stderr = "[reader_nl.cpp:2930] ERROR: unsupported construct: numberof expression")

        assertEquals("unsupported construct: numberof expression", run.result.stats["unsupported"])
        assertNull(run.result.stats["loadError"])
        assertNull(run.result.feasible)
        assertNull(run.result.assignment)
        assertFalse(run.result.proven)
    }

    @Test
    fun `unbounded retains its finite point and its original status`() {
        val run = report(
            """Sense : maximize
                |SCIP Status        : problem is solved [unbounded]
                |Primal Bound       : +1.00000000000000e+20 (3 solutions)
                |Dual Bound         : +1.00000000000000e+20
                |objective value: 1000000
                |x0 1000000 (obj:1)
            """.trimMargin(), nlVariables = 1,
        )

        assertEquals("unbounded", run.result.stats["optimizationStatus"])
        assertNull(run.result.stats["dualBound"])
        assertEquals(true, run.result.feasible)
        assertEquals(1_000_000.0, run.result.objective)
        assertFalse(run.result.proven)
    }

    private fun report(stdout: String, nlVariables: Int? = null, stderr: String = "") = ScipSourceReference.reported(
        DockerReference.Run(stdout, stderr, 0, 3, timedOut = false), "scip", optimize = true, nlVariables, emptyMap(),
    )

    private companion object {
        val OPTIMUM = """Sense : maximize
            |SCIP Status        : problem is solved [optimal solution found]
            |Primal Bound       : +2.00000000000000e+00
            |Dual Bound         : +2.00000000000000e+00
            |objective value: 2
            |
        """.trimMargin()
    }
}
