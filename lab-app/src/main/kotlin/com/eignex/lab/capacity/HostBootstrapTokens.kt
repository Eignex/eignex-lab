package com.eignex.lab.capacity

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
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
    private val stateFile: Path? = null,
) {
    @Serializable
    private data class Entry(val pool: String, val expiresAt: Long)
    private val active = ConcurrentHashMap<String, Entry>()
    private val persistLock = Any()

    init {
        loadPersisted()
    }

    /** Issue a single-use token scoped to [pool], valid for [ttlSeconds] (60..900 s). */
    fun issue(pool: String, ttlSeconds: Long = DEFAULT_TTL_SECONDS): HostBootstrapTokenResponse {
        require(pool.isNotBlank() && pool.length <= 64) { "invalid bootstrap pool" }
        require(ttlSeconds in MIN_TTL_SECONDS..MAX_TTL_SECONDS) {
            "bootstrap token TTL must be between $MIN_TTL_SECONDS and $MAX_TTL_SECONDS seconds"
        }
        return synchronized(persistLock) {
            val now = clock()
            prune(now)
            check(active.size < MAX_ACTIVE_TOKENS) { "too many pending host bootstrap tokens" }
            val bytes = ByteArray(TOKEN_BYTES)
            random.nextBytes(bytes)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            val expiresAt = now + ttlSeconds * 1000L
            active[digest(token)] = Entry(pool, expiresAt)
            persistLocked(now)
            HostBootstrapTokenResponse(token, expiresAt)
        }
    }

    /**
     * Atomically consume [token] and return the host mTLS secret JSON from [secretFile], or null when [token] is
     * missing, unknown, already redeemed, expired, or scoped to a different [expectedPool].
     */
    fun consume(token: String, expectedPool: String? = null): String? {
        if (token.isBlank() || token.length > MAX_TOKEN_LENGTH) return null
        val hash = digest(token)
        val entry = synchronized(persistLock) {
            val existing = active[hash] ?: return null
            val now = clock()
            if (now > existing.expiresAt) {
                active.remove(hash)
                persistLocked(now)
                return null
            }
            if (expectedPool != null && existing.pool != expectedPool) return null
            active.remove(hash)
            persistLocked(now)
            existing
        }
        val content = Files.readString(secretFile).trim()
        validateSecret(content)
        return content
    }

    internal fun activeCount(): Int = synchronized(persistLock) {
        prune(clock())
        active.size
    }

    private fun prune(now: Long) {
        active.entries.removeIf { it.value.expiresAt < now }
    }

    private fun loadPersisted() {
        val file = stateFile ?: return
        if (!Files.isRegularFile(file)) return
        val loaded = runCatching {
            Json.decodeFromString<Map<String, Entry>>(Files.readString(file))
        }.getOrNull() ?: return
        val now = clock()
        for ((hash, entry) in loaded) {
            if (entry.expiresAt >= now && active.size < MAX_ACTIVE_TOKENS) {
                active[hash] = entry
            }
        }
    }

    private fun persistLocked(now: Long) {
        val file = stateFile ?: return
        prune(now)
        val parent = file.toAbsolutePath().parent
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, ".host-bootstrap-", ".tmp")
        try {
            try {
                Files.setPosixFilePermissions(tmp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
            } catch (_: UnsupportedOperationException) {}
            Files.writeString(tmp, Json.encodeToString(active.toMap()))
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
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
