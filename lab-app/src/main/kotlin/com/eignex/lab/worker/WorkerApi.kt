package com.eignex.lab.worker

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import io.ktor.http.*
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.io.readByteArray
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.coroutines.withContext
import io.ktor.util.AttributeKey
import java.net.URI

@Serializable data class WorkerRegistration(val release: String)
/**
 * A worker that sets [wait] keeps its session through journal pressure, asking again after [SolveWait.retryMs]. One that
 * names its [claim] runs several attempts at once: each new name asks for the next whole row that fits the session's free
 * case slots, and asking again under the same name returns the same attempt ([ExecutionStore.claim]).
 */
@Serializable data class ClaimRequest(val wait: Boolean = false, val claim: String? = null)
@Serializable data class SolveWait(val retryMs: Long)
@Serializable data class WorkerSelection(val owner: AttemptOwner, val selections: List<List<Problem>>)
@Serializable data class WorkerBenchSelections(val owner: AttemptOwner, val keys: List<String>)
@Serializable data class WorkerCommit(val owner: AttemptOwner, val result: IterationResult)
/** Preparation commit whose serialized [WorkerCommit] was uploaded to the job's artifact store under [sha256]. */
@Serializable data class WorkerArtifactCommit(val owner: AttemptOwner, val sha256: String, val bytes: Long, val encoding: String = "identity") {
    init {
        require(SHA256.matches(sha256)) { "invalid preparation commit digest" }
        require(encoding in setOf("identity", RequestEncoding.ZSTD)) { "unsupported preparation commit encoding" }
        val limit = if (encoding == RequestEncoding.ZSTD) RequestEncoding.encodedLimit(PREPARATION_COMMIT_BYTES) else PREPARATION_COMMIT_BYTES
        require(bytes in 1..limit) { "preparation commit artifact exceeds transport limit" }
    }
}
@Serializable data class WorkerPhase(val owner: AttemptOwner, val phase: String)
@Serializable data class WorkerPreparationProgress(val owner: AttemptOwner, val progress: PreparationProgress)
@Serializable data class WorkerPreparationDiagnostics(val owner: AttemptOwner, val diagnostics: PreparationDiagnostics)
@Serializable data class WorkerResourceCheckpoint(val owner: AttemptOwner, val checkpoint: ResourceCheckpoint)
@Serializable data class WorkerBuildError(val owner: AttemptOwner, val detail: String)
@Serializable data class WorkerProgress(val owner: AttemptOwner, val index: Int)
@Serializable data class LeaseReply(val leaseMs: Long, val runRemainingMs: Long? = null)
@Serializable data class UploadReply(val offset: Long)

/**
 * Separate listener from the password-authenticated operator API. No operator routes or provider control methods.
 * [inputSigner] is the loopback signer of shared inputs (`LAB_SHARED_INPUT_SIGNER`), read once when the coordinator
 * starts; without one, a request for a signature is refused as unavailable.
 */
