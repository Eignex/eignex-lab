package com.eignex.lab.checker

import com.eignex.lab.domain.Problem
import com.eignex.lab.testDir
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The MIPLIB solchecker checks linear MPS points under the tolerance their record declares. */
class MpsCheckerTest {
    private companion object {
        /** One build for the whole class, kept under the module's build directory and reused by later runs.
         *  `SOLCHECKER_FLAGS` adds compiler flags, for GMP in another prefix. */
        val built = runCatching {
            val flags = System.getenv("SOLCHECKER_FLAGS")?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
            Solchecker(File("build/tmp/checkers").absoluteFile, flags = Solchecker.INCLUDES + flags).binary()
        }
    }

    private val corpus = testDir("corpus").toFile()
    private val work = testDir("checks").toFile()
    private val solchecker: File by lazy {
        if (System.getenv("LAB_REQUIRE_CHECKERS") != "1") assumeTrue(built.isSuccess, "not available here: ${built.exceptionOrNull()?.message}")
        built.getOrThrow()
    }

    private val columns = """
        |    M1        'MARKER'                 'INTORG'
        |    X         COST      1.0            LIM       1.0
        |    M2        'MARKER'                 'INTEND'
        |    Y         COST      2.0            LIM       1.0
    """.trimMargin()

    /** min x + 2y subject to x + y >= [rhs], x integer and y continuous, each under [bounds]. */
    private fun model(bounds: String = " UP BND       X         3.0\n UP BND       Y         2.5", rhs: String = "1.0",
                      columns: String = this.columns, rows: String = " N  COST\n G  LIM") =
        "NAME          TINY\nROWS\n$rows\nCOLUMNS\n$columns\nRHS\n    RHS       LIM       $rhs\nBOUNDS\n$bounds\nENDATA\n"

    private fun semantics(absolute: String, relative: String = "0/1", integerUpper: String = "1") = buildJsonObject {
        put("effective", buildJsonObject {
            put("feasibilityTolerance", buildJsonObject { put("absolute", absolute); put("relative", relative) })
            put("undeclaredIntegers", buildJsonObject { put("lower", "0"); put("upper", integerUpper) })
            put("undeclaredReals", buildJsonObject { put("lower", "0/1"); put("upper", null as String?) })
            put("integrality", "exact")
            put("objective", "exact")
        })
    }

    private fun check(witness: String, objective: String, source: String = model(), semantics: JsonObject? = semantics("1/10000000"),
                      binary: () -> File = { solchecker }): LabCheck {
        val tool = binary() // outside the checker, which turns a skipped assumption into a not-run verdict
        val file = File(corpus, "mps-test/tiny.mps").apply { parentFile.mkdirs(); writeText(source) }
        val record = buildJsonObject {
            put("solver", "klause")
            put("kind", "optimize")
            put("feasible", true)
            put("exactObjective", objective)
            put("finalWitness", witness)
            semantics?.let { put("numericalSemantics", it) }
            put("sourceHashes", buildJsonObject { put("model", sha256(file)) })
        }
        return SourceChecker(listOf(MpsChecker({ tool })), SourceLocator(corpus, hash = ::sha256), work)
            .check(Problem("mps-test", "tiny", collection = "mps-test", format = "MPS"), record)!!
    }

    private fun assertState(state: String, check: LabCheck) = assertEquals(state, check.state, check.toString())

    @Test
    fun `a point is valid only when it is feasible, integral and has the claimed objective`() {
        val valid = check("v X=1 Y=1/2", "2")
        assertState(LabCheck.VALID, valid)
        assertEquals(Policies.MPS, valid.policy)
        assertEquals(Solchecker.CHECKER_VERSION, valid.checkerVersion)
        assertEquals(sha256(solchecker), valid.checkerSha256)
        assertState(LabCheck.INVALID, check("v X=0 Y=0.5", "1"))
        assertState(LabCheck.INVALID, check("v X=4 Y=0", "4"))
        assertContains(check("v X=1.5 Y=0", "1.5").reason, "integrality")
        assertContains(check("v X=1 Y=0", "5").reason, "the objective")
    }

    @Test
    fun `the declared tolerance is absolute, and only a clear violation is invalid`() {
        assertState(LabCheck.VALID, check("v X=0 Y=0.99999995", "1.9999999"))
        assertState(LabCheck.INVALID, check("v X=0 Y=0.99999995", "1.9999999", semantics = semantics("0/1")))
        val large = model(bounds = " UP BND       X         3.0", rhs = "1000000.0")
        val scaled = check("v X=0 Y=999999.95", "1999999.9", large)
        assertState(LabCheck.UNKNOWN, scaled)
        assertContains(scaled.reason, "scaled tolerance")
        assertState(LabCheck.INVALID, check("v X=0 Y=999999", "1999998", large))
        assertState(LabCheck.VALID, check("v X=1 Y=0.5", "2", semantics = semantics("0/1")))
    }

