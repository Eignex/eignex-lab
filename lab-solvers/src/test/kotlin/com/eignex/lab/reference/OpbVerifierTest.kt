package com.eignex.lab.reference

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class OpbVerifierTest {
    @Test
    fun `verifies linear OPB optimization with omitted zeros and near-binary SCIP noise`() {
        val opb = """
            * #variable= 3 #constraint= 2
            min: +3 x1 +2 x2 +10 x3 ;
            +1 x1 +1 x2 >= 1 ;
            +2 x1 +2 x2 +1 x3 = 2 ;
        """.trimIndent()
        val result = OpbVerifier.verify(opb, mapOf("x1" to 1.5e-7, "x2" to 0.9999999))
        val valid = assertIs<OpbVerifier.Result.Valid>(result)
        assertEquals(true, valid.hasObjective)
        assertEquals(false, valid.maximize)
        assertEquals(BigInteger.valueOf(2), valid.exactObjective)
        assertEquals(listOf("x2"), valid.trueVariables)
    }

    @Test
    fun `rejects big-integer floating-point false SAT where double precision hides violation`() {
        // Mirrors devriendt/bitvector_multiplication_selection (intsize=31): 2^30 * x1 - 2^30 * x2 = 1 is UNSAT in Z,
        // but a floating-point MIP solver can satisfy it within feastol=1e-6 via a tiny perturbation on x1/x2.
        val big = BigInteger.ONE.shiftLeft(30)
        val opb = """
            * #variable= 2 #constraint= 1 #equal= 1 intsize= 31
            +$big x1 -$big x2 = 1 ;
        """.trimIndent()
        val result = OpbVerifier.verify(opb, mapOf("x1" to 1.0, "x2" to 1.0 - 1e-9))
        assertIs<OpbVerifier.Result.Invalid>(result)
    }

    @Test
    fun `verifies decision OPB with null objective and all-zero assignment`() {
        val opb = """
            * decision problem
            -1 x1 -1 x2 >= -1 ;
            +1 ~x1 +1 ~x2 = 2 ;
        """.trimIndent()
        val valid = assertIs<OpbVerifier.Result.Valid>(OpbVerifier.verify(opb, emptyMap()))
        assertEquals(false, valid.hasObjective)
        assertEquals(false, valid.maximize)
        assertEquals(null, valid.exactObjective)
        assertEquals(emptyList(), valid.trueVariables)
    }

    @Test
    fun `verifies nonlinear products, negated literals, star separators, max objective, constant offset, and all relops`() {
        val opb = """
            * nonlinear OPB spanning multiple lines
            max:
              +1000000000000000000000000 x1 x2
              -5 * ~x3
              +7 ;
            +3 x1 x2 -2 ~x3 x4 >= 1 ;
            +1 * x1 * ~x3 = 1 ;
            +2 x1 +1 x2 <= 3 ;
            +5 x1 > 4 ;
            -5 x3 < 1 ;
        """.trimIndent()
        // SCIP may also print internal auxiliary variables (like andresultant_0) that are not in the OPB file.
        val assignment = mapOf("x1" to 1.0, "x2" to 1.0, "x4" to 1.0, "andresultant_0" to 12.5)
        val valid = assertIs<OpbVerifier.Result.Valid>(OpbVerifier.verify(opb, assignment))
        assertEquals(true, valid.hasObjective)
        assertEquals(true, valid.maximize)
        assertEquals(BigInteger("1000000000000000000000002"), valid.exactObjective)
        assertEquals(listOf("x1", "x2", "x4"), valid.trueVariables)
        assertIs<OpbVerifier.Result.Invalid>(OpbVerifier.verify("+3 x1 x2 -2 ~x3 x4 >= 2 ;\n", assignment))
    }

    @Test
    fun `rejects non-binary value on any OPB variable even inside a zeroed product`() {
        val opb = "+1 x1 x2 >= 0 ;\n"
        // x1 = 0 zeros out the product, but x2 = 0.5 is non-binary and must still be rejected.
        val result = OpbVerifier.verify(opb, mapOf("x2" to 0.5))
        assertIs<OpbVerifier.Result.Invalid>(result)
    }

    @Test
    fun `fails closed on WBO soft syntax, empty models, and unterminated statements`() {
        assertIs<OpbVerifier.Result.Unparseable>(OpbVerifier.verify("soft: 10 ;\n[5] +1 x1 >= 1 ;\n", mapOf("x1" to 1.0)))
        assertIs<OpbVerifier.Result.Unparseable>(OpbVerifier.verify("* comments only\n", emptyMap()))
        assertIs<OpbVerifier.Result.Unparseable>(OpbVerifier.verify("+1 x1 >= 1\n", mapOf("x1" to 1.0)))
        assertIs<OpbVerifier.Result.Unparseable>(OpbVerifier.verify("+1 x1 >= 1 +2 x2 ;\n", mapOf("x1" to 1.0)))
    }
}
