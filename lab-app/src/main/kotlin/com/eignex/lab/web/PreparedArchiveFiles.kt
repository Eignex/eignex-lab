package com.eignex.lab.web

import com.eignex.lab.domain.*
import com.eignex.lab.execution.JobTrim
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import java.nio.file.Files
import java.nio.file.Path

/** Accepted preparation archives remain listable without copying regional bytes onto the coordinator. */
internal class PreparedArchiveFiles(private val config: Config, private val store: Store, private val artifacts: ArtifactStore,
                                   private val nativeTrees: () -> NativePreparedTrees? = { NativePreparedTrees.environment() },
                                   private val verification: ArtifactFileVerification = ArtifactFileVerification()) {
    data class Archive(val blob: ArtifactBlob, val sha256: String) {
        val file: Path? get() = (blob as? ArtifactBlob.Loose)?.file
    }

    private fun trimmedDirectory(job: Long) = Files.exists(config.jobDir(job).resolve(JobFileNames.TRIMMED))

    private fun accepted(job: Long): Map<String, String> {
        // A fetch must not resurrect bulk that the existing retention policy has already trimmed.
        if (trimmedDirectory(job)) return emptyMap()
        return buildMap {
            for (prep in store.execution.acceptedPreparationSummaries(job)) {
                val iteration = prep.iteration
                if (store.execution.preparationTrimmed(job, iteration)) continue
                for ((name, sha) in prep.artifacts) {
                    if (name.startsWith("preparation/") && name.endsWith(".zip") && sha.matches(SHA256)) {
                        val logical = ExecutionStore.preparationArtifactName(iteration, name)
                        safeRelative(logical)
                        put(logical, sha)
                    }
                }
            }
        }
    }

    /**
     * The accepted archives as listed files. One whose size cannot be read just now (its regional store unreachable)
     * is listed with unknown size rather than failing the whole listing: every other file of the job stays fetchable,
     * and a fetch of that archive reports its own failure.
     */
    fun entries(job: Long): List<FileEntry> = accepted(job).map { (name, sha) ->
        val projected = jobFile(config.jobDir(job), name.split('/'))
        val bytes = try { projected?.let(Files::size) ?: artifacts.size(job, sha) } catch (failure: Exception) {
            System.err.println("job $job archive $name size unavailable: ${failure.javaClass.simpleName}: ${failure.message}")
            FileEntry.UNKNOWN_BYTES
        }
        FileEntry(name, bytes, sha)
    }

    fun resolve(job: Long, segments: List<String>): Archive? {
        if (segments.firstOrNull() != "preparation" || segments.lastOrNull()?.endsWith(".zip") != true) return null
        val projected = jobFile(config.jobDir(job), segments) // Validate request paths before looking up any blob.
        val sha = accepted(job)[segments.joinToString("/")]
        if (sha == null) {
            if (trimmedDirectory(job)) return null
            val snapshot = store.execution.acceptedPreparations(job).flatMap { (iteration, prep) ->
                if (store.execution.preparationTrimmed(job, iteration)) emptyList()
                else prep.bundles.filter {
                    it.tree != null && segments == ExecutionStore.preparationArtifactName(iteration, "preparation/${it.commit}.zip").split('/')
                }
            }.singleOrNull() ?: return null
            // An explicit export stays available without making every ordinary result fetch create a ZIP.
            val hold = store.holds.take(job, JobTrim.HOLD_MS)
            try { return available {
                val (file, digest) = requireNotNull(nativeTrees()).archiveIdentity(snapshot)
                Archive(ArtifactBlob.Loose(file, Files.size(file)), digest)
            } } finally { store.holds.release(job, hold.id) }
        }
        val blob = available {
            projected?.also { verification.verify(it, sha) }?.let { ArtifactBlob.Loose(it, Files.size(it)) }
                ?: artifacts.blob(job, sha)
        }
        return Archive(blob, sha)
    }

    private fun <T> available(read: () -> T): T = try { read() } catch (failure: Exception) {
        System.err.println("accepted preparation archive unavailable: ${failure.javaClass.simpleName}: ${failure.message}")
        throw ApiError.Unavailable("accepted preparation archive unavailable")
    }
}
