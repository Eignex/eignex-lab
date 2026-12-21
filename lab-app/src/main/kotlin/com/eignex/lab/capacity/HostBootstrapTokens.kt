package com.eignex.lab.capacity

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class HostBootstrapTokenRequest(val pool: String, val ttlSeconds: Long = HostBootstrapTokens.DEFAULT_TTL_SECONDS)

@Serializable
data class HostBootstrapTokenResponse(val token: String, val expiresAt: Long)

/**
 * Short-lived, single-use tokens that let a freshly booted cloud host (on providers without a native Secrets Manager,
 * such as Hetzner Cloud) fetch its Nomad client mTLS secret from the coordinator once, without placing static TLS
 * private keys in cloud user-data.
 *
 * Plaintext tokens are never retained in memory: only their SHA-256 digests are indexed, and each digest is atomically
 * removed on first redemption.
 */
class HostBootstrapTokens(
    private val secretFile: Path,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    private data class Entry(val pool: String, val expiresAt: Long)
    private val active = ConcurrentHashMap<String, Entry>()

    /** Issue a single-use token scoped to [pool], valid for [ttlSeconds] (60..900 s). */
    fun issue(pool: String, ttlSeconds: Long = DEFAULT_TTL_SECONDS): HostBootstrapTokenResponse {
        require(pool.isNotBlank() && pool.length <= 64) { "invalid bootstrap pool" }
        require(ttlSeconds in MIN_TTL_SECONDS..MAX_TTL_SECONDS) {
            "bootstrap token TTL must be between $MIN_TTL_SECONDS and $MAX_TTL_SECONDS seconds"
        }
        val now = clock()
        prune(now)
        check(active.size < MAX_ACTIVE_TOKENS) { "too many pending host bootstrap tokens" }
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val expiresAt = now + ttlSeconds * 1000L
        active[digest(token)] = Entry(pool, expiresAt)
        return HostBootstrapTokenResponse(token, expiresAt)
    }

    /**
     * Atomically consume [token] and return the host mTLS secret JSON from [secretFile], or null when [token] is
     * missing, unknown, already redeemed, or expired.
     */
    fun consume(token: String): String? {
        if (token.isBlank() || token.length > MAX_TOKEN_LENGTH) return null
        val entry = active.remove(digest(token)) ?: return null
        if (clock() > entry.expiresAt) return null
        val content = Files.readString(secretFile).trim()
        validateSecret(content)
        return content
    }

    internal fun activeCount(): Int {
        prune(clock())
        return active.size
    }

    private fun prune(now: Long) {
        active.entries.removeIf { it.value.expiresAt < now }
    }

    private fun digest(token: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))

    companion object {
        const val MIN_TTL_SECONDS = 60L
        const val DEFAULT_TTL_SECONDS = 600L
        const val MAX_TTL_SECONDS = 900L
        const val MAX_ACTIVE_TOKENS = 1024
        private const val TOKEN_BYTES = 32
        private const val MAX_TOKEN_LENGTH = 128

        internal fun validateSecret(raw: String) {
            val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: throw IllegalStateException("host bootstrap secret must be a JSON object")
            for (field in listOf("ca", "certificate", "privateKey")) {
                val value = (obj[field] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (value == null || !value.startsWith("-----BEGIN ")) {
                    throw IllegalStateException("host bootstrap secret lacks PEM $field")
                }
            }
        }
    }
}
