package com.eignex.lab.reference

import java.io.File
import java.io.Reader

/**
 * Lightweight SMT-LIB2 scanner for counting top-level `(check-sat)` and `(check-sat-assuming ...)` queries
 * and parsing top-level solver response streams without being fooled by comments, string literals, quoted
 * symbols, or nested S-expressions (such as model blocks).
 */
object SmtLibScript {
    private const val CHECK_SAT = "check-sat"
    private const val CHECK_SAT_ASSUMING = "check-sat-assuming"
    private val STACK_COMMANDS = setOf("push", "pop", "reset-assertions", CHECK_SAT_ASSUMING)

    /** Count top-level `(check-sat)` and `(check-sat-assuming ...)` commands in an SMT-LIB2 file. */
    fun countCheckSats(file: File): Int = file.bufferedReader().use(::countCheckSats)

    /** Count top-level `(check-sat)` and `(check-sat-assuming ...)` commands from [text]. */
    fun countCheckSats(text: String): Int = countCheckSats(text.reader())

    /** Whether [file] contains any top-level stack/assumption command (`push`, `pop`, `reset-assertions`, `check-sat-assuming`). */
    fun hasStackCommands(file: File): Boolean = file.bufferedReader().use(::hasStackCommands)

    /** Whether [text] contains any top-level stack/assumption command. */
    fun hasStackCommands(text: String): Boolean = hasStackCommands(text.reader())

    /** Whether [file] contains more than one top-level check-sat query. */
    fun isIncremental(file: File): Boolean = countCheckSats(file) > 1

    fun countCheckSats(reader: Reader): Int {
        var count = 0
        forEachTopLevelCommand(reader) { word ->
            if (word == CHECK_SAT || word == CHECK_SAT_ASSUMING) count++
        }
        return count
    }

    fun hasStackCommands(reader: Reader): Boolean {
        var found = false
        forEachTopLevelCommand(reader) { word ->
            if (word in STACK_COMMANDS) found = true
        }
        return found
    }

    private fun forEachTopLevelCommand(reader: Reader, onCommand: (String) -> Unit) {
        var depth = 0
        var expectCommand = false
        val token = StringBuilder()

        fun flushToken() {
            if (token.isEmpty()) return
            if (expectCommand) {
                onCommand(token.toString())
                expectCommand = false
            }
            token.setLength(0)
        }

        var ch = reader.read()
        while (ch != -1) {
            val c = ch.toChar()
            when {
                c == ';' -> {
                    flushToken()
                    while (ch != -1 && ch != '\n'.code) ch = reader.read()
                }
                c == '"' -> {
                    flushToken()
                    expectCommand = false
                    ch = reader.read()
                    while (ch != -1) {
                        if (ch == '"'.code) {
                            val next = reader.read()
                            if (next == '"'.code) {
                                ch = reader.read()
                                continue
                            }
                            ch = next
                            break
                        }
                        ch = reader.read()
                    }
                    continue
                }
                c == '|' -> {
                    flushToken()
                    val quoted = StringBuilder()
                    ch = reader.read()
                    while (ch != -1 && ch != '|'.code) {
                        quoted.append(ch.toChar())
                        ch = reader.read()
                    }
                    if (expectCommand) {
                        onCommand(quoted.toString())
                        expectCommand = false
                    }
                }
                c == '(' -> {
                    flushToken()
                    depth++
                    expectCommand = depth == 1
                }
                c == ')' -> {
                    flushToken()
                    if (depth > 0) depth--
                    expectCommand = false
                }
                c.isWhitespace() -> flushToken()
                else -> if (expectCommand) token.append(c)
            }
            ch = reader.read()
        }
        flushToken()
    }

    /** Parsed top-level response stream from an SMT-LIB solver's stdout. */
    data class ParsedOutput(
        /** Ordered top-level `sat`, `unsat`, `unknown` verdicts recorded before any top-level error or timeout. */
        val responses: List<String>,
        val hasError: Boolean,
        val hasTimeout: Boolean,
    )

    /**
     * Extract top-level `sat`, `unsat`, `unknown`, `timeout`, and `(error ...)` responses from solver stdout.
     * Nested S-expressions (such as `(define-fun ...)` models) are skipped via paren-depth tracking so symbol
     * names inside models cannot be mistaken for `(check-sat)` verdicts.
     */
    fun parseOutput(stdout: String): ParsedOutput {
        val responses = ArrayList<String>()
        var hasError = false
        var hasTimeout = false
        var depth = 0
        var expectListHead = false
        val token = StringBuilder()

        fun flushToken() {
            if (token.isEmpty()) return
            val word = token.toString()
            token.setLength(0)
            if (depth == 0) {
                if (!hasError && !hasTimeout) {
                    when (word) {
                        "sat", "unsat", "unknown" -> responses += word
                        "timeout" -> hasTimeout = true
                    }
                } else if (word == "timeout") {
                    hasTimeout = true
                }
            } else if (depth == 1 && expectListHead) {
                if (word == "error") hasError = true
                expectListHead = false
            }
        }

        var i = 0
        val n = stdout.length
        while (i < n) {
            val c = stdout[i]
            when {
                c == ';' -> {
                    flushToken()
                    while (i < n && stdout[i] != '\n') i++
                }
                c == '"' -> {
                    flushToken()
                    expectListHead = false
                    i++
                    while (i < n) {
                        if (stdout[i] == '"') {
                            if (i + 1 < n && stdout[i + 1] == '"') {
                                i += 2
                                continue
                            }
                            break
                        }
                        i++
                    }
                }
                c == '|' -> {
                    flushToken()
                    expectListHead = false
                    i++
                    while (i < n && stdout[i] != '|') i++
                }
                c == '(' -> {
                    flushToken()
                    depth++
                    expectListHead = depth == 1
                }
                c == ')' -> {
                    flushToken()
                    if (depth > 0) depth--
                    expectListHead = false
                }
                c.isWhitespace() -> flushToken()
                else -> if (depth == 0 || (depth == 1 && expectListHead)) token.append(c)
            }
            i++
        }
        flushToken()
        return ParsedOutput(responses, hasError, hasTimeout)
    }
}
