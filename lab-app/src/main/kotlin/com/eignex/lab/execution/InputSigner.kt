package com.eignex.lab.execution

import com.eignex.lab.domain.*
import com.eignex.lab.util.*
import com.eignex.lab.cloud.gcp.GoogleTokens

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/** Presigned HTTPS URL generator for an object store (GCS V4 RSA-SHA256). */
internal fun interface ObjectPresigner {
    fun presign(method: String, key: String, headers: Map<String, String>, expires: Int): String
}

/**
 * `input-signer --config FILE`: the Mac's loopback signing service for the regional input store, which the coordinator
 * and native workers reach at `LAB_SHARED_INPUT_SIGNER`. It answers a POST of `{"method", "key", "sha256"?}` with
 * `{"url", "headers"}`: a five-minute signed URL and the headers its request must send. No stored bytes pass through it
 * and it never hands out the credentials it signs with.
 *
 * It signs reads (HEAD and GET) of `corpus/…`, `corpus-packs/<name>.tar` and `<prefix>/<sha256>` keys, and conditional,
 * checksum-bound writes of corpus packs and of `<prefix>/<sha256>` keys whose hash is the body's `sha256`, for the
 * prefixes `input-blobs`, `build-blobs` ([RegionalBuildArchives]) and `result-blobs` ([ResultBlobs]).
 *
 * The configuration file accepts optional `"provider"` (`"gcs"`, default), `"bucket"`, optional `"port"` (8093), and
 * `"serviceAccount"` (signing via IAM Credentials `signBlob` with Application Default Credentials and no private key
 * file). A malformed request is answered 400, a failure to sign 503.
 */
internal object InputSigner {
    const val DEFAULT_PORT = 8093
    const val EXPIRES_SECONDS = 300
    private const val READ_CACHE_TTL_MS = 240_000L
    private const val READ_CACHE_MAX_ENTRIES = 8_192
    /** A worker checks many inputs concurrently and fresh cloud nodes fan in through the coordinator. */
    private const val SIGNER_BACKLOG = 256
    private const val MAX_REQUEST_BYTES = 8192
    private val BLOB = Regex("(?:input-blobs|build-blobs|result-blobs)/([a-f0-9]{64})")
    private val PACK = Regex("corpus-packs/[A-Za-z0-9][A-Za-z0-9._-]*\\.tar")

    /** A request the signer will sign: [headers] are the ones the signed request must send, and are signed too. */
    data class Operation(val method: String, val key: String, val headers: Map<String, String> = emptyMap())

