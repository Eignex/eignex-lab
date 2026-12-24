package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.util.*

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.InputStream

internal const val PACKED_BYTES = 64 * 1024 * 1024
internal const val PACKED_HEADER_BYTES = 4 * 1024 * 1024
/** Large solver records have a separate, bounded acceptance path; ordinary requests keep their small limit. */
internal const val LARGE_RESULT_BYTES = 64 * 1024 * 1024
/** Streaming selection requests scale to tens of thousands of planned bench cases. */
internal const val PREPARATION_SELECTION_BYTES = 256L * 1024 * 1024
/** Artifact-backed preparation commits stream compressed manifests up to this decoded ceiling. */
internal const val PREPARATION_COMMIT_BYTES = 512L * 1024 * 1024

@Serializable data class ResultBlob(val sha: String, val bytes: Long)

/** Upload data for an owned attempt without accepting any of its cases yet. */
@Serializable data class WorkerPackedArtifacts(val owner: AttemptOwner, val blobs: List<ResultBlob>) {
    companion object {
        fun read(input: InputStream): WorkerPackedArtifacts {
            val prefix = input.readNBytes(4); require(prefix.size == 4)
            val size = java.nio.ByteBuffer.wrap(prefix).int; require(size in 1..PACKED_HEADER_BYTES)
            val header = input.readNBytes(size); require(header.size == size)
            return Json.decodeFromString<WorkerPackedArtifacts>(String(header)).also { validateResultBlobs(it.blobs) }
        }
    }
}

/** A length-prefixed JSON manifest followed by raw blobs in manifest order. No base64 or whole-body buffering. */
@Serializable data class WorkerPackedCommit(val owner: AttemptOwner, val result: IterationResult, val blobs: List<ResultBlob>) {
    fun validate() {
        require(result.preparation == null)
        validateResultBlobs(blobs)
        require(blobs.all { it.sha in result.artifacts.values })
    }
    companion object {
        fun read(input: InputStream, headerLimit: Int = PACKED_HEADER_BYTES): WorkerPackedCommit {
            require(headerLimit in 1..LARGE_RESULT_BYTES)
            val prefix = input.readNBytes(4); require(prefix.size == 4)
            val size = java.nio.ByteBuffer.wrap(prefix).int; require(size in 1..headerLimit)
            val header = input.readNBytes(size); require(header.size == size)
            return Json.decodeFromString<WorkerPackedCommit>(String(header)).also { it.validate() }
        }
    }
}

internal fun validateResultBlobs(blobs: List<ResultBlob>) {
    require(blobs.size in 1..INLINE_FILES && blobs.map { it.sha }.distinct().size == blobs.size)
    require(blobs.all { SHA256.matches(it.sha) && it.bytes in 0..PACKED_BYTES.toLong() })
    require(blobs.sumOf { it.bytes } <= PACKED_BYTES)
}
