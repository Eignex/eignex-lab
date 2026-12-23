package com.eignex.lab.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** One per-query contradiction between two solvers on an incremental SMT-LIB benchmark (1-indexed query). */
@Serializable
data class QueryDisagreement(
    val queryIndex: Int,
    val first: String,
    val second: String,
)

/**
 * Per-query response sequence for an incremental (multi-query) SMT-LIB benchmark.
 *
 * Responses are stored compactly using one character per answered `(check-sat)` / `(check-sat-assuming)` command:
 * `'s'` = `sat`, `'u'` = `unsat`, `'?'` = `unknown`. Under SMT-COMP incremental track rules, a solver's progress
 * within budget is measured by [solvedQueries] (responses that are `sat` or `unsat`), and any shared prefix index
 * where one solver reports `sat` and another reports `unsat` is a soundness disagreement.
 */
@Serializable
data class IncrementalTranscript(
    val responses: String,
    /** Total `(check-sat)` / `(check-sat-assuming)` queries in the benchmark script, when known. */
    val totalQueries: Int? = null,
) {
    init {
        require(responses.all { it == SAT || it == UNSAT || it == UNKNOWN }) {
            "incremental SMT-LIB transcript must contain only 's', 'u', or '?'"
        }
        require(totalQueries == null || totalQueries >= 0) {
            "totalQueries must be non-negative"
        }
    }

    val answeredQueries: Int get() = responses.length
    val solvedQueries: Int get() = responses.count { it == SAT || it == UNSAT }
    val satQueries: Int get() = responses.count { it == SAT }
    val unsatQueries: Int get() = responses.count { it == UNSAT }
    val unknownQueries: Int get() = responses.count { it == UNKNOWN }

    /** True when every query in the script was answered with `sat` or `unsat`. */
    val complete: Boolean
        get() = totalQueries != null && totalQueries > 0 && answeredQueries == totalQueries && unknownQueries == 0

    /** Compact label for UI and summaries, e.g. `12/20 queries` or `12 queries`. */
    fun label(): String =
        if (totalQueries != null) "$solvedQueries/$totalQueries queries" else "$solvedQueries queries"

    /** Detailed breakdown for tooltips/titles. */
    fun detail(): String = buildString {
        append(label())
        if (answeredQueries > 0) {
            append(" (")
            append(satQueries).append(" sat, ")
            append(unsatQueries).append(" unsat")
            if (unknownQueries > 0) append(", ").append(unknownQueries).append(" unknown")
            append(")")
        }
    }

    /** Every 1-indexed query where [this] and [other] contradict each other (`sat` vs `unsat`). */
    fun disagreements(other: IncrementalTranscript): List<QueryDisagreement> {
        val n = minOf(responses.length, other.responses.length)
        val out = ArrayList<QueryDisagreement>()
        for (i in 0 until n) {
            val a = responses[i]
            val b = other.responses[i]
            if ((a == SAT && b == UNSAT) || (a == UNSAT && b == SAT)) {
                out += QueryDisagreement(i + 1, word(a), word(b))
            }
        }
        return out
    }

    /** Return a copy with the 0-indexed positions in [indices] masked to `'?'` (disputed/untrusted). */
    fun maskDisputed(indices: Set<Int>): IncrementalTranscript {
        if (indices.isEmpty()) return this
        val chars = responses.toCharArray()
        var changed = false
        for (i in indices) {
            if (i in chars.indices && chars[i] != UNKNOWN) {
                chars[i] = UNKNOWN
                changed = true
            }
        }
        return if (changed) copy(responses = String(chars)) else this
    }

    companion object {
        const val SAT = 's'
        const val UNSAT = 'u'
        const val UNKNOWN = '?'

        const val STAT_INCREMENTAL = "smtIncremental"
        const val STAT_RESPONSES = "smtIncrementalResponses"
        const val STAT_TOTAL_QUERIES = "smtIncrementalTotalQueries"
        const val STAT_SOLVED_QUERIES = "smtIncrementalSolvedQueries"
        const val STAT_ANSWERED_QUERIES = "smtIncrementalAnsweredQueries"
        const val STAT_SAT_QUERIES = "smtIncrementalSatQueries"
        const val STAT_UNSAT_QUERIES = "smtIncrementalUnsatQueries"
        const val STAT_UNKNOWN_QUERIES = "smtIncrementalUnknownQueries"

        fun word(code: Char): String = when (code) {
            SAT -> "sat"
            UNSAT -> "unsat"
            UNKNOWN -> "unknown"
            else -> error("unknown verdict code '$code'")
        }

        fun encode(verdicts: Iterable<String>): String = buildString {
            for (v in verdicts) {
                when (v.trim().lowercase()) {
                    "sat" -> append(SAT)
                    "unsat" -> append(UNSAT)
                    "unknown" -> append(UNKNOWN)
                    else -> throw IllegalArgumentException("unsupported incremental SMT verdict '$v'")
                }
            }
        }

        /**
         * Parse either compact (`"su?s"`), delimited (`"sat,unsat,unknown,sat"` / whitespace-separated),
         * or JSON array (`["sat","unsat"]`) response strings. Returns null on malformed input.
         */
        fun parseResponses(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.startsWith("[")) {
                val array = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() as? JsonArray ?: return null
                val out = StringBuilder(array.size)
                for (el in array) {
                    val word = (el as? JsonPrimitive)?.content?.trim()?.lowercase() ?: return null
                    out.append(codeForWord(word) ?: return null)
                }
                return out.toString()
            }
            if (trimmed.all { it == SAT || it == UNSAT || it == UNKNOWN }) return trimmed
            val tokens = trimmed.split(',', ' ', '\t', '\n', '\r').filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return ""
            val out = StringBuilder(tokens.size)
            for (token in tokens) {
                out.append(codeForWord(token.lowercase()) ?: return null)
            }
            return out.toString()
        }

        private fun codeForWord(word: String): Char? = when (word) {
            "sat", "s" -> SAT
            "unsat", "u" -> UNSAT
            "unknown", "?" -> UNKNOWN
            else -> null
        }

        /** Read an [IncrementalTranscript] from case record `stats`, or null when the record is single-query. */
        fun fromStats(stat: (String) -> String?): IncrementalTranscript? {
            val rawResponses = stat(STAT_RESPONSES)
            val total = stat(STAT_TOTAL_QUERIES)?.toIntOrNull()?.takeIf { it >= 0 }
            val flagged = stat(STAT_INCREMENTAL) == "true"
            if (rawResponses == null && !flagged) return null
            val responses = if (rawResponses != null) parseResponses(rawResponses) ?: return null else ""
            if (!flagged && responses.length <= 1 && (total == null || total <= 1)) return null
            return IncrementalTranscript(responses, total)
        }

        /** Format a list of query disagreements between [firstName] and [secondName] into one concise reason string. */
        fun describeDisagreements(firstName: String, secondName: String, diffs: List<QueryDisagreement>): String {
            require(diffs.isNotEmpty())
            val first = diffs.first()
            return if (diffs.size == 1) {
                "query #${first.queryIndex}: $firstName says ${first.first}, $secondName says ${first.second}"
            } else {
                "${diffs.size} query disagreements (first at query #${first.queryIndex}: $firstName says ${first.first}, $secondName says ${first.second})"
            }
        }
    }
}
