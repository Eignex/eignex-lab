package com.eignex.lab.worker

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

internal const val WORKER_SOFTWARE_EXIT = 70
internal const val WORKER_TEMPORARY_EXIT = 75

/**
 * The coordinator may bound software crashes, so never disguise transport/revocation as a software exit: a fenced
 * worker exits cleanly; a lost lease, an interrupt or an infrastructure failure is temporary; anything else is the
 * code's own failure.
 */
internal fun workerProcessExit(failure: Throwable): Int = when (failure) {
    is ExecutionFenced -> 0
    is LeaseLost -> WORKER_TEMPORARY_EXIT
    is java.io.IOException, is WorkerInfrastructureFailure, is InterruptedException,
    is java.util.concurrent.CancellationException -> WORKER_TEMPORARY_EXIT
    else -> WORKER_SOFTWARE_EXIT
}

/** EX_TEMPFAIL is a consumer's explicit dependency/infrastructure failure, before code execution. */
internal class WorkerInfrastructureFailure(detail: String) : IllegalStateException(detail)

internal fun checkPreparationExit(exit: Int, signal: Int? = null, oomKilled: Boolean = false, detail: () -> String) {
    if (exit == 0) return
    val text = detail()
    if (exit == WORKER_TEMPORARY_EXIT ||
        (signal != null && signal > 0) ||
        oomKilled ||
        upstreamUnavailable(text) ||
        buildDaemonDisappeared(text)
    ) throw WorkerInfrastructureFailure(text)
    throw WorkerBuildFailure(text)
}

/**
 * A killed or crashed Gradle build daemon (for example a container/host OOM kill or external signal) leaves
 * `./gradlew` exiting with code 1 and signal 0 while reporting that the daemon disappeared. That is an infrastructure
 * loss, not a source compile error, so the attempt must be replaced rather than failing the job.
 */
private val BUILD_DAEMON_DISAPPEARED = listOf(
    Regex("""Gradle build daemon disappeared unexpectedly"""),
    Regex("""The message received from the daemon indicates that the daemon has disappeared"""),
)

internal fun buildDaemonDisappeared(output: String): Boolean = BUILD_DAEMON_DISAPPEARED.any { it.containsMatchIn(output) }

/**
 * A download host's own outage (gateway errors, overload, rate limits, dropped connections) says nothing about the
 * code: the same build passes once the host recovers, so it must replace the attempt instead of failing the job.
 * Client errors such as 404 or 401 stay build failures, since retrying cannot change them.
 */
private val UPSTREAM_UNAVAILABLE = listOf(
    // Gradle dependency resolution: "Could not GET '...'. Received status code 504 from server: Gateway Time-out"
    Regex("""Received status code (5\d\d|408|429) from server"""),
    // Gradle wrapper: "java.io.IOException: Server returned HTTP response code: 504 for URL: https://..."
    Regex("""Server returned HTTP response code: (5\d\d|408|429) for URL"""),
    // Consumer SDK/release download helpers (GitHub REST API returns HTTP 403 with rate remaining 0 when exhausted):
    // "Lab SDK download returned HTTP 403 from api.github.com; rate remaining 0; reset at epoch second 1797935293"
    Regex("""returned HTTP (5\d\d|408|429) from \S+"""),
    Regex("""returned HTTP 403 from \S+[^\n]*rate remaining 0\b""", RegexOption.IGNORE_CASE),
    Regex("""(?:API )?rate limit exceeded""", RegexOption.IGNORE_CASE),
    Regex("""Could not (GET|HEAD) '[^']+'\.\s*(Connect to [^ ]+ failed|Read timed out|Connection reset|The target server failed to respond)"""),
    Regex("""java\.net\.(SocketTimeoutException|ConnectException|UnknownHostException)\b[^\n]*\n\s*at org\.gradle\.wrapper\."""),
)

internal fun upstreamUnavailable(output: String): Boolean = UPSTREAM_UNAVAILABLE.any { it.containsMatchIn(output) }

private val RATE_LIMIT_RESET = Regex("""rate remaining 0\b[^\n]*reset at epoch second (\d+)""", RegexOption.IGNORE_CASE)

/** Epoch milliseconds when an upstream rate limit resets, when the build failure output states one. */
internal fun rateLimitResetAtMs(output: String): Long? =
    RATE_LIMIT_RESET.find(output)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }?.times(1000L)


/**
 * Gradle fails a task whose build cache entry does not unpack instead of rebuilding it:
 * "Failed to load cache entry c952e4094dd8a601e0fa57eb10717e01 for task ':klause:compileKotlinJvm': Could not load
 * from remote cache: Unexpected end of ZLIB input stream". The entry says nothing about the code.
 */
private val BUILD_CACHE_ENTRY_UNUSABLE = Regex("""Failed to load cache entry [0-9a-f]+ for task '[^']+'""")

internal fun buildCacheEntryUnusable(output: String): Boolean = BUILD_CACHE_ENTRY_UNUSABLE.containsMatchIn(output)
