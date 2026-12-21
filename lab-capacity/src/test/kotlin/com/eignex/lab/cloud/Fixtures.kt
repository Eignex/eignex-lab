package com.eignex.lab.cloud

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A grant of [fields] (the startup or ordinary payload's fields, in order) signed with [key]. */
fun grant(key: String, fields: JsonObject): JsonObject = CapacityGrants.sign(fields.toString().toByteArray(), key)

fun payload(pool: String = "general", maxNodes: Int = 4, desired: Int = 2, issuedAt: Long = 1_000_000, schemaVersion: Int = 1,
            extra: Map<String, JsonElement> = emptyMap()) = JsonObject(buildJsonObject {
    put("schemaVersion", schemaVersion); put("pool", pool); put("maxNodes", maxNodes); put("desired", desired)
    put("issuedAt", issuedAt); put("nonce", "test")
} + extra)
