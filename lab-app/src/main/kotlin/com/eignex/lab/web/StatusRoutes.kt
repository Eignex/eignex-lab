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
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/** The queue page, the lab's health and disk, where jobs may run, and the requests to the runner. */
internal fun Route.statusRoutes(services: ApiServices) {
    val config = services.config
    val store = services.store
    get("/") {
        val before = call.parameters["before"]?.let { it.toLongOrNull() ?: throw ApiError.Invalid("before must be a number") }
        val name = call.parameters["name"]?.takeIf { it.isNotBlank() }
        val run = call.parameters["run"]?.let { it.toLongOrNull() ?: throw ApiError.Invalid("run must be a number") }
        val started = System.nanoTime()
        val page = io {
            val view = services.pageQueries.index(before, name, run)
            val histories = if (before == null && name == null && run == null) view.active.associate { it.id to services.estimates.lookup(it) } else emptyMap()
            indexPage(config.status, services.host, view.active, view.schedules, view.history, PAGE_SIZE, view.before, view.name,
                { histories[it.id] }, view.hosts, view.nodes, view.free, view.held, view.nativeUpdatePending, view.parallelism, view.run)
        }
        call.response.header("Server-Timing", "render;dur=${(System.nanoTime() - started) / 1_000_000.0}")
        call.respondHtml(page)
    }
    get("/disk") {
        val view = io { services.pageQueries.disk() }
        if (call.wantsHtml()) call.respondHtml(diskPage(view.disk, view.holds, view.database, view.volumes, view.held))
        else call.respond((view.disk ?: DiskReport(0, view.freeBytes, emptyList()))
            .copy(holds = view.holds, database = view.database, volumes = view.volumes, held = view.held))
    }
    get("/health") {
        call.respond(io {
            val jobs = store.activeJobs()
            Health(true, jobs.count { it.status == Status.QUEUED }, jobs.count { it.status == Status.RUNNING }, freeBytes(config.dataDir),
                services.host.copy(cpu = config.cpuCapabilities, nodeTags = config.localNodeTags),
                runCatching { Volumes.hold(config.paths, config.minFreeBytes) }.getOrNull(), Volumes.report(config.paths),
                readResultJournalReport(config.dataDir), RunningRelease.current,
                readCoordinatorHeartbeats(config.dataDir), readWatchdogReport(config.dataDir))
        })
    }
    // Throughput of the jobs that ended in the last `days` UTC days (default 7), read from what the lab records anyway.
    get("/kpi") {
        val days = call.parameters["days"]?.let { it.toIntOrNull()?.takeIf { n -> n in 1..90 } ?: throw ApiError.Invalid("days must be 1 to 90") } ?: 7
        call.respond(io { store.kpis.report(days) })
    }
    // Where each active job may run and why a queued one waits ([Waiting]), by the rules the runner and the cloud
    // worker follow; read-only.
    get("/placement") {
        call.respond(io { Waiting.report(config.status, store, services.estimates::lookup) })
    }
    get("/placement/{id}") {
        val id = call.longParam()
        val placement = io {
            Waiting.report(config.status, store, services.estimates::lookup).jobs.firstOrNull { it.id == id }
                ?: store.jobsByIds(listOf(id)).firstOrNull()?.let {
                    Waiting.placement(config.status, it, Waiting.view(config.status, store), null, services.estimates::lookup, store.hostProgress(listOf(id))[id].orEmpty())
                }
        } ?: throw ApiError.NotFound("no such job $id")
        call.respond(placement)
    }
    // The runner fetches within seconds and, when the lab's upstream moved, updates between the running job's cases.
    post("/update") {
        io { services.signals.requestUpdate() }
        call.respond(HttpStatusCode.Accepted, "update requested")
    }
    // The runner cleans Docker up ([DockerCleanup]) once it is between jobs and no container runs.
    post("/docker-cleanup") {
        if (!io { services.signals.requestDockerCleanup() }) throw ApiError.Conflict("docker is off on this lab (LAB_DOCKER=none)")
        call.respond(HttpStatusCode.Accepted, "docker cleanup requested: it runs between jobs")
    }
}