    /** The operation a signing request's JSON body asks for; [IllegalArgumentException] when it may not be signed. */
    fun operation(body: JsonElement, provider: String = "gcs"): Operation {
        val request = body as? JsonObject ?: throw IllegalArgumentException("invalid signing request")
        val method = (request["method"] as? JsonPrimitive)?.takeIf { it.isString && it.content in setOf("HEAD", "GET", "PUT") }?.content
        val key = (request["key"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        require(method != null && key != null) { "invalid operation" }
        require(key.split('/').none { it in setOf("", ".", "..") } && '\\' !in key && '\u0000' !in key) { "invalid key" }
        // Content-addressed shared inputs, cloud build archives and cloud solve outputs (which the bucket lifecycle expires).
        val blob = BLOB.matchEntire(key)
        val pack = PACK.matches(key)
        require(blob != null || pack || key.startsWith("corpus/")) { "key outside input cache" }
        if (method != "PUT") return Operation(method, key)
        val sha = request["sha256"].let { if (it == null) "" else (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }
        require(sha != null && SHA256.matches(sha) && (pack || blob != null && sha == blob.groupValues[1])) {
            "writes require a content hash"
        }
        val headers = when (provider) {
            "gcs" -> linkedMapOf(
                "x-goog-if-generation-match" to "0",
                "x-goog-meta-sha256" to sha,
                "x-goog-content-sha256" to sha,
            )
            else -> throw IllegalArgumentException("unsupported input store provider: $provider")
        }
        return Operation(method, key, headers)
    }

    /** The response body for [operation]: its signed URL and the headers to send with it. */
    fun response(operation: Operation, presigner: ObjectPresigner): String = buildJsonObject {
        put("url", presigner.presign(operation.method, operation.key, operation.headers, EXPIRES_SECONDS))
        putJsonObject("headers") { operation.headers.forEach { (name, value) -> put(name, value) } }
    }.toString()

    private data class CacheKey(val method: String, val key: String, val headers: Map<String, String>, val expires: Int)
    private data class CacheEntry(val url: String, val expiresAt: Long)

    /**
     * Single-flight TTL cache for immutable read (`GET`/`HEAD`) signed URLs. Avoids a thundering herd of live
     * IAM `signBlob` RPCs when fresh cloud nodes fetch identical corpus or build blobs concurrently. `PUT` URLs are
     * never cached.
     */
    internal fun caching(
        presigner: ObjectPresigner,
        ttlMs: Long = READ_CACHE_TTL_MS,
        maxEntries: Int = READ_CACHE_MAX_ENTRIES,
        clock: () -> Long = System::currentTimeMillis,
    ): ObjectPresigner = object : ObjectPresigner {
        private val entries = java.util.concurrent.ConcurrentHashMap<CacheKey, CacheEntry>()

        override fun presign(method: String, key: String, headers: Map<String, String>, expires: Int): String {
            if (method !in setOf("GET", "HEAD") || ttlMs <= 0L) {
                return presigner.presign(method, key, headers, expires)
            }
            val effectiveTtl = minOf(ttlMs, (expires * 1000L - 60_000L).coerceAtLeast(0L))
            if (effectiveTtl <= 0L) return presigner.presign(method, key, headers, expires)
            val cacheKey = CacheKey(method, key, headers, expires)
            val at = clock()
            entries[cacheKey]?.takeIf { it.expiresAt > at }?.let { return it.url }
            val computed = entries.compute(cacheKey) { _, existing ->
                val nowMs = clock()
                if (existing != null && existing.expiresAt > nowMs) existing
                else CacheEntry(presigner.presign(method, key, headers, expires), nowMs + effectiveTtl)
            }!!
            if (entries.size > maxEntries) {
                val cutoff = clock()
                entries.entries.removeIf { it.value.expiresAt <= cutoff }
                if (entries.size > maxEntries) {
                    val iter = entries.keys.iterator()
                    var drop = entries.size - maxEntries
                    while (drop > 0 && iter.hasNext()) {
                        iter.next(); iter.remove(); drop--
                    }
                }
            }
            return computed.url
        }
    }

    /**
     * The loopback listener on [port] (0 for any), until [HttpServer.stop]: it answers each request [operation] accepts
     * with [sign]'s response for it.
     */
    fun serve(port: Int, provider: String = "gcs", sign: (Operation) -> String): HttpServer {
        val executor = Executors.newFixedThreadPool(32) { task -> Thread(task, "input-signer").apply { isDaemon = true } }
        return HttpServer.create(InetSocketAddress("127.0.0.1", port), SIGNER_BACKLOG).apply {
            this.executor = executor
            createContext("/") { exchange -> exchange.use { handle(it, provider, sign) } }
            start()
        }
    }

    private fun handle(exchange: HttpExchange, provider: String, sign: (Operation) -> String) {
        if (exchange.requestMethod != "POST") return exchange.sendResponseHeaders(501, -1)
        val operation = try {
            val length = exchange.requestHeaders.getFirst("Content-Length")?.trim()?.toIntOrNull() ?: 0
            require(exchange.requestURI.rawPath == "/" && exchange.requestURI.rawQuery == null && length in 1..MAX_REQUEST_BYTES)
            operation(Json.parseToJsonElement(String(exchange.requestBody.readNBytes(length), Charsets.UTF_8)), provider)
        } catch (_: IllegalArgumentException) {
            return text(exchange, 400, "invalid signing request")
        }
        val result = try {
            sign(operation).toByteArray()
        } catch (_: Exception) {
            return text(exchange, 503, "input signing unavailable")
        }
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, result.size.toLong())
        exchange.responseBody.write(result)
    }

    private fun text(exchange: HttpExchange, status: Int, message: String) {
        val bytes = message.toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    fun main(args: List<String>): Int {
        if (args.size != 2 || args[0] != "--config") {
            System.err.println("usage: eignex-lab input-signer --config FILE")
            return 2
        }
        val presigner: ObjectPresigner
        val provider: String
        val port: Int
        try {
            val config = Json.parseToJsonElement(Files.readString(Path.of(args[1]))).jsonObject
            fun text(name: String) = requireNotNull((config[name] as? JsonPrimitive)?.contentOrNull) { "configuration lacks $name" }
            provider = (config["provider"] as? JsonPrimitive)?.contentOrNull ?: "gcs"
            port = config["port"]?.let { requireNotNull((it as? JsonPrimitive)?.intOrNull) { "port must be a number" } } ?: DEFAULT_PORT
            presigner = when (provider) {
                "gcs" -> {
                    val account = text("serviceAccount")
                    val impersonated = GoogleTokens.Impersonated(GoogleTokens.application(), account)
                    impersonated.invoke()  // verify ADC and impersonation at startup rather than on the first request
                    GcsPresigner(text("bucket"), account, impersonated::signBlob).let(::caching)
                }
                else -> throw IllegalArgumentException("unsupported provider: $provider")
            }
        } catch (e: Exception) {
            System.err.println("input-signer: ${e.message}")
            return 78  // sysexits' configuration error
        }
        serve(port, provider) { response(it, presigner) }
        println("input-signer: listening on 127.0.0.1:$port ($provider)")
        while (true) Thread.sleep(Long.MAX_VALUE)
    }
}

/**
 * Query-string-authenticated (V4 signed) Google Cloud Storage XML API URLs (`GOOG4-RSA-SHA256`), signed by IAM
 * Credentials `signBlob` for [serviceAccount] with no downloaded service-account key.
 */
internal class GcsPresigner(private val bucket: String, private val serviceAccount: String,
                            private val signBlob: (ByteArray) -> ByteArray,
                            private val clock: Clock = Clock.systemUTC(),
                            private val host: String = "storage.googleapis.com") : ObjectPresigner {
    init { require(bucket.isNotEmpty() && serviceAccount.isNotEmpty()) }

    override fun presign(method: String, key: String, headers: Map<String, String>, expires: Int): String {
        val timestamp = TIMESTAMP.format(clock.instant())
        val scope = "${timestamp.substring(0, 8)}/auto/storage/goog4_request"
        val signed = (headers.entries.associate { (name, value) -> name.lowercase() to value.trim().replace(Regex(" +"), " ") } +
            ("host" to host)).toSortedMap()
        val signedHeaders = signed.keys.joinToString(";")
        val query = sortedMapOf(
            "X-Goog-Algorithm" to ALGORITHM,
            "X-Goog-Credential" to "$serviceAccount/$scope",
            "X-Goog-Date" to timestamp,
            "X-Goog-Expires" to expires.toString(),
            "X-Goog-SignedHeaders" to signedHeaders,
        )
        val canonicalQuery = query.entries.joinToString("&") { (name, value) -> encode(name) + "=" + encode(value) }
        val path = "/" + encode(bucket) + "/" + encode(key, slash = true)
        val payloadHash = signed["x-goog-content-sha256"] ?: "UNSIGNED-PAYLOAD"
        val canonicalRequest = listOf(method, path, canonicalQuery, signed.entries.joinToString("") { (name, value) -> "$name:$value\n" },
            signedHeaders, payloadHash).joinToString("\n")
        val stringToSign = listOf(ALGORITHM, timestamp, scope, sha256Hex(canonicalRequest.toByteArray())).joinToString("\n")
        val signature = signBlob(stringToSign.toByteArray()).hex()
        return "https://$host$path?$canonicalQuery&X-Goog-Signature=$signature"
    }

    companion object {
        const val ALGORITHM = "GOOG4-RSA-SHA256"
        private val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        /** RFC 3986 percent-encoding of every byte except unreserved characters (and `/` when [slash]). */
        private fun encode(value: String, slash: Boolean = false): String = buildString {
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val char = (byte.toInt() and 0xff).toChar()
                if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char in "-_.~" || slash && char == '/') append(char)
                else append('%').append("%02X".format(byte.toInt() and 0xff))
            }
        }
    }
}