fun Application.workerApi(
    store: Store,
    backend: NomadBackend,
    artifacts: ArtifactStore,
    inputSigner: URI? = System.getenv("LAB_SHARED_INPUT_SIGNER")?.takeIf { it.isNotBlank() }?.let(::URI),
    /** The shared Gradle remote build cache for preparations; null answers every lookup as a miss. */
    gradleCache: GradleBuildCache? = null,
    /** Optional single-use host bootstrap token store for providers without a Secrets Manager (such as Hetzner). */
    bootstrapTokens: HostBootstrapTokens? = null,
    workAllowed: () -> Boolean,
) {
    install(ContentNegotiation) { json(Json { encodeDefaults = false }) }
    install(StatusPages) {
        exception<ExecutionFenced> { call, _ -> call.respond(HttpStatusCode.Conflict, "execution fenced") }
        exception<RegionalResultRefused> { call, cause ->
            call.application.log.warn("regional result refused: ${cause.message}")
            call.respond(HttpStatusCode.UnprocessableEntity, "regional result refused") }
        exception<IllegalArgumentException> { call, cause ->
            val detail = cause.message?.replace(Regex("\\s+"), " ")?.trim()?.take(512)?.ifEmpty { null }
            call.application.log.warn("worker request rejected: ${cause.javaClass.simpleName}${detail?.let { ": $it" } ?: ""} at ${cause.stackTrace.firstOrNull { it.className.startsWith("com.eignex.lab.") }}")
            call.respond(HttpStatusCode.BadRequest, detail ?: "invalid worker request") }
        exception<WorkerStorageHeld> { call, _ ->
            call.response.header(STORAGE_HELD_HEADER, "true")
            call.respond(HttpStatusCode.ServiceUnavailable, "worker storage admission held")
        }
        exception<IllegalStateException> { call, _ -> call.respond(HttpStatusCode.ServiceUnavailable, "worker service unavailable") }
    }
    fun requireWritableStorage() { if (!workAllowed()) throw WorkerStorageHeld() }
    val cachePartitions = Lru<String, String>(256)
    val sessionBundleSummaries = Lru<String, Map<String, BundleSummary>>(256)
    fun bundleSummary(session: String, sha: String): BundleSummary? {
        val bundles = sessionBundleSummaries[session] ?: store.execution
            .manifestBundles(store.execution.manifestSummary(session))
            .associateBy { it.sha256 }
            .also { sessionBundleSummaries[session] = it }
        return bundles[sha]
    }
    /**
     * One partition per repository and platform of the session's built bundle, so entries never cross either.
     * Resolved from the session's placed platform and lightweight bundle summaries (never full manifest JSON)
     * and cached per session; returns null if a multi-platform manifest's session target is ambiguous.
     */
    fun cachePartition(cache: GradleBuildCache, session: String): String? {
        cachePartitions.get(session)?.let { return it }
        val placement = store.execution.placement(session)
        val built = store.execution.manifestBundles(store.execution.manifestSummary(session)).filter { it.build != null }
        if (built.isEmpty()) return null
        val (targetOs, targetArch) = when {
            placement.targetOs != null && placement.targetArch != null -> placement.targetOs to placement.targetArch
            placement.preparationIteration != null -> {
                val parts = placement.preparationIteration.split(':')
                if (parts.size == 3 && parts[0] == ExecutionStore.PREPARATION) parts[1] to parts[2] else null to null
            }
            else -> null to null
        }
        val matched = when {
            targetOs != null && targetArch != null -> built.filter { it.os == targetOs && it.arch == targetArch }
            else -> {
                val byOs = when (placement.enforcement) {
                    CpuEnforcement.ADVISORY_NATIVE -> built.filter { it.os == "mac" }
                    CpuEnforcement.HARD_QUOTA -> built.filter { it.os == "linux" }
                    null -> built
                }
                val platforms = byOs.map { it.os to it.arch }.distinct()
                if (platforms.size == 1) byOs else emptyList()
            }
        }
        val bundle = matched.firstOrNull() ?: return null
        return cache.partition(bundle.repository, bundle.os, bundle.arch, bundle.toolchain).also { cachePartitions[session] = it }
    }
    routing {
        route("/worker/v1/sessions/{id}") {
            intercept(ApplicationCallPipeline.Call) {
                withContext(CoordinatorIo.control) { proceed() }
            }
            install(WorkerAuth) { this.backend = backend }
            post("/register") {
                withContext(CoordinatorIo.register) {
                    // Its credentials are checked as the session is bound to them; a registration is a release name, no more.
                    val c = call.credentials(); val body = Json.decodeFromString<WorkerRegistration>(call.bodyText(REGISTRATION_BYTES))
                    val manifest = backend.register(c.session, c.token, c.allocation, c.identity, body.release)
                    // Cloud workers then encode their result requests, which leave the provider as metered egress. The native
                    // worker's never leave the machine and stay raw, sparing the CPU its benchmarks measure on.
                    // Every worker sends its cases' peak memory to this coordinator, which keeps it in their records.
                    if (!store.execution.placement(c.session).native) {
                        call.response.header(RequestEncoding.ACCEPT_HEADER, RequestEncoding.ZSTD)
                        call.response.header(RecordTransfer.HEADER, "${RecordTransfer.COMPACT}, ${RecordTransfer.PEAK_MEMORY}")
                    } else call.response.header(RecordTransfer.HEADER, RecordTransfer.PEAK_MEMORY)
                    // Row ordering and session width belong to the coordinator (workers read manifest.budget); pinned workers decode strictly.
                    call.respond(manifest.copy(experiment = manifest.experiment.copy(repeatOrder = RepeatOrder.PROBLEM, sessionVcpus = null)))
                }
            }
            // Gradle's HTTP build cache protocol, proxied by the worker: 404 is a miss, and a refused write is not an error.
            get("/gradle-cache/{key}") {
                val s = call.session
                val cache = gradleCache?.takeIf { s.executionClass == ExecutionClass.PREPARE }
                val entry = cache?.let {
                    withContext(CoordinatorIo.artifacts) {
                        cachePartition(it, s.id)?.let { partition -> it.get(partition, call.parameters["key"]!!) }
                    }
                }
                if (entry == null) call.respond(HttpStatusCode.NotFound) else call.respondFile(entry.toFile())
            }
            put("/gradle-cache/{key}") {
                requireWritableStorage(); val s = call.session
                if (s.desired == Desired.STOP) throw ExecutionFenced("session stopped")
                val cache = gradleCache?.takeIf { s.executionClass == ExecutionClass.PREPARE }
                if (cache == null) { call.respond(HttpStatusCode.NotFound); return@put }
                val stored = withContext(CoordinatorIo.artifacts) {
                    val partition = cachePartition(cache, s.id) ?: return@withContext null
                    call.receiveChannel().toInputStream().use { cache.put(partition, call.parameters["key"]!!, it) }
                }
                if (stored == null) { call.respond(HttpStatusCode.NotFound); return@put }
                call.respond(when (stored) {
                    GradleBuildCache.Put.STORED -> HttpStatusCode.Created
                    GradleBuildCache.Put.TOO_LARGE -> HttpStatusCode.PayloadTooLarge
                    GradleBuildCache.Put.INCOMPLETE -> HttpStatusCode.BadRequest
                })
            }
            post("/claim") {
                requireWritableStorage(); call.session
                val c = call.credentials()
                val request = lenientJson.decodeFromString<ClaimRequest>(call.bodyText(CLAIM_BYTES).ifBlank { "{}" })
                val claim = try { backend.claim(c.session, c.token, c.allocation, waitWhenHeld = request.wait, claimId = request.claim) }
                    catch (_: SolveAdmissionHeld) { call.respond(HttpStatusCode.Accepted, SolveWait(SOLVE_WAIT_MS)); return@post }
                if (claim == null) call.respond(HttpStatusCode.NoContent) else call.respond(claim)
            }
            post("/renew") {
                // Lease and status updates must survive admission holds.
                val s = call.session; val owner = Json.decodeFromString<AttemptOwner>(call.bodyText()); s.requireOwns(owner)
                store.execution.renew(owner); call.respond(LeaseReply(ExecutionStore.LEASE_MS, store.execution.remainingRunMs(s.id)))
            }
            post("/phase") {
                // Lease and status updates must survive admission holds.
                val s = call.session; val body = Json.decodeFromString<WorkerPhase>(call.bodyText()); s.requireOwns(body.owner)
                store.execution.phase(body.owner, body.phase); call.respond(HttpStatusCode.NoContent)
            }
            post("/preparation-progress") {
                val s = call.session; val body = Json.decodeFromString<WorkerPreparationProgress>(call.bodyText(16 * 1024))
                s.requireOwns(body.owner)
                store.execution.preparationProgress(body.owner, body.progress); call.respond(HttpStatusCode.NoContent)
            }
            post("/preparation-diagnostics") {
                val s = call.session; val body = Json.decodeFromString<WorkerPreparationDiagnostics>(call.bodyText(128 * 1024))
                s.requireOwns(body.owner)
                store.execution.preparationDiagnostics(body.owner, body.diagnostics); call.respond(HttpStatusCode.NoContent)
            }
            post("/resource-checkpoint") {
                // Cost evidence remains writable briefly after fencing; result and lease routes stay fenced.
                val s = call.session; val body = Json.decodeFromString<WorkerResourceCheckpoint>(call.bodyText(16 * 1024))
                s.requireOwns(body.owner)
                store.execution.resourceCheckpoint(body.owner, body.checkpoint); call.respond(HttpStatusCode.NoContent)
            }
            post("/deadline-diagnostics") {
                // Deliberately independent of work admission: these bytes cannot become accepted results.
                val s = call.session
                val owner = Json.decodeFromString<AttemptOwner>(call.request.headers["X-Lab-Attempt"] ?: throw ExecutionFenced("attempt required"))
                s.requireOwns(owner)
                store.execution.authorizeDeadlineDiagnostics(owner)
                val body = Json.decodeFromString<WorkerDiagnosticFiles>(call.bodyText(WorkerDiagnostics.WIRE_BYTES))
                withContext(CoordinatorIo.artifacts) { backend.diagnostics.retain(owner, body) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/progress") {
                // Lease and status updates must survive admission holds.
                val s = call.session; val body = Json.decodeFromString<WorkerProgress>(call.bodyText())
                s.requireOwns(body.owner)
                store.execution.caseStarted(body.owner, body.index); call.respond(HttpStatusCode.NoContent)
            }
            put("/logs/{index}/{stream}") {
                withContext(CoordinatorIo.artifacts) {
                    requireWritableStorage(); val s = call.session
                    val owner = Json.decodeFromString<AttemptOwner>(call.request.headers["X-Lab-Attempt"] ?: throw ExecutionFenced("attempt required"))
                    s.requireOwns(owner)
                    val bytes = call.bodyBytes(WorkerLogs.CHUNK_BYTES)
                    val offset = backend.logs.append(owner, call.parameters["index"]!!.toInt(), call.parameters["stream"]!!,
                        call.request.queryParameters["offset"]!!.toLong(), bytes)
                    call.respond(UploadReply(offset))
                }
            }
            put("/worker-log") {
                // The worker's own console, appended at an offset like a case log; any session state may still send it.
                withContext(CoordinatorIo.artifacts) {
                    val s = call.session
                    require(!call.encodedBody())
                    val bytes = call.receiveChannel().readRemaining((WorkerLogs.CHUNK_BYTES + 1).toLong()).readByteArray()
                    require(bytes.size <= WorkerLogs.CHUNK_BYTES)
                    call.respond(UploadReply(backend.logs.appendWorker(s, call.request.queryParameters["offset"]!!.toLong(), bytes)))
                }
            }
            post("/build-failed") {
                // Lease and status updates must survive admission holds.
                val s = call.session; val body = Json.decodeFromString<WorkerBuildError>(call.bodyText())
                s.requireOwns(body.owner)
                store.execution.rejectBuild(body.owner, body.detail); call.respond(HttpStatusCode.NoContent)
            }
            post("/run-timeout") {
                // Lease and status updates must survive admission holds.
                val s = call.session; val owner = Json.decodeFromString<AttemptOwner>(call.bodyText())
                s.requireOwns(owner)
                store.execution.runTimedOut(owner); call.respond(HttpStatusCode.NoContent)
            }
            post("/selection") {
                withContext(CoordinatorIo.artifacts) {
                    requireWritableStorage(); val session = call.session
                    @OptIn(ExperimentalSerializationApi::class)
                    val body = call.bodyStream(PREPARATION_SELECTION_BYTES).use { Json.decodeFromStream<WorkerSelection>(it) }
                    require(body.owner.session == session.id && body.owner.allocation == session.allocation)
                    call.respond(backend.selectPreparation(body.owner, body.selections))
                }
            }
            post("/bench-selections") {
                // Read-only: accepted planner outputs by selection key, for the preparing attempt that asks.
                requireWritableStorage(); val session = call.session
                require(session.executionClass == ExecutionClass.PREPARE)
                val body = Json.decodeFromString<WorkerBenchSelections>(call.bodyText(64 * 1024))
                require(body.owner.session == session.id && body.owner.allocation == session.allocation)
                require(body.keys.size in 1..BenchSelections.MAX_KEYS && body.keys.all { it.matches(SHA256) })
                call.respond(store.execution.benchSelections(body.owner, body.keys.distinct()))
            }
            post("/input-signature") {
                withContext(CoordinatorIo.signing) {
                    requireWritableStorage(); val session = call.session
                    require(session.executionClass == ExecutionClass.PREPARE || session.executionClass == ExecutionClass.SOLVE)
                    val owner = Json.decodeFromString<AttemptOwner>(call.request.headers["X-Lab-Attempt"] ?: throw ExecutionFenced("attempt required"))
                    require(owner.session == session.id && owner.allocation == session.allocation); store.execution.authorize(owner)
                    val signature = Json.decodeFromString<InputSignature>(call.bodyText(8192))
                    if (signature.method == "HEAD" || signature.method == "GET") {
                        // Cloud workers outside the store's private network request short-lived read URLs through their leased attempt;
                        // result-blobs stay coordinator-only.
                        require(signature.sha256 == null && signature.bytes == null)
                        require(signature.key.split('/').none { it in setOf("", ".", "..") } && '\\' !in signature.key && '\u0000' !in signature.key)
                        require(signature.key.matches(Regex("(?:input-blobs|build-blobs)/[a-f0-9]{64}")) ||
                            signature.key.matches(Regex("corpus-packs/[A-Za-z0-9][A-Za-z0-9._-]*\\.tar")) ||
                            signature.key.startsWith("corpus/"))
                        val signer = inputSigner ?: throw IllegalStateException("no shared input signer is configured")
                        call.respond(signInput(signer, signature))
                        return@withContext
                    }
                    require(signature.method == "PUT" && signature.sha256?.matches(SHA256) == true)
                    if (session.executionClass == ExecutionClass.SOLVE) {
                        // A solve may only store its own outputs: by content hash, within one PUT, while its attempt is leased.
                        require(signature.key == ResultBlobs.key(signature.sha256.orEmpty()) && signature.bytes != null && signature.bytes in 0..ResultBlobs.MAX_BYTES)
                        val signer = inputSigner ?: throw RegionalResultRefused("no shared input signer is configured")
                        // A signer that refuses the prefix (not yet granted) is a refusal, not an outage: the worker sends the bytes here.
                        val signed = try { signInput(signer, signature.copy(bytes = null)) }
                            catch (failure: IllegalStateException) { throw RegionalResultRefused("result signing refused: ${failure.message}") }
                        call.respond(signed)
                        return@withContext
                    }
                    require(signature.key == "input-blobs/${signature.sha256}" || signature.key == "${BuildArchives.PREFIX}/${signature.sha256}" ||
                        signature.key.matches(Regex("corpus-packs/[A-Za-z0-9][A-Za-z0-9._-]*\\.tar")))
                    val signer = inputSigner ?: throw IllegalStateException("no shared input signer is configured")
                    call.respond(signInput(signer, signature))
                }
            }
            post("/commit") {
                withContext(CoordinatorIo.artifacts) {
                    requireWritableStorage(); val s = call.session
                    val body = Json.decodeFromString<WorkerCommit>(call.bodyText(if (s.executionClass == ExecutionClass.PREPARE) 64 * 1024 * 1024 else 4 * 1024 * 1024)); s.requireOwns(body.owner)
                    backend.commit(body.owner, body.result); call.respond(HttpStatusCode.NoContent)
                }
            }
            post("/commit-preparation") {
                withContext(CoordinatorIo.artifacts) {
                    requireWritableStorage(); val s = call.session
                    require(s.executionClass == ExecutionClass.PREPARE) { "only preparations may commit by artifact" }
                    val ref = Json.decodeFromString<WorkerArtifactCommit>(call.bodyText(4096))
                    s.requireOwns(ref.owner)
                    store.execution.authorizePreparationCommit(ref.owner)
                    require(artifacts.size(s.jobId, ref.sha256) == ref.bytes) { "preparation commit artifact size mismatch" }
                    val body = artifacts.open(s.jobId, ref.sha256).use { raw ->
                        @OptIn(ExperimentalSerializationApi::class)
                        RequestEncoding.decodeStream(raw, PREPARATION_COMMIT_BYTES, ref.encoding == RequestEncoding.ZSTD).use {
                            Json.decodeFromStream<WorkerCommit>(it)
                        }
                    }
                    require(body.owner == ref.owner) { "preparation commit owner differs from artifact reference" }
                    backend.commit(body.owner, body.result)
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            post("/commit-large") {
                // Keep large records out of the small-result dispatcher and preserve its 4 MiB request limit.
                withContext(CoordinatorIo.packedResults) {
                    requireWritableStorage(); val s = call.session
                    require(s.executionClass == ExecutionClass.SOLVE)
                    val body = Json.decodeFromString<WorkerCommit>(call.bodyText(LARGE_RESULT_BYTES)); s.requireOwns(body.owner)
                    backend.commit(body.owner, body.result); call.respond(HttpStatusCode.NoContent)
                }
            }
            post("/commit-inline") {
                val started = System.nanoTime()
                withContext(CoordinatorIo.results) {
                    val dispatched = System.nanoTime()
                    requireWritableStorage(); val session = call.session
                    val body = Json.decodeFromString<WorkerInlineCommit>(call.bodyText())
                    val received = System.nanoTime()
                    require(body.owner.session == session.id && body.owner.allocation == session.allocation)
                    store.execution.authorizeCommit(body.owner, body.result)
                    val authorized = System.nanoTime()
                    artifacts.putAll(session.jobId, body.decoded())
                    val written = System.nanoTime()
                    backend.commit(body.owner, body.result)
                    val accepted = System.nanoTime()
                    if (accepted - started > 250_000_000) System.err.println("coordinator commit timing: job=${session.jobId} queueMs=${(dispatched-started)/1_000_000} receiveMs=${(received-dispatched)/1_000_000} authorizeMs=${(authorized-received)/1_000_000} writeMs=${(written-authorized)/1_000_000} acceptMs=${(accepted-written)/1_000_000}")
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            for ((path, headerLimit) in listOf("commit-packed" to PACKED_HEADER_BYTES, "commit-packed-large" to LARGE_RESULT_BYTES)) post("/$path") {
                if (artifacts !is ResultJournal) { call.respond(HttpStatusCode.NotFound); return@post }
                // A body no larger than an inline commit's (an encoding worker sends its small results here) shares the small
                // commits' slots; larger or unsized senders keep their own, so a slow upload cannot hold the small ones up.
                val small = (call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: Long.MAX_VALUE) <= INLINE_BYTES
                withContext(if (small) CoordinatorIo.results else CoordinatorIo.packedResults) {
                    requireWritableStorage(); val session = call.session
                    // Reading stops at the header and its declared blobs, which bounds an encoded body as well.
                    call.bodyStream(4L + headerLimit + PACKED_BYTES).use { input ->
                        require(session.executionClass == ExecutionClass.SOLVE)
                        val body = WorkerPackedCommit.read(input, headerLimit)
                        require(body.owner.session == session.id && body.owner.allocation == session.allocation)
                        store.execution.authorizeCommit(body.owner, body.result)
                        artifacts.putPacked(session.jobId, body.blobs, input)
                        backend.commit(body.owner, body.result)
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            post("/uploads-packed") {
                if (artifacts !is ResultJournal) { call.respond(HttpStatusCode.NotFound); return@post }
                withContext(CoordinatorIo.packedResults) {
                    requireWritableStorage(); val session = call.session
                    require(session.executionClass == ExecutionClass.SOLVE)
                    call.bodyStream(4L + PACKED_HEADER_BYTES + PACKED_BYTES).use { input ->
                        val body = WorkerPackedArtifacts.read(input)
                        session.requireOwns(body.owner); store.execution.authorize(body.owner)
                        // A batch acknowledges only durable data. The complete row still needs its final commit.
                        artifacts.putPacked(session.jobId, body.blobs, input)
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            get("/provenances/{sha}") {
                // Whether a build provenance a compact record names is kept ([RecordTransfer]): 404 asks the worker for it.
                val s = call.session; require(s.executionClass == ExecutionClass.SOLVE)
                val sha = call.parameters["sha"]!!; require(sha.matches(SHA256))
                val kept = withContext(CoordinatorIo.artifacts) { store.plans.hasProvenance(sha) }
                call.respond(if (kept) HttpStatusCode.NoContent else HttpStatusCode.NotFound)
            }
            put("/provenances/{sha}") {
                withContext(CoordinatorIo.artifacts) {
                    requireWritableStorage(); val s = call.session; require(s.executionClass == ExecutionClass.SOLVE)
                    val owner = Json.decodeFromString<AttemptOwner>(call.request.headers["X-Lab-Attempt"] ?: throw ExecutionFenced("attempt required"))
                    s.requireOwns(owner); store.execution.authorize(owner)
                    val sha = call.parameters["sha"]!!; require(sha.matches(SHA256))
                    store.plans.putProvenance(sha, call.bodyText(RecordTransfer.PROVENANCE_BYTES))
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            get("/inputs/{sha}") {
                withContext(CoordinatorIo.artifacts) {
                    requireWritableStorage(); val s = call.session; val sha = call.parameters["sha"]!!
                    val summary = requireNotNull(bundleSummary(s.id, sha))
                    val exported = if (summary.tree == null) null else {
                        val bundle = requireNotNull(store.execution.sessionBundle(s.id, sha))
                        requireNotNull(NativePreparedTrees.environment()).archive(bundle) { requireWritableStorage() }
                    }
                    val range = call.request.headers[HttpHeaders.Range] ?: "bytes=0-"
                    val match = requireNotNull(Regex("bytes=([0-9]+)-([0-9]*)").matchEntire(range))
                    val from = match.groupValues[1].toLong()
                    val total = exported?.let(java.nio.file.Files::size) ?: artifacts.size(s.jobId, sha); require(from in 0 until total)
                    val requestedEnd = match.groupValues[2].toLongOrNull() ?: total - 1
                    val end = minOf(requestedEnd, total - 1, from + 8L * 1024 * 1024 - 1); require(end >= from)
                    call.response.status(HttpStatusCode.PartialContent)
                    call.response.header(HttpHeaders.ContentRange, "bytes $from-$end/$total")
                    call.response.header(HttpHeaders.AcceptRanges, "bytes")
                    call.respondOutputStream(ContentType.Application.OctetStream) {
                        withContext(CoordinatorIo.artifacts) {
                            (exported?.let { java.nio.file.Files.newInputStream(it) } ?: artifacts.open(s.jobId, sha, verify = false)).use { input ->
                                input.skipNBytes(from); var left = end - from + 1; val buffer = ByteArray(64 * 1024)
                                while (left > 0) { val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()); check(n > 0); write(buffer, 0, n); left -= n }
                            }
                        }
                    }
                }
            }
            get("/uploads/{sha}") {
                withContext(CoordinatorIo.artifacts) {
                    requireWritableStorage(); val s = call.session; val owner = call.request.headers["X-Lab-Attempt"]?.let { Json.decodeFromString<AttemptOwner>(it) } ?: throw ExecutionFenced("attempt required")
                    s.requireOwns(owner); store.execution.authorize(owner)
                    val sha = call.parameters["sha"]!!
                    val reused = if (call.request.queryParameters["reuse"] == "true") artifacts.reuse(s.jobId, sha) else null
                    call.respond(UploadReply(reused ?: artifacts.offset(s.jobId, sha)))
                }
            }
            put("/uploads/{sha}") {
                withContext(CoordinatorIo.artifacts) {
                    requireWritableStorage(); val s = call.session; val owner = Json.decodeFromString<AttemptOwner>(call.request.headers["X-Lab-Attempt"] ?: throw ExecutionFenced("attempt required"))
                    s.requireOwns(owner); store.execution.authorize(owner)
                    // Ranged uploads stay raw: their offsets count the stored bytes.
                    require(!call.encodedBody())
                    val bytes = call.request.queryParameters["bytes"]!!.toLong(); val offset = call.request.queryParameters["offset"]!!.toLong()
                    val result = call.receiveChannel().toInputStream().use { artifacts.put(s.jobId, call.parameters["sha"]!!, bytes, offset, it) }
                    if (result == bytes && call.request.queryParameters["reuse"] == "true") artifacts.remember(s.jobId, call.parameters["sha"]!!)
                    call.respond(UploadReply(result))
                }
            }
        }
        // Single-use host mTLS bootstrap endpoint (served behind Caddy's existing /worker/v1/* proxy).
        post("/worker/v1/host-bootstrap") {
            val issuer = bootstrapTokens
            if (issuer == null) {
                call.respond(HttpStatusCode.NotFound, "host bootstrap not configured")
                return@post
            }
            val token = call.request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.trim().orEmpty()
            val secret = withContext(CoordinatorIo.capacity) { issuer.consume(token) }
            if (secret == null) {
                call.respond(HttpStatusCode.Unauthorized, "invalid or expired bootstrap token")
                return@post
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(secret, ContentType.Application.Json)
        }
    }
}

/**
 * Whether the request's body is zstd-encoded ([RequestEncoding]); any other encoding but identity is refused. Routes
 * that read their body through [bodyBytes], [bodyText] or [bodyStream] decode it; the others refuse an encoded one.
 */
private fun ApplicationCall.encodedBody(): Boolean = when (request.headers[HttpHeaders.ContentEncoding]?.trim()?.lowercase()) {
    null, "", "identity" -> false
    RequestEncoding.ZSTD -> true
    else -> throw IllegalArgumentException("unsupported request encoding")
}

/** The request's decoded body, refused past [limit] bytes; an encoded one is also refused past its own limit. */
private suspend fun ApplicationCall.bodyBytes(limit: Int): ByteArray {
    val encoded = encodedBody()
    val received = if (encoded) RequestEncoding.encodedLimit(limit.toLong()) else limit.toLong()
    val bytes = receiveChannel().readRemaining(received + 1).readByteArray()
    require(bytes.size <= received)
    return if (encoded) RequestEncoding.decode(bytes, limit) else bytes
}

private suspend fun ApplicationCall.bodyText(limit: Int = 4 * 1024 * 1024): String = String(bodyBytes(limit))

/** The request's decoded body as a stream bounded to [limit] decoded bytes (and encoded bytes when zstd-encoded). */
private suspend fun ApplicationCall.bodyStream(limit: Long): java.io.InputStream =
    RequestEncoding.decodeStream(receiveChannel().toInputStream(), limit, encodedBody())

/** The most a registration's body, a release name, may be. */
private const val REGISTRATION_BYTES = 8 * 1024
private const val CLAIM_BYTES = 1024
internal const val SOLVE_WAIT_MS = 5_000L

private val SESSION = AttributeKey<ExecutionSession>("WorkerSession")

/** The session [WorkerAuth] authenticated this call as. */
private val ApplicationCall.session: ExecutionSession get() = attributes[SESSION]

private fun ApplicationCall.credentials() = WorkerCredentials(parameters["id"]!!,
    request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ") ?: throw ExecutionFenced("credential required"),
    request.headers["X-Lab-Allocation"] ?: throw ExecutionFenced("allocation required"),
    request.headers["X-Lab-Identity"] ?: throw ExecutionFenced("workload identity required"))

private class WorkerAuthConfig {
    lateinit var backend: NomadBackend
}

/** Registration's own path, matched whole: a suffix match would exempt any route whose last segment is `register`. */
private val REGISTER_PATH = Regex("/worker/v1/sessions/[^/]+/register")

/**
 * Authenticates every call under a worker session's route before its handler runs, and keeps the session for it
 * ([session]): a route added there is authenticated whether or not it asks. Registration alone is exempt, by its whole
 * path and method ([REGISTER_PATH]): it presents the credentials the session is then bound to.
 */
private val WorkerAuth = createRouteScopedPlugin("WorkerAuth", ::WorkerAuthConfig) {
    val backend = pluginConfig.backend
    onCall { call ->
        if (call.request.httpMethod == HttpMethod.Post && REGISTER_PATH.matches(call.request.path())) return@onCall
        val c = call.credentials()
        call.attributes.put(SESSION, withContext(CoordinatorIo.control) { backend.authenticate(c.session, c.token, c.allocation, c.identity) })
    }
}

/** What a worker presents on every call: its session and bearer token, its Nomad allocation and workload identity. */
internal data class WorkerCredentials(val session: String, val token: String, val allocation: String, val identity: String) {
    override fun toString() = "WorkerCredentials(session=$session, allocation=$allocation)"
}

/** Refuse [owner] unless it is an attempt of this session on its bound allocation. */
internal fun ExecutionSession.requireOwns(owner: AttemptOwner) =
    require(owner.session == id && owner.allocation == allocation) { "attempt owner does not match the session" }
