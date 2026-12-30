package com.eignex.lab.reference

import java.io.BufferedReader
import java.io.File
import java.math.BigInteger
import kotlin.math.abs

/**
 * Exact [BigInteger] solution verifier for Pseudo-Boolean (OPB) models.
 *
 * Streams an OPB model (linear or nonlinear products, negated literals `~x`, optional `min:`/`max:` objective,
 * and `>=`, `=`, `<=`, `>`, `<` constraints) and checks a candidate variable assignment in arbitrary-precision
 * integer arithmetic. Fails closed on unsupported syntax (such as WBO soft constraints) or non-binary values
 * on any OPB variable.
 */
internal object OpbVerifier {
    /** Tolerance for rounding a floating-point solver's near-0/1 binary values before exact verification. */
    private const val BINARY_TOLERANCE = 1e-5

    sealed class Result {
        data class Valid(
            val hasObjective: Boolean,
            val maximize: Boolean,
            val exactObjective: BigInteger?,
            val trueVariables: List<String>,
        ) : Result()

        data class Invalid(val reason: String) : Result()

        data class Unparseable(val reason: String) : Result()
    }

    fun verify(model: File, assignment: Map<String, Double>): Result =
        CorpusFiles.open(model).bufferedReader().use { verify(it, assignment) }

    fun verify(source: String, assignment: Map<String, Double>): Result =
        source.reader().buffered().use { verify(it, assignment) }

    fun verify(reader: BufferedReader, assignment: Map<String, Double>): Result {
        val ones = HashSet<String>()
        val nonBinary = HashMap<String, Double>()
        for ((name, value) in assignment) {
            when {
                !value.isFinite() -> nonBinary[name] = value
                abs(value - 1.0) <= BINARY_TOLERANCE -> ones.add(name)
                abs(value) <= BINARY_TOLERANCE -> Unit
                else -> nonBinary[name] = value
            }
        }

        val lexer = Lexer(reader)
        val seenTrueVars = LinkedHashSet<String>()
        var hasObjective = false
        var maximize = false
        var objectiveSum = BigInteger.ZERO
        var constraintCount = 0L

        fun literalValue(varName: String, negated: Boolean): Int {
            val bad = nonBinary[varName]
            if (bad != null) throw ValidationFailure("OPB variable '$varName' has non-binary value $bad")
            val bit = if (varName in ones) {
                seenTrueVars.add(varName)
                1
            } else {
                0
            }
            return if (negated) 1 - bit else bit
        }

        fun parseSignedInt(): BigInteger {
            val negative = when (val first = lexer.peek()) {
                is Token.Sign -> {
                    lexer.next()
                    first.ch == '-'
                }
                else -> false
            }
            val digits = lexer.next() as? Token.Digits
                ?: throw ParseFailure("expected integer digits at line ${lexer.lineNumber}")
            val magnitude = BigInteger(digits.text)
            return if (negative) magnitude.negate() else magnitude
        }

        fun parseLiteral(): Int {
            val negated = if (lexer.peek() === Token.Tilde) {
                lexer.next()
                true
            } else {
                false
            }
            val ident = lexer.next() as? Token.Ident
                ?: throw ParseFailure("expected variable name at line ${lexer.lineNumber}")
            return literalValue(ident.name, negated)
        }

        fun parseProductLiterals(required: Boolean): Int? {
            if (lexer.peek() === Token.Star) {
                lexer.next()
                if (lexer.peek() !is Token.Ident && lexer.peek() !== Token.Tilde) {
                    throw ParseFailure("expected literal after '*' at line ${lexer.lineNumber}")
                }
            }
            if (lexer.peek() !is Token.Ident && lexer.peek() !== Token.Tilde) {
                if (required) throw ParseFailure("expected variable literal at line ${lexer.lineNumber}")
                return null
            }
            var product = parseLiteral()
            while (true) {
                val hasStar = lexer.peek() === Token.Star
                if (hasStar) lexer.next()
                when (lexer.peek()) {
                    is Token.Ident, Token.Tilde -> {
                        val lit = parseLiteral()
                        if (lit == 0) product = 0
                    }
                    else -> {
                        if (hasStar) throw ParseFailure("expected literal after '*' at line ${lexer.lineNumber}")
                        break
                    }
                }
            }
            return product
        }

        return try {
            while (true) {
                val first = lexer.peek()
                if (first === Token.Eof) break

                if (first is Token.Ident) {
                    lexer.next()
                    if (lexer.peek() !== Token.Colon) {
                        throw ParseFailure("unexpected identifier '${first.name}' at start of statement on line ${lexer.lineNumber}")
                    }
                    lexer.next() // consume ':'
                    when (first.name) {
                        "min" -> {
                            if (hasObjective) throw ParseFailure("duplicate objective statement at line ${lexer.lineNumber}")
                            hasObjective = true
                            maximize = false
                        }
                        "max" -> {
                            if (hasObjective) throw ParseFailure("duplicate objective statement at line ${lexer.lineNumber}")
                            hasObjective = true
                            maximize = true
                        }
                        else -> throw ParseFailure("unsupported OPB header '${first.name}:' at line ${lexer.lineNumber}")
                    }
                    var sum = BigInteger.ZERO
                    while (lexer.peek() !== Token.Semicolon) {
                        if (lexer.peek() === Token.Eof) {
                            throw ParseFailure("unterminated objective statement before EOF")
                        }
                        val coeff = parseSignedInt()
                        val product = parseProductLiterals(required = false)
                        if (product == null) {
                            // Allow constant offset terms in objective (e.g. `min: +3 x1 +5 ;`).
                            if (lexer.peek() !== Token.Semicolon && lexer.peek() !is Token.Sign) {
                                throw ParseFailure("unexpected token after objective constant at line ${lexer.lineNumber}")
                            }
                            sum = sum.add(coeff)
                        } else if (product != 0) {
                            sum = sum.add(coeff)
                        }
                    }
                    lexer.next() // consume ';'
                    objectiveSum = sum
                } else {
                    constraintCount++
                    var lhs = BigInteger.ZERO
                    while (lexer.peek() !is Token.RelOp) {
                        if (lexer.peek() === Token.Eof || lexer.peek() === Token.Semicolon) {
                            throw ParseFailure("constraint #$constraintCount missing relational operator at line ${lexer.lineNumber}")
                        }
                        val coeff = parseSignedInt()
                        val product = parseProductLiterals(required = true)!!
                        if (product != 0) lhs = lhs.add(coeff)
                    }
                    val op = (lexer.next() as Token.RelOp).op
                    val rhs = parseSignedInt()
                    if (lexer.next() !== Token.Semicolon) {
                        throw ParseFailure("expected ';' after constraint #$constraintCount RHS at line ${lexer.lineNumber}")
                    }
                    val cmp = lhs.compareTo(rhs)
                    val holds = when (op) {
                        Op.GE -> cmp >= 0
                        Op.EQ -> cmp == 0
                        Op.LE -> cmp <= 0
                        Op.GT -> cmp > 0
                        Op.LT -> cmp < 0
                    }
                    if (!holds) {
                        return Result.Invalid("OPB constraint #$constraintCount violated: $lhs ${op.symbol} $rhs")
                    }
                }
            }

            if (constraintCount == 0L && !hasObjective) {
                return Result.Unparseable("OPB model has no constraints or objective")
            }

            Result.Valid(
                hasObjective = hasObjective,
                maximize = maximize,
                exactObjective = if (hasObjective) objectiveSum else null,
                trueVariables = seenTrueVars.toList(),
            )
        } catch (e: ValidationFailure) {
            Result.Invalid(e.message ?: "invalid OPB assignment")
        } catch (e: ParseFailure) {
            Result.Unparseable(e.message ?: "unparseable OPB model")
        }
    }

