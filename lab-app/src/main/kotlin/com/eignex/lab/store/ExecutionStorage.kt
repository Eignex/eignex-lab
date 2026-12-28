package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/* How execution rows store what every session or preparation repeats: kept once in `manifest_parts`, named by `<key>PartRef`. */

internal val MANIFEST_PARTS = setOf("cases", "bundles", "sharedInputs", "sharedSourceInputs", "reusableBuilds")
internal const val MANIFEST_PART_REF = "PartRef"
internal val PREPARATION_PARTS = setOf("bundles", "sharedInputs", "sharedSourceInputs")

internal fun isSplittablePart(value: JsonElement, skipEmpty: Boolean): Boolean = when (value) {
    is JsonArray -> !skipEmpty || value.isNotEmpty()
    is JsonObject -> !skipEmpty || value.isNotEmpty()
    else -> false
}

/**
 * Prepare [obj] with its [keys] replaced by `<key>PartRef` hashes outside a database transaction; returns the rewritten
 * object and the `(sha, json)` parts to insert into `manifest_parts`, or null when nothing in [keys] needs splitting.
 */
internal fun prepareSplitParts(
    obj: JsonObject,
    keys: Set<String>,
    skipEmpty: Boolean = false,
): Pair<JsonObject, List<Pair<String, String>>>? {
    if (keys.none { key -> obj[key]?.let { isSplittablePart(it, skipEmpty) } == true }) return null
    val stored = LinkedHashMap<String, JsonElement>(obj.size)
    val parts = ArrayList<Pair<String, String>>()
    for ((key, value) in obj) {
        if (key in keys && isSplittablePart(value, skipEmpty)) {
            val text = Json.encodeToString(JsonElement.serializer(), value)
            val sha = ExecutionStore.digest(text)
            parts += sha to text
            stored[key + MANIFEST_PART_REF] = JsonPrimitive(sha)
        } else stored[key] = value
    }
    return JsonObject(stored) to parts
}

internal fun prepareSplitManifest(manifest: String): Pair<String, List<Pair<String, String>>>? {
    val parsed = runCatching { Json.parseToJsonElement(manifest) }.getOrNull() as? JsonObject ?: return null
    val (rewritten, parts) = prepareSplitParts(parsed, MANIFEST_PARTS) ?: return null
    return Json.encodeToString(JsonElement.serializer(), rewritten) to parts
}

internal fun prepareSplitResult(result: String): Pair<String, List<Pair<String, String>>>? {
    val parsed = runCatching { Json.parseToJsonElement(result) }.getOrNull() as? JsonObject ?: return null
    val preparation = parsed["preparation"] as? JsonObject ?: return null
    val (rewritten, parts) = prepareSplitParts(preparation, PREPARATION_PARTS, skipEmpty = true) ?: return null
    return Json.encodeToString(JsonElement.serializer(), JsonObject(parsed + ("preparation" to rewritten))) to parts
}

internal fun Tx.storeManifestParts(parts: List<Pair<String, String>>) {
    for ((sha, text) in parts) {
        sqlUpdate("INSERT OR IGNORE INTO manifest_parts (sha, part) VALUES (?, ?)", sha, text)
    }
}

/** [manifest] as it is stored: its [MANIFEST_PARTS], which every session of a job repeats, kept once each in
 *  `manifest_parts` by their sha256 and named as `<key>PartRef` in their place. */
internal fun Tx.splitManifest(manifest: String): String {
    val (rewritten, parts) = prepareSplitManifest(manifest) ?: return manifest
    storeManifestParts(parts)
    return rewritten
}

/** [obj] with its [keys] kept once each in `manifest_parts` by their sha256, named as `<key>PartRef` in their place. */
internal fun Tx.splitParts(obj: JsonObject, keys: Set<String>, skipEmpty: Boolean = false): JsonObject {
    val (rewritten, parts) = prepareSplitParts(obj, keys, skipEmpty) ?: return obj
    storeManifestParts(parts)
    return rewritten
}

/** [obj] as it was written: each `<key>PartRef` back to the part it names, in its place; a part no longer stored is
 *  [missing]'s value for its key, by default an error. */
internal fun Tx.joinParts(obj: JsonObject, missing: (key: String, sha: String) -> JsonElement = { _, sha -> error("manifest part $sha is missing") }): JsonObject {
    val joined = LinkedHashMap<String, JsonElement>(obj.size)
    for ((key, value) in obj) {
        if (!key.endsWith(MANIFEST_PART_REF)) { joined[key] = value; continue }
        val sha = (value as JsonPrimitive).content
        val name = key.removeSuffix(MANIFEST_PART_REF)
        val part = sqlRows("SELECT part FROM manifest_parts WHERE sha = ?", sha) { it.getString(1) }.singleOrNull()
        joined[name] = part?.let(Json::parseToJsonElement) ?: missing(name, sha)
    }
    return JsonObject(joined)
}

