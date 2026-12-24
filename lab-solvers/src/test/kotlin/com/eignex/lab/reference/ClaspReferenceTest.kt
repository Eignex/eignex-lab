package com.eignex.lab.reference

import com.eignex.lab.testDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClaspReferenceTest {
    private val cmd = listOf("docker", "run", "clasp")

    /** What clasp reads on stdin, as [ClaspReference.run] streams it. */
    private fun ClaspReference.ClaspInput.written(): String = java.io.StringWriter().also(::writeTo).toString()

    @Test
    fun `reference objectives should preserve arbitrary integer precision`() {
        for (value in listOf("9007199254740993", "9223372036854775808")) {
            val result = ClaspReference.parse("o $value\ns OPTIMUM FOUND\n", elapsedMs = 10, cmd = cmd)

            assertEquals(value, result.exactObjective)
            assertTrue(result.proven)
        }
    }

    @Test
    fun `an objective beyond the exact bounds is ignored rather than expanded`() {
        for (value in listOf("1e999999999", "1e-999999999", "1".repeat(5_000))) {
            val started = System.nanoTime()
            val result = ClaspReference.parse("o 9\no $value\ns SATISFIABLE\n", elapsedMs = 10, cmd = cmd)
            assertEquals("9", result.exactObjective, value.take(20))
            assertTrue(System.nanoTime() - started < 2_000_000_000L, "parsing $value took too long")
        }
    }

    @Test
    fun `corpus files decode zstd in process and fail loudly on a corrupt frame`() {
        val dir = testDir("corpus").toFile()
        val plain = java.io.File(dir, "m.opb").apply { writeText("* #variable= 1 #constraint= 0\n") }
        val packed = java.io.File(dir, "m.opb.zst").apply { writeBytes(com.github.luben.zstd.Zstd.compress(plain.readBytes())) }
        assertEquals(CorpusFiles.sha256(plain), CorpusFiles.sha256(packed))
        val corrupt = java.io.File(dir, "bad.opb.zst").apply { writeBytes(byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte(), 1, 2, 3)) }
        kotlin.test.assertFails { CorpusFiles.readText(corrupt) }
    }

    @Test
    fun `optimum found should be a proven optimum with the last o cost`() {
        val r = ClaspReference.parse("o 9\no 4\ns OPTIMUM FOUND\n", elapsedMs = 1_200, cmd = cmd)
        assertEquals(true, r.feasible)
        assertTrue(r.proven)
        assertEquals(4.0, r.objective)
        assertEquals("false", r.stats["maximize"], "clasp minimises OPB")
    }

    @Test
    fun `a decision satisfiable should be a proven SAT witness`() {
        val r = ClaspReference.parse("s SATISFIABLE\n", elapsedMs = 300, cmd = cmd)
        assertEquals(true, r.feasible)
        assertTrue(r.proven)
        assertNull(r.objective)
    }

    @Test
    fun `an optimisation incumbent should be feasible but not proven optimal`() {
        val r = ClaspReference.parse("o 7\ns SATISFIABLE\n", elapsedMs = 10_000, cmd = cmd)
        assertEquals(true, r.feasible)
        assertFalse(r.proven)
        assertEquals(7.0, r.objective)
    }

    @Test
    fun `unsatisfiable should be a proof of infeasibility`() {
        val r = ClaspReference.parse("s UNSATISFIABLE\n", elapsedMs = 50, cmd = cmd)
        assertEquals(false, r.feasible)
        assertTrue(r.proven)
    }

    @Test
    fun `unknown or timeout should be undecided`() {
        val r = ClaspReference.parse("s UNKNOWN\n", elapsedMs = 10_000, cmd = cmd)
        assertNull(r.feasible)
        assertFalse(r.proven)
    }

    @Test
    fun `opb should gain the problem line when absent`() {
        val opb = "* a comment\nmin: 1 x1 +2 x2 +3 x3 ;\n+1 x1 +1 x2 >= 1 ;\n+1 x2 +1 x3 >= 1 ;\n"
        val out = ClaspReference.ClaspInput.of(Format.OPB) { opb.reader().buffered() }.written()
        assertEquals("* #variable= 3 #constraint= 2", out.lineSequence().first())
    }

    @Test
    fun `opb comments should not count toward the synthesized problem line`() {
        val opb = "* generated from x99 with 7 rules;\nmin: 1 x1 ;\n+1 x1 +1 x2 >= 1 ;\n"
        val out = ClaspReference.ClaspInput.of(Format.OPB) { opb.reader().buffered() }.written()
        assertEquals("* #variable= 2 #constraint= 1", out.lineSequence().first())
    }

    @Test
    fun `an opb variable index beyond clasp's range should fail with a clear reason`() {
        val opb = "+1 x99999999999 >= 1 ;\n"
        val failure = kotlin.test.assertFailsWith<IllegalArgumentException> {
            ClaspReference.ClaspInput.of(Format.OPB) { opb.reader().buffered() }
        }
        kotlin.test.assertContains(failure.message.orEmpty(), "x99999999999")
    }

    @Test
    fun `opb with an existing problem line should be unchanged`() {
        val opb = "* #variable= 2 #constraint= 1\nmin: 1 x1 +1 x2 ;\n+1 x1 +1 x2 >= 1 ;\n"
        assertEquals(opb, ClaspReference.ClaspInput.of(Format.OPB) { opb.reader().buffered() }.written())
    }

    @Test
    fun `opb should drop the problem-line fields clasp does not read`() {
        val opb = "* #variable= 2 #constraint= 1 #equal= 0 intsize= 5 #soft= 1 mincost= 1 maxcost= 1 sumcost= 1\n" +
            "+1 x1 +1 x2 >= 1 ;\n"
        assertEquals(
            "* #variable= 2 #constraint= 1 #soft= 1 mincost= 1 maxcost= 1 sumcost= 1",
            ClaspReference.ClaspInput.of(Format.OPB) { opb.reader().buffered() }.written().lineSequence().first(),
        )
    }

    @Test
    fun `native clasp binary solves stdin and records pinned solver identity`() {
        val dir = testDir("clasp-native").toFile()
        val fake = java.io.File(dir, "clasp").apply {
            writeText(
                """#!/bin/sh
                |if [ "${'$'}1" = "--version" ]; then
                |  printf 'clasp version 3.4.2\nAddress model: 64-bit\n'
                |  exit 0
                |fi
                |cat > /dev/null
                |printf 'o 7\ns OPTIMUM FOUND\n'
                |""".trimMargin(),
            )
            setExecutable(true)
        }
        val opb = java.io.File(dir, "m.opb").apply { writeText("* #variable= 1 #constraint= 1\nmin: +7 x1 ;\n+1 x1 >= 1 ;\n") }
        val result = ClaspReference.run(Instance("m", Format.OPB, opb), Budget(5_000), binary = fake.path)

        assertEquals(true, result.feasible)
        assertTrue(result.proven)
        assertEquals("7", result.exactObjective)
        assertEquals("clasp version 3.4.2", result.stats["referenceSolverVersion"])
        assertTrue(result.stats["referenceVersion"].orEmpty().startsWith("clasp version 3.4.2|sha256="))
        assertTrue(result.stats["referenceVersion"].orEmpty().endsWith("|--parallel-mode=1,--quiet=2,0|clasp-reference-v1"))
    }

    @Test
    fun `a new-format wcnf should get a problem line and hard clauses at the top weight`() {
        val wcnf = "c two soft, one hard\nh 1 2 0\n3 -1 0\n4 -2 0\n"

        val out = ClaspReference.ClaspInput.of(Format.WCNF) { wcnf.reader().buffered() }.written()

        assertEquals("p wcnf 2 3 8\n8 1 2 0\n3 -1 0\n4 -2 0\n", out)
    }

    @Test
    fun `a tab-separated hard clause should get the top weight too`() {
        val wcnf = "h\t1 2 0\n3\t-1 0\n"

        val out = ClaspReference.ClaspInput.of(Format.WCNF) { wcnf.reader().buffered() }.written()

        assertEquals("p wcnf 2 2 4\n4 1 2 0\n3\t-1 0\n", out)
    }

    @Test
    fun `a classic wcnf should pass unchanged`() {
        val wcnf = "p wcnf 2 2 9\n9 1 2 0\n3 -1 0\n"

        assertEquals(wcnf, ClaspReference.ClaspInput.of(Format.WCNF) { wcnf.reader().buffered() }.written())
    }

    @Test
    fun `a SATLIB trailer should not be passed on as an empty clause`() {
        val text = ClaspReference.ClaspInput.of(Format.DIMACS) { "p cnf 2 1\n1 2 0\n%\n0\n".reader().buffered() }.written()

        assertEquals("p cnf 2 1\n1 2 0\n", text)
    }
}
