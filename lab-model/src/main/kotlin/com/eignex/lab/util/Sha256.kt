package com.eignex.lab.util

import java.security.MessageDigest
import java.util.HexFormat

/** The SHA-256 of [bytes], as 64 lowercase hex digits: the one content digest the app and the solvers share. */
fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** The SHA-256 of [text]'s UTF-8 bytes, as 64 lowercase hex digits. */
fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))
