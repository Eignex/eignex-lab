package com.eignex.lab.checker

import com.eignex.lab.reference.CorpusFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode

/**
 * Linear MPS points, checked by the MIPLIB 2017 solchecker ([Solchecker]) in exact rational arithmetic against the
 * source as [MpsSource] copies it. The witness is the record's final `v name=value …` line; every variable solchecker
 * reads must be assigned, integrality is exact, and the claimed objective is checked with the rows.
 *
 * The feasibility tolerance is the absolute one the record declares ([Tolerance]). Solchecker scales the tolerance it is
 * given by each row's magnitude, so its acceptance alone is not enough: a point is valid when solchecker accepts it and
 * its largest unscaled violation is within the declared tolerance, and invalid when solchecker rejects it. Between the
 * two it is unknown. There a solver that reads the source's decimals as binary64 can be right about its own numbers and
 * still differ from the exact decimals by rounding, which grows with the row; for the same reason solchecker is never
 * given less than [ROUNDING]. Rejected bounds or constraints are also unknown when a side solchecker takes to be 1e20
 * could be one the source leaves unbounded.
 */
class MpsChecker(private val solchecker: () -> File, private val timeoutMs: Long = TIMEOUT_MS) : FormatChecker {
    override val format = "MPS"
    override val policy = Policies.MPS
    override val checker = "miplib-solchecker"

    override fun check(case: CheckCase, work: File): Verdict {
        fun unsupported(reason: String) = Verdict(LabCheck.UNSUPPORTED, reason, Solchecker.CHECKER_VERSION)
        val tolerance = try {
            Tolerance.of(case.record)
        } catch (e: IllegalArgumentException) {
            return unsupported(e.message.orEmpty())
        }
        val objective = case.claimedObjective
            ?: return Verdict(LabCheck.UNKNOWN, "the record holds no exact claimed objective to check", Solchecker.CHECKER_VERSION)
        val point = try {
            Point.of(case.witness, objective)
        } catch (e: IllegalArgumentException) {
            return unsupported(e.message.orEmpty())
        }
        val model = File(work, "model.mps")
        val magnitudes = try {
            CorpusFiles.open(case.sources.model).bufferedReader(Charsets.ISO_8859_1).use { MpsSource.copy(it, model) }
        } catch (e: MpsSource.Unsupported) {
            return unsupported(e.message.orEmpty())
        }
        val solution = File(work, "point.sol").apply { writeText(point.text) }
        val binary = solchecker()
        val sha = sha256(binary)
        val linear = tolerance.max(ROUNDING).toPlainString()
        val run = BoundedToolProcess.run(listOf(binary.path, model.path, solution.path, linear, "0"), work,
            ToolLimits(CPU_SECONDS, timeoutMs), inputs = listOf(model, solution))
        val diagnostic = "command: ${binary.path} model.mps point.sol $linear 0 (declared absolute tolerance " +
            "${tolerance.toPlainString()})\nexit ${run.exit ?: "none (killed)"} after ${run.elapsedMs} ms; output: ${run.tail(12)}"
        fun verdict(state: String, reason: String) = Verdict(state, reason, Solchecker.CHECKER_VERSION, sha,
            diagnostic = diagnostic, resourceReceipts = listOfNotNull(run.resources))
        if (run.timedOut) return verdict(LabCheck.NOT_RUN, "solchecker did not finish within ${timeoutMs / 1000} s")
        if (run.resources?.qualified() != true) return verdict(LabCheck.NOT_RUN, "solchecker's resource envelope was incomplete or exceeded")
        if ("Read MPS: 0" in run.stdout) return verdict(LabCheck.UNSUPPORTED, "solchecker cannot read this source: ${run.stderr.trim()}")
        val size = SIZE.find(run.stdout)
        val checked = CHECK.find(run.stdout)
        val violated = VIOLATIONS.find(run.stdout)
        if (run.exit != 0 || size == null || checked == null || violated == null) {
            return verdict(LabCheck.UNKNOWN, "solchecker could not decide (exit ${run.exit}): ${run.tail()}")
        }
        val variables = size.groupValues[1].toInt()
        if ("unexpected variable" in run.stderr || variables != point.variables) {
            return verdict(LabCheck.UNKNOWN, "the witness's ${point.variables} names are not the $variables variables solchecker read")
        }
        val (integral, feasible, priced) = checked.destructured
        // Solchecker prints violations rounded to 16 digits.
        fun within(printed: String) = printed.toBigDecimal().multiply(PRINTED) <= tolerance
        // No bound or row activity can reach a side solchecker takes to be finite only because it has no infinity.
        val bounded = magnitudes.plain && point.magnitude.multiply(magnitudes.coefficient) < MpsSource.INFINITY
        val violations = "largest violation ${violated.groupValues[1]} in bounds and constraints, ${violated.groupValues[2]} in the objective"
        val failed = listOfNotNull("integrality".takeIf { integral != "1" }, "the bounds or constraints".takeIf { feasible != "1" && bounded },
            "the objective".takeIf { priced != "1" })
        return when {
            failed.isNotEmpty() -> verdict(LabCheck.INVALID, "solchecker rejected ${failed.joinToString(" and ")}: $violations")
            feasible != "1" -> verdict(LabCheck.UNKNOWN, "solchecker rejected the bounds or constraints, but the model or point has " +
                "magnitudes where it and MPS solvers differ: $violations")
            within(violated.groupValues[1]) && within(violated.groupValues[2]) -> verdict(LabCheck.VALID, "solchecker accepted the point and its objective: $violations")
            else -> verdict(LabCheck.UNKNOWN, "solchecker accepted the point only under its scaled tolerance: $violations, " +
                "over the declared ${tolerance.toPlainString()}")
        }
    }

