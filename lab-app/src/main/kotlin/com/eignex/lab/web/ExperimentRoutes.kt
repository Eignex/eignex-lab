package com.eignex.lab.web

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.DefaultJson
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** Submitting experiments ([ExperimentService]) and reading their plans, cases and results in every format. */
internal fun Route.experimentRoutes(services: ApiServices) {
    val store = services.store
    val idempotency = services.submitIdempotency
    // An experiment is queued as a job with no commands; the runner plans its cases when it first sets it up.
    post("/experiments") {
        val body = call.receive<JsonObject>()
        val key = call.request.header("Idempotency-Key")?.trim()?.takeIf { it.isNotEmpty() }
        val submission = if (key == null) {
            services.experiments.submit(body)
        } else {
            require(key.length <= MAX_IDEMPOTENCY_KEY_CHARS && key.none(Char::isISOControl)) { "invalid Idempotency-Key header" }
            idempotency.execute(key, sha256Hex(body.toString())) { services.experiments.submit(body) }
        }
        when (submission) {
            is Submission.Queued -> call.respond(HttpStatusCode.Created, submission.created)
            is Submission.Refused -> throw ApiError.Conflict(submission.reason)
        }
    }
    // A new job with an ended bench job's recipe, frozen to some of its workloads; the ended job itself is unchanged.
    post("/jobs/{id}/rerun") {
        val id = call.longParam()
        val spec = call.receive<RerunSpec>()
        when (val submission = services.experiments.rerun(id, spec.cases) ?: throw ApiError.NotFound("no such job")) {
            is Submission.Queued -> call.respond(HttpStatusCode.Created, submission.created)
            is Submission.Refused -> throw ApiError.Conflict(submission.reason)
        }
    }
    get("/experiments/{id}/metrics.csv") {
        val id = call.longParam()
        val cases = io { store.plans.pageCases(id) }
        call.respondTextWriter(ContentType.Text.CSV) { BenchRuns.writeMetricsCsv(cases, this) }
    }
    get("/experiments/{id}/cases") {
        val id = call.longParam()
        if (call.parameters["paired"] == "true") {
            val pairs = io {
                val job = call.job(store, withCommands = false)
                val arms = store.plans.arms(id).map { it.arm }.ifEmpty { Experiments.arms(job.experiment) }
                val labels = arms.map { it.label }
                val references = arms.filter { it.values["backend"] == REFERENCE_BACKEND }.map { it.label }.toSet()
                val rows = pairedResults(labels, OptimumClaims.qualify(store, store.plans.pageCases(id)), references)
                PairedReport(labels[0], labels[1], rows)
            }
            call.respond(pairs)
        } else call.respond(io { store.plans.cases(id) })
    }
    // Every case whole, as JSON Lines: its record with its final witness, its build provenance and the lab's verdict
    // as `labCheck`, its producer record as the database keeps it, cut to its time to best ([StoredRecords]). It is
    // read and written a page of cases at a time, so a job of thousands of cases with large witnesses streams out
    // without being held in memory, and the store is free between pages.
    get("/experiments/{id}/cases.jsonl") {
        val id = call.longParam()
        call.respondTextWriter(ContentType("application", "x-ndjson")) {
            var from = 0
            while (true) {
                val page = io { store.plans.cases(id, from, CASES_PAGE) }
                for (case in page) write(DefaultJson.encodeToString(CaseResult.serializer(), case) + "\n")
                flush()
                if (page.size < CASES_PAGE) break
                from = page.last().index + 1
            }
        }
    }
    // Its case processes' peak resident memory, overall and by arm ([PeakMemory]), to size the memory a case reserves.
    get("/experiments/{id}/memory") {
        call.respond(io { PeakMemory.of(store.plans.peakMemory(call.existingJobId(store))) })
    }
    get("/experiments/{id}/cases.csv") {
        val id = call.longParam()
        val cases = io { OptimumClaims.qualify(store, store.plans.csvCases(id)) }
        call.respondTextWriter(ContentType.Text.CSV) { Results.writeCasesCsv(cases, this) }
    }
    get("/experiments/{id}/bench.csv") {
        val id = call.longParam()
        val arm = call.parameters["arm"] ?: throw ApiError.Invalid("arm is required")
        val seed = call.parameters["seed"]?.let { it.toLongOrNull() ?: throw ApiError.Invalid("seed must be a number") }
        val cases = io { OptimumClaims.qualify(store, store.plans.pageCases(id)) }
        call.respondTextWriter(ContentType.Text.CSV) { Results.writeBenchCsv(cases, arm, seed, this) }
    }
}

/**
 * Bounded single-flight deduplication for `POST /experiments` carrying an `Idempotency-Key` header.
 * Retries with the same key and identical request payload return the original [Submission.Queued] response;
 * reusing a key with a different payload returns a conflict.
 */
internal class SubmitIdempotency(private val capacity: Int = MAX_IDEMPOTENCY_KEYS) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Stored(val payloadHash: String, val submission: Submission.Queued)
    private class Pending(val payloadHash: String, val deferred: CompletableDeferred<Submission> = CompletableDeferred())

    private val completed = object : LinkedHashMap<String, Stored>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Stored>?): Boolean = size > capacity
    }
    private val inFlight = HashMap<String, Pending>()

    suspend fun execute(key: String, payloadHash: String, submit: suspend () -> Submission): Submission {
        val pending = synchronized(this) {
            completed[key]?.let { stored ->
                if (stored.payloadHash != payloadHash) throw ApiError.Conflict("Idempotency-Key reused with a different request body")
                return stored.submission
            }
            val existing = inFlight[key]
            if (existing != null) {
                if (existing.payloadHash != payloadHash) throw ApiError.Conflict("Idempotency-Key reused with a different request body")
                existing
            } else {
                val created = Pending(payloadHash)
                inFlight[key] = created
                // Run detached from the owning HTTP request's cancellation so a committed store.create() is
                // always recorded and shared with coalesced waiters and subsequent retries.
                scope.launch {
                    try {
                        val result = submit()
                        synchronized(this@SubmitIdempotency) {
                            inFlight.remove(key, created)
                            if (result is Submission.Queued) completed[key] = Stored(payloadHash, result)
                        }
                        created.deferred.complete(result)
                    } catch (failure: Throwable) {
                        synchronized(this@SubmitIdempotency) { inFlight.remove(key, created) }
                        created.deferred.completeExceptionally(failure)
                    }
                }
                created
            }
        }
        return pending.deferred.await()
    }

    override fun close() {
        scope.cancel()
    }
}

/** Cases `/experiments/{id}/cases.jsonl` reads from the store at once. */
private const val CASES_PAGE = 32
private const val MAX_IDEMPOTENCY_KEYS = 1024
private const val MAX_IDEMPOTENCY_KEY_CHARS = 128