    private class ValidationFailure(message: String) : RuntimeException(message)
    private class ParseFailure(message: String) : RuntimeException(message)

    private enum class Op(val symbol: String) { GE(">="), EQ("="), LE("<="), GT(">"), LT("<") }

    private sealed class Token {
        data class Sign(val ch: Char) : Token()
        data class Digits(val text: String) : Token()
        data class Ident(val name: String) : Token()
        data class RelOp(val op: Op) : Token()
        object Tilde : Token()
        object Star : Token()
        object Colon : Token()
        object Semicolon : Token()
        object Eof : Token()
    }

    private class Lexer(private val reader: BufferedReader) {
        private var line: String? = null
        private var pos: Int = 0
        private var buffered: Token? = null
        var lineNumber: Int = 0
            private set

        fun peek(): Token {
            val existing = buffered
            if (existing != null) return existing
            val tok = readToken()
            buffered = tok
            return tok
        }

        fun next(): Token {
            val tok = peek()
            buffered = null
            return tok
        }

        private fun readToken(): Token {
            while (true) {
                var current = line
                while (current == null || pos >= current.length) {
                    val nextLine = reader.readLine() ?: return Token.Eof
                    lineNumber++
                    var firstNonWs = 0
                    while (firstNonWs < nextLine.length && nextLine[firstNonWs].isWhitespace()) firstNonWs++
                    if (firstNonWs >= nextLine.length || nextLine[firstNonWs] == '*') {
                        current = null
                        continue
                    }
                    line = nextLine
                    pos = firstNonWs
                    current = nextLine
                }

                while (pos < current.length && current[pos].isWhitespace()) pos++
                if (pos >= current.length) {
                    line = null
                    continue
                }

                val c = current[pos]
                return when {
                    c == ';' -> { pos++; Token.Semicolon }
                    c == ':' -> { pos++; Token.Colon }
                    c == '~' -> { pos++; Token.Tilde }
                    c == '*' -> { pos++; Token.Star }
                    c == '+' || c == '-' -> { pos++; Token.Sign(c) }
                    c == '>' -> {
                        if (pos + 1 < current.length && current[pos + 1] == '=') {
                            pos += 2; Token.RelOp(Op.GE)
                        } else {
                            pos++; Token.RelOp(Op.GT)
                        }
                    }
                    c == '<' -> {
                        if (pos + 1 < current.length && current[pos + 1] == '=') {
                            pos += 2; Token.RelOp(Op.LE)
                        } else {
                            pos++; Token.RelOp(Op.LT)
                        }
                    }
                    c == '=' -> {
                        if (pos + 1 < current.length && current[pos + 1] == '=') {
                            throw ParseFailure("unexpected '==' at line $lineNumber")
                        }
                        pos++
                        Token.RelOp(Op.EQ)
                    }
                    c in '0'..'9' -> {
                        val start = pos
                        while (pos < current.length && current[pos] in '0'..'9') pos++
                        if (pos < current.length && (current[pos] == '.' || isIdentStart(current[pos]))) {
                            throw ParseFailure("malformed integer token at line $lineNumber")
                        }
                        Token.Digits(current.substring(start, pos))
                    }
                    isIdentStart(c) -> {
                        val start = pos
                        pos++
                        while (pos < current.length && isIdentPart(current[pos])) pos++
                        Token.Ident(current.substring(start, pos))
                    }
                    else -> throw ParseFailure("unexpected character '$c' at line $lineNumber")
                }
            }
        }

        private fun isIdentStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c == '_'

        private fun isIdentPart(c: Char): Boolean =
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
                c == '_' || c == '[' || c == ']' || c == '{' || c == '}' || c == '^' || c == '.'
    }
}
