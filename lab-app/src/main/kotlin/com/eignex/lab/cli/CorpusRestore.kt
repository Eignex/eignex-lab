package com.eignex.lab.cli

import com.eignex.lab.domain.Config
import com.eignex.lab.execution.InputRequestRetry
import com.eignex.lab.execution.RestoredCorpusFile
import com.eignex.lab.execution.SharedInputs
import com.eignex.lab.store.Store
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files

/** Lab-host maintenance using an already accepted preparation as the only source of input identities. */
internal object CorpusRestore {
    fun main(args: List<String>, config: Config): Int {
        val job = args.firstOrNull()?.toLongOrNull()
        if (args.size != 2 || job == null || job <= 0) {
            System.err.println("usage: eignex-lab corpus-restore ACCEPTED_PREPARATION_JOB COLLECTION")
            return 2
        }
        try {
            check(!System.getenv("LAB_SHARED_INPUT_SIGNER").isNullOrBlank()) {
                "LAB_SHARED_INPUT_SIGNER is required for authenticated restoration"
            }
            val inputs = checkNotNull(SharedInputs.environment(requests = InputRequestRetry(log = System.err::println))) {
                "shared input transport is not configured"
            }
            check(Files.isRegularFile(config.database)) { "lab database must already exist" }
            check(Files.isSameFile(config.corpusDir, inputs.root)) { "LAB_CORPUS and LAB_SHARED_INPUT_ROOT must identify the same directory" }
            val preparation = checkNotNull(Store(config.database).execution.acceptedPreparation(job)) {
                "job $job has no accepted preparation"
            }
            val collection = args[1]
            val files = inputs.restoreCollection(collection, preparation.sharedInputs, config.minFreeBytes)
            println(Json.encodeToString(Receipt(job, collection, files)))
            return 0
        } catch (failure: Exception) {
            System.err.println("corpus restore: ${failure.message ?: failure.javaClass.simpleName}")
            return 1
        }
    }

    @Serializable
    private data class Receipt(val acceptedJob: Long, val collection: String, val files: List<RestoredCorpusFile>)
}
