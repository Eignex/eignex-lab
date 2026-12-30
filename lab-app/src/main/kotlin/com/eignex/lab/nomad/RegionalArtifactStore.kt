package com.eignex.lab.nomad

import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.store.*

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * The coordinator's artifacts, with cloud build archives left in the regional store ([BuildArchives]) and, when
 * [results] is given, large cloud solve outputs too ([ResultBlobs]). An archive missing here is checked there by its
 * content hash alone, and either is copied here only once a reader here opens it, which is the only time its bytes
 * cross the internet.
 */
internal class RegionalArtifactStore(private val local: ArtifactStore, private val builds: BuildArchives,
                                     staging: Path, private val results: BuildArchives? = null) : ArtifactStore by local {
    private val scratch = RegionalFetchStaging(staging)
    // Complete result publication belongs to the local CAS, not the regional preparation archive store.
    override fun putComplete(job: Long, blobs: List<ResultBlob>, source: (ResultBlob) -> InputStream) =
        local.putComplete(job, blobs, source)
    /** Fetches of one blob into one job serialize; striped, so the locks stay bounded however many blobs are fetched. */
    private val fetches = Array(FETCH_STRIPES) { Any() }
    private fun held(job: Long, sha: String) = local.contains(job, sha)

    // An unreachable store holds nothing usable just now; readers then fail as they would without it.
    override fun regional(job: Long, sha: String): Boolean = !held(job, sha) && runCatching { builds.size(sha) }.getOrNull() != null
    override fun verify(job: Long, sha: String) {
        if (held(job, sha)) local.verify(job, sha) else checkNotNull(builds.size(sha)) { "artifact missing" }
    }
    override fun size(job: Long, sha: String): Long =
        if (held(job, sha)) local.size(job, sha) else checkNotNull(builds.size(sha)) { "artifact missing" }
    override fun regionalResult(sha: String): Long? =
        (results ?: throw RegionalResultRefused("no regional result store")).size(sha)
    override fun file(job: Long, sha: String): Path { fetch(job, sha); return local.file(job, sha) }
    override fun readFile(job: Long, sha: String): Path { fetch(job, sha); return local.readFile(job, sha) }
    override fun blob(job: Long, sha: String): ArtifactBlob { fetch(job, sha); return local.blob(job, sha) }
    override fun contains(job: Long, sha: String): Boolean = local.contains(job, sha)
    override fun open(job: Long, sha: String, verify: Boolean): InputStream { fetch(job, sha); return local.open(job, sha, verify) }

    /** Copy regional blob [sha] into [job]'s local artifacts; the local store checks its hash before publishing it. */
    private fun fetch(job: Long, sha: String) {
        if (held(job, sha)) return
        synchronized(fetches[Math.floorMod((job to sha).hashCode(), FETCH_STRIPES)]) {
            if (held(job, sha)) return
            // Not held anywhere: leave the local read to fail as it always has.
            val (store, size) = builds.size(sha)?.let { builds to it } ?: results?.size(sha)?.let { results to it } ?: return
            scratch.use { temporary ->
                store.get(sha, temporary)
                val offset = local.offset(job, sha)
                Files.newInputStream(temporary).use { input -> input.skipNBytes(offset); local.put(job, sha, size, offset, input) }
            }
        }
    }
}

private const val FETCH_STRIPES = 256