    /** A witness as solchecker's SOL file, with the number of [variables] it assigns and the sum of their [magnitude]s. */
    internal class Point(val text: String, val variables: Int, val magnitude: BigDecimal) {
        companion object {
            private val NUMBER = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?|[+-]?[0-9]+/[0-9]+")
            private val SPACE = Regex("\\s+")
            private val MAGNITUDE = MathContext(20, RoundingMode.UP)

            /** The longest number the patched solchecker reads. */
            const val MAX_NUMBER = 4095

            /** Throws [IllegalArgumentException], saying why, on a value solchecker cannot read exactly. */
            fun of(witness: String, objective: String): Point {
                val tokens = witness.trim().split(SPACE)
                require(tokens.first() == "v") { "the witness is not a `v name=value` line" }
                val seen = HashSet<String>()
                var magnitude = BigDecimal.ZERO
                val text = buildString {
                    append("=obj= ").append(decimal(objective)).append('\n')
                    for (token in tokens.drop(1)) {
                        val at = token.lastIndexOf('=')
                        require(at > 0) { "the witness has a malformed coordinate ${token.take(64)}" }
                        val name = token.substring(0, at)
                        require(name.length < 256 && name != "=obj=" && name != "=infeas=") { "solchecker cannot read the variable name ${name.take(64)}" }
                        require(seen.add(name)) { "the witness assigns ${name.take(64)} twice" }
                        val value = decimal(token.substring(at + 1))
                        // Rounded up: the sum is only ever compared with a limit.
                        magnitude = magnitude.add(BigDecimal(value).abs(), MAGNITUDE)
                        append(name).append(' ').append(value).append('\n')
                    }
                }
                return Point(text, seen.size, magnitude)
            }

            /** [text], a decimal or a fraction, as the plain decimal it equals. */
            fun decimal(text: String): String {
                require(NUMBER.matches(text)) { "the value ${text.take(64)} is not a number" }
                val value = try {
                    if ('/' in text) BigDecimal(BigInteger(text.substringBefore('/'))).divide(BigDecimal(text.substringAfter('/')))
                    else BigDecimal(text)
                } catch (e: ArithmeticException) {
                    throw IllegalArgumentException("the value ${text.take(64)} has no exact decimal, the only number solchecker reads", e)
                }.stripTrailingZeros()
                // Bounding the scale first keeps a huge exponent from being written out.
                require(value.scale() in -MAX_NUMBER..MAX_NUMBER && value.toPlainString().length <= MAX_NUMBER) {
                    "the value ${text.take(64)} is over $MAX_NUMBER characters, solchecker's input limit"
                }
                return value.toPlainString()
            }
        }
    }

    /** The absolute feasibility tolerance a record's effective `numericalSemantics` declares. */
    internal object Tolerance {
        /** Throws [IllegalArgumentException], saying why, on semantics solchecker does not implement. */
        fun of(record: JsonObject): BigDecimal {
            val semantics = record["numericalSemantics"] as? JsonObject
                ?: ((record["stats"] as? JsonObject)?.get("numericalSemantics") as? JsonPrimitive)
                    ?.let { runCatching { Json.parseToJsonElement(it.content) }.getOrNull() as? JsonObject }
            val effective = semantics?.get("effective") as? JsonObject
            val slack = effective?.get("feasibilityTolerance") as? JsonObject
            requireNotNull(slack) { "the record declares no numerical semantics, so no tolerance to check it under" }
            fun range(name: String) = (effective[name] as? JsonObject)?.let { it.rational("lower") to it.rational("upper") }
            require(range("undeclaredIntegers") == ("0" to "1") && range("undeclaredReals") == ("0" to null)) {
                "the record declares default bounds other than solchecker's"
            }
            require(effective.text("integrality") == "exact" && effective.text("objective") == "exact") {
                "the record declares integrality or an objective that is not exact"
            }
            require(slack.rational("relative") == "0") { "the record declares a relative feasibility tolerance" }
            val absolute = BigDecimal(requireNotNull(slack.rational("absolute")) { "the record declares no absolute feasibility tolerance" })
            require(absolute.signum() >= 0) { "the record declares a negative feasibility tolerance" }
            return absolute
        }

        private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

        private fun JsonObject.rational(name: String): String? = text(name)?.let(Point::decimal)
    }

    companion object {
        const val CPU_SECONDS = 60L
        const val TIMEOUT_MS = 65_000L

        /** The least relative tolerance solchecker is given: well above binary64 rounding summed along a row. */
        private val ROUNDING = BigDecimal("0.000000001")

        /** Bounds the exact violation above by its 16 printed digits. */
        private val PRINTED = BigDecimal("1.00000000000001")
        private val SIZE = Regex("""MIP has (\d+) vars""")
        private val CHECK = Regex("""Check SOL: Integrality (\d) Constraints (\d) Objective (\d)""")
        private val VIOLATIONS = Regex("""Maximum violations: Integrality \S+ Constraints ([0-9.e+-]+) Objective ([0-9.e+-]+)""")
    }
}
