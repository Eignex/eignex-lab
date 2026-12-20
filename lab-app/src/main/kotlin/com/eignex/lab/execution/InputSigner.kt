package com.eignex.lab.execution

import com.eignex.lab.domain.*
import com.eignex.lab.util.*
import com.eignex.lab.cloud.aws.AwsCredentials
import com.eignex.lab.cloud.aws.AwsProfileCredentials
import com.eignex.lab.cloud.aws.SigV4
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
import java.util.Base64
import java.util.concurrent.Executors

/** Presigned HTTPS URL generator for an object store (S3 SigV4 or GCS V4 RSA-SHA256). */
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
 * The configuration file selects `"provider"` (`"s3"`, default, or `"gcs"`), `"bucket"`, optional `"port"` (8093), and
 * either AWS `"region"` + `"profile"` (`s3`) or `"serviceAccount"` (`gcs`, signing via IAM Credentials `signBlob` with
 * Application Default Credentials and no private key file). A malformed request is answered 400, a failure to sign 503.
 */
internal object InputSigner {
    const val DEFAULT_PORT = 8093
    const val EXPIRES_SECONDS = 300
    /** A worker checks eight inputs concurrently and several may share this listener. */
    private const val BACKLOG = 64
    private const val MAX_REQUEST_BYTES = 8192
    private val BLOB = Regex("(?:input-blobs|build-blobs|result-blobs)/([a-f0-9]{64})")
    private val PACK = Regex("corpus-packs/[A-Za-z0-9][A-Za-z0-9._-]*\\.tar")

    /** A request the signer will sign: [headers] are the ones the signed request must send, and are signed too. */
    data class Operation(val method: String, val key: String, val headers: Map<String, String> = emptyMap())

    /** The operation a signing request's JSON body asks for; [IllegalArgumentException] when it may not be signed. */
    fun operation(body: JsonElement, provider: String = "s3"): Operation {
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
            "s3" -> {
                val checksum = Base64.getEncoder().encodeToString(java.util.HexFormat.of().parseHex(sha))
                linkedMapOf("If-None-Match" to "*", "x-amz-meta-sha256" to sha, "x-amz-checksum-sha256" to checksum)
            }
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

    /**
     * The loopback listener on [port] (0 for any), until [HttpServer.stop]: it answers each request [operation] accepts
     * with [sign]'s response for it.
     */
    fun serve(port: Int, provider: String = "s3", sign: (Operation) -> String): HttpServer {
        val executor = Executors.newFixedThreadPool(16) { task -> Thread(task, "input-signer").apply { isDaemon = true } }
        return HttpServer.create(InetSocketAddress("127.0.0.1", port), BACKLOG).apply {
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
            provider = (config["provider"] as? JsonPrimitive)?.contentOrNull ?: "s3"
            port = config["port"]?.let { requireNotNull((it as? JsonPrimitive)?.intOrNull) { "port must be a number" } } ?: DEFAULT_PORT
            presigner = when (provider) {
                "s3" -> {
                    val credentials = AwsProfileCredentials(text("profile"), region = text("region"))
                    credentials.invoke()  // an unusable profile stops here, in the service's log, rather than at each request
                    S3Presigner(text("bucket"), text("region"), credentials)
                }
                "gcs" -> {
                    val account = text("serviceAccount")
                    val impersonated = GoogleTokens.Impersonated(GoogleTokens.application(), account)
                    impersonated.invoke()  // verify ADC and impersonation at startup rather than on the first request
                    GcsPresigner(text("bucket"), account, impersonated::signBlob)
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
 * Query-string-authenticated (presigned) S3 URLs, signed with AWS Signature Version 4 as the AWS SDKs sign them for a
 * virtual-hosted bucket: the payload unsigned, and every header the request must send signed beside `host`.
 */
internal class S3Presigner(private val bucket: String, private val region: String, private val credentials: () -> AwsCredentials,
                           private val clock: Clock = Clock.systemUTC(), private val host: String = host(bucket, region)) : ObjectPresigner {
    init { require(bucket.isNotEmpty() && region.isNotEmpty()) }

    override fun presign(method: String, key: String, headers: Map<String, String>, expires: Int): String {
        val signing = credentials()
        val timestamp = SigV4.TIMESTAMP.format(clock.instant())
        val scope = SigV4.scope(timestamp, region, "s3")
        val signed = (headers.entries.associate { (name, value) -> name.lowercase() to value.trim().replace(Regex(" +"), " ") } +
            ("host" to host)).toSortedMap()
        val signedHeaders = signed.keys.joinToString(";")
        val query = sortedMapOf(
            "X-Amz-Algorithm" to SigV4.ALGORITHM,
            "X-Amz-Credential" to "${signing.accessKeyId}/$scope",
            "X-Amz-Date" to timestamp,
            "X-Amz-Expires" to expires.toString(),
            "X-Amz-SignedHeaders" to signedHeaders,
        )
        signing.sessionToken?.let { query["X-Amz-Security-Token"] = it }
        val canonicalQuery = query.entries.joinToString("&") { (name, value) -> SigV4.encode(name) + "=" + SigV4.encode(value) }
        val path = "/" + SigV4.encode(key, slash = true)
        val payloadHash = signed["x-goog-content-sha256"] ?: "UNSIGNED-PAYLOAD"
        val canonicalRequest = listOf(method, path, canonicalQuery, signed.entries.joinToString("") { (name, value) -> "$name:$value\n" },
            signedHeaders, payloadHash).joinToString("\n")
        val signature = SigV4.signature(signing.secretAccessKey, timestamp, region, "s3", canonicalRequest)
        return "https://$host$path?$canonicalQuery&X-Amz-Signature=$signature"
    }

    companion object {
        /** The bucket's virtual-hosted endpoint; us-east-1 keeps the global one, as the SDKs do. */
        fun host(bucket: String, region: String) = if (region == "us-east-1") "$bucket.s3.amazonaws.com" else "$bucket.s3.$region.amazonaws.com"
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
        val timestamp = SigV4.TIMESTAMP.format(clock.instant())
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
        val canonicalQuery = query.entries.joinToString("&") { (name, value) -> SigV4.encode(name) + "=" + SigV4.encode(value) }
        val path = "/" + SigV4.encode(bucket) + "/" + SigV4.encode(key, slash = true)
        val payloadHash = signed["x-goog-content-sha256"] ?: "UNSIGNED-PAYLOAD"
        val canonicalRequest = listOf(method, path, canonicalQuery, signed.entries.joinToString("") { (name, value) -> "$name:$value\n" },
            signedHeaders, payloadHash).joinToString("\n")
        val stringToSign = listOf(ALGORITHM, timestamp, scope, sha256Hex(canonicalRequest.toByteArray())).joinToString("\n")
        val signature = signBlob(stringToSign.toByteArray()).hex()
        return "https://$host$path?$canonicalQuery&X-Goog-Signature=$signature"
    }

    companion object {
        const val ALGORITHM = "GOOG4-RSA-SHA256"
    }
}
