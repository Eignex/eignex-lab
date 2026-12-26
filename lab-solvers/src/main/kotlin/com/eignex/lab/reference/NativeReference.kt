package com.eignex.lab.reference

import java.io.Writer
import java.util.concurrent.TimeUnit

/**
 * Runs a reference solver shipped as a native binary (cvc5, kissat, HiGHS): its own [ProcessBuilder], the instance on
 * stdin when an input writer is given, and a watchdog that force-kills a run that ignores its own time limit, so one
 * solve can never hang a sweep. Returns the solver's stdout and the wall-clock elapsed.
 */
internal object NativeReference {
    private const val EXIT_WAIT_MS = 5_000L

    data class ProcessOutput(
        val stdout: String,
        val stderr: String,
        val elapsedMs: Long,
        val exitCode: Int,
        val timedOut: Boolean,
    )

    fun exec(cmd: List<String>, timeoutMillis: Long, input: ((Writer) -> Unit)? = null): Pair<String, Long> {
        val startNanos = System.nanoTime()
        WatchedProcess.start(ProcessBuilder(cmd).redirectErrorStream(true), timeoutMillis, input).use { watched ->
            val stdout = watched.process.inputStream.bufferedReader().readText()
            watched.process.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)
            return stdout to (System.nanoTime() - startNanos) / NANOS_PER_MS
        }
    }

    fun execProcess(
        cmd: List<String>,
        timeoutMillis: Long,
        input: ((Writer) -> Unit)? = null,
        directory: java.io.File? = null,
        strictTimeout: Boolean = false,
    ): ProcessOutput {
        val startNanos = System.nanoTime()
        val pb = ProcessBuilder(cmd).apply { if (directory != null) directory(directory) }
        WatchedProcess.start(pb, timeoutMillis, input, strictTimeout = strictTimeout).use { watched ->
            val errBuf = StringBuilder()
            val errReader = Thread {
                try {
                    watched.process.errorStream.bufferedReader().use { errBuf.append(it.readText()) }
                } catch (_: Throwable) {
                    // Best-effort stderr drain; process exit/timeout already captured.
                }
            }.apply { isDaemon = true; start() }
            val stdout = watched.process.inputStream.bufferedReader().readText()
            val exited = watched.process.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)
            errReader.join(EXIT_WAIT_MS)
            val exitCode = if (exited) watched.process.exitValue() else 137
            return ProcessOutput(stdout, errBuf.toString(), (System.nanoTime() - startNanos) / NANOS_PER_MS, exitCode, watched.timedOut)
        }
    }

    private const val NANOS_PER_MS = 1_000_000L
}
