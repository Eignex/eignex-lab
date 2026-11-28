package com.eignex.lab.cloud.aws

import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * AWS Signature Version 4's shared steps, for the lab's two signers: [AwsSigner] (headers) and the input store's S3
 * presigner (query string). Each canonicalises its own request; from the canonical request on, both sign alike.
 */
object SigV4 {
    const val ALGORITHM = "AWS4-HMAC-SHA256"

    /** The `x-amz-date` (or `X-Amz-Date`) form of an instant; its first eight characters are the scope's date. */
    val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    /** The credential scope of a request signed at [timestamp]. */
    fun scope(timestamp: String, region: String, service: String) = "${timestamp.take(8)}/$region/$service/aws4_request"

    /** The hex signature of [canonicalRequest], signed at [timestamp] for [service] in [region] with [secretAccessKey]. */
    fun signature(secretAccessKey: String, timestamp: String, region: String, service: String, canonicalRequest: String): String {
        val stringToSign = listOf(ALGORITHM, timestamp, scope(timestamp, region, service), sha256Hex(canonicalRequest.toByteArray()))
            .joinToString("\n")
        return HexFormat.of().formatHex(hmac(signingKey(secretAccessKey, timestamp.take(8), region, service), stringToSign))
    }

    /** The signing key: `AWS4` and the secret, then HMAC-SHA256 over the date, region, service and `aws4_request`. */
    fun signingKey(secretAccessKey: String, date: String, region: String, service: String): ByteArray =
        listOf(date, region, service, "aws4_request").fold("AWS4$secretAccessKey".toByteArray()) { key, part -> hmac(key, part) }

    /** The SHA-256 of [bytes], as 64 lowercase hex digits. */
    fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hmac(key: ByteArray, text: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.toByteArray())

    /** RFC 3986 percent-encoding of every byte but the unreserved characters (and `/` when [slash]), as SigV4 requires. */
    fun encode(value: String, slash: Boolean = false): String = buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val char = (byte.toInt() and 0xff).toChar()
            if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char in "-_.~" || slash && char == '/') append(char)
            else append('%').append("%02X".format(byte.toInt() and 0xff))
        }
    }
}