/** [manifest] as it was written: each `<key>PartRef` back to the part it names, in its place. */
internal fun Tx.joinManifest(manifest: String): String {
    if (MANIFEST_PART_REF !in manifest) return manifest
    val spans = findTopLevelPartRefs(manifest)
    if (spans.isEmpty()) return manifest
    val parts = loadManifestParts(spans.map { it.sha })
    return splicePartRefs(manifest, spans, parts) { _, sha -> error("manifest part $sha is missing") }
}

/** A committed result as it is stored: its preparation's bundles and shared input lists, which every session manifest
 *  and repeated run share, kept once in `manifest_parts`. */
internal fun Tx.splitResult(result: String): String {
    val (rewritten, parts) = prepareSplitResult(result) ?: return result
    storeManifestParts(parts)
    return rewritten
}

/**
 * A stored result as it was committed: its preparation's parts back in place. Releases 85fa1892 to the fix of
 * [ExecutionMaintenance.dropUnusedManifestParts] dropped bundle parts of done jobs' preparations: such a preparation
 * reads with no bundles, so its selections, plans and artifacts stay readable.
 */
internal fun Tx.joinResult(result: String): String {
    if (MANIFEST_PART_REF !in result) return result
    val spans = findPreparationPartRefs(result)
    if (spans.isEmpty()) return result
    val parts = loadManifestParts(spans.map { it.sha })
    return splicePartRefs(result, spans, parts) { _, _ -> "[]" }
}

internal data class PartRefSpan(val start: Int, val end: Int, val name: String, val sha: String)

internal fun Tx.loadManifestParts(shas: Collection<String>): Map<String, String> {
    val distinct = shas.distinct()
    if (distinct.isEmpty()) return emptyMap()
    if (distinct.size == 1) {
        val sha = distinct.single()
        val part = sqlRows("SELECT part FROM manifest_parts WHERE sha = ?", sha) { it.getString(1) }.singleOrNull()
        return if (part != null) mapOf(sha to part) else emptyMap()
    }
    return sqlRows(
        "SELECT sha, part FROM manifest_parts WHERE sha IN (${distinct.joinToString(",") { "?" }})",
        *distinct.toTypedArray(),
    ) { it.getString(1) to it.getString(2) }.toMap()
}

internal fun splicePartRefs(
    json: String,
    spans: List<PartRefSpan>,
    parts: Map<String, String>,
    missing: (name: String, sha: String) -> String,
): String {
    if (spans.isEmpty()) return json
    val replacements = spans.map { span ->
        val raw = parts[span.sha] ?: missing(span.name, span.sha)
        "${Json.encodeToString(span.name)}:$raw"
    }
    var capacity = json.length
    for (i in spans.indices) {
        capacity += replacements[i].length - (spans[i].end - spans[i].start)
    }
    val out = StringBuilder(capacity.coerceAtLeast(json.length))
    var cursor = 0
    for (i in spans.indices) {
        val span = spans[i]
        out.append(json, cursor, span.start)
        out.append(replacements[i])
        cursor = span.end
    }
    out.append(json, cursor, json.length)
    return out.toString()
}

/**
 * Scan top-level JSON object members for `"<name>PartRef":"<sha>"` entries without building a DOM tree.
 */
internal fun findTopLevelPartRefs(json: String): List<PartRefSpan> {
    if (MANIFEST_PART_REF !in json) return emptyList()
    val start = skipWs(json, 0)
    if (start >= json.length || json[start] != '{') return emptyList()
    return scanObjectPartRefs(json, start)
}

/**
 * Scan the top-level `"preparation"` JSON object for `"<name>PartRef":"<sha>"` entries without building a DOM tree.
 * Avoids parsing tens of megabytes of selections/plans just to splice a single `bundlesPartRef`.
 */
