package com.eignex.lab.checker

import com.eignex.lab.reference.ReferenceIdentity
import com.eignex.lab.testDir
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.*

class MiniZincCheckerTest {
    private val work = testDir("mzn-completion").toFile()
    private val model = File(work, "test.mzn")
    private val data = File(work, "test.dzn")
    private val checker = MiniZincChecker()

    @AfterTest fun clean() { work.deleteRecursively() }

    private fun instance(witness: String, claim: String? = null, level: String = "model"): CheckCase {
        val record = buildJsonObject {
            put("kind", if (claim == null) "satisfy" else "optimize")
            if (claim != null) put("exactObjective", claim)
            putJsonObject("stats") { put("finalWitnessLevel", level) }
            putJsonObject("sourceHashes") {
                if (model.exists()) put("model", sha256(model))
                if (data.exists()) put("data", sha256(data))
            }
        }
        return CheckCase(record, SourceFiles(model, data.takeIf { it.exists() }), witness)
    }

    private fun requireTools() {
        val found = ReferenceIdentity.findExecutable(System.getenv("LAB_MINIZINC") ?: "minizinc") != null
        if (System.getenv("LAB_REQUIRE_CHECKERS") == "1") assertTrue(found, "MiniZinc is required")
        assumeTrue(found, "MiniZinc is not installed")
    }

    @Test fun `only complete discrete output assignments are data`() {
        val schema = Json.parseToJsonElement("""{"type":"interface","input":{},"included_files":[],"method":"min",
            "output":{"x":{"type":"int"},"flags":{"type":"bool","dim":1}}}""").jsonObject
        val good = "x = -2; flags = [true, false];"
        fun bind(witness: String, claim: String = "-4") = MiniZincCompletion.bind(instance(witness, claim), schema)
        val point = bind("$good\n_objective = -4;\n% klause-assignment: hidden=123;")
        assertEquals("x = -2;\nflags = [true, false];", point.data)
        assertEquals("constraint int_eq(_objective, -4);\n", point.objectiveConstraint)
        assertEquals("solve satisfy;\n", point.residual("solve :: int_search([x],input_order,indomain_min,complete) minimize cost;"))
        assertNull(point.residual("solve maximize cost;"))
        assertNull(point.residual("solve satisfy;"))
        assertNull(point.residual("var 0.0..1.0: cost;\nsolve minimize cost;"))
        for (bad in listOf("x = 0;", "$good x=0;", "$good n=3;", "$good _objective=-3;",
            "x = _; flags=[true,false];", "$good constraint false;", "x=foo(); flags=[true,false];",
            "x=1.5; flags=[true,false];", "x=3 - 5; flags=[true,false];", good.dropLast(1))) {
            assertFailsWith<IllegalArgumentException>(bad) { bind(bad) }
        }
        for (bad in listOf("1/3", "NaN", "2147483647")) assertFailsWith<IllegalArgumentException> { bind(good, bad) }
    }

    @Test fun `unmapped coordinates missing or changed bytes and elapsed budgets never reject`() {
        assertEquals(LabCheck.UNSUPPORTED, checker.check(instance("x=1;", level = "flatzinc"), work).state)
        val missing = instance("x=1;")
        model.writeText("var 1..3: x; solve satisfy;")
        assertEquals(LabCheck.NOT_RUN, checker.check(missing, work).state)
        val changed = instance("x=1;")
        model.appendText("\n")
        assertEquals(LabCheck.NOT_RUN, checker.check(changed, work).state)
        assertEquals(LabCheck.UNKNOWN, MiniZincChecker(0).check(instance("x=1;"), work).state)
    }

    @Test fun `Gecode completes hidden variables but cannot repair reported outputs`() {
        requireTools()
        model.writeText("""
            int: n;
            var 1..n: x;
            constraint let {var 1..4: y, var 1..4: z} in y*y + z*z = x;
            solve satisfy;
        """.trimIndent())
        data.writeText("n = 10;")
        val valid = checker.check(instance("x = 5;"), work)
        assertEquals(LabCheck.VALID, valid.state, valid.toString())
        assertEquals(5, valid.resourceReceipts.size)
        assertTrue(valid.resourceReceipts.all { it.qualified() })
        assertEquals(valid.sha256, valid.resourceReceipts.last().inputFiles[valid.resourceReceipts.last().toolCommand.first()])
        assertContains(valid.inputs.last().text, "solve satisfy;")
        assertContains(valid.inputs.last().text, "int_times")
        assertNull(valid.optimumEvidence)
        val invalid = checker.check(instance("x = 6;"), work)
        assertEquals(LabCheck.INVALID, invalid.state, invalid.reason)
        val original = instance("x = 5;")
        data.writeText("n = 11;")
        assertEquals(LabCheck.NOT_RUN, checker.check(original, work).state)
    }

    @Test fun `Gecode must complete hidden decisions at the claim even when better completions exist`() {
        requireTools()
        model.writeText("""
            var 1..5: x;
            solve minimize let { var 1..4: y } in x + 2*y;
        """.trimIndent())
        val valid = checker.check(instance("x = 2; _objective = 8;", "8"), work)
        assertEquals(LabCheck.VALID, valid.state, valid.reason)
        val impossible = checker.check(instance("x = 2; _objective = 7;", "7"), work)
        assertEquals(LabCheck.INVALID, impossible.state, impossible.reason)
    }

    @Test fun `both directions require the exact expression objective without proving optimality`() {
        requireTools()
        for (direction in listOf("minimize", "maximize")) {
            model.writeText("""
                include "alldifferent.mzn";
                array[1..2] of var 1..4: x;
                constraint alldifferent(x);
                solve :: int_search(x, input_order, indomain_min, complete) $direction 2 * sum(x);
            """.trimIndent())
            val valid = checker.check(instance("x = [1,3]; _objective = 8;\n% klause-assignment: ignored", "8"), work)
            assertEquals(LabCheck.VALID, valid.state, valid.reason)
            assertEquals("constraint int_eq(_objective, 8);\n", valid.inputs[1].text)
            assertContains(valid.inputs.last().text, "solve satisfy;")
            assertFalse(valid.inputs.last().text.contains(direction))
            val wrong = checker.check(instance("x = [1,3]; _objective = 6;", "6"), work)
            assertEquals(LabCheck.INVALID, wrong.state, wrong.reason)
            val bad = checker.check(instance("x = [2,2];", "8"), work)
            assertEquals(LabCheck.INVALID, bad.state, bad.reason)
        }
    }
}
