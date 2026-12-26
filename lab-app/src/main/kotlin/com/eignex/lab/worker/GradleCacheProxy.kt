package com.eignex.lab.worker

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors

/** A loopback Gradle HTTP build cache for this worker's builds, forwarding to the coordinator over the worker's own
 * authenticated session. Gradle cannot present the worker's credentials itself; nothing else can reach it.
 * Any coordinator failure reads as a miss or a refused store, which Gradle treats as a cold, not a failed, build. */
internal class GradleCacheProxy private constructor(
    private val getEntry: (key: String, output: (status: Int, length: Long, write: (OutputStream) -> Unit) -> Unit) -> Unit,
    private val putEntry: (key: String, exchange: HttpExchange) -> Int,
) : AutoCloseable {
    constructor(
        forward: (method: String, key: String, body: ByteArray?) -> Pair<Int, ByteArray>,
        maxEntryBytes: Int = 128 * 1024 * 1024,
    ) : this(
        getEntry = { key, respond ->
            val (status, body) = runCatching { forward("GET", key, null) }.getOrDefault(404 to ByteArray(0))
            respond(status, body.size.toLong()) { out -> out.write(body) }
        },
        putEntry = { key, exchange ->
            val body = exchange.requestBody.readNBytes(maxEntryBytes + 1)
            if (body.size > maxEntryBytes) 413
            else runCatching { forward("PUT", key, body).first }.getOrDefault(503)
        },
    )

    private val executor = Executors.newFixedThreadPool(4) { Thread(it, "worker-gradle-cache").apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 32).apply {
        createContext("/cache/") { exchange -> exchange.use { handle(it) } }
        executor = this@GradleCacheProxy.executor
        start()
    }
    val url: String get() = "http://127.0.0.1:${server.address.port}/cache/"

    private fun handle(exchange: HttpExchange) {
        val key = exchange.requestURI.path.removePrefix("/cache/")
        if (!KEY.matches(key)) return exchange.sendResponseHeaders(400, -1)
        when (exchange.requestMethod) {
            "GET" -> getEntry(key) { status, length, write ->
                if (status != 200) exchange.sendResponseHeaders(404, -1)
                else {
                    exchange.sendResponseHeaders(200, length.takeIf { it > 0 } ?: -1)
                    if (length > 0) write(exchange.responseBody)
                }
            }
            "PUT" -> {
                val status = putEntry(key, exchange)
                exchange.sendResponseHeaders(if (status in 200..299) 201 else if (status == 413) 413 else 503, -1)
            }
            else -> exchange.sendResponseHeaders(405, -1)
        }
    }

    override fun close() { server.stop(0); executor.shutdownNow() }

    companion object {
        private val KEY = Regex("[0-9a-f]{32,128}")

        /** File-backed streaming proxy so concurrent 128 MiB cache entries never allocate large heap arrays. */
        fun streaming(
            stagingDir: Path,
            maxEntryBytes: Long = 128L * 1024 * 1024,
            fetch: (key: String, destination: Path) -> Int,
            store: (key: String, source: Path) -> Int,
        ): GradleCacheProxy = GradleCacheProxy(
            getEntry = { key, respond ->
                Files.createDirectories(stagingDir)
                val temp = Files.createTempFile(stagingDir, ".gc-get-", ".tmp")
                try {
                    val status = runCatching { fetch(key, temp) }.getOrDefault(404)
                    if (status != 200 || !Files.isRegularFile(temp)) respond(404, 0L) {}
                    else respond(200, Files.size(temp)) { out -> Files.newInputStream(temp).use { it.transferTo(out) } }
                } finally {
                    Files.deleteIfExists(temp)
                }
            },
            putEntry = { key, exchange ->
                Files.createDirectories(stagingDir)
                val temp = Files.createTempFile(stagingDir, ".gc-put-", ".tmp")
                try {
                    var total = 0L
                    var tooLarge = false
                    Files.newOutputStream(temp).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = exchange.requestBody.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxEntryBytes) { tooLarge = true; break }
                            out.write(buf, 0, n)
                        }
                    }
                    if (tooLarge) 413 else runCatching { store(key, temp) }.getOrDefault(503)
                } finally {
                    Files.deleteIfExists(temp)
                }
            },
        )
    }
}
