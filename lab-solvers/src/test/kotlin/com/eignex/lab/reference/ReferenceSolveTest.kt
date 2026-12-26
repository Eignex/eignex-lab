package com.eignex.lab.reference

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReferenceSolveTest {
    @Test
    fun `each format should default to its first reference solver`() {
        val defaults = Format.entries.associateWith { ReferenceSolve.solverIdFor(it) }

        assertEquals(
            mapOf(
                Format.MINIZINC to "cp-sat", Format.XCSP3 to "cp-sat", Format.DIMACS to "clasp", Format.OPB to "clasp",
                Format.WCNF to "clasp", Format.SMTLIB to "z3", Format.MPS to "scip", Format.LP to "scip",
                Format.AMPL_NL to "scip",
            ),
            defaults,
        )
    }

    @Test
    fun `a named second reference should be accepted for its format`() {
        assertEquals("kissat", ReferenceSolve.solverIdFor(Format.DIMACS, "kissat"))
        assertEquals("bitwuzla", ReferenceSolve.solverIdFor(Format.SMTLIB, "bitwuzla"))
        assertEquals("opensmt", ReferenceSolve.solverIdFor(Format.SMTLIB, "opensmt"))
        assertEquals("yices2", ReferenceSolve.solverIdFor(Format.SMTLIB, "yices2"))
        assertEquals("uwrmaxsat", ReferenceSolve.solverIdFor(Format.WCNF, "uwrmaxsat"))
        assertEquals("uwrmaxsat", ReferenceSolve.solverIdFor(Format.OPB, "uwrmaxsat"))
        assertEquals("roundingsat", ReferenceSolve.solverIdFor(Format.OPB, "roundingsat"))
        assertEquals("scip", ReferenceSolve.solverIdFor(Format.OPB, "scip"))
        assertEquals("choco", ReferenceSolve.solverIdFor(Format.XCSP3, "choco"))
        assertEquals("shot", ReferenceSolve.solverIdFor(Format.AMPL_NL, "shot"))
        assertEquals("highs", ReferenceSolve.solverIdFor(Format.LP, "highs"))
    }

    @Test
    fun `unsupported XCSP solvers should be rejected before reference invocation`() {
        val instance = Instance("absent", Format.XCSP3, File("absent.xml"))
        val errors = listOf("ace", "unknown").map { solver ->
            assertFailsWith<IllegalArgumentException> {
                ReferenceSolve.run(instance, Budget(1), solver)
            }.message
        }

        assertEquals(
            listOf("ace", "unknown").map {
                "reference solver '$it' does not solve XCSP3; it is solved by cp-sat, choco"
            },
            errors,
        )
    }
}
