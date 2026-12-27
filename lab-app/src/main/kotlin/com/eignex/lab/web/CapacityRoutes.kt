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
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/**
 * The operator's view of Nomad capacity and the manual capacity leases, behind the API's password and same-site gate:
 * no worker route can create a lease.
 */
internal fun Route.capacityRoutes(services: ApiServices) {
    val config = services.config
    val store = services.store
    get("/capacity") {
        call.respond(io { readCapacityReport(config.nomadCapacityReport) } ?: throw ApiError.Unavailable("Nomad capacity has not reported"))
    }
    get("/nodes") {
        val page = io {
            nodesPage(config.local, services.host, readCapacityReport(config.nomadCapacityReport), store.capacityLeases.active(), services.capacitySettings.get(),
                readResultJournalReport(config.dataDir))
        }
        call.respondHtml(page)
    }
    get("/journal") {
        call.respond(io { readResultJournalReport(config.dataDir) } ?: throw ApiError.Unavailable("Result journal has not reported"))
    }
    get("/capacity/view") { call.respondRedirect("/nodes") }
    get("/capacity/leases") { call.respond(io { store.capacityLeases.active() }) }
    post("/capacity/leases") {
        if (config.nomadCapacitySettings == null) throw ApiError.Conflict("Nomad capacity is not configured")
        val settings = io { services.capacitySettings.get() } ?: throw ApiError.Unavailable("the Nomad capacity settings could not be read")
        val request = call.receive<CapacityRequest>()
        val pool = settings.pools.singleOrNull { it.id == request.pool } ?: throw ApiError.NotFound("unknown pool ${request.pool}")
        require(request.nodes in 1..pool.maxNodes && request.ttlSec in 1..3600) { "capacity requests must fit the pool limit and expire within one hour" }
        settings.maxVcpus?.let { limit ->
            require(request.nodes.toLong() * pool.vcpus <= limit) { "capacity request exceeds the global vCPU limit" }
        }
        pool.quotaGroup?.let { group ->
            require(request.nodes.toLong() * pool.vcpus <= settings.quotaGroups.getValue(group)) {
                "capacity request exceeds quota group $group vCPU limit"
            }
        }
        val poolsById = settings.pools.associateBy { it.id }
        val lease = io {
            store.capacityLeases.request(pool.id, request.nodes, request.ttlSec * 1000) { active ->
                val activePoolNodes = active.filter { it.pool == pool.id }.sumOf { it.nodes }
                if (activePoolNodes + request.nodes > pool.maxNodes) {
                    throw ApiError.Conflict("active capacity leases on pool ${pool.id} ($activePoolNodes) plus ${request.nodes} exceed pool limit ${pool.maxNodes}")
                }
                settings.maxVcpus?.let { limit ->
                    val activeVcpus = active.sumOf { lease -> (poolsById[lease.pool]?.vcpus?.toLong() ?: 0L) * lease.nodes }
                    if (activeVcpus + request.nodes.toLong() * pool.vcpus > limit) {
                        throw ApiError.Conflict("active capacity leases ($activeVcpus vCPUs) plus request exceed global limit $limit")
                    }
                }
                pool.quotaGroup?.let { group ->
                    val groupLimit = settings.quotaGroups.getValue(group)
                    val activeGroupVcpus = active.filter { poolsById[it.pool]?.quotaGroup == group }
                        .sumOf { lease -> (poolsById[lease.pool]?.vcpus?.toLong() ?: 0L) * lease.nodes }
                    if (activeGroupVcpus + request.nodes.toLong() * pool.vcpus > groupLimit) {
                        throw ApiError.Conflict("active capacity leases in quota group $group ($activeGroupVcpus vCPUs) plus request exceed limit $groupLimit")
                    }
                }
            }
        }
        call.respond(HttpStatusCode.Accepted, lease)
    }
    delete("/capacity/leases/{id}") {
        val id = call.parameters["id"]!!
        if (!io { store.capacityLeases.release(id) }) throw ApiError.NotFound("no such lease")
        call.respond(HttpStatusCode.NoContent)
    }
    get("/jobs/{id}/execution") {
        val id = io { call.existingJobId(store) }
        val reports = io { store.execution.reports(id) }
        if (call.wantsHtml()) call.respondHtml(executionPage(id, reports)) else call.respond(reports)
    }
}
