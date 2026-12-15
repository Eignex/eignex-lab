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
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.JsonObject

/** Submitting experiments ([ExperimentService]) and reading their plans, cases and results in every format. */
internal fun Route.experimentRoutes(services: ApiServices) {
    val store = services.store
    // An experiment is queued as a job with no commands; the runner plans its cases when it first sets it up.
    post("/experiments") {
        when (val submission = services.experiments.submit(call.receive<JsonObject>())) {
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
        call.respondText(io { BenchRuns.metricsCsv(store.plans.cases(call.longParam())) }, ContentType.Text.CSV)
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
        call.respondText(io { Results.casesCsv(OptimumClaims.qualify(store, store.plans.cases(call.longParam()))) }, ContentType.Text.CSV)
    }
    get("/experiments/{id}/bench.csv") {
        val id = call.longParam()
        val arm = call.parameters["arm"] ?: throw ApiError.Invalid("arm is required")
        val seed = call.parameters["seed"]?.let { it.toLongOrNull() ?: throw ApiError.Invalid("seed must be a number") }
        call.respondText(io { Results.benchCsv(OptimumClaims.qualify(store, store.plans.cases(id)), arm, seed) }, ContentType.Text.CSV)
    }
}

/** Cases `/experiments/{id}/cases.jsonl` reads from the store at once. */
private const val CASES_PAGE = 32
