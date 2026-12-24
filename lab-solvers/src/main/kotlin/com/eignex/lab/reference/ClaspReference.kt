package com.eignex.lab.reference

import com.eignex.lab.domain.*

import java.io.BufferedReader
import java.io.Writer
import java.math.BigInteger
import kotlin.math.abs

/**
 * DIMACS and OPB reference adapter for clasp in the [IMAGE] container. Instances stream
 * on stdin; OPB receives a synthesized problem header when absent. Containers have
 * memory limits, a deadline watchdog and label-based cleanup.
 */
object ClaspReference {
    const val IMAGE = "eignex-lab-clasp:latest"

    /** Label on every reference container, so stragglers can be reaped (`docker kill --filter label`). */
    const val CONTAINER_LABEL = "eignex-lab-clasp-ref"

    private val docker = DockerReference(IMAGE, CONTAINER_LABEL, "clasp")

    /** Solve [instance] (DIMACS, OPB or WCNF) with clasp under [budget], single-threaded. Uses a native `clasp`
     *  binary when present (or configured via `LAB_CLASP`), else the [IMAGE] container. The instance is streamed
     *  on stdin (OPB and WCNF get their problem line synthesized first). Objective sense is always minimise for
     *  OPB (clasp's only PB mode); DIMACS has none — both report `maximize=false`. */
    fun run(instance: Instance, budget: Budget, binary: String? = null): ReferenceResult {
        val started = System.nanoTime()
        val native = resolveNative(binary)
        val identity = if (native != null) ReferenceIdentity.native(native.path, budget.timeoutMillis)
            else ReferenceIdentity.image(IMAGE, budget.timeoutMillis)
        val file = instance.model
        // Streamed, never held: a MaxSAT instance can be gigabytes of text, and several run at once.
        val input = ClaspInput.of(instance.format) { CorpusFiles.open(file).bufferedReader() }
        val remaining = budget.timeoutMillis - (System.nanoTime() - started) / 1_000_000
        check(remaining > 0) { "clasp identity exhausted the reference case budget" }
        val timeoutSec = (remaining / 1000).coerceAtLeast(1)
        val arguments = listOf(
            "--time-limit=$timeoutSec",
            "--parallel-mode=1",
            // No models: on a large MaxSAT instance every improving model is gigabytes of `v` lines, and the
            // reference reads only the status and `o` lines.
            "--quiet=2,0",
        )
        val (stdout, cmd) = if (native != null) {
            val cmd = listOf(identity.executable) + arguments
            NativeReference.exec(cmd, remaining, input::writeTo).first to cmd
        } else {
            val pinned = DockerReference(identity.executable, CONTAINER_LABEL, "clasp")
            val name = docker.containerName()
            val cmd = pinned.command(name, arguments = arguments, interactive = true)
            pinned.exec(cmd, name, remaining, input::writeTo).stdout to cmd
        }
        val result = parse(stdout, (System.nanoTime() - started) / 1_000_000, cmd)
        return result.copy(stats = result.stats + identity.stats +
            ("referenceVersion" to "${identity.stats.getValue("referenceVersion")}|--parallel-mode=1,--quiet=2,0|clasp-reference-v1"))
    }

    private fun resolveNative(override: String?): java.io.File? {
        val explicit = override ?: System.getenv("LAB_CLASP")?.takeIf { it.isNotBlank() }
        return if (explicit != null) ReferenceIdentity.executable(explicit) else ReferenceIdentity.findExecutable("clasp")
    }

    /** clasp's status is a `s <STATUS>` line; a PB optimisation streams incumbents as `o <cost>` lines
     *  (the last is the best/optimum). Map to the [ReferenceResult] the reference sweep scores. */
    fun parse(stdout: String, elapsedMs: Long, cmd: List<String>): ReferenceResult {
        val lines = stdout.lineSequence().map { it.trim() }.toList()
        val status = lines.lastOrNull { it.startsWith("s ") }?.removePrefix("s ")?.trim()
        val bestObjective = lines.filter { it.startsWith("o ") }
            .mapNotNull { ExactObjective.parse(it.removePrefix("o ").trim()) }
            .lastOrNull()
        val feasible = when (status) {
            "OPTIMUM FOUND", "SATISFIABLE" -> true
            "UNSATISFIABLE" -> false
            else -> null
        }
        // clasp is complete, so a decision instance (no `o` lines ⇒ it wasn't optimising) is *decided* by
        // a model: SAT is proven. A `SATISFIABLE` with `o` lines is an optimisation that found an incumbent
        // but timed out before proving optimum.
        val optimising = bestObjective != null
        val proven = when (status) {
            "OPTIMUM FOUND", "UNSATISFIABLE" -> true
            "SATISFIABLE" -> !optimising
            else -> false
        }
        val timeMs = elapsedMs.takeIf { feasible == true }
        return ReferenceResult(
            feasible = feasible,
            objective = bestObjective?.approximate().takeIf { feasible == true },
            exactObjective = bestObjective?.toString().takeIf { feasible == true },
            elapsedMs = elapsedMs,
            timeToBestMs = timeMs,
            timeToFirstFeasibleMs = timeMs,
            proven = proven,
            // Seconds, so [BenchCli.solveReference] derives the proof/first-feasible time uniformly.
            stats = mapOf("solveTime" to (elapsedMs / 1000.0).toString(), "maximize" to "false"),
            rawOutput = stdout,
            command = cmd.joinToString(" "),
        )
    }

