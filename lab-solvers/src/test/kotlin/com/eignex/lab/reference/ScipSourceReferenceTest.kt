package com.eignex.lab.reference

import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    fun `LP drops reader-generated variables and preserves a declared column with a reserved name`() {
        val auxiliaries = "[nonlinear] <quadobj>: 0.5*(<x>)^2-<quadobjvar> <= 0;\n" +
            "[indicator] <row>: <b> = 1 -> <indslack_row> = 0 (<indlin_row>);\n"
        val solution = "quadobjvar 2 (obj:1)\nindslack_row 1 (obj:0)\nx 0 (obj:1)\n"
        val run = ScipSourceReference.reported(DockerReference.Run(auxiliaries + OPTIMUM + solution, "", 0, 3,
            timedOut = false), "scip", optimize = true, nlVariables = null, evidence = emptyMap()) { candidates ->
            assertEquals(setOf("quadobjvar", "indslack_row"), candidates)
            setOf("quadobjvar")
        }

        assertEquals("quadobjvar 2.0\nx 0.0\n", run.result.assignment)
    }

    @Test
    fun `LP name lookup distinguishes source columns from labels and comments and verifies source bytes`() {
        val file = File.createTempFile("lp-source", ".lp")
        try {
            file.writeText("minimize\n 2quadobjvar\n subject to\n indslack_row: x <= 2 \\ indslack_comment\nend\n")
            val digest = CorpusFiles.sha256(file)
            val candidates = setOf("quadobjvar", "indslack_row", "indslack_comment")
            assertEquals(setOf("quadobjvar"), ScipSourceReference.declaredLpNames(file, digest, candidates))
            file.appendText("\n")
            assertFailsWith<IllegalStateException> { ScipSourceReference.declaredLpNames(file, digest, candidates) }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `NL uses ordinals across variable types and ignores solver-generated coordinates`() {
        val source = ("b3 2 1 0 #" + "x".repeat(5_000) + "\n" + " ".repeat(5_000) + "3 1 1 0 0 # counts\n")
            .toByteArray() + 0xff.toByte()
        val transferred = ByteArrayOutputStream()
        val header = ScipSourceReference.copyNl(source.inputStream(), transferred)
        assertContentEquals(source, transferred.toByteArray())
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
    fun `an LP with colliding reader and source names has no usable native verdict`() {
        val variables = "VARIABLES\n[continuous] <quadobjvar>: obj=1\n[continuous] <quadobjvar>: obj=1\n"
        val run = report(variables + OPTIMUM + "quadobjvar 2 (obj:1)\n")

        assertEquals("unsupported", run.result.stats["claimedStatus"])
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

    @Test
    fun `native scip binary stages LP cleanly and records pinned solver identity`() {
        val dir = com.eignex.lab.testDir("scip-source-native").toFile()
        val fake = File(dir, "scip").apply {
            writeText(
                """#!/bin/sh
                |if [ "${'$'}1" = "--version" ]; then
                |  printf 'SCIP version 10.1.0 [precision: 8 byte]\n'
                |  exit 0
                |fi
                |printf 'Sense : maximize\n'
                |printf 'SCIP Status        : problem is solved [optimal solution found]\n'
                |printf 'Primal Bound       : +2.00000000000000e+00 (1 solutions)\n'
                |printf 'Dual Bound         : +2.00000000000000e+00\nGap                : 0.00 %%\n'
                |printf 'objective value: 2\nx 2 (obj:1)\n'
                |""".trimMargin(),
            )
            setExecutable(true)
        }
        val lp = File(dir, "m.lp").apply { writeText("maximize\n x\nsubject to\n c1: x <= 2\nend\n") }
        val run = ScipSourceReference.run(Instance("m", Format.LP, lp), Budget(5_000), processors = 1, seed = 3,
            modelSha256 = null, binary = fake.path)

        assertTrue(run.optimize)
        assertTrue(run.maximize)
        assertTrue(run.result.proven)
        assertEquals(2.0, run.result.objective)
        assertEquals("x 2.0\n", run.result.assignment)
        assertTrue(run.result.stats["referenceVersion"].orEmpty().startsWith("SCIP version 10.1.0 [precision: 8 byte]|sha256="))
        assertTrue(run.result.stats["referenceVersion"].orEmpty().endsWith("|scip-lp-nl-native-report-1"))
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