    @Test
    fun `a rejection caused by solchecker's finite infinity withdraws nothing`() {
        val unbounded = model(bounds = " LO BND       X         0.0")
        assertState(LabCheck.UNKNOWN, check("v X=1000000000000000000000 Y=0", "1e21", unbounded))
        assertState(LabCheck.INVALID, check("v X=1000000000000000000000 Y=0", "5", unbounded))
        val marker = model(rhs = "1e30")
        assertState(LabCheck.UNKNOWN, check("v X=1 Y=0", "1", marker))
        val negligible = model(columns = columns.replace("LIM       1.0", "LIM       1e-17"))
        assertState(LabCheck.UNKNOWN, check("v X=1 Y=0", "1", negligible))
    }

    @Test
    fun `a violation that only prints as the tolerance is not within it`() {
        val source = model(rhs = "2.0")
        assertState(LabCheck.UNKNOWN, check("v X=0 Y=1.999999899999999999999999999999", "3.999999799999999999999999999998", source))
        assertState(LabCheck.VALID, check("v X=0 Y=1.999999900000001", "3.999999800000002", source))
    }

    @Test
    fun `an upper bound of one survives a later lower bound`() {
        for (lower in listOf(" LO BND       X         0.0", " LI BND       X         0", " MI BND       X")) {
            val source = model(bounds = " UP BND       X         1.0\n UP BND       Y         2.5\n$lower")
            assertState(LabCheck.VALID, check("v X=1 Y=0", "1", source))
            assertState(LabCheck.INVALID, check("v X=7 Y=0", "7", source))
        }
    }

    @Test
    fun `a witness that does not name exactly the source's variables is not judged`() {
        assertState(LabCheck.UNKNOWN, check("v X=1", "1"))
        assertState(LabCheck.UNKNOWN, check("v X=1 Y=0 Z=0", "1"))
        assertState(LabCheck.UNKNOWN, check("v X=1 Z=0", "1"))
        assertState(LabCheck.UNSUPPORTED, check("v X=1 X=1 Y=0", "1"))
        assertContains(check("v X=1 Y=1/3", "5/3").reason, "no exact decimal")
    }

    @Test
    fun `a source solchecker would misread or cannot read is unsupported`() {
        fun assertUnsupported(source: String, reason: String) {
            val check = check("v X=1 Y=0", "1", source)
            assertState(LabCheck.UNSUPPORTED, check)
            assertContains(check.reason, reason)
        }
        assertUnsupported(model().replace("RHS\n", "RHS\n    RHS       COST      5.0\n"), "objective constant")
        assertUnsupported(model().replace("ENDATA", "SOS\n S1 SOS       S1\n    X         1\nENDATA"), "section SOS")
        assertUnsupported(model(bounds = " SC BND       Y         2.5"), "SC bound")
        assertUnsupported(model(bounds = " UP BND       Y         -1.0"), "negative upper bound")
        assertUnsupported(model(bounds = " UP BND       Y         inf"), "not a decimal")
        assertUnsupported(model(bounds = " UP BND       Y         1\n UP BND       Y         2"), "twice on one side")
        assertUnsupported(model(columns = "$columns\n    X         LIM       1.0"), "in two places")
        assertUnsupported(model(columns = "    X         COST      1.0            COST      1.0"), "two objective coefficients")
        assertUnsupported(model().replace(Regex("RHS\n    RHS.*\n"), ""), "cannot read this source")
    }

    @Test
    fun `a record is checked only under semantics solchecker implements`() {
        fun assertUnsupported(semantics: JsonObject?) = assertState(LabCheck.UNSUPPORTED, check("v X=1 Y=0", "1", semantics = semantics))
        assertUnsupported(null)
        assertUnsupported(semantics("1/10000000", relative = "1/1000000"))
        assertUnsupported(semantics("1/10000000", integerUpper = "5"))
    }

    @Test
    fun `values past upstream's input limit are read whole up to the patched one`() {
        // Upstream aborts on a number over 31 characters.
        val value = "0." + "5".repeat(MpsChecker.Point.MAX_NUMBER - 2)
        val twice = java.math.BigDecimal(value).multiply(java.math.BigDecimal(2)).add(java.math.BigDecimal.ONE).toPlainString()
        assertState(LabCheck.VALID, check("v X=1 Y=$value", twice))
        assertState(LabCheck.UNSUPPORTED, check("v X=1 Y=${value}5", "2"))
        assertState(LabCheck.UNSUPPORTED, check("v X=1 Y=1e999999999", "2"))
    }

    @Test
    fun `a tool that is missing or prints no verdict decides nothing`() {
        fun tool(script: String) = File(testDir("tool").toFile(), "solchecker").apply { writeText("#!/bin/sh\n$script\n"); setExecutable(true) }
        assertState(LabCheck.UNKNOWN, check("v X=1 Y=0", "1") { tool("exit 134") })
        assertState(LabCheck.NOT_RUN, check("v X=1 Y=0", "1") { File(corpus, "absent") })
    }

    @Test
    fun `only the pinned archive is ever built`() {
        val dir = testDir("checkers").toFile()
        assertContains(assertFailsWith<IllegalStateException> { Solchecker(dir, archive = Solchecker.PATCH).binary() }.message!!, "differs from its pin")
        assertEquals(emptyList(), dir.walkTopDown().filter { it.isFile }.toList())
    }
}