internal fun findPreparationPartRefs(json: String): List<PartRefSpan> {
    if (MANIFEST_PART_REF !in json) return emptyList()
    var i = skipWs(json, 0)
    if (i >= json.length || json[i] != '{') return emptyList()
    i = skipWs(json, i + 1)
    if (i < json.length && json[i] == '}') return emptyList()
    while (i < json.length) {
        if (json[i] != '"') return emptyList()
        val keyEnd = scanJsonStringEnd(json, i) ?: return emptyList()
        val isPrep = stringEqualsLiteral(json, i, keyEnd, "preparation")
        i = skipWs(json, keyEnd)
        if (i >= json.length || json[i] != ':') return emptyList()
        val valStart = skipWs(json, i + 1)
        if (valStart >= json.length) return emptyList()
        if (isPrep) {
            return if (json[valStart] == '{') scanObjectPartRefs(json, valStart) else emptyList()
        }
        val valEnd = skipJsonValue(json, valStart) ?: return emptyList()
        i = skipWs(json, valEnd)
        if (i >= json.length) return emptyList()
        when (json[i]) {
            ',' -> i = skipWs(json, i + 1)
            '}' -> return emptyList()
            else -> return emptyList()
        }
    }
    return emptyList()
}

private fun scanObjectPartRefs(json: String, objStart: Int): List<PartRefSpan> {
    val spans = mutableListOf<PartRefSpan>()
    var i = skipWs(json, objStart + 1)
    if (i < json.length && json[i] == '}') return spans
    while (i < json.length) {
        if (json[i] != '"') return emptyList()
        val keyStart = i
        val keyEnd = scanJsonStringEnd(json, keyStart) ?: return emptyList()
        i = skipWs(json, keyEnd)
        if (i >= json.length || json[i] != ':') return emptyList()
        val valStart = skipWs(json, i + 1)
        if (valStart >= json.length) return emptyList()
        val valEnd = skipJsonValue(json, valStart) ?: return emptyList()
        if (keyEndsWithPartRef(json, keyStart, keyEnd) && json[valStart] == '"') {
            val key = decodeJsonString(json, keyStart, keyEnd)
            if (key.endsWith(MANIFEST_PART_REF)) {
                val sha = decodeJsonString(json, valStart, valEnd)
                spans.add(PartRefSpan(keyStart, valEnd, key.removeSuffix(MANIFEST_PART_REF), sha))
            }
        }
        i = skipWs(json, valEnd)
        if (i >= json.length) return emptyList()
        when (json[i]) {
            ',' -> i = skipWs(json, i + 1)
            '}' -> return spans
            else -> return emptyList()
        }
    }
    return emptyList()
}

private fun skipWs(json: String, from: Int): Int {
    var i = from
    while (i < json.length) {
        when (json[i]) {
            ' ', '\t', '\r', '\n' -> i++
            else -> return i
        }
    }
    return i
}

private fun scanJsonStringEnd(json: String, start: Int): Int? {
    var i = start + 1
    while (i < json.length) {
        when (json[i]) {
            '"' -> return i + 1
            '\\' -> {
                i += 2
                if (i > json.length) return null
            }
            else -> i++
        }
    }
    return null
}

private fun skipJsonValue(json: String, start: Int): Int? {
    if (start >= json.length) return null
    return when (json[start]) {
        '"' -> scanJsonStringEnd(json, start)
        '{', '[' -> {
            var depth = 0
            var i = start
            while (i < json.length) {
                when (json[i]) {
                    '"' -> i = scanJsonStringEnd(json, i) ?: return null
                    '{', '[' -> { depth++; i++ }
                    '}', ']' -> {
                        depth--
                        i++
                        if (depth == 0) return i
                    }
                    else -> i++
                }
            }
            null
        }
        else -> {
            var i = start
            while (i < json.length) {
                when (json[i]) {
                    ',', '}', ']', ' ', '\t', '\r', '\n' -> return i
                    else -> i++
                }
            }
            i
        }
    }
}

private fun stringEqualsLiteral(json: String, start: Int, end: Int, literal: String): Boolean {
    if (end - start != literal.length + 2) return false
    for (k in literal.indices) {
        if (json[start + 1 + k] != literal[k]) return false
    }
    return true
}

private fun keyEndsWithPartRef(json: String, start: Int, end: Int): Boolean {
    val contentLen = end - start - 2
    if (contentLen < MANIFEST_PART_REF.length) return false
    // Fast check for unescaped suffix; fall back to decode if backslash is present.
    val suffixStart = end - 1 - MANIFEST_PART_REF.length
    var matches = true
    for (k in MANIFEST_PART_REF.indices) {
        if (json[suffixStart + k] != MANIFEST_PART_REF[k]) { matches = false; break }
    }
    if (matches) return true
    for (p in start + 1 until end - 1) if (json[p] == '\\') return true
    return false
}

private fun decodeJsonString(json: String, start: Int, end: Int): String {
    for (p in start + 1 until end - 1) {
        if (json[p] == '\\') return Json.decodeFromString(json.substring(start, end))
    }
    return json.substring(start + 1, end - 1)
}
