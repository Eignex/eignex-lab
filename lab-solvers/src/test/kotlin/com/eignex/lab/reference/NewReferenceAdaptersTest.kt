package com.eignex.lab.reference

import com.eignex.lab.testDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NewReferenceAdaptersTest {
    @Test
    fun `BitwuzlaReference runs native binary with ms time-limit and incremental support`() {
        val dir = testDir("bitwuzla-ref").toFile()
        val fake = script(dir, "bitwuzla", """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "0.11.1"; exit 0; fi
            echo "sat"
            echo "unsat"
        """.trimIndent())
        val smt = File(dir, "inc.smt2").apply {
            writeText("(set-logic QF_BV)\n(check-sat)\n(check-sat)\n")
        }
        val res = BitwuzlaReference.run(Instance("inc", Format.SMTLIB, smt), Budget(5_000), binary = fake.path)
        assertEquals(true, res.feasible)
        assertTrue(res.proven)
        assertEquals("su", res.stats[com.eignex.lab.domain.IncrementalTranscript.STAT_RESPONSES])
        assertTrue(res.stats["referenceVersion"].orEmpty().startsWith("0.11.1|sha256="))
        assertTrue(res.stats["referenceVersion"].orEmpty().endsWith("|bitwuzla-incremental-v1"))
        assertTrue("--time-limit" in res.command)
    }

    @Test
    fun `OpenSmtReference captures stderr version banner, stages non-smt2 suffix, and enforces strict deadline`() {
        val dir = testDir("opensmt-ref").toFile()
        val fake = script(dir, "opensmt", """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "v2.9.2" >&2; exit 0; fi
            case "${'$'}1" in
              *.smt2) echo "unsat" ;;
              *) echo "(error \"extension not recognized\")"; exit 1 ;;
            esac
        """.trimIndent())
        val smt = File(dir, "model_without_ext").apply {
            writeText("(set-logic QF_LIA)\n(check-sat)\n")
        }
        val res = OpenSmtReference.run(Instance("m", Format.SMTLIB, smt), Budget(5_000), binary = fake.path)
        assertEquals(false, res.feasible)
        assertTrue(res.proven)
        assertTrue(res.command.endsWith(".smt2"))
        assertTrue(res.stats["referenceVersion"].orEmpty().startsWith("v2.9.2|sha256="))
        assertTrue(res.stats["referenceVersion"].orEmpty().endsWith("|opensmt-reference-v1"))

        val slow = script(dir, "opensmt-slow", """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "v2.9.2" >&2; exit 0; fi
            sleep 10
            echo "sat"
        """.trimIndent())
        val timedOut = OpenSmtReference.run(Instance("slow", Format.SMTLIB, smt), Budget(500), binary = slow.path)
        assertNull(timedOut.feasible)
        assertFalse(timedOut.proven)
        assertEquals("timeout", timedOut.stats["referenceStatus"])
        assertEquals("true", timedOut.stats["referenceWatchdogKilled"])
        assertTrue((timedOut.elapsedMs ?: Long.MAX_VALUE) < 5_000L)
    }

    @Test
    fun `Yices2Reference passes incremental flag on multi-query and single-query push-pop scripts`() {
        val dir = testDir("yices2-ref").toFile()
        val fake = script(dir, "yices-smt2", """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "Yices 2.8.0"; exit 0; fi
            echo "sat"
            echo "sat"
        """.trimIndent())
        val smt = File(dir, "inc.smt2").apply {
            writeText("(set-logic QF_LIA)\n(check-sat)\n(check-sat)\n")
        }
        val res = Yices2Reference.run(Instance("inc", Format.SMTLIB, smt), Budget(5_000), binary = fake.path)
        assertEquals(true, res.feasible)
        assertTrue(res.proven)
        assertTrue("--incremental" in res.command)
        assertTrue("--timeout=" in res.command)
        assertTrue(res.stats["referenceVersion"].orEmpty().startsWith("Yices 2.8.0|sha256="))
        assertTrue(res.stats["referenceVersion"].orEmpty().endsWith("|--incremental|yices2-incremental-v1"))

        val singleFake = script(dir, "yices-smt2-single", """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "Yices 2.8.0"; exit 0; fi
            echo "sat"
        """.trimIndent())
        val pushPopSingle = File(dir, "pushpop.smt2").apply {
            writeText("(set-logic QF_LIA)\n(push 1)\n(check-sat)\n(pop 1)\n")
        }
        val singleRes = Yices2Reference.run(Instance("pp", Format.SMTLIB, pushPopSingle), Budget(5_000), binary = singleFake.path)
        assertEquals(true, singleRes.feasible)
        assertTrue(singleRes.proven)
        assertTrue("--incremental" in singleRes.command)
        assertTrue(singleRes.stats["referenceVersion"].orEmpty().endsWith("|--incremental|yices2-reference-v1"))
    }

    @Test
    fun `UwrMaxSatReference passes -m on WCNF and parses OPTIMUM FOUND with exit 30`() {
        val dir = testDir("uwrmaxsat-ref").toFile()
        val fake = script(dir, "uwrmaxsat", """
            #!/bin/sh
            if [ "${'$'}1" = "-h" ]; then
              echo "c UWrMaxSat version 2.0.6 -- a MaxSAT and pseudo-Boolean solver"
              exit 0
            fi
            echo "o 5"
            echo "o 2"
            echo "s OPTIMUM FOUND"
            exit 30
        """.trimIndent())
        val wcnf = File(dir, "m.wcnf").apply { writeText("h 1 2 0\n3 -1 0\n2 -2 0\n") }
        val res = UwrMaxSatReference.run(Instance("m", Format.WCNF, wcnf), Budget(5_000), binary = fake.path)
        assertEquals(true, res.feasible)
        assertTrue(res.proven)
        assertEquals(2.0, res.objective)
        assertEquals("2", res.exactObjective)
        assertTrue(" -m " in res.command)
        assertTrue(res.stats["referenceVersion"].orEmpty().startsWith("UWrMaxSat version 2.0.6|sha256="))
    }

    @Test
    fun `RoundingSatReference parses OPTIMUM FOUND and commit hash on OPB`() {
        val dir = testDir("roundingsat-ref").toFile()
        val fake = script(dir, "roundingsat", """
            #!/bin/sh
            if [ "${'$'}1" = "--help" ]; then echo "Usage: ${'$'}0 [OPTIONS] instance.(opb|cnf|wcnf)"; exit 0; fi
            echo "c RoundingSat 2"
            echo "c commit d4edbf7908a9bb951fd181940919e0f3ac7ab1ee"
            echo "o 2"
            echo "s OPTIMUM FOUND"
        """.trimIndent())
        val opb = File(dir, "m.opb").apply { writeText("min: +3 x1 +2 x2 ;\n+1 x1 +1 x2 >= 1 ;\n") }
        val res = RoundingSatReference.run(Instance("m", Format.OPB, opb), Budget(5_000), binary = fake.path)
        assertEquals(true, res.feasible)
        assertTrue(res.proven)
        assertEquals(2.0, res.objective)
        assertEquals("2", res.exactObjective)
        assertEquals("d4edbf7908a9bb951fd181940919e0f3ac7ab1ee", res.stats["referenceCommit"])
        assertTrue(res.stats["referenceVersion"].orEmpty().startsWith("RoundingSat 2|sha256="))
    }

    @Test
    fun `ScipReference runOpb solves OPB natively and records pinned identity`() {
        val dir = testDir("scip-opb-ref").toFile()
        val fake = script(dir, "scip", """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then echo "SCIP version 10.1.0"; exit 0; fi
            echo "SCIP Status        : problem is solved [optimal solution found]"
            echo "Primal Bound       : +2.00000000000000e+00 (1 solutions)"
            echo "Dual Bound         : +2.00000000000000e+00"
            echo "Gap                : 0.00 %"
            echo "objective value: 2"
            echo "x2 1 (obj:2)"
        """.trimIndent())
        val opb = File(dir, "m.opb").apply { writeText("min: +3 x1 +2 x2 ;\n+1 x1 +1 x2 >= 1 ;\n") }
        val res = ScipReference.runOpb(Instance("m", Format.OPB, opb), Budget(5_000), binary = fake.path)
        assertEquals(true, res.feasible)
        assertFalse(res.proven)
        assertEquals(2.0, res.objective)
        assertEquals("2", res.exactObjective)
        assertEquals("false", res.stats["maximize"])
        assertEquals("valid", res.stats["validation"])
        assertEquals("opb-bigint", res.stats["validationMethod"])
        assertNull(res.stats["dualBound"])
        assertTrue(res.stats["referenceVersion"].orEmpty().endsWith("|${ScipReference.OPB_VERSION}"))
    }

    @Test
    fun `Xcsp3ChocoReference parses COP maximization with XML witness and requires witness`() {
        val dir = testDir("choco-xcsp3-ref").toFile()
        val fakeJava = script(dir, "java", """
            #!/bin/sh
            echo "c Choco-solver with LCG (6.0.5, 261218_12:59)"
            echo "o 8 0.0"
            echo "o 13 0.0"
            echo "s OPTIMUM FOUND"
            echo "v <instantiation id='sol2' type='solution' cost='13' >"
            echo "v <list>x y </list>"
            echo "v <values>6 1 </values>"
            echo "v </instantiation>"
        """.trimIndent())
        val fakeJar = File(dir, "choco-solver-6.0.5-light.jar").apply { writeText("jar-bytes") }
        val xml = File(dir, "cop.xml").apply {
            writeText("<instance format=\"XCSP3\" type=\"COP\"><objectives><maximize type=\"sum\"/></objectives></instance>\n")
        }
        val res = Xcsp3ChocoReference.run(
            Instance("cop", Format.XCSP3, xml),
            Budget(5_000),
            workers = 1,
            seed = 3,
            javaBinary = fakeJava.path,
            jarPath = fakeJar.path,
        )
        assertEquals(true, res.feasible)
        assertTrue(res.proven)
        assertEquals(13.0, res.objective)
        assertEquals("13", res.exactObjective)
        assertEquals("true", res.stats["maximize"])
        assertTrue(Witness.xcsp3(res.rawOutput) != null)
        assertTrue(res.stats["referenceVersion"].orEmpty().startsWith("Choco-solver 6.0.5|sha256="))

        // Without witness, a claimed feasible result is rejected as undecided.
        val noWitness = Xcsp3ChocoReference.parse(
            stdout = "o 13 0.0\ns OPTIMUM FOUND\n", stderr = "", exitCode = 0, timedOut = false,
            elapsedMs = 10, cmd = listOf("java"), optimize = true, maximize = true, identity = "id",
        )
        assertNull(noWitness.feasible)
        assertFalse(noWitness.proven)
    }

    @Test
    fun `ShotReference parses OSrL optimal solution, infeasible, and hashes real binary`() {
        val dir = testDir("shot-ref").toFile()
        val binDir = File(dir, "SHOTpy_bin").apply { mkdirs() }
        val realBin = File(binDir, "SHOT").apply { writeText("elf-payload"); setExecutable(true) }
        val wrapper = script(dir, "SHOT", """
            #!/bin/sh
            if [ "${'$'}1" = "--help" ]; then
              echo " Version: 2.0. Git hash: dede5e5. Released: Nov 12 2026."
              exit 0
            fi
            osrl=""
            while [ "${'$'}#" -gt 0 ]; do
              if [ "${'$'}1" = "--osrl" ]; then osrl="${'$'}2"; shift 2; continue; fi
              shift
            done
            cat > "${'$'}osrl" <<'XML'
            <osrl>
              <optimization numberOfSolutions="1" numberOfVariables="2" numberOfConstraints="1" numberOfObjectives="1">
                <solution>
                  <variables><values numberOfVar="2"><var idx="0" name="x_0">5</var><var idx="1" name="x_1">0</var></values></variables>
                  <objectives><values numberOfObj="1"><obj idx="-1">10</obj></values></objectives>
                  <status type="globallyOptimal" description="Solved to global optimality"/>
                </solution>
              </optimization>
            </osrl>
            XML
            echo " Objective function direction:      minimize             minimize"
            echo " Globally optimal primal solution found."
            echo " Objective bound (minimization) [dual, primal]:  [10, 10]."
            echo " Total solution time:                            0.015"
        """.trimIndent())
        val nl = File(dir, "m.nl").apply {
            writeText("g3 1 1 0\n 2 1 1 0 0\n")
        }
        val run = ShotReference.run(Instance("m", Format.AMPL_NL, nl), Budget(5_000), processors = 1, seed = 3,
            modelSha256 = null, binary = wrapper.path)
        assertEquals("shot", run.solver)
        assertTrue(run.optimize)
        assertFalse(run.maximize)
        assertEquals(true, run.result.feasible)
        assertTrue(run.result.proven)
        assertEquals(10.0, run.result.objective)
        assertEquals("10.0", run.result.stats["dualBound"])
        assertEquals("x0 5.0\nx1 0.0\n", run.result.assignment)
        assertEquals(com.eignex.lab.checker.sha256(realBin), run.result.stats["referenceSolverSha256"])

        val inf = ShotReference.reported(
            stdout = " Objective function direction: minimize\n Problem is infeasible.\n Objective bound (minimization) [dual, primal]: [-1.79769e+308, 1.79769e+308].\n",
            stderr = "", exitCode = 0, elapsedMs = 5, timedOut = false,
            osrlXml = "<osrl><optimization numberOfSolutions=\"0\"/></osrl>",
            command = "SHOT", optimize = true, nlVariables = 1, evidence = emptyMap(),
        )
        assertEquals(false, inf.result.feasible)
        assertTrue(inf.result.proven)
        assertNull(inf.result.objective)

        // Gap-limited optimal status (primal=1e9, dual=999999950 -> relative gap 5e-8 > 1e-9) stays unproven.
        val gapLimited = ShotReference.reported(
            stdout = " Objective function direction: minimize\n Globally optimal primal solution found.\n Objective bound (minimization) [dual, primal]: [999999950, 1000000000].\n",
            stderr = "", exitCode = 0, elapsedMs = 5, timedOut = false,
            osrlXml = null, command = "SHOT", optimize = true, nlVariables = 1, evidence = emptyMap(),
        )
        assertEquals(true, gapLimited.result.feasible)
        assertFalse(gapLimited.result.proven)
        assertEquals(1_000_000_000.0, gapLimited.result.objective)
        assertTrue(gapLimited.result.stats["proof"].orEmpty().startsWith("gap-limited"))
    }

    @Test
    fun `HighsReference detects LP maximize and minimize headers`() {
        assertTrue(HighsReference.lpMaximize("\\ comment\nMaximize\n obj: x1\nEnd\n"))
        assertFalse(HighsReference.lpMaximize("\\ comment\nMinimize\n obj: x1\nEnd\n"))
    }

    private fun script(dir: File, name: String, content: String): File = File(dir, name).apply {
        writeText(content + "\n")
        setExecutable(true)
    }
}
