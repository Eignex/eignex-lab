package com.eignex.lab.checker

import java.io.BufferedReader
import java.io.File
import java.math.BigDecimal

/**
 * Copies an MPS source for solchecker, refusing what solchecker 1.0.4 would silently read as a different model. The one
 * line it adds repeats a `UP … 1` bound after a later lower bound of the same column: solchecker otherwise drops that
 * upper bound from an integer column. Everything else is copied as written, and nothing is evaluated here. Sources
 * solchecker rejects itself, such as one without an `RHS` section, are left for it to reject.
 */
internal object MpsSource {
    /** Thrown for a source solchecker would misread. */
    class Unsupported(message: String) : Exception(message)

    /**
     * What a source says about magnitudes: its largest coefficient, and whether it is [plain], with no constraint side
     * or bound that is an infinity marker on the wrong side and no coefficient so small that solvers read it as zero.
     */
    class Magnitudes(val coefficient: BigDecimal, val plain: Boolean)

    /** The finite bound solchecker gives an unbounded side, and the magnitude at which MPS writers mean no bound. */
    val INFINITY = BigDecimal("1e20")
    private val NEGLIGIBLE = BigDecimal("1e-16")

    private const val MAX_LINE = 1000
    private const val MAX_NAME = 255
    private const val MAX_EXPONENT = 1000
    private val SPACE = Regex("[ \\t]+")
    private val NUMBER = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE]([+-]?[0-9]{1,6}))?")
    private val SECTIONS = setOf("NAME", "OBJSENSE", "ROWS", "LAZYCONS", "COLUMNS", "RHS", "RANGES", "BOUNDS", "INDICATORS", "ENDATA")
    private val VALUED = setOf("LO", "UP", "FX", "LI", "UI")
    private val VALUELESS = setOf("FR", "MI", "PL", "BV")
    private val LOWER = setOf("LO", "LI", "MI")
    private val UPPER = setOf("UP", "UI", "PL")

    /** Copy [source] to [target]; throws [Unsupported], saying why, on a source solchecker would misread. */
    fun copy(source: BufferedReader, target: File): Magnitudes =
        target.bufferedWriter(Charsets.US_ASCII).use { out -> Reader(source) { out.write(it); out.write("\n") }.read() }

    private class Bounds(var lower: Boolean = false, var upper: Boolean = false, var upperOne: String? = null, var negativeUpper: Boolean = false)

    private class Reader(private val source: BufferedReader, private val emit: (String) -> Unit) {
        private var section = ""
        private var objective: String? = null
        private var column: String? = null
        private val columns = HashSet<String>()
        private val costed = HashSet<String>()
        private val vectors = HashMap<String, String>()
        private val vectorRows = HashMap<String, HashSet<String>>()
        private val bounds = HashMap<String, Bounds>()
        private var coefficient = BigDecimal.ONE
        private var plain = true

        fun read(): Magnitudes {
            while (section != "ENDATA") {
                val line = source.readLine() ?: break
                if (line.length > MAX_LINE) refuse("has a line over $MAX_LINE characters")
                if (line.any { it != '\t' && it.code !in 32..126 }) refuse("has a character outside printable ASCII")
                emit(line)
                if (line.isBlank() || line.startsWith("*")) continue
                val fields = line.trim().split(SPACE)
                if (fields.any { it.length > MAX_NAME }) refuse("has a field over $MAX_NAME characters")
                if (fields.any { it.startsWith("$") }) refuse("has a `$` comment inside a line")
                if (line[0] != ' ' && line[0] != '\t') {
                    if (fields[0] !in SECTIONS) refuse("has a section ${fields[0].take(40)}")
                    section = fields[0]
                } else data(line, fields)
            }
            bounds.entries.firstOrNull { it.value.negativeUpper && !it.value.lower }?.let {
                refuse("gives ${it.key} a negative upper bound and no lower bound")
            }
            return Magnitudes(coefficient, plain)
        }

        private fun data(line: String, fields: List<String>) {
            when (section) {
                "ROWS" -> if (objective == null && fields[0] == "N") objective = fields.getOrNull(1)
                "COLUMNS" -> column(fields)
                "RHS", "RANGES" -> vector(fields)
                "BOUNDS" -> bound(line, fields)
            }
        }

        private fun column(fields: List<String>) {
            if (fields.any { it.trim('\'').equals("MARKER", ignoreCase = true) }) {
                if (fields.size != 3 || fields[1] != "'MARKER'" || fields[2] !in setOf("'INTORG'", "'INTEND'")) refuse("has an unfamiliar MARKER line")
                return
            }
            if (fields.size != 3 && fields.size != 5) refuse("has a COLUMNS line of ${fields.size} fields")
            if (fields[0] != column) {
                if (!columns.add(fields[0])) refuse("lists column ${fields[0]} in two places")
                column = fields[0]
            }
            for (i in 1 until fields.size step 2) {
                val magnitude = number(fields[i + 1]).abs()
                coefficient = coefficient.max(magnitude)
                if (magnitude.signum() != 0 && magnitude <= NEGLIGIBLE) plain = false
                if (fields[i] == objective && !costed.add(fields[0])) refuse("gives column ${fields[0]} two objective coefficients")
            }
        }

        private fun vector(fields: List<String>) {
            if (fields.size !in 2..5) refuse("has a $section line of ${fields.size} fields")
            val named = fields.size % 2
            oneVector(if (named == 1) fields[0] else "")
            for (i in named until fields.size step 2) {
                if (fields[i] == objective) refuse("has an objective constant")
                if (!vectorRows.getOrPut(section) { HashSet() }.add(fields[i])) refuse("gives row ${fields[i]} two $section values")
                if (number(fields[i + 1]).abs() >= INFINITY) plain = false
            }
        }

        private fun bound(line: String, fields: List<String>) {
            val type = fields[0]
            val named = when {
                type in VALUED && fields.size in 3..4 -> fields.size == 4
                type in VALUELESS && fields.size in 2..4 -> fields.size > 2
                else -> refuse("has a $type bound of ${fields.size} fields")
            }
            oneVector(if (named) fields[1] else "")
            val name = fields[if (named) 2 else 1]
            val value = if (type in VALUED || fields.size == 4) number(fields.last()) else null
            if (value != null && ((type !in UPPER && value >= INFINITY) || (type !in LOWER && value <= INFINITY.negate()))) plain = false
            val seen = bounds.getOrPut(name) { Bounds() }
            if ((type !in UPPER && seen.lower) || (type !in LOWER && seen.upper)) refuse("bounds column $name twice on one side")
            if (type !in UPPER) seen.lower = true
            if (type !in LOWER) seen.upper = true
            if (type == "UP" && value!!.signum() < 0) seen.negativeUpper = true
            if (type == "UP" && value!!.compareTo(BigDecimal.ONE) == 0) seen.upperOne = line
            else if (type in LOWER) seen.upperOne?.let(emit)
        }

        private fun oneVector(name: String) {
            if (vectors.getOrPut(section) { name } != name) refuse("has several $section vectors")
        }

        private fun number(text: String): BigDecimal {
            val match = NUMBER.matchEntire(text) ?: refuse("has the value ${text.take(40)}, which is not a decimal")
            val exponent = match.groupValues[1]
            if (exponent.isNotEmpty() && exponent.toInt() !in -MAX_EXPONENT..MAX_EXPONENT) refuse("has the value ${text.take(40)}, whose exponent is too large")
            return BigDecimal(text)
        }

        private fun refuse(what: String): Nothing = throw Unsupported("the MPS source $what, which solchecker would misread")
    }
}