    /**
     * An instance as clasp reads it, written in two passes over [open]: the first works out the problem line a
     * file without one needs, the second streams the body through, so the instance is never held in memory.
     */
    class ClaspInput private constructor(
        private val open: () -> BufferedReader,
        private val header: String?,
        /** A line that ends the instance: it and everything after it stay out. */
        private val end: (String) -> Boolean = { false },
        private val line: (String) -> String?,
    ) {
        fun writeTo(out: Writer) {
            if (header != null) {
                out.write(header)
                out.write("\n")
            }
            open().useLines { lines ->
                for (raw in lines) {
                    if (end(raw)) break
                    val written = line(raw) ?: continue
                    out.write(written)
                    out.write("\n")
                }
            }
        }

        companion object {
            fun of(format: Format, open: () -> BufferedReader): ClaspInput = when (format) {
                // The PB24/PB25 normalizer adds `#equal=` and `intsize=` to the problem line, which clasp 3.3
                // refuses as a parse error on line 1; it reads the line without them.
                Format.OPB -> ClaspInput(open, opbHeader(open)) { line ->
                    if (PROBLEM_LINE.containsMatchIn(line)) line.replace(UNREAD_FIELDS, "") else line
                }

                Format.WCNF -> wcnf(open)

                // SATLIB's random-3SAT files close with a `%` line and then a lone `0`, which clasp reads as an
                // empty clause, making every one of them unsatisfiable. `%` ends the formula.
                else -> ClaspInput(open, null, end = { it.trim() == "%" }) { it }
            }

            private fun opbHeader(open: () -> BufferedReader): String? = open().useLines { lines ->
                var nVar = 0
                var nCon = 0
                for (line in lines) {
                    if (PROBLEM_LINE.containsMatchIn(line)) return@useLines null
                    val t = line.trim()
                    // A comment names no variable and holds no constraint, whatever its text says.
                    if (t.startsWith("*")) continue
                    VARIABLE.findAll(line).forEach {
                        val index = requireNotNull(it.groupValues[1].toIntOrNull()) {
                            "OPB variable ${it.value.take(32)} exceeds the variable indices clasp reads"
                        }
                        nVar = maxOf(nVar, index)
                    }
                    if (t.endsWith(";") && !t.startsWith("min:") && !t.startsWith("max:")) nCon++
                }
                "* #variable= $nVar #constraint= $nCon"
            }

            private fun wcnf(open: () -> BufferedReader): ClaspInput {
                var classic = false
                var maxVar = 0
                var clauses = 0
                var softTotal = BigInteger.ZERO
                open().useLines { lines ->
                    for (raw in lines) {
                        if (WCNF_PROBLEM_LINE.containsMatchIn(raw)) {
                            classic = true
                            break
                        }
                        val clause = raw.trim()
                        if (clause.isEmpty() || clause.startsWith("c")) continue
                        clauses++
                        val tokens = clause.split(WHITESPACE)
                        if (tokens[0] != "h") softTotal += tokens[0].toBigInteger()
                        for (literal in tokens.drop(1)) maxVar = maxOf(maxVar, abs(literal.toInt()))
                    }
                }
                if (classic) return ClaspInput(open, null) { it }
                val top = softTotal + BigInteger.ONE
                return ClaspInput(open, "p wcnf $maxVar $clauses $top") { raw ->
                    val clause = raw.trim()
                    when {
                        clause.isEmpty() || clause.startsWith("c") -> null
                        // Any whitespace separates `h` from the clause, as it does the clause's other tokens.
                        clause.length > 1 && clause[0] == 'h' && clause[1].isWhitespace() -> "$top ${clause.substring(1).trimStart()}"
                        else -> clause
                    }
                }
            }
        }
    }

    private val WCNF_PROBLEM_LINE = Regex("""(?m)^\s*p\s+wcnf\b""")

    private val PROBLEM_LINE = Regex("""(?m)^\s*\*\s*#variable=""")

    /** Problem-line fields the PB competition normalizer writes and clasp does not read. */
    private val UNREAD_FIELDS = Regex("""\s+(#equal|intsize)=\s*\d+""")
    private val VARIABLE = Regex("""x(\d+)""")
    private val WHITESPACE = Regex("""\s+""")
}
