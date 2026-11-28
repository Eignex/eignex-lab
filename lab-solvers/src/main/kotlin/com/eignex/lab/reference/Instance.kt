package com.eignex.lab.reference

import com.eignex.lab.checker.*

import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** The source formats a reference solver reads, named in solver-v1 records. */
enum class Format { MINIZINC, XCSP3, DIMACS, OPB, WCNF, SMTLIB, MPS }

/**
 * One problem as the repository manifest resolves it: its [model] file (plain or zstd-compressed), the
 * MiniZinc [data] file, and the [includeDirs] its collection ships for `minizinc -I`.
 */
data class Instance(
    val name: String,
    val format: Format,
    val model: File,
    val data: File? = null,
    val includeDirs: List<File> = emptyList(),
)

/** How long a reference solver may run. */
data class Budget(val timeoutMillis: Long)

/**
 * One reference solve: verdict, objective, proof, timings, the solver's stats and its raw output. [assignment] is the
 * solution a solver returned as `name value` lines, kept beside the record so the verdict can be checked again.
 */
data class ReferenceResult(
    val feasible: Boolean?,
    val objective: Double?,
    val timeToBestMs: Long?,
    val timeToFirstFeasibleMs: Long? = null,
    val proven: Boolean,
    val stats: Map<String, String>,
    val rawOutput: String,
    val command: String,
    val assignment: String? = null,
    /** Subprocess wall-clock duration, including launch and output consumption; null when unavailable. */
    val elapsedMs: Long? = null,
    val exactObjective: String? = null,
)

fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }

/** The `solveTime` stat in milliseconds, when a solver reported a usable one. */
fun solveTimeMs(stats: Map<String, String>): Long? = stats["solveTime"]?.toDoubleOrNull()
    ?.takeIf { it.isFinite() && it >= 0 }?.let { (it * 1000).toLong() }
